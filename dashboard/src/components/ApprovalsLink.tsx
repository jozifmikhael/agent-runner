import { NavLink } from 'react-router';
import { useRuns } from '../state/RunsProvider';

const LOADING_COUNT = '…';

export function ApprovalsLink() {
  const { list, runs, nextCursor } = useRuns().state.approvals;
  const count =
    list.kind === 'loading'
      ? LOADING_COUNT
      : list.kind === 'error'
        ? null
        : `${runs.length}${nextCursor === null ? '' : '+'}`;

  return (
    <NavLink to="/approvals">
      {count === null ? 'Needs approval' : `Needs approval (${count})`}
    </NavLink>
  );
}
