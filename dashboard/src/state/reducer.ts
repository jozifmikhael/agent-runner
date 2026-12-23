import {
  AWAITING_APPROVAL,
  type Decision,
  type Evaluation,
  type Run,
  type RunDetail,
  type RunEvent,
} from '../api/types';
import {
  appendPage,
  isNewerOrSame,
  loadedThrough,
  mergeEvents,
  mergeSnapshot,
  NO_FILTER,
  sameFilter,
  statusFilter,
  upsertRun,
  type LoadedThrough,
  type RunFilter,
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

/** The needs-approval queue: a list of its own, independent of the runs filter. */
export interface ApprovalsState {
  runs: readonly Run[];
  nextCursor: string | null;
  loadedThrough: LoadedThrough;
  list: Load;
  loadingMore: boolean;
  moreError: string | null;
  /** Newest copy of each run delivered while the request is in flight; null when none is. */
  arrivals: ReadonlyMap<string, Run> | null;
  /** The same for a Load more request in flight; null when none is. A new list request clears it, as does a list that no longer ends at its cursor: the Load more result is then dropped. */
  moreArrivals: ReadonlyMap<string, Run> | null;
}

export interface State {
  filter: RunFilter;
  runs: readonly Run[];
  nextCursor: string | null;
  loadedThrough: LoadedThrough;
  list: Load;
  loadingMore: boolean;
  moreError: string | null;
  /** Newest copy of each run delivered while the request is in flight; null when none is. */
  listArrivals: ReadonlyMap<string, Run> | null;
  /** The same for a Load more request in flight; null when none is. A new list request clears it, as does a list that no longer ends at its cursor: the Load more result is then dropped. */
  moreArrivals: ReadonlyMap<string, Run> | null;
  approvals: ApprovalsState;
  detail: DetailState | null;
  connected: boolean;
}

export const initialState: State = {
  filter: NO_FILTER,
  runs: [],
  nextCursor: null,
  loadedThrough: null,
  list: { kind: 'loading' },
  loadingMore: false,
  moreError: null,
  listArrivals: null,
  moreArrivals: null,
  approvals: {
    runs: [],
    nextCursor: null,
    loadedThrough: null,
    list: { kind: 'loading' },
    loadingMore: false,
    moreError: null,
    arrivals: null,
    moreArrivals: null,
  },
  detail: null,
  connected: false,
};

interface NextPage {
  /** The cursor the page was requested with. */
  cursor: string;
  runs: readonly Run[];
  nextCursor: string | null;
}

export type Action =
  | { type: 'filterChanged'; filter: RunFilter }
  | { type: 'listRequested' }
  | { type: 'listLoading' }
  | { type: 'listLoaded'; runs: readonly Run[]; nextCursor: string | null }
  | { type: 'listFailed'; message: string }
  | { type: 'moreStarted' }
  | ({ type: 'moreLoaded' } & NextPage)
  | { type: 'moreFailed'; cursor: string; message: string }
  | { type: 'approvalsRequested' }
  | { type: 'approvalsLoaded'; runs: readonly Run[]; nextCursor: string | null }
  | { type: 'approvalsFailed'; message: string }
  | { type: 'approvalsMoreStarted' }
  | ({ type: 'approvalsMoreLoaded' } & NextPage)
  | { type: 'approvalsMoreFailed'; cursor: string; message: string }
  | { type: 'runReceived'; run: Run }
  | { type: 'eventReceived'; event: RunEvent }
  | { type: 'detailOpened'; id: string }
  | { type: 'detailClosed' }
  | ({ type: 'detailLoaded' } & RunDetail)
  | { type: 'detailFailed'; id: string; load: DetailLoad }
  | { type: 'connection'; connected: boolean };

/**
 * Whether a Load more request still continues the list. A refetch that was already in flight
 * when it was sent can land first and move the end of the list, and rows appended after that
 * would leave a gap.
 */
function continuesList(
  list: { loadingMore: boolean; nextCursor: string | null },
  cursor: string | null,
): boolean {
  return list.loadingMore && list.nextCursor === cursor;
}

const APPROVALS_FILTER = statusFilter(AWAITING_APPROVAL);
const NO_ARRIVALS: ReadonlyMap<string, Run> = new Map();

function withArrival(
  arrivals: ReadonlyMap<string, Run> | null,
  run: Run,
): ReadonlyMap<string, Run> | null {
  if (!arrivals) return null;
  const stored = arrivals.get(run.id);
  if (stored && !isNewerOrSame(run, stored)) return arrivals;
  return new Map(arrivals).set(run.id, run);
}

function withRun(detail: DetailState, run: Run): DetailState {
  if (detail.run && !isNewerOrSame(run, detail.run)) return detail;
  return { ...detail, run };
}

export function reducer(state: State, action: Action): State {
  switch (action.type) {
    case 'filterChanged':
      if (sameFilter(action.filter, state.filter)) return state;
      return {
        ...state,
        filter: action.filter,
        runs: [],
        nextCursor: null,
        loadedThrough: null,
        list: { kind: 'loading' },
        loadingMore: false,
        moreError: null,
        listArrivals: null,
        moreArrivals: null,
      };
    case 'listRequested':
      return {
        ...state,
        // The result of a Load more sent before this is dropped, so nothing would end it.
        loadingMore: false,
        listArrivals: new Map(),
        moreArrivals: null,
      };
    case 'listLoading':
      return { ...state, list: { kind: 'loading' } };
    case 'listLoaded': {
      const end = loadedThrough(action.runs, action.nextCursor);
      const moreContinues = continuesList(state, action.nextCursor);
      return {
        ...state,
        runs: mergeSnapshot(
          state.runs,
          action.runs,
          state.filter,
          state.listArrivals ?? NO_ARRIVALS,
          end,
        ),
        nextCursor: action.nextCursor,
        loadedThrough: end,
        list: { kind: 'ready' },
        loadingMore: moreContinues,
        moreError: null,
        listArrivals: null,
        moreArrivals: moreContinues ? state.moreArrivals : null,
      };
    }
    case 'listFailed':
      // Keep what is on screen when only a background refresh failed.
      return state.list.kind === 'ready'
        ? { ...state, listArrivals: null }
        : {
            ...state,
            list: { kind: 'error', message: action.message },
            listArrivals: null,
          };
    case 'moreStarted':
      return {
        ...state,
        loadingMore: true,
        moreError: null,
        moreArrivals: new Map(),
      };
    case 'moreLoaded': {
      if (!continuesList(state, action.cursor)) return state;
      const end = loadedThrough(action.runs, action.nextCursor);
      return {
        ...state,
        runs: appendPage(
          state.runs,
          action.runs,
          state.filter,
          state.moreArrivals ?? NO_ARRIVALS,
          end,
        ),
        nextCursor: action.nextCursor,
        loadedThrough: end,
        loadingMore: false,
        moreArrivals: null,
      };
    }
    case 'moreFailed':
      if (!continuesList(state, action.cursor)) return state;
      return {
        ...state,
        loadingMore: false,
        moreError: action.message,
        moreArrivals: null,
      };
    case 'approvalsRequested':
      return {
        ...state,
        approvals: {
          ...state.approvals,
          loadingMore: false,
          arrivals: new Map(),
          moreArrivals: null,
        },
      };
    case 'approvalsLoaded': {
      const end = loadedThrough(action.runs, action.nextCursor);
      const moreContinues = continuesList(state.approvals, action.nextCursor);
      return {
        ...state,
        approvals: {
          runs: mergeSnapshot(
            state.approvals.runs,
            action.runs,
            APPROVALS_FILTER,
            state.approvals.arrivals ?? NO_ARRIVALS,
            end,
          ),
          nextCursor: action.nextCursor,
          loadedThrough: end,
          list: { kind: 'ready' },
          loadingMore: moreContinues,
          moreError: null,
          arrivals: null,
          moreArrivals: moreContinues ? state.approvals.moreArrivals : null,
        },
      };
    }
    case 'approvalsFailed':
      // As with the runs list: a failed background refresh leaves the queue showing.
      return state.approvals.list.kind === 'ready'
        ? { ...state, approvals: { ...state.approvals, arrivals: null } }
        : {
            ...state,
            approvals: {
              ...state.approvals,
              list: { kind: 'error', message: action.message },
              arrivals: null,
            },
          };
    case 'approvalsMoreStarted':
      return {
        ...state,
        approvals: {
          ...state.approvals,
          loadingMore: true,
          moreError: null,
          moreArrivals: new Map(),
        },
      };
    case 'approvalsMoreLoaded': {
      if (!continuesList(state.approvals, action.cursor)) return state;
      const end = loadedThrough(action.runs, action.nextCursor);
      return {
        ...state,
        approvals: {
          ...state.approvals,
          runs: appendPage(
            state.approvals.runs,
            action.runs,
            APPROVALS_FILTER,
            state.approvals.moreArrivals ?? NO_ARRIVALS,
            end,
          ),
          nextCursor: action.nextCursor,
          loadedThrough: end,
          loadingMore: false,
          moreArrivals: null,
        },
      };
    }
    case 'approvalsMoreFailed':
      if (!continuesList(state.approvals, action.cursor)) return state;
      return {
        ...state,
        approvals: {
          ...state.approvals,
          loadingMore: false,
          moreError: action.message,
          moreArrivals: null,
        },
      };
    case 'runReceived':
      return {
        ...state,
        approvals: {
          ...state.approvals,
          runs: upsertRun(
            state.approvals.runs,
            action.run,
            APPROVALS_FILTER,
            state.approvals.loadedThrough,
          ),
          arrivals: withArrival(state.approvals.arrivals, action.run),
          moreArrivals: withArrival(state.approvals.moreArrivals, action.run),
        },
        runs: upsertRun(
          state.runs,
          action.run,
          state.filter,
          state.loadedThrough,
        ),
        listArrivals: withArrival(state.listArrivals, action.run),
        moreArrivals: withArrival(state.moreArrivals, action.run),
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
