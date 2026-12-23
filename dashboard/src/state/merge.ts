import type { Run, RunEvent, RunStatus } from '../api/types';

/** What the runs list shows; a null part does not filter. */
export interface RunFilter {
  status: RunStatus | null;
  tag: string | null;
  q: string | null;
}

export const NO_FILTER: RunFilter = { status: null, tag: null, q: null };

export function statusFilter(status: RunStatus): RunFilter {
  return { ...NO_FILTER, status };
}

export function sameFilter(a: RunFilter, b: RunFilter): boolean {
  return a.status === b.status && a.tag === b.tag && a.q === b.q;
}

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

// The server's ILIKE lowercases each character on its own: toLowerCase alone would turn İ
// into two characters and a word-final Σ into ς, and drop a run the server matches.
function foldCase(text: string): string {
  return text.replaceAll('İ', 'i').replaceAll('Σ', 'σ').toLowerCase();
}

function matchesFilter(run: Run, { status, tag, q }: RunFilter): boolean {
  return (
    (status === null || run.status === status) &&
    (tag === null || run.tags.includes(tag)) &&
    (q === null || foldCase(run.task).includes(foldCase(q)))
  );
}

/**
 * Where the loaded rows end: the last row of the last page, as the server sent it, or null
 * when no page follows. The next page starts after this row even if it has since left the
 * list, so the last row still showing cannot stand in for it.
 */
export type LoadedThrough = Run | null;

export function loadedThrough(
  page: readonly Run[],
  nextCursor: string | null,
): LoadedThrough {
  return nextCursor === null ? null : (page.at(-1) ?? null);
}

/** Applies a run the stream (or a submit) delivered to the loaded rows of the list. */
export function upsertRun(
  runs: readonly Run[],
  incoming: Run,
  filter: RunFilter,
  end: LoadedThrough,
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
  // Past the end it belongs to a page not loaded yet.
  if (end && compareRuns(incoming, end) > 0) return runs;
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
 * entered the filter past the end, which was skipped then, gets its place now.
 */
export function appendPage(
  runs: readonly Run[],
  page: readonly Run[],
  filter: RunFilter,
  arrivals: ReadonlyMap<string, Run>,
  end: LoadedThrough,
): readonly Run[] {
  const known = new Set(runs.map((run) => run.id));
  const fresh = page.filter((run) => !known.has(run.id));
  return [...arrivals.values()].reduce<readonly Run[]>(
    (rows, run) => upsertRun(rows, run, filter, end),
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
 * every other stored row the snapshot does not contain is dropped. Such a run need not be
 * stored: it was skipped if it was past the end of the rows the snapshot replaces.
 */
export function mergeSnapshot(
  stored: readonly Run[],
  snapshot: readonly Run[],
  filter: RunFilter,
  arrived: ReadonlyMap<string, Run>,
  end: LoadedThrough,
): readonly Run[] {
  const byId = new Map(stored.map((run) => [run.id, run]));
  const merged = snapshot.flatMap((run) => {
    const known = newestKnown(byId.get(run.id), arrived.get(run.id));
    if (!known || isNewerOrSame(run, known)) return [run];
    return matchesFilter(known, filter) ? [known] : [];
  });
  const inSnapshot = new Set(snapshot.map((run) => run.id));
  return [...arrived.values()]
    .filter((run) => !inSnapshot.has(run.id))
    .reduce<readonly Run[]>(
      (runs, run) =>
        upsertRun(runs, newestKnown(byId.get(run.id), run) ?? run, filter, end),
      merged,
    );
}
