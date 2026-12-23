import { Link } from 'react-router';
import { Button } from '../components/ui/Button';
import { Card } from '../components/ui/Card';
import { DataTable } from '../components/ui/DataTable';
import { EmptyState } from '../components/ui/EmptyState';
import { Notice } from '../components/ui/Notice';
import { formatAge, truncate } from '../format';
import { useRuns } from '../state/RunsProvider';
import { useNow } from '../useNow';

export function ApprovalsPage() {
  const { state, reloadApprovals, loadMoreApprovals } = useRuns();
  const { approvals } = state;
  const now = useNow();

  return (
    <>
      <h1>Needs approval</h1>
      {approvals.list.kind === 'loading' && <p>Loading runs…</p>}
      {approvals.list.kind === 'error' && (
        <Notice tone="error">
          <p>{approvals.list.message}</p>
          <Button onClick={reloadApprovals}>Retry</Button>
        </Notice>
      )}
      {approvals.list.kind === 'ready' && approvals.runs.length === 0 && (
        <EmptyState
          title="No runs need approval."
          nextStep="Runs held by the evaluation gate appear here."
        />
      )}
      {approvals.list.kind === 'ready' && approvals.runs.length > 0 && (
        <Card>
          <DataTable caption="Awaiting approval">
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
          </DataTable>
        </Card>
      )}
      {approvals.moreError && (
        <Notice tone="error">{approvals.moreError}</Notice>
      )}
      {approvals.list.kind === 'ready' && approvals.nextCursor !== null && (
        <Button
          onClick={loadMoreApprovals}
          disabled={approvals.moreRequest !== null}
        >
          Load more
        </Button>
      )}
    </>
  );
}
