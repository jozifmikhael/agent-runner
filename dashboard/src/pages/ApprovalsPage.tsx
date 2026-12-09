import { Link } from 'react-router';
import { formatAge, truncate } from '../format';
import { useRuns } from '../state/RunsProvider';
import { useNow } from '../useNow';
import styles from './pages.module.css';

export function ApprovalsPage() {
  const { state, reloadApprovals, loadMoreApprovals } = useRuns();
  const { approvals } = state;
  const now = useNow();

  return (
    <>
      <h1>Needs approval</h1>
      {approvals.list.kind === 'loading' && <p>Loading runs…</p>}
      {approvals.list.kind === 'error' && (
        <div role="alert">
          <p>{approvals.list.message}</p>
          <button type="button" onClick={reloadApprovals}>
            Retry
          </button>
        </div>
      )}
      {approvals.list.kind === 'ready' && approvals.runs.length === 0 && (
        <p>Nothing awaits approval.</p>
      )}
      {approvals.list.kind === 'ready' && approvals.runs.length > 0 && (
        <table aria-label="Awaiting approval" className={styles.table}>
          <thead>
            <tr>
              <th scope="col">Task</th>
              <th scope="col">Worker</th>
              <th scope="col">Attempt</th>
              <th scope="col">Held for</th>
            </tr>
          </thead>
          <tbody>
            {approvals.runs.map((run) => (
              <tr key={run.id}>
                <td>
                  <Link to={`/runs/${run.id}`} title={run.task}>
                    {truncate(run.task)}
                  </Link>
                </td>
                <td>{run.workerId ?? '—'}</td>
                <td>{run.attempt}</td>
                <td>{formatAge(run.updatedAt, now)}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {approvals.moreError && <p role="alert">{approvals.moreError}</p>}
      {approvals.list.kind === 'ready' && approvals.nextCursor !== null && (
        <button
          type="button"
          onClick={loadMoreApprovals}
          disabled={approvals.loadingMore}
        >
          Load more
        </button>
      )}
    </>
  );
}
