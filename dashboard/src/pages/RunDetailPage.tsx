import { useEffect, useState, type ReactNode } from 'react';
import { Link, useParams } from 'react-router';
import { ApprovalPanel } from '../components/ApprovalPanel';
import { ResultView } from '../components/ResultView';
import { StageViewer } from '../components/StageViewer';
import { Button } from '../components/ui/Button';
import { Card } from '../components/ui/Card';
import { EmptyState } from '../components/ui/EmptyState';
import { Notice } from '../components/ui/Notice';
import { StatusBadge } from '../components/ui/StatusBadge';
import { formatScore, formatTime } from '../format';
import { useRuns } from '../state/RunsProvider';
import { UUID_PATTERN } from '../uuid';
import styles from './pages.module.css';

export function RunDetailPage() {
  const { id = '' } = useParams();
  const validId = UUID_PATTERN.test(id);
  const { state, openRun, closeRun } = useRuns();
  const [notice, setNotice] = useState<{ id: string; text: string } | null>(
    null,
  );

  useEffect(() => {
    if (!validId) return;
    openRun(id);
    return closeRun;
  }, [id, validId, openRun, closeRun]);

  // Keyed by run id so a notice never follows the reader to another run.
  if (notice !== null && notice.id !== id) setNotice(null);
  const decisionNotice = notice?.id === id ? notice.text : null;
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
        <Notice tone="error">
          <p>
            {detail.load.kind === 'error'
              ? detail.load.message
              : 'Unexpected response'}
          </p>
          <Button onClick={() => openRun(id)}>Retry</Button>
        </Notice>
        {back}
      </>
    );
  }

  const run = detail.run;
  const fields: [string, ReactNode][] = [
    ['Status', <StatusBadge status={run.status} />],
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
      {decisionNotice && <Notice tone="error">{decisionNotice}</Notice>}
      <div className={styles.stack}>
        <Card>
          <p className={styles.task}>{run.task}</p>
          <dl className={styles.fields}>
            {fields.map(([name, value]) => (
              <div key={name}>
                <dt>{name}</dt>
                <dd>{value}</dd>
              </div>
            ))}
          </dl>
        </Card>
        {detail.evaluation && (
          <Card>
            <h2>Evaluation</h2>
            <dl className={styles.fields}>
              <div>
                <dt>Score</dt>
                <dd>{formatScore(detail.evaluation.score)}</dd>
              </div>
              <div>
                <dt>Passed</dt>
                <dd>{detail.evaluation.passed ? 'yes' : 'no'}</dd>
              </div>
            </dl>
            <ul aria-label="Reasons" className={styles.events}>
              {detail.evaluation.reasons.map((reason, index) => (
                <li key={index}>
                  <ResultView text={reason} />
                </li>
              ))}
            </ul>
          </Card>
        )}
        {detail.result !== null && (
          <Card>
            <h2>Result</h2>
            <div role="group" aria-label="Result">
              <ResultView text={detail.result} />
            </div>
          </Card>
        )}
        {detail.decision && (
          <Card>
            <h2>Decision</h2>
            <p>
              {detail.decision.decision === 'approved'
                ? 'Approved'
                : 'Rejected'}{' '}
              by {detail.decision.reviewer}{' '}
              <time dateTime={detail.decision.decidedAt}>
                {formatTime(detail.decision.decidedAt)}
              </time>
            </p>
            {detail.decision.comment && (
              <p className={styles.task}>{detail.decision.comment}</p>
            )}
          </Card>
        )}
        {run.status === 'awaiting_approval' && (
          <Card>
            <h2>Approval</h2>
            <ApprovalPanel
              runId={run.id}
              onNotice={(text) =>
                setNotice(text === null ? null : { id, text })
              }
            />
          </Card>
        )}
        <StageViewer events={detail.events} retryOf={run.retryOf} />
        <Card>
          <h2>Timeline</h2>
          {detail.events.length === 0 && (
            <EmptyState
              title="No events yet."
              nextStep="Stage updates from the worker appear here."
            />
          )}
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
        </Card>
      </div>
    </>
  );
}
