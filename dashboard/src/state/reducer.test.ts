import { describe, expect, it } from 'vitest';
import type { Run } from '../api/types';
import { makeRun } from '../test/support';
import { NO_FILTER, statusFilter } from './merge';
import { initialState, reducer, type Action, type State } from './reducer';

const A = makeRun({
  id: '00000000-0000-4000-8000-00000000000a',
  createdAt: '2026-01-01T00:00:00Z',
  task: 'task a',
});
const B = makeRun({
  id: '00000000-0000-4000-8000-00000000000b',
  createdAt: '2026-01-02T00:00:00Z',
  task: 'task b',
});

const Q = makeRun({
  id: '00000000-0000-4000-8000-00000000000c',
  task: 'task q',
  status: 'queued',
});
const T0 = '2026-01-01T00:00:00Z';
const T5 = '2026-01-01T00:00:05Z';
const T9 = '2026-01-01T00:00:09Z';

const [OLDEST, OLDER, NEWER, NEWEST] = [1, 2, 3, 4].map((day) =>
  makeRun({
    id: `00000000-0000-4000-8000-0000000000d${day}`,
    createdAt: `2026-01-0${day}T00:00:00Z`,
    status: 'awaiting_approval',
  }),
) as [Run, Run, Run, Run];

function apply(...actions: Action[]): State {
  return actions.reduce(reducer, initialState);
}

