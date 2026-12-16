import {
  act,
  fireEvent,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  READY_STATE_CLOSED,
  json,
  makeEvent,
  makeRun,
  page,
  problem,
  renderApp,
} from '../test/support';
import { RUN_NOT_FOUND } from '../api/errors';
import type { Run } from '../api/types';
import { STREAM_RETRY_INITIAL_MS, STREAM_RETRY_MAX_MS } from './RunsProvider';

const RUN = makeRun();
const DETAIL_URL = `/runs/${RUN.id}`;

function detailFetch(events = [makeEvent({ id: 1 })], run = RUN) {
  return vi
    .fn<typeof fetch>()
    .mockImplementation(async (input) =>
      String(input).includes(`/runs/${run.id}`)
        ? json({ ...run, events })
        : json(page([run])),
    );
}

const APPROVALS_QUERY = 'status=awaiting_approval';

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

const listCalls = (mock: ReturnType<typeof detailFetch>) =>
  mock.mock.calls.filter(
    ([url]) =>
      String(url).includes('/runs?') &&
      !String(url).includes('status=awaiting_approval'),
  );

afterEach(() => {
  vi.useRealTimers();
  vi.restoreAllMocks();
});

describe('stream connection', () => {
  it('createsTheStreamBeforeTheFirstListFetch', async () => {
    const order: string[] = [];
    const mock = detailFetch();
    const tracked = vi.fn<typeof fetch>(async (input, init) => {
      order.push(String(input).includes('/runs?') ? 'list' : 'other');
      return mock(input, init);
    });

    renderApp(tracked, '/', () => order.push('stream'));
    await screen.findByRole('table', { name: 'Runs' });

    expect(order.slice(0, 2)).toEqual(['stream', 'list']);
  });

  it('readsReconnectingUntilTheStreamOpensThenLive', async () => {
    const { streams } = renderApp(detailFetch());
    expect(screen.getByRole('status').textContent).toBe('reconnecting');

    act(() => streams[0]!.open());

    expect(screen.getByRole('status').textContent).toBe('live');
    act(() => streams[0]!.fail(0));
    expect(screen.getByRole('status').textContent).toBe('reconnecting');
  });

  it('refetchesTheListWhenTheStreamOpensAgainAfterAnError', async () => {
    const mock = detailFetch();
    const { streams } = renderApp(mock);
    await screen.findByRole('table', { name: 'Runs' });
    act(() => streams[0]!.open());
    await waitFor(() => expect(listCalls(mock)).toHaveLength(2));

    act(() => streams[0]!.fail(0));
    act(() => streams[0]!.open());

    await waitFor(() => expect(listCalls(mock)).toHaveLength(3));
  });

  it('createsANewStreamAfterTheBackoffWhenTheOldOneIsClosed', async () => {
    vi.useFakeTimers();
    const { streams } = renderApp(detailFetch());
    await act(async () => {});

    act(() => streams[0]!.fail(READY_STATE_CLOSED));
    act(() => vi.advanceTimersByTime(STREAM_RETRY_INITIAL_MS - 1));
    expect(streams).toHaveLength(1);
    act(() => vi.advanceTimersByTime(1));
    expect(streams).toHaveLength(2);

    act(() => streams[1]!.fail(READY_STATE_CLOSED));
    act(() => vi.advanceTimersByTime(STREAM_RETRY_INITIAL_MS * 2 - 1));
    expect(streams).toHaveLength(2);
    act(() => vi.advanceTimersByTime(1));
    expect(streams).toHaveLength(3);
    expect(streams[0]!.closed).toBe(true);
  });

  it('capsTheBackoffAndResetsItOnOpen', async () => {
    vi.useFakeTimers();
    const { streams } = renderApp(detailFetch());
    await act(async () => {});

    for (let i = 0; i < 8; i++) {
      act(() => streams[i]!.fail(READY_STATE_CLOSED));
      act(() => vi.advanceTimersByTime(STREAM_RETRY_MAX_MS));
    }
    const before = streams.length;
    act(() => streams[before - 1]!.fail(READY_STATE_CLOSED));
    act(() => vi.advanceTimersByTime(STREAM_RETRY_MAX_MS));
    expect(streams).toHaveLength(before + 1);

    act(() => streams[before]!.open());
    act(() => streams[before]!.fail(READY_STATE_CLOSED));
    act(() => vi.advanceTimersByTime(STREAM_RETRY_INITIAL_MS));
    expect(streams).toHaveLength(before + 2);
  });

  it('doesNotRecreateAStreamThatTheBrowserIsReconnecting', async () => {
    vi.useFakeTimers();
    const { streams } = renderApp(detailFetch());
    await act(async () => {});

    act(() => streams[0]!.fail(0));
    act(() => vi.advanceTimersByTime(STREAM_RETRY_MAX_MS));

    expect(streams).toHaveLength(1);
    expect(streams[0]!.closed).toBe(false);
  });

  it('dropsAMalformedMessageAndWarnsWithTheEventTypeOnly', async () => {
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => {});
    const { streams } = renderApp(detailFetch());
    await screen.findByRole('table', { name: 'Runs' });

    act(() => streams[0]!.emit('run', 'not json {secret-task}'));
    act(() => streams[0]!.emit('run', { task: 'no id' }));

    expect(warn).toHaveBeenCalledTimes(2);
    expect(String(warn.mock.calls[0]?.[0])).toContain('run');
    expect(JSON.stringify(warn.mock.calls)).not.toContain('secret-task');
    expect(
      within(screen.getByRole('table', { name: 'Runs' })).getAllByRole('row'),
    ).toHaveLength(2);
  });
});

