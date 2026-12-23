import {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useMemo,
  useReducer,
  useRef,
  type ReactNode,
} from 'react';
import { useSearchParams } from 'react-router';
import type { Client } from '../api/client';
import { isRun, isRunEvent } from '../api/client';
import { ApiError, RUN_NOT_FOUND, describeError } from '../api/errors';
import { AWAITING_APPROVAL, type Run } from '../api/types';
import { parseFilter } from './filters';
import type { RunFilter } from './merge';
import { initialState, reducer, type State } from './reducer';

export const STREAM_RETRY_INITIAL_MS = 1000;
export const STREAM_RETRY_MAX_MS = 30_000;
export const STREAM_URL = '/api/v1/runs/stream';
// EventSource.CLOSED from the HTML standard; jsdom has no EventSource to read it from.
const READY_STATE_CLOSED = 2;

/** The slice of EventSource the provider uses, so tests can inject a fake. */
export interface StreamSource {
  readonly readyState: number;
  addEventListener(type: string, listener: (event: Event) => void): void;
  close(): void;
}

export type StreamFactory = () => StreamSource;

export const browserStream: StreamFactory = () => new EventSource(STREAM_URL);

interface RunsContextValue {
  state: State;
  client: Client;
  setFilter(filter: RunFilter): void;
  reloadList(): void;
  loadMore(): void;
  reloadApprovals(): void;
  loadMoreApprovals(): void;
  openRun(id: string): void;
  closeRun(): void;
  reloadDetail(): void;
  runSubmitted(run: Run): void;
}

const RunsContext = createContext<RunsContextValue | null>(null);

export function useRuns(): RunsContextValue {
  const value = useContext(RunsContext);
  if (value === null) throw new Error('useRuns needs a RunsProvider');
  return value;
}

/** Parses a stream message; drops (and names the event type of) one that is unusable. */
function parseMessage<T>(
  type: string,
  event: Event,
  isValid: (value: unknown) => value is T,
): T | null {
  const data = (event as MessageEvent).data;
  let parsed: unknown = null;
  try {
    parsed = JSON.parse(String(data));
  } catch {
    // Reported below with the other unusable shapes.
  }
  if (!isValid(parsed)) {
    console.warn(`Dropped a malformed "${type}" stream event`);
    return null;
  }
  return parsed;
}

