import { useEffect, useMemo, useRef } from 'react';
import { Link, useSearchParams } from 'react-router';
import { SubmitForm } from '../components/SubmitForm';
import { Button } from '../components/ui/Button';
import { DataTable } from '../components/ui/DataTable';
import { EmptyState } from '../components/ui/EmptyState';
import { Notice } from '../components/ui/Notice';
import { TextFilter } from '../components/TextFilter';
import { RUN_STATUSES, StatusBadge } from '../components/ui/StatusBadge';
import { formatAge, truncate } from '../format';
import {
  filterParams,
  parseFilter,
  SEARCH_MAX_LENGTH,
  toStatus,
} from '../state/filters';
import type { RunFilter } from '../state/merge';
import { useRuns } from '../state/RunsProvider';
import { isValidTag, TAG_MAX_LENGTH } from '../tags';
import { useNow } from '../useNow';
import styles from './pages.module.css';

const FILTER_ALL = '';
const toTagDraft = (text: string) => text.trim().toLowerCase();
const isTagFilter = (tag: string) => tag === '' || isValidTag(tag);

export function RunsPage() {
  const { state, setFilter, reloadList, loadMore } = useRuns();
  const now = useNow();
  const [params, setParams] = useSearchParams();
  const query = params.toString();
  const filter = useMemo(
    () => parseFilter(new URLSearchParams(query)),
    [query],
  );

  // Two text filters can fire before the page renders again; the second builds on the first.
  const latest = useRef(filter);

  // The URL decides the filter; parts it cannot ask for are removed from it.
  useEffect(() => {
    latest.current = filter;
    setFilter(filter);
    const corrected = filterParams(filter).toString();
    if (corrected !== query) setParams(corrected, { replace: true });
  }, [filter, query, setFilter, setParams]);

  const applyFilter = (
    change: Partial<RunFilter>,
    options?: { replace: boolean },
  ) => {
    latest.current = { ...latest.current, ...change };
    setParams(filterParams(latest.current), options);
  };

  return (
    <>
      <h1>Runs</h1>
      <SubmitForm />
      <div className={styles.toolbar}>
        <label htmlFor="status-filter">Status</label>
        <select
          id="status-filter"
          value={filter.status ?? FILTER_ALL}
          onChange={(event) =>
            applyFilter({ status: toStatus(event.target.value) })
          }
        >
          <option value={FILTER_ALL}>All</option>
          {RUN_STATUSES.map((status) => (
            <option key={status} value={status}>
              {status}
            </option>
          ))}
        </select>
        <TextFilter
          id="tag-filter"
          label="Tag"
          value={filter.tag ?? ''}
          maxLength={TAG_MAX_LENGTH}
          normalize={toTagDraft}
          isValid={isTagFilter}
          onApply={(tag) => applyFilter({ tag }, { replace: true })}
        />
        <TextFilter
          id="search-filter"
          label="Search"
          value={filter.q ?? ''}
          maxLength={SEARCH_MAX_LENGTH}
          onApply={(q) => applyFilter({ q }, { replace: true })}
        />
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
              <th scope="col">Priority</th>
              <th scope="col">Tags</th>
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
                <td>{run.priority}</td>
                <td>
                  <div className={styles.tags}>
                    {run.tags.map((tag) => (
                      <Button key={tag} onClick={() => applyFilter({ tag })}>
                        {tag}
                      </Button>
                    ))}
                  </div>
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
        <Button onClick={loadMore} disabled={state.moreRequest !== null}>
          Load more
        </Button>
      )}
    </>
  );
}
