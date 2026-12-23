import { ApiError, UnexpectedResponseError, parseRetryAfter } from './errors';
import type {
  Decision,
  DecisionValue,
  Evaluation,
  FieldViolation,
  Run,
  RunDetail,
  RunEvent,
  RunPage,
  RunStats,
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
  getRun(id: string, signal?: AbortSignal): Promise<RunDetail>;
  getStats(hours: number, signal: AbortSignal): Promise<RunStats>;
  createRun(
    task: string,
    idempotencyKey: string,
    signal: AbortSignal,
  ): Promise<Run>;
  decide(
    id: string,
    decision: DecisionRequest,
    signal: AbortSignal,
  ): Promise<Run>;
}

export interface DecisionRequest {
  decision: DecisionValue;
  reviewer: string;
  comment?: string;
}

const DECISION_VALUES: readonly string[] = [
  'approved',
  'rejected',
] satisfies readonly DecisionValue[];
const MIN_SCORE = 0;
const MAX_SCORE = 1;
const QUEUE_COUNTS = ['queued', 'running', 'awaitingApproval'];
const RUN_COUNTS = ['submitted', 'succeeded', 'failed', 'cancelled', 'held'];
const STAGE_COUNTS = ['count', 'avgMillis', 'p95Millis'];
const TOKEN_COUNTS = [
  'inputTokens',
  'outputTokens',
  'cacheReadInputTokens',
  'cacheCreationInputTokens',
  'runsWithUsage',
  'avgTokensPerRun',
];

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

function hasCounts(
  value: unknown,
  names: readonly string[],
): value is Record<string, unknown> {
  return (
    isRecord(value) &&
    names.every((name) => {
      const count = value[name];
      // JSON has no NaN, but a huge literal such as 1e999 parses to Infinity.
      return typeof count === 'number' && Number.isFinite(count) && count >= 0;
    })
  );
}

function isTimestamp(value: unknown): boolean {
  return typeof value === 'string' && !Number.isNaN(Date.parse(value));
}

export function isRunStats(value: unknown): value is RunStats {
  return (
    isRecord(value) &&
    isTimestamp(value.generatedAt) &&
    hasCounts(value.queue, QUEUE_COUNTS) &&
    hasCounts(value.totals, RUN_COUNTS) &&
    hasCounts(value.tokens, TOKEN_COUNTS) &&
    Array.isArray(value.buckets) &&
    value.buckets.length === value.hours &&
    value.buckets.every(
      (bucket) =>
        hasCounts(bucket, RUN_COUNTS) && isTimestamp(bucket.hourStart),
    ) &&
    Array.isArray(value.stages) &&
    value.stages.every(
      (stage) =>
        hasCounts(stage, STAGE_COUNTS) && typeof stage.stage === 'string',
    )
  );
}

function toRunPage(body: unknown): RunPage | null {
  if (!isRecord(body) || !Array.isArray(body.items)) return null;
  if (!body.items.every(isRun)) return null;
  const cursor = body.nextCursor ?? null;
  if (cursor !== null && typeof cursor !== 'string') return null;
  return { items: body.items, nextCursor: cursor };
}

function isStringArray(value: unknown): value is string[] {
  return (
    Array.isArray(value) && value.every((item) => typeof item === 'string')
  );
}

function isEvaluation(value: unknown): value is Evaluation {
  return (
    isRecord(value) &&
    typeof value.passed === 'boolean' &&
    typeof value.score === 'number' &&
    Number.isFinite(value.score) &&
    value.score >= MIN_SCORE &&
    value.score <= MAX_SCORE &&
    isStringArray(value.reasons)
  );
}

function toDecision(value: Record<string, unknown>): Decision | null {
  const comment = value.comment ?? null;
  const { decision, reviewer, decidedAt } = value;
  if (
    typeof decision !== 'string' ||
    !DECISION_VALUES.includes(decision) ||
    typeof reviewer !== 'string' ||
    typeof decidedAt !== 'string' ||
    (comment !== null && typeof comment !== 'string')
  ) {
    return null;
  }
  return { decision: decision as DecisionValue, reviewer, decidedAt, comment };
}

type Outcome<T> = { ok: true; value: T } | { ok: false };

/** Absent and null both mean "none"; anything else must pass `convert`. */
function optional<T>(
  value: unknown,
  convert: (present: unknown) => T | null,
): Outcome<T | null> {
  if (value === undefined || value === null) return { ok: true, value: null };
  const converted = convert(value);
  return converted === null ? { ok: false } : { ok: true, value: converted };
}

/** Gives every event of a detail response an `output`, so it differs from a stream event. */
function toDetailEvent(event: RunEvent): RunEvent {
  return {
    ...event,
    output: typeof event.output === 'string' ? event.output : null,
  };
}

function toRunDetail(body: unknown): RunDetail | null {
  if (!isRecord(body)) return null;
  const events = body.events;
  if (!Array.isArray(events) || !events.every(isRunEvent)) return null;
  const result = optional(body.result, (v) =>
    typeof v === 'string' ? v : null,
  );
  const evaluation = optional(body.evaluation, (v) =>
    isEvaluation(v) ? v : null,
  );
  const decision = optional(body.decision, (v) =>
    isRecord(v) ? toDecision(v) : null,
  );
  if (!isRun(body)) return null;
  if (!result.ok || !evaluation.ok || !decision.ok) return null;
  return {
    run: body,
    events: events.map(toDetailEvent),
    result: result.value,
    evaluation: evaluation.value,
    decision: decision.value,
  };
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

    async getRun(id, signal) {
      const response = await send(
        `${BASE_PATH}/runs/${encodeURIComponent(id)}`,
        { signal },
      );
      return parseBody(response, toRunDetail);
    },

    async getStats(hours, signal) {
      const query = new URLSearchParams({ hours: String(hours) });
      const response = await send(`${BASE_PATH}/runs/stats?${query}`, {
        signal,
      });
      return parseBody(response, (body) => (isRunStats(body) ? body : null));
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

    async decide(id, { decision, reviewer, comment }, signal) {
      const response = await send(
        `${BASE_PATH}/runs/${encodeURIComponent(id)}/decision`,
        {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({
            decision,
            reviewer,
            ...(comment !== undefined && comment.trim() !== '' && { comment }),
          }),
          signal,
        },
      );
      return parseBody(response, (body) => (isRun(body) ? body : null));
    },
  };
}