describe('list refetch', () => {
  /** Answers each request in order; a `null` entry is held until the returned release is called. */
  function sequenced(...pages: (Run[] | null)[]) {
    const queue = [...pages];
    let release: (response: Response) => void = () => {};
    const mock = vi.fn<typeof fetch>(() => {
      const next = queue.shift();
      if (next === null) {
        return new Promise<Response>((resolve) => (release = resolve));
      }
      return Promise.resolve(json(page(next ?? [])));
    });
    return { mock, release: (run: Run[]) => release(json(page(run))) };
  }

  it('keepsARunStreamedWhileTheReconnectRefetchIsInFlight', async () => {
    const running = {
      ...A,
      status: 'running' as const,
      updatedAt: '2026-01-01T00:00:09Z',
    };
    const held = sequenced([A], null);
    const mock = vi.fn<typeof fetch>((input, init) =>
      String(input).includes(APPROVALS_QUERY)
        ? Promise.resolve(json(page([])))
        : held.mock(input, init),
    );
    const { streams } = renderApp(mock);
    await screen.findByRole('link', { name: 'task a' });
    act(() => streams[0]!.open());
    await waitFor(() => expect(listCalls(mock)).toHaveLength(2));

    act(() => streams[0]!.emit('run', B));
    await screen.findByRole('link', { name: 'task b' });
    await act(async () => held.release([running]));

    await waitFor(() =>
      expect(
        within(
          screen.getByRole('link', { name: 'task a' }).closest('tr')!,
        ).getByText('running'),
      ).toBeTruthy(),
    );
    expect(
      within(screen.getByRole('table', { name: 'Runs' }))
        .getAllByRole('link')
        .map((link) => link.textContent),
    ).toEqual(['task b', 'task a']);
  });

  it('approvalsKeepARunStreamedWhileTheirRefetchIsInFlight', async () => {
    const held = (id: string, task: string, createdAt: string) =>
      makeRun({ id, task, createdAt, status: 'awaiting_approval' });
    const H1 = held(
      '00000000-0000-4000-8000-0000000000a1',
      'held 1',
      '2026-01-01T00:00:00Z',
    );
    const H2 = held(
      '00000000-0000-4000-8000-0000000000a2',
      'held 2',
      '2026-01-02T00:00:00Z',
    );
    const N = held(
      '00000000-0000-4000-8000-0000000000a3',
      'new held',
      '2026-01-03T00:00:00Z',
    );
    const approvals = sequenced([H1], null);
    const mock = vi.fn<typeof fetch>((input, init) =>
      String(input).includes(APPROVALS_QUERY)
        ? approvals.mock(input, init)
        : Promise.resolve(json(page([]))),
    );
    const { streams } = renderApp(mock, '/approvals');
    await screen.findByRole('link', { name: 'held 1' });
    act(() => streams[0]!.open());
    await waitFor(() =>
      expect(
        mock.mock.calls.filter(([url]) =>
          String(url).includes(APPROVALS_QUERY),
        ),
      ).toHaveLength(2),
    );

    act(() => streams[0]!.emit('run', N));
    await screen.findByRole('link', { name: 'new held' });
    await act(async () => approvals.release([H2]));

    await screen.findByRole('link', { name: 'held 2' });
    expect(
      within(screen.getByRole('table', { name: 'Awaiting approval' }))
        .getAllByRole('link')
        .map((link) => link.textContent),
    ).toEqual(['new held', 'held 2']);
  });

  it('approvalsDropARunDecidedWhileTheirRefetchIsInFlight', async () => {
    const held = (id: string, task: string, createdAt: string) =>
      makeRun({ id, task, createdAt, status: 'awaiting_approval' });
    const H1 = held(
      '00000000-0000-4000-8000-0000000000a1',
      'held 1',
      '2026-01-01T00:00:00Z',
    );
    const H2 = held(
      '00000000-0000-4000-8000-0000000000a2',
      'held 2',
      '2026-01-02T00:00:00Z',
    );
    const approvals = sequenced([H1], null);
    const mock = vi.fn<typeof fetch>((input, init) =>
      String(input).includes(APPROVALS_QUERY)
        ? approvals.mock(input, init)
        : Promise.resolve(json(page([]))),
    );
    const { streams } = renderApp(mock, '/approvals');
    await screen.findByRole('link', { name: 'held 1' });
    act(() => streams[0]!.open());
    await waitFor(() =>
      expect(
        mock.mock.calls.filter(([url]) =>
          String(url).includes(APPROVALS_QUERY),
        ),
      ).toHaveLength(2),
    );

    act(() =>
      streams[0]!.emit('run', {
        ...H1,
        status: 'succeeded',
        updatedAt: '2026-01-01T00:00:09Z',
      }),
    );
    await waitFor(() =>
      expect(screen.queryByRole('link', { name: 'held 1' })).toBeNull(),
    );
    await act(async () => approvals.release([H1, H2]));

    await screen.findByRole('link', { name: 'held 2' });
    expect(
      within(screen.getByRole('table', { name: 'Awaiting approval' }))
        .getAllByRole('link')
        .map((link) => link.textContent),
    ).toEqual(['held 2']);
  });
});

