import {
  act,
  fireEvent,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { json, makeRun, page, renderApp } from '../test/support';

const APPROVALS_QUERY = 'status=awaiting_approval';
const HEADER_LINK = /^Needs approval/;

const HELD_A = makeRun({
  id: '00000000-0000-4000-8000-0000000000a1',
  task: 'held a',
  status: 'awaiting_approval',
  workerId: 'worker-1',
  attempt: 1,
  createdAt: '2026-01-01T00:00:00Z',
  updatedAt: '2026-01-01T00:00:10Z',
});
const HELD_B = makeRun({
  id: '00000000-0000-4000-8000-0000000000b2',
  task: 'held b',
  status: 'awaiting_approval',
  createdAt: '2026-01-02T00:00:00Z',
  updatedAt: '2026-01-02T00:00:10Z',
});

/** Serves each queue page in order to the approvals query and an empty page to the rest. */
function fetchWithQueue(...queuePages: unknown[]) {
  const queue = [...queuePages];
  return vi.fn<typeof fetch>(async (input) =>
    json(
      String(input).includes(APPROVALS_QUERY)
        ? (queue.shift() ?? page([]))
        : page([]),
    ),
  );
}

const queueRequests = (mock: ReturnType<typeof fetchWithQueue>) =>
  mock.mock.calls.filter(([url]) => String(url).includes(APPROVALS_QUERY));

const headerLink = () => screen.getByRole('link', { name: HEADER_LINK });

async function rows() {
  const table = await screen.findByRole('table', { name: 'Awaiting approval' });
  return within(table).getAllByRole('row').slice(1);
}

describe('needs-approval queue', () => {
  it('listsOnlyAwaitingRunsFromTheStatusQuery', async () => {
    const mock = fetchWithQueue(page([HELD_B, HELD_A]));
    renderApp(mock, '/approvals');

    const [first, second] = await rows();

    expect(String(queueRequests(mock)[0]?.[0])).toContain(APPROVALS_QUERY);
    expect(
      within(first!).getByRole('link', { name: 'held b' }).getAttribute('href'),
    ).toBe(`/runs/${HELD_B.id}`);
    expect(within(second!).getByText('worker-1')).toBeTruthy();
  });

  it('headerCountFollowsTheStream', async () => {
    const { streams } = renderApp(fetchWithQueue(page([])));
    await waitFor(() =>
      expect(headerLink().textContent).toBe('Needs approval (0)'),
    );

    act(() => streams[0]!.emit('run', HELD_A));
    await waitFor(() =>
      expect(headerLink().textContent).toBe('Needs approval (1)'),
    );
    act(() =>
      streams[0]!.emit('run', {
        ...HELD_A,
        status: 'succeeded',
        updatedAt: '2026-01-01T00:00:20Z',
      }),
    );

    await waitFor(() =>
      expect(headerLink().textContent).toBe('Needs approval (0)'),
    );
  });

  it('headerShowsPlusWhenAnotherPageExists', async () => {
    renderApp(fetchWithQueue(page([HELD_A], 'cursor-1')));

    await waitFor(() =>
      expect(headerLink().textContent).toBe('Needs approval (1+)'),
    );
  });

  it('headerShowsNoCountWhenTheQueueFailedToLoad', async () => {
    const mock = vi.fn<typeof fetch>(async (input) =>
      String(input).includes(APPROVALS_QUERY)
        ? new Response('<html>', { status: 500 })
        : json(page([])),
    );
    renderApp(mock);

    await waitFor(() => expect(mock).toHaveBeenCalledTimes(2));

    await waitFor(() =>
      expect(headerLink().textContent).toBe('Needs approval'),
    );
  });

  it('emptyQueueSaysNoRunsNeedApproval', async () => {
    renderApp(fetchWithQueue(page([])), '/approvals');

    expect(await screen.findByText('No runs need approval.')).toBeTruthy();
  });

  it('showsTheErrorWithRetryWhenTheQueueFailsToLoad', async () => {
    let failing = true;
    const mock = vi.fn<typeof fetch>(async (input) => {
      if (!String(input).includes(APPROVALS_QUERY)) return json(page([]));
      return failing
        ? new Response('<html>', { status: 500 })
        : json(page([HELD_A]));
    });
    renderApp(mock, '/approvals');
    await screen.findByText('Request failed (HTTP 500)');

    failing = false;
    fireEvent.click(screen.getByRole('button', { name: 'Retry' }));

    expect(await rows()).toHaveLength(1);
  });

  it('reconnectRefetchesTheQueue', async () => {
    const mock = fetchWithQueue(page([HELD_A]), page([]));
    const { streams } = renderApp(mock, '/approvals');
    await rows();

    act(() => streams[0]!.open());

    await waitFor(() =>
      expect(screen.getByText('No runs need approval.')).toBeTruthy(),
    );
    expect(queueRequests(mock)).toHaveLength(2);
  });

  it('loadMoreWorksAsSoonAsItsButtonIsOnScreen', async () => {
    const mock = fetchWithQueue(page([HELD_B], 'cursor-1'), page([HELD_A]));
    const observer = new MutationObserver(() => {
      const button = screen.queryByRole('button', { name: 'Load more' });
      if (!button) return;
      observer.disconnect();
      button.click();
    });
    observer.observe(document.body, { childList: true, subtree: true });
    renderApp(mock, '/approvals');

    await waitFor(async () => expect(await rows()).toHaveLength(2));
  });

  it('ignoresAnOldPageAfterTheQueueWasReloaded', async () => {
    const more: ((response: Response) => void)[] = [];
    const mock = vi.fn<typeof fetch>(async (input) => {
      const url = String(input);
      if (!url.includes(APPROVALS_QUERY)) return json(page([]));
      if (!url.includes('cursor=')) return json(page([HELD_B], 'cursor-1'));
      return new Promise<Response>((resolve) => more.push(resolve));
    });
    const { streams } = renderApp(mock, '/approvals');
    await rows();
    fireEvent.click(screen.getByRole('button', { name: 'Load more' }));
    await waitFor(() => expect(more).toHaveLength(1));
    act(() => streams[0]!.open());
    await waitFor(() => expect(queueRequests(mock)).toHaveLength(3));
    const button = screen.getByRole<HTMLButtonElement>('button', {
      name: 'Load more',
    });
    await waitFor(() => expect(button.disabled).toBe(false));
    fireEvent.click(button);
    await waitFor(() => expect(more).toHaveLength(2));

    await act(async () => more[0]!(json(page([{ ...HELD_A, task: 'old' }]))));
    expect(screen.queryByText('old')).toBeNull();
    await act(async () => more[1]!(json(page([HELD_A]))));

    expect(await rows()).toHaveLength(2);
    expect(screen.queryByText('old')).toBeNull();
  });

  it('failedLoadMoreShowsTheErrorAndCanBeRetried', async () => {
    const queue = [
      () => json(page([HELD_B], 'cursor-1')),
      () => {
        throw new TypeError('failed');
      },
      () => json(page([HELD_A])),
    ];
    const mock = vi.fn<typeof fetch>(async (input) =>
      String(input).includes(APPROVALS_QUERY)
        ? queue.shift()!()
        : json(page([])),
    );
    renderApp(mock, '/approvals');
    await rows();

    fireEvent.click(screen.getByRole('button', { name: 'Load more' }));
    expect(
      await screen.findByText('Cannot reach the control plane'),
    ).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: 'Load more' }));

    await waitFor(async () => expect(await rows()).toHaveLength(2));
  });

  it('loadMoreAppendsTheNextPage', async () => {
    const mock = fetchWithQueue(page([HELD_B], 'cursor-1'), page([HELD_A]));
    renderApp(mock, '/approvals');
    await rows();

    fireEvent.click(screen.getByRole('button', { name: 'Load more' }));

    await waitFor(() =>
      expect(String(queueRequests(mock)[1]?.[0])).toContain('cursor=cursor-1'),
    );
    await waitFor(async () => expect(await rows()).toHaveLength(2));
    expect(screen.queryByRole('button', { name: 'Load more' })).toBeNull();
  });
});