describe('reducer', () => {
  it('doesNotUndoARunEventWithAnOlderListSnapshot', () => {
    const stale = makeRun({ updatedAt: '2026-01-01T00:00:00Z' });
    const fresh = makeRun({
      status: 'running',
      updatedAt: '2026-01-01T00:00:09Z',
    });
    const state = reducer(initialState, { type: 'runReceived', run: fresh });

    const next = reducer(state, {
      type: 'listLoaded',
      runs: [stale],
      nextCursor: null,
    });

    expect(next.runs).toEqual([fresh]);
  });

  it('listKeepsARunReceivedWhileItsRequestWasInFlight', () => {
    const next = apply(
      { type: 'listRequested' },
      { type: 'runReceived', run: B },
      { type: 'listLoaded', runs: [A], nextCursor: null },
    );

    expect(next.runs).toEqual([B, A]);
  });

  it('listLeavesOutARunThatLeftTheFilterWhileItsRequestWasInFlight', () => {
    const next = apply(
      { type: 'filterChanged', filter: statusFilter('queued') },
      { type: 'listRequested' },
      { type: 'listLoaded', runs: [{ ...Q, updatedAt: T0 }], nextCursor: null },
      { type: 'listRequested' },
      {
        type: 'runReceived',
        run: { ...Q, status: 'running', updatedAt: T9 },
      },
      { type: 'listLoaded', runs: [{ ...Q, updatedAt: T0 }], nextCursor: null },
    );

    expect(next.runs).toEqual([]);
  });

  it('filterChangeLeavesOutARunThatLeftTheFilterInFlight', () => {
    const next = apply(
      { type: 'filterChanged', filter: statusFilter('queued') },
      { type: 'listRequested' },
      {
        type: 'runReceived',
        run: { ...Q, status: 'running', updatedAt: T9 },
      },
      { type: 'listLoaded', runs: [{ ...Q, updatedAt: T0 }], nextCursor: null },
    );

    expect(next.runs).toEqual([]);
  });

  it('arrivalsKeepTheNewestDeliveredCopy', () => {
    const next = apply(
      { type: 'listRequested' },
      { type: 'runReceived', run: { ...B, updatedAt: T9 } },
      { type: 'runReceived', run: { ...B, updatedAt: T5 } },
    );

    expect(next.listArrivals?.get(B.id)).toEqual({ ...B, updatedAt: T9 });
  });

  it('arrivalsKeepTheLaterCopyOfTheSameVersion', () => {
    const next = apply(
      { type: 'listRequested' },
      { type: 'runReceived', run: { ...B, updatedAt: T5 } },
      {
        type: 'runReceived',
        run: { ...B, status: 'running', updatedAt: T5 },
      },
    );

    expect(next.listArrivals?.get(B.id)).toEqual({
      ...B,
      status: 'running',
      updatedAt: T5,
    });
  });

  it('recordsNoArrivalsOutsideARequest', () => {
    const next = apply(
      { type: 'listRequested' },
      { type: 'listLoaded', runs: [A], nextCursor: null },
      { type: 'runReceived', run: B },
    );

    expect(next.listArrivals).toBeNull();
  });

  it('aNewerRequestRestartsTheArrivals', () => {
    const next = apply(
      { type: 'listRequested' },
      { type: 'runReceived', run: B },
      { type: 'listRequested' },
      { type: 'listLoaded', runs: [A], nextCursor: null },
    );

    expect(next.runs).toEqual([A]);
  });

  it('listFailedEndsTheArrivalWindow', () => {
    const next = apply(
      { type: 'listRequested' },
      { type: 'listLoaded', runs: [], nextCursor: null },
      { type: 'listRequested' },
      { type: 'runReceived', run: B },
      { type: 'listFailed', message: 'down' },
    );

    expect(next.listArrivals).toBeNull();
  });

  it('filterChangedEndsTheArrivalWindow', () => {
    const next = apply(
      { type: 'listRequested' },
      { type: 'runReceived', run: B },
      { type: 'filterChanged', filter: statusFilter('queued') },
    );

    expect(next.listArrivals).toBeNull();
  });

  it('aFailedFirstLoadEndsTheArrivalWindow', () => {
    const next = apply(
      { type: 'listRequested' },
      { type: 'listFailed', message: 'down' },
    );

    expect(next.listArrivals).toBeNull();
  });

  describe('loadMore', () => {
    const queued = makeRun({
      id: '00000000-0000-4000-8000-0000000000b1',
      status: 'queued',
      updatedAt: T0,
    });
    const claimed = { ...queued, status: 'running' as const, updatedAt: T9 };

    it('moreLoadedDropsARunThatLeftTheFilterWhileInFlight', () => {
      const next = apply(
        { type: 'filterChanged', filter: statusFilter('queued') },
        { type: 'listLoaded', runs: [], nextCursor: 'cursor-1' },
        { type: 'moreStarted', request: 1, cursor: 'cursor-1' },
        { type: 'runReceived', run: claimed },
        {
          type: 'moreLoaded',
          request: 1,
          runs: [queued],
          nextCursor: null,
        },
      );

      expect(next.runs).toEqual([]);
    });

    it.each([
      { nextCursor: 'cursor-2', expected: [NEWEST, NEWER, OLDER] },
      { nextCursor: null, expected: [NEWEST, NEWER, OLDER, OLDEST] },
    ])(
      'moreLoadedShowsARunThatEnteredTheListWhileInFlight($nextCursor)',
      ({ nextCursor, expected }) => {
        const next = apply(
          { type: 'listLoaded', runs: [NEWEST], nextCursor: 'cursor-1' },
          { type: 'moreStarted', request: 1, cursor: 'cursor-1' },
          { type: 'runReceived', run: NEWER },
          { type: 'runReceived', run: OLDEST },
          { type: 'moreLoaded', request: 1, runs: [OLDER], nextCursor },
        );

        expect(next.runs).toEqual(expected);
      },
    );

    it('showsARunThatEntersAfterTheLastLoadedRowLeft', () => {
      const next = apply(
        { type: 'filterChanged', filter: statusFilter('awaiting_approval') },
        { type: 'listLoaded', runs: [NEWEST, OLDER], nextCursor: 'cursor-1' },
        {
          type: 'runReceived',
          run: { ...OLDER, status: 'succeeded', updatedAt: T9 },
        },
        { type: 'runReceived', run: NEWER },
        { type: 'runReceived', run: OLDEST },
      );

      expect(next.runs).toEqual([NEWEST, NEWER]);
    });

    it('aFullyLoadedListTakesARunPastItsLastRow', () => {
      const next = apply(
        { type: 'listLoaded', runs: [NEWEST], nextCursor: null },
        { type: 'runReceived', run: OLDER },
      );

      expect(next.runs).toEqual([NEWEST, OLDER]);
    });

    describe('a refetch that lands during a Load more', () => {
      const started = apply(
        { type: 'listLoaded', runs: [NEWEST, NEWER], nextCursor: 'cursor-1' },
        { type: 'listRequested' },
        { type: 'moreStarted', request: 1, cursor: 'cursor-1' },
        { type: 'listLoaded', runs: [NEWEST], nextCursor: 'cursor-0' },
      );

      it('dropsAPageRequestedBeforeTheEndMoved', () => {
        const next = reducer(started, {
          type: 'moreLoaded',
          request: 1,
          runs: [OLDEST],
          nextCursor: null,
        });

        expect(next.runs).toEqual([NEWEST]);
        expect(next.nextCursor).toBe('cursor-0');
      });

      it('endsTheLoadMoreItReplaced', () => {
        expect(started.moreRequest).toBeNull();
        expect(started.moreArrivals).toBeNull();
      });

      it('keepsTheNextLoadMoreRunningWhenTheOldOneFails', () => {
        const next = [
          { type: 'moreStarted', request: 2, cursor: 'cursor-0' } as const,
          { type: 'moreFailed', request: 1, message: 'down' } as const,
        ].reduce<State>(reducer, started);

        expect(next.moreRequest).toBe(2);
        expect(next.moreError).toBeNull();
      });

      it('ignoresAnAbandonedPageWhenTheListEndsAtItsCursorAgain', () => {
        const next = (
          [
            { type: 'listLoaded', runs: [NEWEST], nextCursor: 'cursor-1' },
            { type: 'moreStarted', request: 2, cursor: 'cursor-1' },
            {
              type: 'moreLoaded',
              request: 1,
              runs: [OLDEST],
              nextCursor: null,
            },
          ] satisfies Action[]
        ).reduce<State>(reducer, started);

        expect(next.runs).toEqual([NEWEST]);
        expect(next.moreRequest).toBe(2);
      });

      it('doesNotStartFromACursorTheListHasLeft', () => {
        const next = reducer(started, {
          type: 'moreStarted',
          request: 2,
          cursor: 'cursor-1',
        });

        expect(next).toBe(started);
      });

      it('keepsALoadMoreWhoseCursorStillEndsTheList', () => {
        const next = apply(
          { type: 'listLoaded', runs: [NEWEST], nextCursor: 'cursor-1' },
          { type: 'listRequested' },
          { type: 'moreStarted', request: 1, cursor: 'cursor-1' },
          { type: 'listLoaded', runs: [NEWEST], nextCursor: 'cursor-1' },
        );

        expect(next.moreRequest).toBe(1);
      });
    });

    it('aFailedRefetchLeavesLoadMoreUsable', () => {
      const next = apply(
        { type: 'listLoaded', runs: [NEWEST], nextCursor: 'cursor-1' },
        { type: 'moreStarted', request: 1, cursor: 'cursor-1' },
        { type: 'listRequested' },
        { type: 'listFailed', message: 'down' },
      );

      expect(next.moreRequest).toBeNull();
    });

    it('moreFailedClearsMoreArrivals', () => {
      const started = apply(
        { type: 'listLoaded', runs: [], nextCursor: 'cursor-1' },
        { type: 'moreStarted', request: 1, cursor: 'cursor-1' },
      );
      expect(started.moreArrivals).toEqual(new Map());

      const next = reducer(started, {
        type: 'moreFailed',
        request: 1,
        message: 'down',
      });

      expect(next.moreArrivals).toBeNull();
    });

    it('filterChangedEndsTheLoadMoreOfTheOldFilter', () => {
      const next = apply(
        { type: 'listLoaded', runs: [], nextCursor: 'cursor-1' },
        { type: 'moreStarted', request: 1, cursor: 'cursor-1' },
        { type: 'filterChanged', filter: statusFilter('queued') },
      );

      expect(next.moreRequest).toBeNull();
    });

    it('filterChangedClearsMoreArrivals', () => {
      const next = apply(
        { type: 'listLoaded', runs: [], nextCursor: 'cursor-1' },
        { type: 'moreStarted', request: 1, cursor: 'cursor-1' },
        { type: 'filterChanged', filter: statusFilter('queued') },
      );

      expect(next.moreArrivals).toBeNull();
    });

    it('listRequestedClearsMoreArrivals', () => {
      const next = apply(
        { type: 'listLoaded', runs: [], nextCursor: 'cursor-1' },
        { type: 'moreStarted', request: 1, cursor: 'cursor-1' },
        { type: 'listRequested' },
      );

      expect(next.moreArrivals).toBeNull();
    });

    it('moreLoadedClearsMoreArrivals', () => {
      const next = apply(
        { type: 'listLoaded', runs: [], nextCursor: 'cursor-1' },
        { type: 'moreStarted', request: 1, cursor: 'cursor-1' },
        { type: 'moreLoaded', request: 1, runs: [], nextCursor: null },
      );

      expect(next.moreArrivals).toBeNull();
    });
  });

  describe('approvals', () => {
    const held = makeRun({
      id: '00000000-0000-4000-8000-0000000000a1',
      status: 'awaiting_approval',
      updatedAt: '2026-01-01T00:00:05Z',
    });

    it('approvalsGainARunThatEntersAwaitingApproval', () => {
      const next = reducer(initialState, { type: 'runReceived', run: held });

      expect(next.approvals.runs).toEqual([held]);
    });

    it('approvalsDropARunThatLeavesAwaitingApproval', () => {
      const state = reducer(initialState, { type: 'runReceived', run: held });

      const next = reducer(state, {
        type: 'runReceived',
        run: {
          ...held,
          status: 'succeeded',
          updatedAt: '2026-01-01T00:00:09Z',
        },
      });

      expect(next.approvals.runs).toEqual([]);
    });

    it('approvalsIgnoreARunOutsideTheLoadedPage', () => {
      const newer = makeRun({
        id: '00000000-0000-4000-8000-0000000000a2',
        status: 'awaiting_approval',
        createdAt: '2026-01-02T00:00:00Z',
      });
      const older = makeRun({
        id: '00000000-0000-4000-8000-0000000000a3',
        status: 'awaiting_approval',
        createdAt: '2025-12-01T00:00:00Z',
      });
      const state = reducer(initialState, {
        type: 'approvalsLoaded',
        runs: [newer],
        nextCursor: 'cursor-1',
      });

      const next = reducer(state, { type: 'runReceived', run: older });

      expect(next.approvals.runs).toEqual([newer]);
    });

    it('approvalsMoreLoadedDropsARunDecidedWhileInFlight', () => {
      const next = apply(
        { type: 'approvalsLoaded', runs: [], nextCursor: 'cursor-1' },
        { type: 'approvalsMoreStarted', request: 1, cursor: 'cursor-1' },
        {
          type: 'runReceived',
          run: { ...held, status: 'succeeded', updatedAt: T9 },
        },
        {
          type: 'approvalsMoreLoaded',
          request: 1,
          runs: [held],
          nextCursor: null,
        },
      );

      expect(next.approvals.runs).toEqual([]);
    });

    it.each([
      { nextCursor: 'cursor-2', expected: [NEWEST, NEWER, OLDER] },
      { nextCursor: null, expected: [NEWEST, NEWER, OLDER, OLDEST] },
    ])(
      'approvalsMoreLoadedShowsARunHeldWhileInFlight($nextCursor)',
      ({ nextCursor, expected }) => {
        const next = apply(
          { type: 'approvalsLoaded', runs: [NEWEST], nextCursor: 'cursor-1' },
          { type: 'approvalsMoreStarted', request: 1, cursor: 'cursor-1' },
          { type: 'runReceived', run: NEWER },
          { type: 'runReceived', run: OLDEST },
          {
            type: 'approvalsMoreLoaded',
            request: 1,
            runs: [OLDER],
            nextCursor,
          },
        );

        expect(next.approvals.runs).toEqual(expected);
      },
    );

    it('approvalsShowARunHeldAfterTheLastLoadedRowLeft', () => {
      const next = apply(
        {
          type: 'approvalsLoaded',
          runs: [NEWEST, OLDER],
          nextCursor: 'cursor-1',
        },
        {
          type: 'runReceived',
          run: { ...OLDER, status: 'succeeded', updatedAt: T9 },
        },
        { type: 'runReceived', run: NEWER },
        { type: 'runReceived', run: OLDEST },
      );

      expect(next.approvals.runs).toEqual([NEWEST, NEWER]);
    });

    it('fullyLoadedApprovalsTakeARunPastTheirLastRow', () => {
      const next = apply(
        { type: 'approvalsLoaded', runs: [NEWEST], nextCursor: null },
        { type: 'runReceived', run: OLDER },
      );

      expect(next.approvals.runs).toEqual([NEWEST, OLDER]);
    });

    describe('a refetch that lands during a Load more', () => {
      const started = apply(
        {
          type: 'approvalsLoaded',
          runs: [NEWEST, NEWER],
          nextCursor: 'cursor-1',
        },
        { type: 'approvalsRequested' },
        { type: 'approvalsMoreStarted', request: 1, cursor: 'cursor-1' },
        { type: 'approvalsLoaded', runs: [NEWEST], nextCursor: 'cursor-0' },
      );

      it('approvalsDropsAPageRequestedBeforeTheEndMoved', () => {
        const next = reducer(started, {
          type: 'approvalsMoreLoaded',
          request: 1,
          runs: [OLDEST],
          nextCursor: null,
        });

        expect(next.approvals.runs).toEqual([NEWEST]);
        expect(next.approvals.nextCursor).toBe('cursor-0');
      });

      it('approvalsEndsTheLoadMoreItReplaced', () => {
        expect(started.approvals.moreRequest).toBeNull();
        expect(started.approvals.moreArrivals).toBeNull();
      });

      it('approvalsKeepsTheNextLoadMoreRunningWhenTheOldOneFails', () => {
        const next = [
          {
            type: 'approvalsMoreStarted',
            request: 2,
            cursor: 'cursor-0',
          } as const,
          {
            type: 'approvalsMoreFailed',
            request: 1,
            message: 'down',
          } as const,
        ].reduce<State>(reducer, started);

        expect(next.approvals.moreRequest).toBe(2);
        expect(next.approvals.moreError).toBeNull();
      });

      it('approvalsIgnoresAnAbandonedPageWhenTheListEndsAtItsCursorAgain', () => {
        const next = (
          [
            { type: 'approvalsLoaded', runs: [NEWEST], nextCursor: 'cursor-1' },
            { type: 'approvalsMoreStarted', request: 2, cursor: 'cursor-1' },
            {
              type: 'approvalsMoreLoaded',
              request: 1,
              runs: [OLDEST],
              nextCursor: null,
            },
          ] satisfies Action[]
        ).reduce<State>(reducer, started);

        expect(next.approvals.runs).toEqual([NEWEST]);
        expect(next.approvals.moreRequest).toBe(2);
      });

      it('approvalsDoesNotStartFromACursorTheListHasLeft', () => {
        const next = reducer(started, {
          type: 'approvalsMoreStarted',
          request: 2,
          cursor: 'cursor-1',
        });

        expect(next).toBe(started);
      });

      it('approvalsKeepsALoadMoreWhoseCursorStillEndsTheList', () => {
        const next = apply(
          { type: 'approvalsLoaded', runs: [NEWEST], nextCursor: 'cursor-1' },
          { type: 'approvalsRequested' },
          { type: 'approvalsMoreStarted', request: 1, cursor: 'cursor-1' },
          { type: 'approvalsLoaded', runs: [NEWEST], nextCursor: 'cursor-1' },
        );

        expect(next.approvals.moreRequest).toBe(1);
      });
    });

    it('approvalsAFailedRefetchLeavesLoadMoreUsable', () => {
      const next = apply(
        { type: 'approvalsLoaded', runs: [NEWEST], nextCursor: 'cursor-1' },
        { type: 'approvalsMoreStarted', request: 1, cursor: 'cursor-1' },
        { type: 'approvalsRequested' },
        { type: 'approvalsFailed', message: 'down' },
      );

      expect(next.approvals.moreRequest).toBeNull();
    });

    it('approvalsMoreFailedClearsMoreArrivals', () => {
      const next = apply(
        { type: 'approvalsLoaded', runs: [], nextCursor: 'cursor-1' },
        { type: 'approvalsMoreStarted', request: 1, cursor: 'cursor-1' },
        { type: 'approvalsMoreFailed', request: 1, message: 'down' },
      );

      expect(next.approvals.moreArrivals).toBeNull();
    });

    it('approvalsRequestedClearsMoreArrivals', () => {
      const next = apply(
        { type: 'approvalsLoaded', runs: [], nextCursor: 'cursor-1' },
        { type: 'approvalsMoreStarted', request: 1, cursor: 'cursor-1' },
        { type: 'approvalsRequested' },
      );

      expect(next.approvals.moreArrivals).toBeNull();
    });

    it('approvalsLoadedKeepsTheMoreArrivalsOfALoadMoreInFlight', () => {
      const next = apply(
        { type: 'approvalsLoaded', runs: [], nextCursor: 'cursor-1' },
        { type: 'approvalsRequested' },
        { type: 'approvalsMoreStarted', request: 1, cursor: 'cursor-1' },
        {
          type: 'runReceived',
          run: { ...held, status: 'succeeded', updatedAt: T9 },
        },
        { type: 'approvalsLoaded', runs: [], nextCursor: 'cursor-1' },
        {
          type: 'approvalsMoreLoaded',
          request: 1,
          runs: [held],
          nextCursor: null,
        },
      );

      expect(next.approvals.runs).toEqual([]);
    });

    it('approvalsMoreLoadedClearsMoreArrivals', () => {
      const next = apply(
        { type: 'approvalsLoaded', runs: [], nextCursor: 'cursor-1' },
        { type: 'approvalsMoreStarted', request: 1, cursor: 'cursor-1' },
        {
          type: 'approvalsMoreLoaded',
          request: 1,
          runs: [],
          nextCursor: null,
        },
      );

      expect(next.approvals.moreArrivals).toBeNull();
    });

    it('approvalsKeepARunThatArrivedWhileTheirRequestWasInFlight', () => {
      const next = apply(
        { type: 'approvalsRequested' },
        { type: 'runReceived', run: held },
        { type: 'approvalsLoaded', runs: [], nextCursor: null },
      );

      expect(next.approvals.runs).toEqual([held]);
    });

    it('approvalsLeaveOutARunDecidedWhileTheirRequestWasInFlight', () => {
      const next = apply(
        { type: 'approvalsLoaded', runs: [held], nextCursor: null },
        { type: 'approvalsRequested' },
        {
          type: 'runReceived',
          run: { ...held, status: 'succeeded', updatedAt: T9 },
        },
        { type: 'approvalsLoaded', runs: [held], nextCursor: null },
      );

      expect(next.approvals.runs).toEqual([]);
    });

    it('approvalArrivalsKeepTheNewestDeliveredCopy', () => {
      const next = apply(
        { type: 'approvalsRequested' },
        { type: 'runReceived', run: { ...B, updatedAt: T9 } },
        { type: 'runReceived', run: { ...B, updatedAt: T5 } },
      );

      expect(next.approvals.arrivals?.get(B.id)).toEqual({
        ...B,
        updatedAt: T9,
      });
    });

    it('aNewerApprovalsRequestRestartsTheArrivals', () => {
      const next = apply(
        { type: 'approvalsRequested' },
        { type: 'runReceived', run: held },
        { type: 'approvalsRequested' },
        { type: 'approvalsLoaded', runs: [], nextCursor: null },
      );

      expect(next.approvals.runs).toEqual([]);
    });

    it('approvalsFailedEndsTheArrivalWindow', () => {
      const next = apply(
        { type: 'approvalsRequested' },
        { type: 'approvalsLoaded', runs: [], nextCursor: null },
        { type: 'approvalsRequested' },
        { type: 'runReceived', run: held },
        { type: 'approvalsFailed', message: 'down' },
      );

      expect(next.approvals.arrivals).toBeNull();
    });

    it('recordsNoApprovalArrivalsOutsideARequest', () => {
      const next = apply(
        { type: 'approvalsRequested' },
        { type: 'approvalsLoaded', runs: [], nextCursor: null },
        { type: 'runReceived', run: held },
      );

      expect(next.approvals.arrivals).toBeNull();
    });

    it('aFailedFirstApprovalsLoadEndsTheArrivalWindow', () => {
      const next = apply(
        { type: 'approvalsRequested' },
        { type: 'approvalsFailed', message: 'down' },
      );

      expect(next.approvals.arrivals).toBeNull();
    });
  });
});

describe('a change of filter', () => {
  it.each([
    ['status', { ...NO_FILTER, status: 'queued' as const }],
    ['tag', { ...NO_FILTER, tag: 'ui' }],
    ['q', { ...NO_FILTER, q: 'docs' }],
  ])('dropsTheLoadedRowsWhen%sChanges', (_part, filter) => {
    const loaded = apply(
      { type: 'listLoaded', runs: [A], nextCursor: 'next' },
      { type: 'moreStarted', request: 1, cursor: 'next' },
    );

    const next = reducer(loaded, { type: 'filterChanged', filter });

    expect(next.runs).toEqual([]);
    expect(next.nextCursor).toBeNull();
    expect(next.moreRequest).toBeNull();
  });

  it('keepsTheLoadedRowsWhenNoPartChanged', () => {
    const loaded = apply(
      { type: 'filterChanged', filter: { ...NO_FILTER, tag: 'ui' } },
      { type: 'listLoaded', runs: [A], nextCursor: null },
    );

    const next = reducer(loaded, {
      type: 'filterChanged',
      filter: { ...NO_FILTER, tag: 'ui' },
    });

    expect(next).toBe(loaded);
  });
});