describe('open run', () => {
  async function openDetail(mock = detailFetch()) {
    const view = renderApp(mock, DETAIL_URL);
    await screen.findByRole('heading', { name: `Run ${RUN.id}` });
    return { ...view, mock };
  }

  it('appendsARunEventAndIgnoresOneWhoseIdIsAlreadyPresent', async () => {
    const { streams } = await openDetail();
    const events = () =>
      within(screen.getByRole('list', { name: 'Events' })).getAllByRole(
        'listitem',
      );
    expect(events()).toHaveLength(1);

    act(() =>
      streams[0]!.emit(
        'run-event',
        makeEvent({ id: 2, kind: 'stage_completed' }),
      ),
    );
    act(() =>
      streams[0]!.emit(
        'run-event',
        makeEvent({ id: 2, kind: 'stage_completed' }),
      ),
    );

    expect(events()).toHaveLength(2);
    expect(events()[1]!.textContent).toContain('stage_completed');
  });

  it('ignoresARunEventForADifferentRun', async () => {
    const { streams } = await openDetail();

    act(() =>
      streams[0]!.emit(
        'run-event',
        makeEvent({ id: 7, runId: '00000000-0000-4000-8000-0000000000ff' }),
      ),
    );

    expect(
      within(screen.getByRole('list', { name: 'Events' })).getAllByRole(
        'listitem',
      ),
    ).toHaveLength(1);
  });

  it('doesNotOverwriteTheOpenRunWithAnOlderUpdate', async () => {
    const running = makeRun({
      status: 'running',
      attempt: 1,
      updatedAt: '2026-01-01T00:00:05Z',
    });
    const { streams } = await openDetail(detailFetch([], running));
    expect(screen.getByText('running')).toBeTruthy();

    act(() =>
      streams[0]!.emit(
        'run',
        makeRun({ status: 'queued', updatedAt: '2026-01-01T00:00:01Z' }),
      ),
    );

    expect(screen.getByText('running')).toBeTruthy();
  });

  it('refetchesTheOpenRunWhenTheStreamOpens', async () => {
    const { streams, mock } = await openDetail();
    const detailCalls = () =>
      mock.mock.calls.filter(([url]) => String(url).endsWith(RUN.id));
    expect(detailCalls()).toHaveLength(1);

    act(() => streams[0]!.open());

    await waitFor(() => expect(detailCalls()).toHaveLength(2));
  });

  it('aStreamedStatusChangeRefetchesTheDetail', async () => {
    const { streams, mock } = await openDetail();
    const detailCalls = () =>
      mock.mock.calls.filter(([url]) => String(url).endsWith(RUN.id));
    expect(detailCalls()).toHaveLength(1);

    act(() =>
      streams[0]!.emit(
        'run',
        makeRun({ status: 'running', updatedAt: '2026-01-01T00:00:05Z' }),
      ),
    );

    await waitFor(() => expect(detailCalls()).toHaveLength(2));
  });

  it('aStreamedStageChangeWithTheSameStatusDoesNotRefetch', async () => {
    const { streams, mock } = await openDetail();
    const detailCalls = () =>
      mock.mock.calls.filter(([url]) => String(url).endsWith(RUN.id));

    act(() =>
      streams[0]!.emit(
        'run',
        makeRun({ stage: 'plan', updatedAt: '2026-01-01T00:00:05Z' }),
      ),
    );

    // The run event reached the page, so the handler ran before this assertion.
    await screen.findByText('plan');
    expect(detailCalls()).toHaveLength(1);
  });

  it('showsRunNotFoundWhenTheServerSaysSo', async () => {
    const mock = vi
      .fn<typeof fetch>()
      .mockImplementation(async (input) =>
        String(input).includes(`/runs/${RUN.id}`)
          ? problem(RUN_NOT_FOUND, 404)
          : json(page([])),
      );
    renderApp(mock, DETAIL_URL);

    expect(
      await screen.findByRole('heading', { name: 'Run not found' }),
    ).toBeTruthy();
  });

  it('showsNotFoundWithoutRequestingARunWhoseIdIsNotAUuid', async () => {
    const mock = detailFetch();
    renderApp(mock, '/runs/not-a-uuid');

    expect(
      await screen.findByRole('heading', { name: 'Run not found' }),
    ).toBeTruthy();
    fireEvent.click(screen.getByRole('link', { name: 'Back to runs' }));
    await screen.findByRole('table', { name: 'Runs' });
    expect(
      mock.mock.calls.some(([url]) => String(url).includes('not-a-uuid')),
    ).toBe(false);
  });
});