export function RunsProvider({
  client,
  createStream,
  children,
}: {
  client: Client;
  /** Must be a stable reference: a new one reopens the stream. */
  createStream: StreamFactory;
  children: ReactNode;
}) {
  const [params] = useSearchParams();
  // Read once, so a page opened on a filtered URL never asks for the unfiltered list.
  const [state, dispatch] = useReducer(reducer, params, (url) => ({
    ...initialState,
    filter: parseFilter(url),
  }));
  const stateRef = useRef(state);
  const listRequest = useRef(0);
  const listAbort = useRef<AbortController | null>(null);
  const approvalsRequest = useRef(0);
  const detailRequest = useRef(0);
  const refetchAll = useRef<() => void>(() => {});
  const refetchDetail = useRef<(id: string) => void>(() => {});

  useEffect(() => {
    stateRef.current = state;
  });

  const loadList = useCallback(
    async (filter: RunFilter) => {
      const request = ++listRequest.current;
      listAbort.current?.abort();
      const { signal } = (listAbort.current = new AbortController());
      // A run delivered after this point may be missing from the snapshot.
      dispatch({ type: 'listRequested' });
      try {
        const page = await client.listRuns({ ...filter, signal });
        if (request !== listRequest.current) return;
        dispatch({
          type: 'listLoaded',
          runs: page.items,
          nextCursor: page.nextCursor,
        });
      } catch (error) {
        if (request !== listRequest.current) return;
        dispatch({ type: 'listFailed', message: describeError(error) });
      }
    },
    [client],
  );

  const loadApprovals = useCallback(async () => {
    const request = ++approvalsRequest.current;
    // A run delivered after this point may be missing from the snapshot.
    dispatch({ type: 'approvalsRequested' });
    try {
      const page = await client.listRuns({ status: AWAITING_APPROVAL });
      if (request !== approvalsRequest.current) return;
      dispatch({
        type: 'approvalsLoaded',
        runs: page.items,
        nextCursor: page.nextCursor,
      });
    } catch (error) {
      if (request !== approvalsRequest.current) return;
      dispatch({ type: 'approvalsFailed', message: describeError(error) });
    }
  }, [client]);

  const loadDetail = useCallback(
    async (id: string) => {
      const request = ++detailRequest.current;
      try {
        const detail = await client.getRun(id);
        if (request !== detailRequest.current) return;
        dispatch({ type: 'detailLoaded', ...detail });
      } catch (error) {
        if (request !== detailRequest.current) return;
        const notFound =
          error instanceof ApiError && error.type === RUN_NOT_FOUND;
        dispatch({
          type: 'detailFailed',
          id,
          load: notFound
            ? { kind: 'not-found' }
            : { kind: 'error', message: describeError(error) },
        });
      }
    },
    [client],
  );

  useEffect(() => {
    refetchAll.current = () => {
      const { filter, detail } = stateRef.current;
      void loadList(filter);
      void loadApprovals();
      if (detail) void loadDetail(detail.id);
    };
    refetchDetail.current = (id) => void loadDetail(id);
  }, [loadList, loadApprovals, loadDetail]);

  // Declared before the fetch effect below: the stream opens before the first fetch.
  useEffect(() => {
    let source: StreamSource | null = null;
    let timer: ReturnType<typeof setTimeout> | undefined;
    let delay = STREAM_RETRY_INITIAL_MS;

    const connect = () => {
      const current = createStream();
      source = current;
      current.addEventListener('open', () => {
        delay = STREAM_RETRY_INITIAL_MS;
        dispatch({ type: 'connection', connected: true });
        refetchAll.current();
      });
      current.addEventListener('error', () => {
        dispatch({ type: 'connection', connected: false });
        // Not closed means the browser is reconnecting by itself.
        if (current.readyState !== READY_STATE_CLOSED) return;
        current.close();
        timer = setTimeout(connect, delay);
        delay = Math.min(delay * 2, STREAM_RETRY_MAX_MS);
      });
      current.addEventListener('run', (event) => {
        const run = parseMessage('run', event, isRun);
        if (!run) return;
        // A status change brings a result, evaluation or decision the run event lacks.
        const open = stateRef.current.detail;
        if (open?.id === run.id && open.run?.status !== run.status) {
          refetchDetail.current(run.id);
        }
        dispatch({ type: 'runReceived', run });
      });
      current.addEventListener('run-event', (event) => {
        const parsed = parseMessage('run-event', event, isRunEvent);
        if (parsed) dispatch({ type: 'eventReceived', event: parsed });
      });
    };

    connect();
    return () => {
      clearTimeout(timer);
      source?.close();
    };
  }, [createStream]);

  useEffect(() => {
    void loadList(state.filter);
  }, [loadList, state.filter]);

  useEffect(() => {
    void loadApprovals();
  }, [loadApprovals]);

  const setFilter = useCallback((filter: RunFilter) => {
    dispatch({ type: 'filterChanged', filter });
  }, []);

  const reloadList = useCallback(() => {
    dispatch({ type: 'listLoading' });
    void loadList(stateRef.current.filter);
  }, [loadList]);

  const loadMore = useCallback(async () => {
    const { nextCursor, filter, loadingMore } = stateRef.current;
    if (nextCursor === null || loadingMore) return;
    const request = listRequest.current;
    dispatch({ type: 'moreStarted' });
    try {
      const page = await client.listRuns({
        ...filter,
        cursor: nextCursor,
      });
      // A refetch or filter change since the click makes this page stale.
      if (request !== listRequest.current) return;
      dispatch({
        type: 'moreLoaded',
        cursor: nextCursor,
        runs: page.items,
        nextCursor: page.nextCursor,
      });
    } catch (error) {
      if (request !== listRequest.current) return;
      dispatch({
        type: 'moreFailed',
        cursor: nextCursor,
        message: describeError(error),
      });
    }
  }, [client]);

  const loadMoreApprovals = useCallback(async () => {
    const { nextCursor, loadingMore } = stateRef.current.approvals;
    if (nextCursor === null || loadingMore) return;
    const request = approvalsRequest.current;
    dispatch({ type: 'approvalsMoreStarted' });
    try {
      const page = await client.listRuns({
        status: AWAITING_APPROVAL,
        cursor: nextCursor,
      });
      // A refetch since the click makes this page stale.
      if (request !== approvalsRequest.current) return;
      dispatch({
        type: 'approvalsMoreLoaded',
        cursor: nextCursor,
        runs: page.items,
        nextCursor: page.nextCursor,
      });
    } catch (error) {
      if (request !== approvalsRequest.current) return;
      dispatch({
        type: 'approvalsMoreFailed',
        cursor: nextCursor,
        message: describeError(error),
      });
    }
  }, [client]);

  const openRun = useCallback(
    (id: string) => {
      dispatch({ type: 'detailOpened', id });
      void loadDetail(id);
    },
    [loadDetail],
  );

  const closeRun = useCallback(() => {
    detailRequest.current++;
    dispatch({ type: 'detailClosed' });
  }, []);

  const reloadDetail = useCallback(() => {
    const open = stateRef.current.detail;
    if (open) void loadDetail(open.id);
  }, [loadDetail]);

  const runSubmitted = useCallback((run: Run) => {
    dispatch({ type: 'runReceived', run });
  }, []);

  const value = useMemo(
    () => ({
      state,
      client,
      setFilter,
      reloadList,
      loadMore: () => void loadMore(),
      reloadApprovals: () => void loadApprovals(),
      loadMoreApprovals: () => void loadMoreApprovals(),
      openRun,
      closeRun,
      reloadDetail,
      runSubmitted,
    }),
    [
      state,
      client,
      setFilter,
      reloadList,
      loadMore,
      loadApprovals,
      loadMoreApprovals,
      openRun,
      closeRun,
      reloadDetail,
      runSubmitted,
    ],
  );

  return <RunsContext.Provider value={value}>{children}</RunsContext.Provider>;
}
