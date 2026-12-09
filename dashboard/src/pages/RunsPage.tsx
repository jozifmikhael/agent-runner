import { Link } from 'react-router';
import type { RunStatus } from '../api/types';
import { SubmitForm } from '../components/SubmitForm';
import { formatAge, truncate } from '../format';
import { useRuns } from '../state/RunsProvider';
import { useNow } from '../useNow';
import styles from './pages.module.css';

const FILTER_ALL = '';
const STATUSES: readonly RunStatus[] = [
  'queued',
  'running',
  'succeeded',
  'failed',
  'awaiting_approval',
];

function isStatus(value: string): value is RunStatus {
  return STATUSES.some((status) => status === value);
}

export function RunsPage() {
  const { state, setFilter, reloadList, loadMore } = useRuns();
  const now = useNow();

  return (
    <>
      <h1>Runs</h1>
      <SubmitForm />
      <div className={styles.toolbar}>
        <label htmlFor="status-filter">Status</label>
        <select
          id="status-filter"
          value={state.filter ?? FILTER_ALL}
          onChange={(event) =>
            setFilter(isStatus(event.target.value) ? event.target.value : null)
          }
        >
          <option value={FILTER_ALL}>All</option>
          {STATUSES.map((status) => (
            <option key={status} value={status}>
              {status}
            </option>
          ))}
        </select>
      </div>

      {state.list.kind === 'loading' && <p>Loading runs…</p>}
      {state.list.kind === 'error' && (
        <div role="alert">
          <p>{state.list.message}</p>
          <button type="button" onClick={reloadList}>
            Retry
          </button>
        </div>
      )}
      {state.list.kind === 'ready' && state.runs.length === 0 && (
        <p>No runs yet.</p>
      )}
      {state.list.kind === 'ready' && state.runs.length > 0 && (
        <table aria-label="Runs" className={styles.table}>
          <thead>
            <tr>
              <th scope="col">Status</th>
              <th scope="col">Task</th>
              <th scope="col">Stage</th>
              <th scope="col">Attempt</th>
              <th scope="col">Worker</th>
              <th scope="col">Age</th>
            </tr>
          </thead>
          <tbody>
            {state.runs.map((run) => (
              <tr key={run.id}>
                <td data-status={run.status}>{run.status}</td>
                <td>
                  <Link to={`/runs/${run.id}`} title={run.task}>
                    {truncate(run.task)}
                  </Link>
                </td>
                <td>{run.stage ?? '—'}</td>
                <td>{run.attempt}</td>
                <td>{run.workerId ?? '—'}</td>
                <td>{formatAge(run.createdAt, now)}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {state.moreError && <p role="alert">{state.moreError}</p>}
      {state.list.kind === 'ready' && state.nextCursor !== null && (
        <button type="button" onClick={loadMore} disabled={state.loadingMore}>
          Load more
        </button>
      )}
    </>
  );
}
