import type { FieldViolation, ProblemType } from './types';

// `satisfies` makes the build fail if the API stops declaring one of these types.
export const VALIDATION_FAILED =
  'urn:agent-runner:problem:validation-failed' satisfies ProblemType;
export const QUEUE_FULL =
  'urn:agent-runner:problem:queue-full' satisfies ProblemType;
export const RUN_NOT_FOUND =
  'urn:agent-runner:problem:run-not-found' satisfies ProblemType;
export const RUN_NOT_AWAITING_APPROVAL =
  'urn:agent-runner:problem:run-not-awaiting-approval' satisfies ProblemType;

const MAX_RETRY_AFTER_DIGITS = 9;
const RETRY_AFTER_PATTERN = new RegExp(`^\\d{1,${MAX_RETRY_AFTER_DIGITS}}$`);

const UNREACHABLE = 'Cannot reach the control plane';
const GATEWAY_STATUSES: readonly number[] = [502, 504];

function isGatewayFailure(error: ApiError): boolean {
  return error.type === undefined && GATEWAY_STATUSES.includes(error.status);
}

/** A non-2xx answer. `type` is absent when the body was not Problem Details. */
export class ApiError extends Error {
  constructor(
    readonly status: number,
    readonly type?: string,
    readonly violations: readonly FieldViolation[] = [],
    readonly retryAfterSeconds?: number,
  ) {
    super(`HTTP ${status}`);
  }
}

/** A 2xx answer whose body is not the shape the API promises. */
export class UnexpectedResponseError extends Error {
  constructor() {
    super('Unexpected response');
  }
}

/** Seconds from an untrusted Retry-After header; only a short run of digits counts. */
export function parseRetryAfter(value: string | null): number | undefined {
  if (value === null) return undefined;
  const trimmed = value.trim();
  return RETRY_AFTER_PATTERN.test(trimmed) ? Number(trimmed) : undefined;
}

/** The one-line text for a failed load; submit has its own, per problem type. */
export function describeError(error: unknown): string {
  // A gateway answering for a control plane that is down sends no Problem Details, so
  // 502 and 504 without one read as unreachable; 503 stays a plain status (queue-full
  // carries Problem Details and is described by the submit form).
  if (error instanceof ApiError && isGatewayFailure(error)) {
    return UNREACHABLE;
  }
  if (error instanceof ApiError) return `Request failed (HTTP ${error.status})`;
  if (error instanceof UnexpectedResponseError) return error.message;
  return UNREACHABLE;
}
