import {
  act,
  fireEvent,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import { useLocation } from 'react-router';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { QUEUE_FULL } from '../api/errors';
import { SEARCH_DEBOUNCE_MS } from '../components/TextFilter';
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

const TAGGED = makeRun({
  id: '00000000-0000-4000-8000-00000000000d',
  task: 'task tagged',
  priority: 'high',
  tags: ['ui', 'docs'],
});

/** Every list request but the approvals queue's, as its query parameters. */
const listQueries = (mock: ReturnType<typeof fetchReturning>) =>
  listRequests(mock).map(([url]) =>
    Object.fromEntries(new URL(String(url), 'http://x').searchParams),
  );

const fetchRuns = (items = [TAGGED]) =>
  vi.fn<typeof fetch>(async (input) =>
    json(String(input).includes(APPROVALS_QUERY) ? page([]) : page(items)),
  );

const field = (label: string) =>
  screen.getByLabelText(label) as HTMLInputElement;
const enter = (label: string, value: string) =>
  fireEvent.change(field(label), { target: { value } });
const elapse = (ms: number) =>
  act(async () => {
    vi.advanceTimersByTime(ms);
  });

/** The query string of the page's current URL. */
function renderAt(mock: ReturnType<typeof fetchReturning>, route = '/') {
  const search = { current: '' };
  function Spy() {
    search.current = useLocation().search;
    return null;
  }
  const view = renderApp(mock, route, undefined, <Spy />);
  return { ...view, search };
}

describe('filters', () => {
  afterEach(() => vi.useRealTimers());

  it('showsThePriorityAndTagsOfEachRun', async () => {
    renderApp(fetchRuns());

    const [row] = await rows();

    const cells = within(row!).getAllByRole('cell');
    expect(cells[2]!.textContent).toBe('high');
    expect(
      within(cells[3]!)
        .getAllByRole('button')
        .map((button) => button.textContent),
    ).toEqual(['ui', 'docs']);
  });

  it('filtersRoundTripThroughUrl', async () => {
    const mock = fetchRuns();
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const { search } = renderAt(mock, '/?status=queued&tag=ui&q=task');
    await rows();

    expect(listQueries(mock)).toEqual([
      { limit: '20', status: 'queued', tag: 'ui', q: 'task' },
    ]);
    expect(field('Status').value).toBe('queued');
    expect(field('Tag').value).toBe('ui');
    expect(field('Search').value).toBe('task');

    enter('Search', 'a & b=c');
    await elapse(SEARCH_DEBOUNCE_MS);

    expect(search.current).toBe('?status=queued&tag=ui&q=a+%26+b%3Dc');
    expect(listQueries(mock).at(-1)).toEqual({
      limit: '20',
      status: 'queued',
      tag: 'ui',
      q: 'a & b=c',
    });

    enter('Search', '');
    enter('Tag', '');
    await elapse(SEARCH_DEBOUNCE_MS);
    fireEvent.change(field('Status'), { target: { value: '' } });

    await waitFor(() => expect(search.current).toBe(''));
    expect(listQueries(mock).at(-1)).toEqual({ limit: '20' });
  });

  it.each([
    ['an underscore', 'tag=a_b'],
    ['an uppercase letter', 'tag=Ui'],
    ['33 characters', `tag=${'a'.repeat(33)}`],
    ['an empty value', 'tag='],
  ])('invalidTagParamIsDropped (%s)', async (_case, query) => {
    const mock = fetchRuns();
    const { search } = renderAt(mock, `/?${query}&status=queued`);
    await rows();

    await waitFor(() => expect(search.current).toBe('?status=queued'));
    expect(listQueries(mock)).toEqual([{ limit: '20', status: 'queued' }]);
  });

  it.each([
    ['101 characters', `q=${'a'.repeat(101)}`],
    ['a NUL', 'q=a%00b'],
    ['an empty value', 'q='],
  ])('invalidSearchParamIsDropped (%s)', async (_case, query) => {
    const mock = fetchRuns();
    const { search } = renderAt(mock, `/?${query}&tag=ui`);
    await rows();

    await waitFor(() => expect(search.current).toBe('?tag=ui'));
    expect(listQueries(mock)).toEqual([{ limit: '20', tag: 'ui' }]);
  });

  it('aSearchOf100CharactersIsKept', async () => {
    const mock = fetchRuns();
    renderApp(mock, `/?q=${'a'.repeat(100)}`);
    await rows();

    expect(listQueries(mock)).toEqual([{ limit: '20', q: 'a'.repeat(100) }]);
    expect(field('Search').maxLength).toBe(100);
  });

  it('unknownStatusParamIsDropped', async () => {
    const mock = fetchRuns();
    const { search } = renderAt(mock, '/?status=done');
    await rows();

    await waitFor(() => expect(search.current).toBe(''));
    expect(listQueries(mock)).toEqual([{ limit: '20' }]);
  });

  it('searchDebouncesAndAbortsEarlierRequest', async () => {
    const signals: AbortSignal[] = [];
    const mock = vi.fn<typeof fetch>(async (input, init) => {
      const url = String(input);
      if (url.includes(APPROVALS_QUERY)) return json(page([]));
      if (!url.includes('q=')) return json(page([TAGGED]));
      signals.push(init!.signal!);
      return new Promise<Response>(() => {});
    });
    vi.useFakeTimers({ shouldAdvanceTime: true });
    renderApp(mock);
    await rows();

    enter('Search', 't');
    await elapse(SEARCH_DEBOUNCE_MS - 1);
    enter('Search', 'ta');
    await elapse(SEARCH_DEBOUNCE_MS - 1);
    expect(listRequests(mock)).toHaveLength(1);
    await elapse(1);
    expect(listQueries(mock).at(-1)).toEqual({ limit: '20', q: 'ta' });
    expect(signals.map((signal) => signal.aborted)).toEqual([false]);

    enter('Search', 'tas');
    await elapse(SEARCH_DEBOUNCE_MS);

    expect(listRequests(mock)).toHaveLength(3);
    expect(signals.map((signal) => signal.aborted)).toEqual([true, false]);
  });

  it('aTagAndASearchTypedTogetherBothApply', async () => {
    const mock = fetchRuns();
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const { search } = renderAt(mock);
    await rows();

    enter('Search', 'task');
    enter('Tag', 'ui');
    await elapse(SEARCH_DEBOUNCE_MS);

    expect(search.current).toBe('?tag=ui&q=task');
  });

  it('aPendingSearchKeepsAFilterChosenWhileItWaited', async () => {
    const mock = fetchRuns();
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const { search } = renderAt(mock);
    await rows();

    enter('Search', 'task');
    fireEvent.change(field('Status'), { target: { value: 'queued' } });
    await elapse(SEARCH_DEBOUNCE_MS);

    expect(search.current).toBe('?status=queued&q=task');
  });

  it('aPendingSearchIsDroppedWhenThePageIsLeft', async () => {
    const mock = fetchRuns();
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const { search } = renderAt(mock);
    await rows();

    enter('Search', 'task');
    fireEvent.click(screen.getByRole('link', { name: /^Needs approval/ }));
    await elapse(SEARCH_DEBOUNCE_MS);

    expect(search.current).toBe('');
    expect(screen.getByRole('heading', { level: 1 }).textContent).toBe(
      'Needs approval',
    );
  });

  it('aURLChangeFromOutsideReplacesTheTypedSearch', async () => {
    const mock = fetchRuns();
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const { search } = renderAt(mock, '/?q=old');
    await rows();

    enter('Search', 'pending');
    fireEvent.click(screen.getByRole('link', { name: 'Runs' }));
    await elapse(SEARCH_DEBOUNCE_MS);

    expect(search.current).toBe('');
    expect(field('Search').value).toBe('');
  });

  it('anInvalidTypedTagIsMarkedAndNotRequested', async () => {
    const mock = fetchRuns();
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const { search } = renderAt(mock, '/?tag=ui');
    await rows();

    enter('Tag', 'a_b');
    await elapse(SEARCH_DEBOUNCE_MS);

    expect(field('Tag').getAttribute('aria-invalid')).toBe('true');
    expect(search.current).toBe('?tag=ui');
    expect(listRequests(mock)).toHaveLength(1);

    enter('Tag', ' Docs ');
    await elapse(SEARCH_DEBOUNCE_MS);

    expect(field('Tag').getAttribute('aria-invalid')).toBe('false');
    expect(search.current).toBe('?tag=docs');
  });

  it('tagButtonSetsTagFilter', async () => {
    const mock = fetchRuns();
    const { search } = renderAt(mock, '/?status=queued');
    await rows();

    fireEvent.click(screen.getByRole('button', { name: 'docs' }));

    await waitFor(() => expect(search.current).toBe('?status=queued&tag=docs'));
    expect(field('Tag').value).toBe('docs');
    await waitFor(() =>
      expect(listQueries(mock).at(-1)).toEqual({
        limit: '20',
        status: 'queued',
        tag: 'docs',
      }),
    );
  });

  it('loadMoreKeepsTheTagAndSearch', async () => {
    const mock = fetchReturning(page([TAGGED], 'cursor-1'), page([]));
    renderApp(mock, '/?tag=ui&q=task');
    await rows();

    fireEvent.click(screen.getByRole('button', { name: 'Load more' }));

    await waitFor(() =>
      expect(listQueries(mock)[1]).toEqual({
        limit: '20',
        tag: 'ui',
        q: 'task',
        cursor: 'cursor-1',
      }),
    );
  });
});
