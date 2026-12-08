import type {
  Decision,
  Evaluation,
  Run,
  RunDetail,
  RunEvent,
} from '../api/types';
import {
  appendPage,
  isNewerOrSame,
  mergeEvents,
  mergeSnapshot,
  upsertRun,
  type StatusFilter,
} from './merge';

export type Load =
  { kind: 'loading' } | { kind: 'ready' } | { kind: 'error'; message: string };

export type DetailLoad = Load | { kind: 'not-found' };

export interface DetailState {
  id: string;
  load: DetailLoad;
  run: Run | null;
  events: readonly RunEvent[];
  result: string | null;
  evaluation: Evaluation | null;
  decision: Decision | null;
}

export interface State {
  filter: StatusFilter;
  runs: readonly Run[];
  nextCursor: string | null;
  list: Load;
  loadingMore: boolean;
  moreError: string | null;
  detail: DetailState | null;
  connected: boolean;
}

export const initialState: State = {
  filter: null,
  runs: [],
  nextCursor: null,
  list: { kind: 'loading' },
  loadingMore: false,
  moreError: null,
  detail: null,
  connected: false,
};

export type Action =
  | { type: 'filterChanged'; filter: StatusFilter }
  | { type: 'listLoading' }
  | { type: 'listLoaded'; runs: readonly Run[]; nextCursor: string | null }
  | { type: 'listFailed'; message: string }
  | { type: 'moreStarted' }
  | { type: 'moreLoaded'; runs: readonly Run[]; nextCursor: string | null }
  | { type: 'moreFailed'; message: string }
  | { type: 'runReceived'; run: Run }
  | { type: 'eventReceived'; event: RunEvent }
  | { type: 'detailOpened'; id: string }
  | { type: 'detailClosed' }
  | ({ type: 'detailLoaded' } & RunDetail)
  | { type: 'detailFailed'; id: string; load: DetailLoad }
  | { type: 'connection'; connected: boolean };

function withRun(detail: DetailState, run: Run): DetailState {
  if (detail.run && !isNewerOrSame(run, detail.run)) return detail;
  return { ...detail, run };
}

export function reducer(state: State, action: Action): State {
  switch (action.type) {
    case 'filterChanged':
      return {
        ...state,
        filter: action.filter,
        runs: [],
        nextCursor: null,
        list: { kind: 'loading' },
        loadingMore: false,
        moreError: null,
      };
    case 'listLoading':
      return { ...state, list: { kind: 'loading' } };
    case 'listLoaded':
      return {
        ...state,
        runs: mergeSnapshot(state.runs, action.runs, state.filter),
        nextCursor: action.nextCursor,
        list: { kind: 'ready' },
        loadingMore: false,
        moreError: null,
      };
    case 'listFailed':
      // Keep what is on screen when only a background refresh failed.
      return state.list.kind === 'ready'
        ? state
        : { ...state, list: { kind: 'error', message: action.message } };
    case 'moreStarted':
      return { ...state, loadingMore: true, moreError: null };
    case 'moreLoaded':
      return {
        ...state,
        runs: appendPage(state.runs, action.runs),
        nextCursor: action.nextCursor,
        loadingMore: false,
      };
    case 'moreFailed':
      return { ...state, loadingMore: false, moreError: action.message };
    case 'runReceived':
      return {
        ...state,
        runs: upsertRun(
          state.runs,
          action.run,
          state.filter,
          state.nextCursor !== null,
        ),
        detail:
          state.detail?.id === action.run.id
            ? withRun(state.detail, action.run)
            : state.detail,
      };
    case 'eventReceived':
      if (state.detail?.id !== action.event.runId) return state;
      return {
        ...state,
        detail: {
          ...state.detail,
          events: mergeEvents(state.detail.events, [action.event]),
        },
      };
    case 'detailOpened':
      return {
        ...state,
        detail: {
          id: action.id,
          load: { kind: 'loading' },
          run: null,
          events: [],
          result: null,
          evaluation: null,
          decision: null,
        },
      };
    case 'detailClosed':
      return { ...state, detail: null };
    case 'detailLoaded': {
      if (state.detail?.id !== action.run.id) return state;
      const detail = withRun(state.detail, action.run);
      return {
        ...state,
        detail: {
          ...detail,
          load: { kind: 'ready' },
          events: mergeEvents(detail.events, action.events),
          result: action.result,
          evaluation: action.evaluation,
          decision: action.decision,
        },
      };
    }
    case 'detailFailed':
      if (state.detail?.id !== action.id) return state;
      // As with the list: a failed background refresh leaves the loaded run showing.
      if (state.detail.load.kind === 'ready') return state;
      return { ...state, detail: { ...state.detail, load: action.load } };
    case 'connection':
      return { ...state, connected: action.connected };
  }
}
