import {
  act,
  fireEvent,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { QUEUE_FULL } from '../api/errors';
import { json, makeRun, page, problem, renderApp } from '../test/support';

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

const APPROVALS_QUERY = 'status=awaiting_approval';

/** Serves the bodies in order to the runs list; the approvals queue gets its own empty page. */
function fetchReturning(...bodies: unknown[]) {
  const queue = [...bodies];
  return vi.fn<typeof fetch>(async (input) =>
    json(String(input).includes(APPROVALS_QUERY) ? page([]) : queue.shift()),
  );
}

/** Plays the responses in order to the runs list; a rejected one is a network failure. */
function fetchSequence(...responses: (Response | Error)[]) {
  const queue = [...responses];
  return vi.fn<typeof fetch>(async (input) => {
    if (String(input).includes(APPROVALS_QUERY)) return json(page([]));
    const next = queue.shift()!;
    if (next instanceof Error) throw next;
    return next;
  });
}

const listRequests = (mock: ReturnType<typeof fetchReturning>) =>
  mock.mock.calls.filter(([url]) => !String(url).includes(APPROVALS_QUERY));

async function rows() {
  const table = await screen.findByRole('table', { name: 'Runs' });
  return within(table).getAllByRole('row').slice(1);
}

describe('runs list', () => {
  it('rendersEachRunWithItsStatusAndATaskLink', async () => {
    renderApp(fetchReturning(page([B, A])));

    const [first] = await rows();

    expect(within(first!).getByText('queued')).toBeTruthy();
    const link = within(first!).getByRole('link', { name: 'task b' });
    expect(link.getAttribute('href')).toBe(`/runs/${B.id}`);
  });

  it('updatesARowInPlaceWhenARunEventArrives', async () => {
    const { streams } = renderApp(fetchReturning(page([A])));
    await rows();

    act(() =>
      streams[0]!.emit('run', {
        ...A,
        status: 'running',
        attempt: 1,
        updatedAt: '2026-01-01T00:00:05Z',
      }),
    );

    const [row] = await rows();
    expect(within(row!).getByText('running')).toBeTruthy();
    expect(await rows()).toHaveLength(1);
  });

  it('rendersMarkupInATaskAsLiteralText', async () => {
    const hostile = makeRun({ task: '<img src=x onerror=alert(1)>' });
    const { container } = renderApp(fetchReturning(page([hostile])));

    await rows();

    const table = screen.getByRole('table', { name: 'Runs' });
    expect(within(table).getByRole('link').textContent).toBe(
      '<img src=x onerror=alert(1)>',
    );
    expect(container.querySelector('img')).toBeNull();
  });

  it('removesARunWhoseStatusLeavesTheActiveFilter', async () => {
    const queued = makeRun({ id: A.id, task: 'task a', status: 'queued' });
    const { streams } = renderApp(
      fetchReturning(page([queued]), page([queued])),
    );
    await rows();
    fireEvent.change(screen.getByLabelText('Status'), {
      target: { value: 'queued' },
    });
    await rows();

    act(() =>
      streams[0]!.emit('run', {
        ...queued,
        status: 'running',
        updatedAt: '2026-01-01T00:00:09Z',
      }),
    );

    await waitFor(() =>
      expect(screen.queryByRole('table', { name: 'Runs' })).toBeNull(),
    );
    expect(screen.getByText('No runs yet.')).toBeTruthy();
  });

  it('showsAnUnreachableMessageWithRetryInsteadOfSpinningForever', async () => {
    renderApp(fetchSequence(new TypeError('failed'), json(page([A]))));

    expect(
      await screen.findByText('Cannot reach the control plane'),
    ).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: 'Retry' }));

    expect(await rows()).toHaveLength(1);
  });

  it('showsUnexpectedResponseWhenA2xxBodyIsMalformed', async () => {
    renderApp(fetchReturning({ items: 'nope' }));

    expect(await screen.findByText('Unexpected response')).toBeTruthy();
  });

  it('loadsTheNextPageWithTheCursorWithoutDuplicatingAStreamInsertedRun', async () => {
    const mock = fetchReturning(page([A], 'cursor-1'), page([B, A]));
    const { streams } = renderApp(mock);
    await rows();
    act(() => streams[0]!.emit('run', B));
    await waitFor(async () => expect(await rows()).toHaveLength(2));

    fireEvent.click(screen.getByRole('button', { name: 'Load more' }));

    await waitFor(() =>
      expect(String(listRequests(mock)[1]?.[0])).toContain('cursor=cursor-1'),
    );
    await waitFor(() =>
      expect(screen.queryByRole('button', { name: 'Load more' })).toBeNull(),
    );
    expect(
      within(screen.getByRole('table', { name: 'Runs' })).getAllByRole('link'),
    ).toHaveLength(2);
  });

  it('ignoresAnOldPageWhenTheNewFilterEndsAtTheSameCursor', async () => {
    const more: ((response: Response) => void)[] = [];
    const mock = vi.fn<typeof fetch>(async (input) => {
      const url = String(input);
      if (url.includes(APPROVALS_QUERY)) return json(page([]));
      if (!url.includes('cursor=')) return json(page([B], 'cursor-1'));
      return new Promise<Response>((resolve) => more.push(resolve));
    });
    renderApp(mock);
    await rows();
    fireEvent.click(screen.getByRole('button', { name: 'Load more' }));
    await waitFor(() => expect(more).toHaveLength(1));
    fireEvent.change(screen.getByLabelText('Status'), {
      target: { value: 'queued' },
    });
    fireEvent.click(await screen.findByRole('button', { name: 'Load more' }));
    await waitFor(() => expect(more).toHaveLength(2));

    await act(async () =>
      more[0]!(json(page([{ ...A, status: 'queued', task: 'old' }]))),
    );
    expect(screen.queryByText('old')).toBeNull();
    await act(async () => more[1]!(json(page([{ ...A, status: 'queued' }]))));

    expect(await rows()).toHaveLength(2);
    expect(screen.queryByText('old')).toBeNull();
  });

  it('failedLoadMoreShowsTheErrorAndCanBeRetried', async () => {
    renderApp(
      fetchSequence(
        json(page([B], 'cursor-1')),
        new TypeError('failed'),
        json(page([A])),
      ),
    );
    await rows();

    fireEvent.click(screen.getByRole('button', { name: 'Load more' }));
    expect(
      await screen.findByText('Cannot reach the control plane'),
    ).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: 'Load more' }));

    await waitFor(async () => expect(await rows()).toHaveLength(2));
  });

  it('discardsAPageThatArrivesAfterTheFilterChanged', async () => {
    let releaseMore: (response: Response) => void = () => {};
    const mock = vi.fn<typeof fetch>().mockImplementation((input) => {
      const url = String(input);
      if (url.includes(APPROVALS_QUERY)) return Promise.resolve(json(page([])));
      if (url.includes('cursor=')) {
        return new Promise<Response>((resolve) => (releaseMore = resolve));
      }
      return Promise.resolve(
        json(url.includes('status=queued') ? page([B]) : page([A], 'cursor-1')),
      );
    });
    renderApp(mock);
    await rows();
    fireEvent.click(screen.getByRole('button', { name: 'Load more' }));
    await waitFor(() => expect(listRequests(mock)).toHaveLength(2));
    fireEvent.change(screen.getByLabelText('Status'), {
      target: { value: 'queued' },
    });
    await screen.findByRole('link', { name: 'task b' });

    await act(async () => releaseMore(json(page([makeRun({ id: 'late' })]))));

    expect(
      within(screen.getByRole('table', { name: 'Runs' })).getAllByRole('link'),
    ).toHaveLength(1);
  });

  it.each([502, 504])(
    'showsUnreachableWithRetryForANonJson%sGatewayBody',
    async (status) => {
      renderApp(
        fetchSequence(new Response('<html>', { status }), json(page([A]))),
      );

      expect(
        await screen.findByText('Cannot reach the control plane'),
      ).toBeTruthy();
      fireEvent.click(screen.getByRole('button', { name: 'Retry' }));
      expect(await rows()).toHaveLength(1);
    },
  );

  it('keepsTheStatusForANonJson500', async () => {
    renderApp(
      vi
        .fn<typeof fetch>()
        .mockResolvedValue(new Response('<html>', { status: 500 })),
    );

    expect(await screen.findByText('Request failed (HTTP 500)')).toBeTruthy();
  });

  it('keepsTheStatusForA502ThatCarriesProblemDetails', async () => {
    renderApp(
      vi.fn<typeof fetch>().mockResolvedValue(problem(QUEUE_FULL, 502)),
    );

    expect(await screen.findByText('Request failed (HTTP 502)')).toBeTruthy();
  });

  it('keepsTheStatusForA503WithProblemDetails', async () => {
    renderApp(
      vi.fn<typeof fetch>().mockResolvedValue(problem(QUEUE_FULL, 503)),
    );

    expect(await screen.findByText('Request failed (HTTP 503)')).toBeTruthy();
  });
});
