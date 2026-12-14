import { describe, expect, it } from 'vitest';
import { makeEvent, makeRun } from '../test/support';
import { appendPage, mergeEvents, mergeSnapshot, upsertRun } from './merge';

const OLDER = makeRun({ id: 'a', createdAt: '2026-01-01T00:00:00Z' });
const NEWER = makeRun({ id: 'b', createdAt: '2026-01-02T00:00:00Z' });
const NEWEST = makeRun({ id: 'c', createdAt: '2026-01-03T00:00:00Z' });

describe('upsertRun', () => {
  it('insertsAnUnknownRunInCreatedAtDescendingOrder', () => {
    const result = upsertRun([NEWEST, OLDER], NEWER, null, false);

    expect(result.map((run) => run.id)).toEqual(['c', 'b', 'a']);
  });

  it('breaksCreatedAtTiesByIdDescending', () => {
    const low = makeRun({ id: 'a', createdAt: OLDER.createdAt });
    const high = makeRun({ id: 'z', createdAt: OLDER.createdAt });

    const result = upsertRun([low], high, null, false);

    expect(result.map((run) => run.id)).toEqual(['z', 'a']);
  });

  it('ignoresAnUnknownRunBeyondTheLastLoadedRowWhenMorePagesExist', () => {
    const result = upsertRun([NEWEST, NEWER], OLDER, null, true);

    expect(result.map((run) => run.id)).toEqual(['c', 'b']);
  });

  it('appendsAnUnknownRunBeyondTheLastRowWhenNoMorePagesRemain', () => {
    const result = upsertRun([NEWEST, NEWER], OLDER, null, false);

    expect(result.map((run) => run.id)).toEqual(['c', 'b', 'a']);
  });

  it('ignoresAnUnknownRunOutsideTheFilter', () => {
    const running = makeRun({ id: 'x', status: 'running' });

    expect(upsertRun([OLDER], running, 'queued', false)).toEqual([OLDER]);
  });

  it('doesNotOverwriteANewerRunWithAnOlderOne', () => {
    const stored = makeRun({
      id: 'a',
      status: 'running',
      updatedAt: '2026-01-01T00:00:05Z',
    });
    const stale = makeRun({
      id: 'a',
      status: 'queued',
      updatedAt: '2026-01-01T00:00:01Z',
    });

    expect(upsertRun([stored], stale, null, false)).toEqual([stored]);
  });

  it('replacesWhenUpdatedAtIsEqual', () => {
    const stored = makeRun({ id: 'a', status: 'queued' });
    const same = makeRun({ id: 'a', status: 'running' });

    expect(upsertRun([stored], same, null, false)).toEqual([same]);
  });

  it('removesARunWhoseNewStatusLeavesTheFilter', () => {
    const stored = makeRun({ id: 'a', status: 'queued' });
    const moved = makeRun({
      id: 'a',
      status: 'running',
      updatedAt: '2026-01-01T00:00:09Z',
    });

    expect(upsertRun([stored], moved, 'queued', false)).toEqual([]);
  });

  it('keepsARunWhoseStaleUpdateWouldHaveLeftTheFilter', () => {
    const stored = makeRun({
      id: 'a',
      status: 'queued',
      updatedAt: '2026-01-01T00:00:09Z',
    });
    const stale = makeRun({
      id: 'a',
      status: 'running',
      updatedAt: '2026-01-01T00:00:01Z',
    });

    expect(upsertRun([stored], stale, 'queued', false)).toEqual([stored]);
  });
});

describe('mergeEvents', () => {
  it('ignoresAnEventWhoseIdIsAlreadyPresent', () => {
    const events = [makeEvent({ id: 1 })];

    expect(mergeEvents(events, [makeEvent({ id: 1, message: 'dup' })])).toBe(
      events,
    );
  });

  it('keepsEventsSortedById', () => {
    const result = mergeEvents(
      [makeEvent({ id: 5 })],
      [makeEvent({ id: 2 }), makeEvent({ id: 9 })],
    );

    expect(result.map((event) => event.id)).toEqual([2, 5, 9]);
  });
});

describe('appendPage', () => {
  it('skipsRunsAlreadyInserted', () => {
    const result = appendPage([NEWER], [NEWER, OLDER]);

    expect(result.map((run) => run.id)).toEqual(['b', 'a']);
  });
});

describe('mergeSnapshot', () => {
  const stale = makeRun({ id: 'a', updatedAt: '2026-01-01T00:00:00Z' });
  const fresh = makeRun({
    id: 'a',
    status: 'running',
    updatedAt: '2026-01-01T00:00:09Z',
  });
  const NO_ARRIVALS: ReadonlySet<string> = new Set();

  it('keepsAStoredRunThatIsNewerThanTheSnapshotCopy', () => {
    expect(mergeSnapshot([fresh], [stale], null, NO_ARRIVALS, false)).toEqual([
      fresh,
    ]);
  });

  it('takesTheSnapshotCopyWhenItIsNewerOrSame', () => {
    expect(mergeSnapshot([stale], [fresh], null, NO_ARRIVALS, false)).toEqual([
      fresh,
    ]);
    expect(mergeSnapshot([fresh], [fresh], null, NO_ARRIVALS, false)).toEqual([
      fresh,
    ]);
  });

  it('dropsAStoredRunTheSnapshotDoesNotContain', () => {
    expect(mergeSnapshot([fresh], [], null, NO_ARRIVALS, false)).toEqual([]);
  });

  it('dropsANewerStoredRunThatLeftTheFilter', () => {
    expect(
      mergeSnapshot([fresh], [stale], 'queued', NO_ARRIVALS, false),
    ).toEqual([]);
  });

  it('keepsAnArrivedRunTheSnapshotDoesNotContain', () => {
    const result = mergeSnapshot(
      [NEWEST],
      [NEWER, OLDER],
      null,
      new Set(['c']),
      false,
    );

    expect(result.map((run) => run.id)).toEqual(['c', 'b', 'a']);
  });

  it('placesAKeptRunInCreatedAtOrder', () => {
    const result = mergeSnapshot(
      [NEWER],
      [NEWEST, OLDER],
      null,
      new Set(['b']),
      false,
    );

    expect(result.map((run) => run.id)).toEqual(['c', 'b', 'a']);
  });

  it('dropsAnArrivedRunOutsideTheFilter', () => {
    const running = makeRun({
      id: 'x',
      status: 'running',
      createdAt: NEWEST.createdAt,
    });

    const result = mergeSnapshot(
      [running],
      [NEWER],
      'queued',
      new Set(['x']),
      false,
    );

    expect(result.map((run) => run.id)).toEqual(['b']);
  });

  it('dropsAnArrivedRunBeyondTheLastRowWhenMorePagesExist', () => {
    const result = mergeSnapshot(
      [OLDER],
      [NEWEST, NEWER],
      null,
      new Set(['a']),
      true,
    );

    expect(result.map((run) => run.id)).toEqual(['c', 'b']);
  });

  it('keepsAnArrivedRunBeyondTheLastRowWhenNoMorePagesRemain', () => {
    const result = mergeSnapshot(
      [OLDER],
      [NEWEST, NEWER],
      null,
      new Set(['a']),
      false,
    );

    expect(result.map((run) => run.id)).toEqual(['c', 'b', 'a']);
  });
});
