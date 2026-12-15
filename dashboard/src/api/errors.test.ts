import { describe, expect, it } from 'vitest';
import { ApiError, FORBIDDEN, UNAUTHENTICATED, describeError } from './errors';

describe('describeError', () => {
  it('describesUnauthenticated', () => {
    expect(describeError(new ApiError(401, UNAUTHENTICATED))).toBe(
      'The dashboard server has no valid API key (AGENT_RUNNER_CLIENT_KEY)',
    );
  });

  it('describesForbidden', () => {
    expect(describeError(new ApiError(403, FORBIDDEN))).toBe(
      "The dashboard's API key is not allowed to do this",
    );
  });

  it('describesA401WithoutTheTypeByItsStatus', () => {
    expect(describeError(new ApiError(401))).toBe('Request failed (HTTP 401)');
  });
});
