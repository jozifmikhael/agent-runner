import { memo, useCallback, useState } from 'react';
import type { Client } from '../api/client';
import { describeError } from '../api/errors';
import type { RunStats } from '../api/types';
import { BarChart } from '../components/charts/BarChart';
import { Card } from '../components/ui/Card';
import { EmptyState } from '../components/ui/EmptyState';
import { Notice } from '../components/ui/Notice';
import { formatDuration, formatRate, formatZonedTime } from '../format';
import { useRuns } from '../state/RunsProvider';
import { usePolling } from '../usePolling';
import styles from './OverviewPage.module.css';

export const STATS_REFRESH_MS = 10_000;

const WINDOWS = [
  { hours: 24, label: 'Last 24 hours' },
  { hours: 168, label: 'Last 7 days' },
] as const;

/** Everything on screen; `generatedAt` changes with every answer and is not shown. */
function versionOf(stats: RunStats): string {
  return JSON.stringify({ ...stats, generatedAt: undefined });
}

const count = (value: number) => value.toLocaleString();

function Figures({
  title,
  figures,
}: {
  title: string;
  figures: readonly (readonly [label: string, value: string])[];
}) {
  return (
    <>
      <h2 className={styles.cardTitle}>{title}</h2>
      <dl className={styles.figures}>
        {figures.map(([label, value]) => (
          <div key={label}>
            <dt>{label}</dt>
            <dd>{value}</dd>
          </div>
        ))}
      </dl>
    </>
  );
}

function isEmptyWindow({ totals, stages, tokens }: RunStats): boolean {
  return (
    Object.values(totals).every((value) => value === 0) &&
    stages.length === 0 &&
    tokens.runsWithUsage === 0
  );
}

function RunsPerHour({ buckets }: { buckets: RunStats['buckets'] }) {
  const hours = buckets.map(({ hourStart }) => formatZonedTime(hourStart));
  const ends = [0, Math.floor(hours.length / 2), hours.length - 1];
  return (
    <BarChart
      title="Runs per hour"
      categoryHeading="Hour starting"
      categories={hours}
      layout="stacked"
      bars={[
        {
          label: 'Succeeded',
          tone: 'ok',
          values: buckets.map((bucket) => bucket.succeeded),
        },
        {
          label: 'Failed',
          tone: 'danger',
          values: buckets.map((bucket) => bucket.failed),
        },
        {
          label: 'Cancelled',
          tone: 'muted',
          values: buckets.map((bucket) => bucket.cancelled),
        },
      ]}
      line={{
        label: 'Submitted',
        tone: 'accent',
        values: buckets.map((bucket) => bucket.submitted),
      }}
      axisLabels={[...new Set(ends)].map((index) => hours[index] ?? '')}
      formatValue={count}
    />
  );
}

function TimePerStage({ stages }: { stages: RunStats['stages'] }) {
  if (stages.length === 0) return <p>No timed stages in this window.</p>;
  const names = stages.map(({ stage }) => stage);
  return (
    <BarChart
      title="Time per stage"
      categoryHeading="Stage"
      categories={names}
      layout="grouped"
      bars={[
        {
          label: 'Average',
          tone: 'accent',
          values: stages.map((stage) => stage.avgMillis),
        },
        {
          label: '95th percentile',
          tone: 'faded',
          values: stages.map((stage) => stage.p95Millis),
        },
      ]}
      axisLabels={names}
      formatValue={formatDuration}
    />
  );
}

function Dashboard({ stats }: { stats: RunStats }) {
  const { queue, totals, tokens } = stats;
  const finished = totals.succeeded + totals.failed + totals.cancelled;
  const queueCard = (
    <Card>
      <Figures
        title="Queue now"
        figures={[
          ['Queued', count(queue.queued)],
          ['Running', count(queue.running)],
          ['Awaiting approval', count(queue.awaitingApproval)],
        ]}
      />
    </Card>
  );

  // The queue is the present, so it shows even when the window holds nothing.
  if (isEmptyWindow(stats)) {
    return (
      <>
        <div className={styles.cards}>{queueCard}</div>
        <EmptyState
          title="No runs in this window."
          nextStep="Submit a task on Runs."
        />
      </>
    );
  }

  return (
    <>
      <div className={styles.cards}>
        {queueCard}
        <Card>
          <Figures
            title={`Outcomes of ${count(finished)} finished`}
            figures={[
              ['Success rate', formatRate(totals.succeeded, finished)],
              ['Failed rate', formatRate(totals.failed, finished)],
              ['Cancelled rate', formatRate(totals.cancelled, finished)],
              ['Held rate', formatRate(totals.held, finished)],
            ]}
          />
        </Card>
        <Card>
          <Figures
            title="Tokens"
            figures={[
              // Input plus output, the sum the server's per-run average divides.
              ['Total', count(tokens.inputTokens + tokens.outputTokens)],
              ['Average per run', count(tokens.avgTokensPerRun)],
              ['Cache read', count(tokens.cacheReadInputTokens)],
              ['Cache write', count(tokens.cacheCreationInputTokens)],
            ]}
          />
        </Card>
      </div>
      <div className={styles.charts}>
        <Card>
          <RunsPerHour buckets={stats.buckets} />
        </Card>
        <Card>
          <TimePerStage stages={stats.stages} />
        </Card>
      </div>
    </>
  );
}

// Memoized so that run stream events, which re-render the page, do not redraw the charts.
const Stats = memo(function Stats({
  client,
  hours,
}: {
  client: Client;
  hours: number;
}) {
  const load = useCallback(
    (signal: AbortSignal) => client.getStats(hours, signal),
    [client, hours],
  );
  const { data, failure } = usePolling(load, STATS_REFRESH_MS, versionOf);

  return (
    <>
      {failure !== null && (
        <Notice tone="error">
          {failure.staleSince !== null && (
            <p>Stale since {formatZonedTime(failure.staleSince)}</p>
          )}
          <p>{describeError(failure.error)}</p>
        </Notice>
      )}
      {data === null && failure === null && <p>Loading statistics…</p>}
      {data !== null && <Dashboard stats={data} />}
    </>
  );
});

export function OverviewPage() {
  const { client } = useRuns();
  const [hours, setHours] = useState<number>(WINDOWS[0].hours);

  return (
    <>
      <h1>Overview</h1>
      <div className={styles.toolbar}>
        <label htmlFor="stats-window">Window</label>
        <select
          id="stats-window"
          value={hours}
          onChange={(event) => setHours(Number(event.target.value))}
        >
          {WINDOWS.map((window) => (
            <option key={window.hours} value={window.hours}>
              {window.label}
            </option>
          ))}
        </select>
      </div>
      {/* Keyed, so one window's numbers never show under the other's name. */}
      <Stats key={hours} client={client} hours={hours} />
    </>
  );
}
