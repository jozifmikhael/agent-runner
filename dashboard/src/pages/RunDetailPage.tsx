import { useEffect } from 'react';
import { Link, useParams } from 'react-router';
import { formatTime } from '../format';
import { useRuns } from '../state/RunsProvider';
import styles from './pages.module.css';

const UUID_PATTERN =
  /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

export function RunDetailPage() {
  const { id = '' } = useParams();
  const validId = UUID_PATTERN.test(id);
  const { state, openRun, closeRun } = useRuns();

  useEffect(() => {
    if (!validId) return;
    openRun(id);
    return closeRun;
  }, [id, validId, openRun, closeRun]);

  const detail = state.detail?.id === id ? state.detail : null;
  const back = <Link to="/">Back to runs</Link>;

  if (!validId || detail?.load.kind === 'not-found') {
    return (
      <>
        <h1>Run not found</h1>
        {back}
      </>
    );
  }
  if (detail === null || detail.load.kind === 'loading') {
    return <p>Loading run…</p>;
  }
  if (detail.load.kind === 'error' || detail.run === null) {
    return (
      <>
        <p role="alert">
          {detail.load.kind === 'error'
            ? detail.load.message
            : 'Unexpected response'}
        </p>
        <button type="button" onClick={() => openRun(id)}>
          Retry
        </button>
        {back}
      </>
    );
  }

  const run = detail.run;
  const fields: [string, string][] = [
    ['Status', run.status],
    ['Stage', run.stage ?? '—'],
    ['Attempt', String(run.attempt)],
    ['Worker', run.workerId ?? '—'],
    ['Created', formatTime(run.createdAt)],
    ['Claimed', formatTime(run.claimedAt)],
    ['Updated', formatTime(run.updatedAt)],
    ['Lease expires', formatTime(run.leaseExpiresAt)],
    ['Finished', formatTime(run.finishedAt)],
  ];

  return (
    <>
      {back}
      <h1>Run {run.id}</h1>
      <p className={styles.task}>{run.task}</p>
      <dl className={styles.fields}>
        {fields.map(([name, value]) => (
          <div key={name}>
            <dt>{name}</dt>
            <dd>{value}</dd>
          </div>
        ))}
      </dl>
      <h2>Timeline</h2>
      {detail.events.length === 0 && <p>No events yet.</p>}
      <ol aria-label="Events" className={styles.events}>
        {detail.events.map((event) => (
          <li key={event.id}>
            <strong>{event.kind}</strong>
            {event.stage && <span> · {event.stage}</span>}
            {event.message && <span> · {event.message}</span>}
            <time dateTime={event.createdAt}>
              {' '}
              · {formatTime(event.createdAt)}
            </time>
          </li>
        ))}
      </ol>
    </>
  );
}
