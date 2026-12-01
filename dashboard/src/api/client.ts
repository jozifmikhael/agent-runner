import { ApiError, UnexpectedResponseError, parseRetryAfter } from './errors';
import type {
  FieldViolation,
  Run,
  RunDetail,
  RunEvent,
  RunPage,
  RunStatus,
} from './types';

const BASE_PATH = '/api/v1';
export const DEFAULT_PAGE_SIZE = 20;

export interface ListOptions {
  status: RunStatus | null;
  cursor?: string;
  signal?: AbortSignal;
}

export interface Client {
  listRuns(options: ListOptions): Promise<RunPage>;
  getRun(id: string): Promise<RunDetail>;
  createRun(
    task: string,
    idempotencyKey: string,
    signal: AbortSignal,
  ): Promise<Run>;
}

type Fetch = typeof fetch;

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

export function isRun(value: unknown): value is Run {
  return (
    isRecord(value) &&
    typeof value.id === 'string' &&
    typeof value.task === 'string' &&
    typeof value.status === 'string' &&
    typeof value.attempt === 'number' &&
    typeof value.createdAt === 'string' &&
    typeof value.updatedAt === 'string'
  );
}

export function isRunEvent(value: unknown): value is RunEvent {
  return (
    isRecord(value) &&
    typeof value.id === 'number' &&
    typeof value.runId === 'string' &&
    typeof value.kind === 'string' &&
    typeof value.createdAt === 'string'
  );
}

function toRunPage(body: unknown): RunPage | null {
  if (!isRecord(body) || !Array.isArray(body.items)) return null;
  if (!body.items.every(isRun)) return null;
  const cursor = body.nextCursor ?? null;
  if (cursor !== null && typeof cursor !== 'string') return null;
  return { items: body.items, nextCursor: cursor };
}

function toRunDetail(body: unknown): RunDetail | null {
  if (!isRecord(body)) return null;
  const events = body.events;
  if (!Array.isArray(events) || !events.every(isRunEvent)) return null;
  return isRun(body) ? { run: body, events } : null;
}

function toViolations(value: unknown): FieldViolation[] {
  if (!Array.isArray(value)) return [];
  return value.filter(isRecord).map((entry) => ({
    field: typeof entry.field === 'string' ? entry.field : undefined,
    message: typeof entry.message === 'string' ? entry.message : undefined,
  }));
}

async function toApiError(response: Response): Promise<ApiError> {
  let body: unknown;
  try {
    body = await response.json();
  } catch {
    // Not JSON (a proxy's HTML error page, say): all we can trust is the status.
    return new ApiError(response.status);
  }
  if (!isRecord(body) || typeof body.type !== 'string') {
    return new ApiError(response.status);
  }
  return new ApiError(
    response.status,
    body.type,
    toViolations(body.errors),
    parseRetryAfter(response.headers.get('Retry-After')),
  );
}

async function parseBody<T>(
  response: Response,
  convert: (body: unknown) => T | null,
): Promise<T> {
  let body: unknown;
  try {
    body = await response.json();
  } catch {
    throw new UnexpectedResponseError();
  }
  const converted = convert(body);
  if (converted === null) throw new UnexpectedResponseError();
  return converted;
}

export function createClient(
  fetchImpl: Fetch = (input, init) => fetch(input, init),
): Client {
  async function send(url: string, init?: RequestInit): Promise<Response> {
    const response = await fetchImpl(url, init);
    if (!response.ok) throw await toApiError(response);
    return response;
  }

  return {
    async listRuns({ status, cursor, signal }) {
      const query = new URLSearchParams({ limit: String(DEFAULT_PAGE_SIZE) });
      if (status) query.set('status', status);
      if (cursor) query.set('cursor', cursor);
      const response = await send(`${BASE_PATH}/runs?${query}`, { signal });
      return parseBody(response, toRunPage);
    },

    async getRun(id) {
      const response = await send(
        `${BASE_PATH}/runs/${encodeURIComponent(id)}`,
      );
      return parseBody(response, toRunDetail);
    },

    async createRun(task, idempotencyKey, signal) {
      const response = await send(`${BASE_PATH}/runs`, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          'Idempotency-Key': idempotencyKey,
        },
        body: JSON.stringify({ task }),
        signal,
      });
      return parseBody(response, (body) => (isRun(body) ? body : null));
    },
  };
}
