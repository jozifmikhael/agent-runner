import type { Run, RunEvent, RunStatus } from '../api/types';

export type StatusFilter = RunStatus | null;

function time(iso: string): number {
  return Date.parse(iso);
}

/** Newest first, then by id descending: the order `GET /runs` returns. */
export function compareRuns(a: Run, b: Run): number {
  const byCreated = time(b.createdAt) - time(a.createdAt);
  if (byCreated !== 0) return byCreated;
  return a.id < b.id ? 1 : a.id > b.id ? -1 : 0;
}

export function isNewerOrSame(incoming: Run, stored: Run): boolean {
  return time(incoming.updatedAt) >= time(stored.updatedAt);
}

function matchesFilter(run: Run, filter: StatusFilter): boolean {
  return filter === null || run.status === filter;
}

/** Applies a run the stream (or a submit) delivered to the loaded page of the list. */
export function upsertRun(
  runs: readonly Run[],
  incoming: Run,
  filter: StatusFilter,
  hasMorePages: boolean,
): readonly Run[] {
  const index = runs.findIndex((run) => run.id === incoming.id);
  const inFilter = matchesFilter(incoming, filter);

  if (index >= 0) {
    const stored = runs[index]!;
    if (!isNewerOrSame(incoming, stored)) return runs;
    if (!inFilter) return runs.filter((run) => run.id !== incoming.id);
    return runs.map((run) => (run.id === incoming.id ? incoming : run));
  }

  if (!inFilter) return runs;
  const last = runs.at(-1);
  // Beyond the last loaded row it belongs to a page not loaded yet.
  if (hasMorePages && last && compareRuns(incoming, last) > 0) return runs;
  const position = runs.findIndex((run) => compareRuns(incoming, run) < 0);
  if (position < 0) return [...runs, incoming];
  return [...runs.slice(0, position), incoming, ...runs.slice(position)];
}

/** Adds events, ignoring ids already present, kept sorted by id. */
export function mergeEvents(
  events: readonly RunEvent[],
  incoming: readonly RunEvent[],
): readonly RunEvent[] {
  const known = new Set(events.map((event) => event.id));
  const fresh = incoming.filter((event) => !known.has(event.id));
  if (fresh.length === 0) return events;
  return [...events, ...fresh].sort((a, b) => a.id - b.id);
}

/**
 * Appends a page, skipping runs the stream already inserted. The page was read before the
 * changes the stream delivered while the request was in flight, so those are applied again
 * on top of it: a newer copy replaces its row or removes it from the filter, and a run that
 * entered the filter past the last loaded row, which was skipped then, gets its place now.
 */
export function appendPage(
  runs: readonly Run[],
  page: readonly Run[],
  filter: StatusFilter,
  arrivals: ReadonlyMap<string, Run>,
  hasMorePages: boolean,
): readonly Run[] {
  const known = new Set(runs.map((run) => run.id));
  const fresh = page.filter((run) => !known.has(run.id));
  return [...arrivals.values()].reduce<readonly Run[]>(
    (rows, run) => upsertRun(rows, run, filter, hasMorePages),
    [...runs, ...fresh],
  );
}

function newestKnown(
  stored: Run | undefined,
  arrived: Run | undefined,
): Run | undefined {
  if (!stored || !arrived) return stored ?? arrived;
  return isNewerOrSame(arrived, stored) ? arrived : stored;
}

/**
 * A fresh list snapshot replaces the loaded rows, except where a newer copy is known: a
 * copy the stream delivered while the request was in flight decides when it is newer than
 * the snapshot's row, even after its leaving event has already removed the row from the
 * list (the same rule as the detail refetch). The snapshot is otherwise authoritative
 * for membership, except for a run delivered after the request was sent: its commit
 * can follow the snapshot's read, so it is kept (placed like any streamed run) and
 * every other stored row the snapshot does not contain is dropped.
 */
export function mergeSnapshot(
  stored: readonly Run[],
  snapshot: readonly Run[],
  filter: StatusFilter,
  arrived: ReadonlyMap<string, Run>,
  hasMorePages: boolean,
): readonly Run[] {
  const byId = new Map(stored.map((run) => [run.id, run]));
  const merged = snapshot.flatMap((run) => {
    const known = newestKnown(byId.get(run.id), arrived.get(run.id));
    if (!known || isNewerOrSame(run, known)) return [run];
    return matchesFilter(known, filter) ? [known] : [];
  });
  const inSnapshot = new Set(snapshot.map((run) => run.id));
  return stored
    .filter((run) => arrived.has(run.id) && !inSnapshot.has(run.id))
    .reduce<readonly Run[]>(
      (runs, run) => upsertRun(runs, run, filter, hasMorePages),
      merged,
    );
}
