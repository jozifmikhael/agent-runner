import { describe, expect, it } from 'vitest';
import type { Run } from '../api/types';
import { makeEvent, makeRun } from '../test/support';
import { appendPage, mergeEvents, mergeSnapshot, upsertRun } from './merge';

const OLDER = makeRun({ id: 'a', createdAt: '2026-01-01T00:00:00Z' });
const NEWER = makeRun({ id: 'b', createdAt: '2026-01-02T00:00:00Z' });
const NEWEST = makeRun({ id: 'c', createdAt: '2026-01-03T00:00:00Z' });

describe('upsertRun', () => {
  it('insertsAnUnknownRunInCreatedAtDescendingOrder', () => {
    const result = upsertRun([NEWEST, OLDER], NEWER, null, null);

    expect(result.map((run) => run.id)).toEqual(['c', 'b', 'a']);
  });

  it('breaksCreatedAtTiesByIdDescending', () => {
    const low = makeRun({ id: 'a', createdAt: OLDER.createdAt });
    const high = makeRun({ id: 'z', createdAt: OLDER.createdAt });

    const result = upsertRun([low], high, null, null);

    expect(result.map((run) => run.id)).toEqual(['z', 'a']);
  });

  it('ignoresAnUnknownRunBeyondTheLastLoadedRowWhenMorePagesExist', () => {
    const result = upsertRun([NEWEST, NEWER], OLDER, null, NEWER);

    expect(result.map((run) => run.id)).toEqual(['c', 'b']);
  });

  it('appendsAnUnknownRunBeyondTheLastRowWhenNoMorePagesRemain', () => {
    const result = upsertRun([NEWEST, NEWER], OLDER, null, null);

    expect(result.map((run) => run.id)).toEqual(['c', 'b', 'a']);
  });

  it('insertsARunBeforeTheEndWhoseRowHasLeft', () => {
    expect(upsertRun([NEWEST], NEWER, null, OLDER)).toEqual([NEWEST, NEWER]);
  });

  it('ignoresARunBeyondTheEndWhenNoRowIsLeft', () => {
    expect(upsertRun([], OLDER, null, NEWER)).toEqual([]);
  });

  it('ignoresAnUnknownRunOutsideTheFilter', () => {
    const running = makeRun({ id: 'x', status: 'running' });

    expect(upsertRun([OLDER], running, 'queued', null)).toEqual([OLDER]);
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

    expect(upsertRun([stored], stale, null, null)).toEqual([stored]);
  });

  it('replacesWhenUpdatedAtIsEqual', () => {
    const stored = makeRun({ id: 'a', status: 'queued' });
    const same = makeRun({ id: 'a', status: 'running' });

    expect(upsertRun([stored], same, null, null)).toEqual([same]);
  });

  it('removesARunWhoseNewStatusLeavesTheFilter', () => {
    const stored = makeRun({ id: 'a', status: 'queued' });
    const moved = makeRun({
      id: 'a',
      status: 'running',
      updatedAt: '2026-01-01T00:00:09Z',
    });

    expect(upsertRun([stored], moved, 'queued', null)).toEqual([]);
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

    expect(upsertRun([stored], stale, 'queued', null)).toEqual([stored]);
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
  const NONE: ReadonlyMap<string, Run> = new Map();
  const T0 = '2026-01-01T00:00:00Z';
  const T9 = '2026-01-01T00:00:09Z';

  it('appendPageSkipsRowsAlreadyListed', () => {
    const result = appendPage([NEWER], [NEWER, OLDER], null, NONE, null);

    expect(result.map((run) => run.id)).toEqual(['b', 'a']);
  });

  it('appendPageDropsARowWhoseArrivalLeftTheFilter', () => {
    const queued = makeRun({ id: 'a', status: 'queued', updatedAt: T0 });
    const claimed = { ...queued, status: 'running' as const, updatedAt: T9 };

    const result = appendPage(
      [NEWER],
      [queued],
      'queued',
      new Map([[claimed.id, claimed]]),
      null,
    );

    expect(result).toEqual([NEWER]);
  });

  it('appendPageKeepsThePageRowWhenTheArrivalIsOlder', () => {
    const page = makeRun({ id: 'a', status: 'queued', updatedAt: T9 });
    const older = { ...page, status: 'running' as const, updatedAt: T0 };

    const result = appendPage(
      [NEWER],
      [page],
      'queued',
      new Map([[older.id, older]]),
      null,
    );

    expect(result).toEqual([NEWER, page]);
  });

  it('appendPageUsesANewerArrivalStillInTheFilter', () => {
    const page = makeRun({ id: 'a', task: 'old', updatedAt: T0 });
    const newer = { ...page, task: 'new', updatedAt: T9 };

    const result = appendPage(
      [NEWER],
      [page],
      null,
      new Map([[newer.id, newer]]),
      null,
    );

    expect(result).toEqual([NEWER, newer]);
  });

  it('appendPageInsertsAnArrivalThatEnteredTheFilterWithinThePage', () => {
    const result = appendPage(
      [NEWEST],
      [OLDER],
      null,
      new Map([[NEWER.id, NEWER]]),
      OLDER,
    );

    expect(result).toEqual([NEWEST, NEWER, OLDER]);
  });

  it('appendPageInsertsAnArrivalAfterThePagesLastRowLeftTheFilter', () => {
    const last = { ...OLDER, status: 'queued' as const, updatedAt: T0 };
    const claimed = { ...last, status: 'running' as const, updatedAt: T9 };
    const requeued = { ...NEWER, status: 'queued' as const };
    const first = { ...NEWEST, status: 'queued' as const };

    const result = appendPage(
      [first],
      [last],
      'queued',
      new Map<string, Run>([
        [claimed.id, claimed],
        [requeued.id, requeued],
      ]),
      last,
    );

    expect(result).toEqual([first, requeued]);
  });

  it('appendPageLeavesAnArrivalBeyondThePageForALaterOne', () => {
    const result = appendPage(
      [NEWEST],
      [NEWER],
      null,
      new Map([[OLDER.id, OLDER]]),
      NEWER,
    );

    expect(result).toEqual([NEWEST, NEWER]);
  });

  it('appendPageAddsAnArrivalPastTheLastPage', () => {
    const result = appendPage(
      [NEWEST],
      [NEWER],
      null,
      new Map([[OLDER.id, OLDER]]),
      null,
    );

    expect(result).toEqual([NEWEST, NEWER, OLDER]);
  });
});

describe('mergeSnapshot', () => {
  const stale = makeRun({ id: 'a', updatedAt: '2026-01-01T00:00:00Z' });
  const fresh = makeRun({
    id: 'a',
    status: 'running',
    updatedAt: '2026-01-01T00:00:09Z',
  });
  const NO_ARRIVALS: ReadonlyMap<string, Run> = new Map();

  it('keepsAStoredRunThatIsNewerThanTheSnapshotCopy', () => {
    expect(mergeSnapshot([fresh], [stale], null, NO_ARRIVALS, null)).toEqual([
      fresh,
    ]);
  });

  it('takesTheSnapshotCopyWhenItIsNewerOrSame', () => {
    expect(mergeSnapshot([stale], [fresh], null, NO_ARRIVALS, null)).toEqual([
      fresh,
    ]);
    expect(mergeSnapshot([fresh], [fresh], null, NO_ARRIVALS, null)).toEqual([
      fresh,
    ]);
  });

  it('dropsAStoredRunTheSnapshotDoesNotContain', () => {
    expect(mergeSnapshot([fresh], [], null, NO_ARRIVALS, null)).toEqual([]);
  });

  it('dropsANewerStoredRunThatLeftTheFilter', () => {
    expect(
      mergeSnapshot([fresh], [stale], 'queued', NO_ARRIVALS, null),
    ).toEqual([]);
  });

  it('keepsAnArrivedRunTheSnapshotDoesNotContain', () => {
    const result = mergeSnapshot(
      [NEWEST],
      [NEWER, OLDER],
      null,
      new Map([['c', NEWEST]]),
      null,
    );

    expect(result.map((run) => run.id)).toEqual(['c', 'b', 'a']);
  });

  it('addsAnArrivedRunThatWasPastTheEndOfTheReplacedRows', () => {
    const result = mergeSnapshot(
      [NEWEST],
      [NEWEST, OLDER],
      null,
      new Map([['b', NEWER]]),
      OLDER,
    );

    expect(result.map((run) => run.id)).toEqual(['c', 'b', 'a']);
  });

  it('keepsTheStoredCopyOfAnArrivedRunWhenItIsNewer', () => {
    expect(
      mergeSnapshot([fresh], [], null, new Map([['a', stale]]), null),
    ).toEqual([fresh]);
  });

  it('placesAKeptRunInCreatedAtOrder', () => {
    const result = mergeSnapshot(
      [NEWER],
      [NEWEST, OLDER],
      null,
      new Map([['b', NEWER]]),
      null,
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
      new Map([['x', running]]),
      null,
    );

    expect(result.map((run) => run.id)).toEqual(['b']);
  });

  it('dropsAnArrivedRunBeyondTheLastRowWhenMorePagesExist', () => {
    const result = mergeSnapshot(
      [OLDER],
      [NEWEST, NEWER],
      null,
      new Map([['a', OLDER]]),
      NEWER,
    );

    expect(result.map((run) => run.id)).toEqual(['c', 'b']);
  });

  it('keepsAnArrivedRunBeyondTheLastRowWhenNoMorePagesRemain', () => {
    const result = mergeSnapshot(
      [OLDER],
      [NEWEST, NEWER],
      null,
      new Map([['a', OLDER]]),
      null,
    );

    expect(result.map((run) => run.id)).toEqual(['c', 'b', 'a']);
  });

  describe('copies delivered while the request was in flight', () => {
    const t0 = '2026-01-01T00:00:00Z';
    const t5 = '2026-01-01T00:00:05Z';
    const t9 = '2026-01-01T00:00:09Z';
    const Q = makeRun({ id: 'q', status: 'queued' });
    const H = makeRun({ id: 'h', status: 'awaiting_approval' });

    it('dropsASnapshotRowWhoseArrivedCopyIsNewerAndOutsideTheFilter', () => {
      const snapshotRow = { ...H, updatedAt: t0 };
      const arrived = { ...H, status: 'succeeded' as const, updatedAt: t9 };

      const result = mergeSnapshot(
        [],
        [snapshotRow],
        'awaiting_approval',
        new Map([['h', arrived]]),
        null,
      );

      expect(result).toEqual([]);
    });

    it('keepsTheArrivedCopyWhenItIsNewerAndStillInTheFilter', () => {
      const snapshotRow = { ...Q, updatedAt: t0 };
      const arrived = { ...Q, updatedAt: t9, attempt: 1 };

      const result = mergeSnapshot(
        [],
        [snapshotRow],
        'queued',
        new Map([['q', arrived]]),
        null,
      );

      expect(result).toEqual([arrived]);
    });

    it('takesTheSnapshotRowWhenTheArrivedCopyIsTheSameVersion', () => {
      const snapshotRow = { ...Q, updatedAt: t5 };
      const arrived = { ...Q, status: 'running' as const, updatedAt: t5 };

      const result = mergeSnapshot(
        [],
        [snapshotRow],
        'queued',
        new Map([['q', arrived]]),
        null,
      );

      expect(result).toEqual([snapshotRow]);
    });

    it('prefersTheNewerOfTheStoredAndArrivedCopies', () => {
      const storedCopy = { ...Q, updatedAt: t9 };
      const arrived = { ...Q, status: 'running' as const, updatedAt: t5 };

      const result = mergeSnapshot(
        [storedCopy],
        [{ ...Q, updatedAt: t0 }],
        'queued',
        new Map([['q', arrived]]),
        null,
      );

      expect(result).toEqual([storedCopy]);
    });

    it('prefersTheArrivedCopyWhenItTiesTheStoredCopy', () => {
      const storedCopy = { ...Q, updatedAt: t5 };
      const arrived = { ...Q, status: 'running' as const, updatedAt: t5 };

      const result = mergeSnapshot(
        [storedCopy],
        [{ ...Q, updatedAt: t0 }],
        'queued',
        new Map([['q', arrived]]),
        null,
      );

      expect(result).toEqual([]);
    });
  });
});
