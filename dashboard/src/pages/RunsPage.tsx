import { Link } from 'react-router';
import type { RunStatus } from '../api/types';
import { SubmitForm } from '../components/SubmitForm';
import { Button } from '../components/ui/Button';
import { DataTable } from '../components/ui/DataTable';
import { EmptyState } from '../components/ui/EmptyState';
import { Notice } from '../components/ui/Notice';
import { StatusBadge } from '../components/ui/StatusBadge';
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
        <Notice tone="error">
          <p>{state.list.message}</p>
          <Button onClick={reloadList}>Retry</Button>
        </Notice>
      )}
      {state.list.kind === 'ready' && state.runs.length === 0 && (
        <EmptyState
          title="No runs yet."
          nextStep="Submit a task above to start one."
        />
      )}
      {state.list.kind === 'ready' && state.runs.length > 0 && (
        <DataTable caption="Runs">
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
                <td>
                  <StatusBadge status={run.status} />
                </td>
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
        </DataTable>
      )}
      {state.moreError && <Notice tone="error">{state.moreError}</Notice>}
      {state.list.kind === 'ready' && state.nextCursor !== null && (
        <Button onClick={loadMore} disabled={state.loadingMore}>
          Load more
        </Button>
      )}
    </>
  );
}
