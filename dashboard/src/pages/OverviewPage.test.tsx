import { act, fireEvent, screen, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { RunStats } from '../api/types';
import { POLL_TIMEOUT_MS } from '../usePolling';
import { json, makeStats, page, renderApp } from '../test/support';
import { STATS_REFRESH_MS } from './OverviewPage';

const BUSY = makeStats({
  queue: { queued: 3, running: 2, awaitingApproval: 1 },
  totals: { submitted: 9, succeeded: 5, failed: 2, cancelled: 1, held: 4 },
  tokens: {
    inputTokens: 600,
    outputTokens: 300,
    cacheReadInputTokens: 70,
    cacheCreationInputTokens: 50,
    runsWithUsage: 2,
    avgTokensPerRun: 450,
  },
});

type Answer = (signal: AbortSignal) => Promise<Response>;

const answer =
  (stats: RunStats): Answer =>
  async () =>
    json(stats);
const unreachable: Answer = async () => {
  throw new TypeError('Failed to fetch');
};
/** Never answers, and rejects like `fetch` when the request is aborted. */
const hang: Answer = (signal) =>
  new Promise((_, reject) => {
    signal.addEventListener('abort', () =>
      reject(new DOMException('aborted', 'AbortError')),
    );
  });

/** Plays the answers in order to the stats requests; the last one repeats. */
function statsFetch(...answers: Answer[]) {
  const queue = [...answers];
  const requests: { url: string; signal: AbortSignal }[] = [];
  const fetchMock = vi.fn<typeof fetch>(async (input, init) => {
    const url = String(input);
    if (!url.includes('/runs/stats')) return json(page([]));
    const signal = init!.signal!;
    requests.push({ url, signal });
    return (queue.length > 1 ? queue.shift()! : queue[0]!)(signal);
  });
  return { fetchMock, requests };
}

let visibility: DocumentVisibilityState = 'visible';

function setVisibility(state: DocumentVisibilityState) {
  visibility = state;
  document.dispatchEvent(new Event('visibilitychange'));
}

beforeEach(() => {
  vi.useFakeTimers();
  visibility = 'visible';
  Object.defineProperty(document, 'visibilityState', {
    configurable: true,
    get: () => visibility,
  });
});

afterEach(() => {
  Reflect.deleteProperty(document, 'visibilityState');
  vi.useRealTimers();
  vi.unstubAllEnvs();
});

const advance = (millis: number) =>
  act(() => vi.advanceTimersByTimeAsync(millis));

async function open(fetchMock: typeof fetch) {
  const view = renderApp(
    fetchMock as ReturnType<typeof vi.fn<typeof fetch>>,
    '/overview',
  );
  await advance(0);
  return view;
}

/** The reader's default locale, which differs between machines, in the given zone. */
const zoned = (iso: string, timeZone: string) =>
  new Intl.DateTimeFormat(undefined, {
    month: 'short',
    day: 'numeric',
    hour: '2-digit',
    minute: '2-digit',
    timeZoneName: 'short',
    timeZone,
  }).format(new Date(iso));

/** The value shown beside a card's label. */
const figure = (label: string) =>
  screen.getByText(label, { selector: 'dt' }).nextElementSibling?.textContent;

describe('overview', () => {
  it('rendersQueueRatesAndTokens', async () => {
    await open(statsFetch(answer(BUSY)).fetchMock);

    expect(
      [
        'Queued',
        'Running',
        'Awaiting approval',
        'Success rate',
        'Failed rate',
        'Cancelled rate',
        'Held rate',
        'Total',
        'Average per run',
        'Cache read',
        'Cache write',
      ].map((label) => [label, figure(label)]),
    ).toEqual([
      ['Queued', '3'],
      ['Running', '2'],
      ['Awaiting approval', '1'],
      ['Success rate', '62.5%'],
      ['Failed rate', '25%'],
      ['Cancelled rate', '12.5%'],
      ['Held rate', '50%'],
      ['Total', '900'],
      ['Average per run', '450'],
      ['Cache read', '70'],
      ['Cache write', '50'],
    ]);
  });

  it('rateWithZeroDenominatorShowsDash', async () => {
    const stats = makeStats({
      totals: {
        submitted: 1,
        succeeded: 0,
        failed: 0,
        cancelled: 0,
        held: 1,
      },
    });

    await open(statsFetch(answer(stats)).fetchMock);

    expect(
      ['Success rate', 'Failed rate', 'Cancelled rate', 'Held rate'].map(
        figure,
      ),
    ).toEqual(['—', '—', '—', '—']);
  });

  it('showsStageTimesAndHoursInLocalTimeWithItsZone', async () => {
    vi.stubEnv('TZ', 'Asia/Kolkata');
    const stats = makeStats({
      totals: BUSY.totals,
      stages: [{ stage: 'plan', count: 1, avgMillis: 850, p95Millis: 12_340 }],
    });

    await open(statsFetch(answer(stats)).fetchMock);

    const rowsOf = (name: string) =>
      within(screen.getByRole('table', { name }))
        .getAllByRole('row')
        .map((row) => [...row.children].map((cell) => cell.textContent));
    expect(rowsOf('Runs per hour')[1]).toEqual([
      zoned('2026-01-01T00:00:00Z', 'Asia/Kolkata'),
      '0',
      '0',
      '0',
      '0',
    ]);
    expect(rowsOf('Time per stage')[1]).toEqual(['plan', '850 ms', '12.3 s']);
  });

  it('windowSelectorRequests168Hours', async () => {
    const week = makeStats(
      { queue: { queued: 7, running: 0, awaitingApproval: 0 } },
      168,
    );
    const { fetchMock, requests } = statsFetch(answer(BUSY), answer(week));
    await open(fetchMock);

    fireEvent.change(screen.getByLabelText('Window'), {
      target: { value: '168' },
    });
    await advance(0);

    expect(requests.map(({ url }) => url)).toEqual([
      '/api/v1/runs/stats?hours=24',
      '/api/v1/runs/stats?hours=168',
    ]);
    expect(figure('Queued')).toBe('7');
  });

  it('aNewWindowDoesNotShowTheOldNumbers', async () => {
    await open(statsFetch(answer(BUSY), hang).fetchMock);
    expect(figure('Queued')).toBe('3');

    fireEvent.change(screen.getByLabelText('Window'), {
      target: { value: '168' },
    });
    await advance(0);

    expect(screen.queryByText('Queued', { selector: 'dt' })).toBeNull();
  });

  it('refreshesEveryTenSeconds', async () => {
    const later = makeStats({
      queue: { queued: 4, running: 0, awaitingApproval: 0 },
    });
    await open(statsFetch(answer(BUSY), answer(later)).fetchMock);

    await advance(STATS_REFRESH_MS);

    expect(STATS_REFRESH_MS).toBe(10_000);
    expect(figure('Queued')).toBe('4');
  });

  it('failedRefreshKeepsDataAndShowsStale', async () => {
    vi.stubEnv('TZ', 'UTC');
    // The second answer, one refresh later, repeats the first and is the last one confirmed.
    vi.setSystemTime(new Date('2026-03-04T05:05:50Z'));
    const { fetchMock } = statsFetch(
      answer(BUSY),
      answer(BUSY),
      unreachable,
      unreachable,
      answer(BUSY),
    );
    await open(fetchMock);

    await advance(3 * STATS_REFRESH_MS);

    expect(screen.getByRole('alert').textContent).toBe(
      `Stale since ${zoned('2026-03-04T05:06:00Z', 'UTC')}Cannot reach the control plane`,
    );
    expect(figure('Queued')).toBe('3');

    await advance(STATS_REFRESH_MS);
    expect(screen.queryByRole('alert')).toBeNull();
  });

  it('hiddenTabDoesNotPoll', async () => {
    const { fetchMock, requests } = statsFetch(answer(BUSY));
    await open(fetchMock);
    setVisibility('hidden');

    await advance(5 * STATS_REFRESH_MS);

    expect(requests).toHaveLength(1);
  });

  it('becomingVisibleRefreshesImmediately', async () => {
    visibility = 'hidden';
    const { fetchMock, requests } = statsFetch(answer(BUSY));
    await open(fetchMock);

    setVisibility('visible');
    await advance(0);

    expect(requests).toHaveLength(1);
    expect(figure('Queued')).toBe('3');
  });

  it('tickSkippedWhileRequestInFlight', async () => {
    const { fetchMock, requests } = statsFetch(hang);
    await open(fetchMock);

    await advance(2 * STATS_REFRESH_MS);

    expect(requests).toHaveLength(1);
  });

  it('hungRequestTimesOutAndPollingResumes', async () => {
    const { fetchMock } = statsFetch(hang, hang, answer(BUSY));
    await open(fetchMock);

    await advance(POLL_TIMEOUT_MS);
    expect(screen.getByRole('alert').textContent).toBe(
      'Cannot reach the control plane',
    );

    await advance(POLL_TIMEOUT_MS);
    expect(figure('Queued')).toBe('3');
  });

  it('leavingThePageAbortsTheRequestInFlight', async () => {
    const { fetchMock, requests } = statsFetch(hang);
    const view = await open(fetchMock);

    view.unmount();

    expect(requests[0]!.signal.aborted).toBe(true);
    await advance(2 * STATS_REFRESH_MS);
    expect(requests).toHaveLength(1);
  });

  it('emptyWindowShowsEmptyState', async () => {
    await open(statsFetch(answer(makeStats())).fetchMock);

    expect(screen.getByText('No runs in this window.')).toBeTruthy();
    expect(screen.getByText('Submit a task on Runs.')).toBeTruthy();
    expect(screen.queryByRole('img')).toBeNull();
    expect(figure('Queued')).toBe('0');
  });

  it('malformedStatsShowsError', async () => {
    const malformed = { ...BUSY, buckets: [] };

    await open(statsFetch(answer(malformed)).fetchMock);

    expect(screen.getByRole('alert').textContent).toBe('Unexpected response');
    expect(screen.queryByRole('img')).toBeNull();
    expect(screen.queryByRole('table', { name: 'Runs per hour' })).toBeNull();
  });
});
