import type { RunStatus } from '../api/types';
import { RUN_STATUSES } from '../components/ui/StatusBadge';
import { isValidTag } from '../tags';
import type { RunFilter } from './merge';

// Mirrors `TextLimits.MAX_SEARCH_LENGTH` in the control plane.
export const SEARCH_MAX_LENGTH = 100;

export function toStatus(value: string | null): RunStatus | null {
  return RUN_STATUSES.find((status) => status === value) ?? null;
}

// The server refuses a NUL, which a Postgres text column cannot hold.
function toSearch(value: string | null): string | null {
  if (!value || value.length > SEARCH_MAX_LENGTH || value.includes('\0')) {
    return null;
  }
  return value;
}

/** The filter a URL asks for; a part the server would refuse is left out. */
export function parseFilter(params: URLSearchParams): RunFilter {
  const tag = params.get('tag');
  return {
    status: toStatus(params.get('status')),
    tag: tag !== null && isValidTag(tag) ? tag : null,
    q: toSearch(params.get('q')),
  };
}

export function filterParams({ status, tag, q }: RunFilter): URLSearchParams {
  const params = new URLSearchParams();
  if (status) params.set('status', status);
  if (tag) params.set('tag', tag);
  if (q) params.set('q', q);
  return params;
}
