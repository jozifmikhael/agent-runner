import { describe, expect, it, vi } from 'vitest';
import { json, makeRun, page, problem } from '../test/support';
import { createClient } from './client';
import {
  ApiError,
  QUEUE_FULL,
  UnexpectedResponseError,
  VALIDATION_FAILED,
} from './errors';

function clientReturning(response: Response) {
  return createClient(vi.fn<typeof fetch>().mockResolvedValue(response));
}

async function failureOf(promise: Promise<unknown>): Promise<unknown> {
  try {
    await promise;
  } catch (error) {
    return error;
  }
  throw new Error('expected the request to fail');
}

const LIST = { status: null } as const;

describe('client errors', () => {
  it('carriesTheProblemTypeAndFieldViolations', async () => {
    const client = clientReturning(
      problem(VALIDATION_FAILED, 400, {
        errors: [{ field: 'task', message: 'too long' }],
      }),
    );

    const error = await failureOf(client.listRuns(LIST));

    expect(error).toBeInstanceOf(ApiError);
    expect(error).toMatchObject({
      status: 400,
      type: VALIDATION_FAILED,
      violations: [{ field: 'task', message: 'too long' }],
    });
  });

  it('readsRetryAfterAsSeconds', async () => {
    const client = clientReturning(
      problem(QUEUE_FULL, 503, {}, { 'Retry-After': '7' }),
    );

    expect(await failureOf(client.listRuns(LIST))).toMatchObject({
      retryAfterSeconds: 7,
    });
  });

  it.each(['-1', '1.5', 'soon', '1234567890', ''])(
    'omitsRetryAfterValue_%s',
    async (value) => {
      const client = clientReturning(
        problem(QUEUE_FULL, 503, {}, { 'Retry-After': value }),
      );

      expect(await failureOf(client.listRuns(LIST))).toMatchObject({
        retryAfterSeconds: undefined,
      });
    },
  );

  it('turnsANonJsonErrorBodyIntoAnUntypedErrorWithOnlyTheStatus', async () => {
    const client = clientReturning(
      new Response('<html>bad gateway</html>', { status: 502 }),
    );

    const error = await failureOf(client.listRuns(LIST));

    expect(error).toMatchObject({
      status: 502,
      type: undefined,
      violations: [],
    });
  });

  it('turnsAJsonErrorBodyWithoutATypeIntoAnUntypedError', async () => {
    const client = clientReturning(json({ message: 'nope' }, 500));

    expect(await failureOf(client.listRuns(LIST))).toMatchObject({
      status: 500,
      type: undefined,
    });
  });

  it('rejectsA2xxBodyThatIsNotTheDocumentedShape', async () => {
    const client = clientReturning(json({ items: [{ id: 1 }] }));

    expect(await failureOf(client.listRuns(LIST))).toBeInstanceOf(
      UnexpectedResponseError,
    );
  });

  it('rejectsA2xxBodyThatIsNotJson', async () => {
    const client = clientReturning(new Response('oops', { status: 200 }));

    expect(await failureOf(client.listRuns(LIST))).toBeInstanceOf(
      UnexpectedResponseError,
    );
  });
});

describe('client requests', () => {
  it('sendsTheStatusFilterAndCursorAsQueryParameters', async () => {
    const fetchMock = vi
      .fn<typeof fetch>()
      .mockResolvedValue(json(page([makeRun()])));

    await createClient(fetchMock).listRuns({ status: 'queued', cursor: 'abc' });

    const url = String(fetchMock.mock.calls[0]?.[0]);
    expect(url).toContain('status=queued');
    expect(url).toContain('cursor=abc');
  });
});
