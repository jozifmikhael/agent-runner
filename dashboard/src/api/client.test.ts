import { describe, expect, it, vi } from 'vitest';
import { json, makeRun, makeStats, page, problem } from '../test/support';
import { createClient, type Client } from './client';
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
    const client = clientReturning(json({ type: 42 }, 500));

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

const RUN_ID = '00000000-0000-4000-8000-000000000001';
const EVALUATION = { passed: false, score: 0.2, reasons: ['too short'] };
const DECISION = {
  decision: 'approved',
  reviewer: 'alice',
  decidedAt: '2026-01-01T00:00:09Z',
  comment: 'ok',
};

function detailBody(extra: Record<string, unknown>) {
  return { ...makeRun({ status: 'awaiting_approval' }), events: [], ...extra };
}

describe('client decisions', () => {
  it('decidePostsJsonToTheDecisionPathAndReturnsTheRun', async () => {
    const fetchMock = vi
      .fn<typeof fetch>()
      .mockResolvedValue(json(makeRun({ status: 'succeeded' })));
    const signal = new AbortController().signal;

    const run = await createClient(fetchMock).decide(
      RUN_ID,
      { decision: 'approved', reviewer: 'alice', comment: 'ok' },
      signal,
    );

    const [url, init] = fetchMock.mock.calls[0]!;
    expect(String(url)).toBe(`/api/v1/runs/${RUN_ID}/decision`);
    expect(init?.method).toBe('POST');
    expect(new Headers(init?.headers).get('Content-Type')).toBe(
      'application/json',
    );
    expect(JSON.parse(String(init?.body))).toEqual({
      decision: 'approved',
      reviewer: 'alice',
      comment: 'ok',
    });
    expect(init?.signal).toBe(signal);
    expect(run.status).toBe('succeeded');
  });

  it('decideOmitsABlankComment', async () => {
    const fetchMock = vi.fn<typeof fetch>().mockResolvedValue(json(makeRun()));

    await createClient(fetchMock).decide(
      RUN_ID,
      { decision: 'rejected', reviewer: 'alice', comment: '  \n' },
      new AbortController().signal,
    );

    expect(JSON.parse(String(fetchMock.mock.calls[0]![1]?.body))).toEqual({
      decision: 'rejected',
      reviewer: 'alice',
    });
  });

  it('decideRejectsAResponseThatIsNotARun', async () => {
    const client = clientReturning(json({}));

    expect(
      await failureOf(
        client.decide(
          RUN_ID,
          { decision: 'approved', reviewer: 'alice' },
          new AbortController().signal,
        ),
      ),
    ).toBeInstanceOf(UnexpectedResponseError);
  });
});

describe('client run detail', () => {
  it('getRunReadsResultEvaluationAndDecision', async () => {
    const client = clientReturning(
      json(
        detailBody({
          result: 'done',
          evaluation: EVALUATION,
          decision: DECISION,
        }),
      ),
    );

    const detail = await client.getRun(RUN_ID);

    expect(detail.result).toBe('done');
    expect(detail.evaluation).toEqual(EVALUATION);
    expect(detail.decision).toEqual(DECISION);
  });

  it('getRunTreatsAbsentEvaluationAndDecisionAsNull', async () => {
    const bare = await clientReturning(json(detailBody({}))).getRun(RUN_ID);
    const nulls = await clientReturning(
      json(detailBody({ result: null, evaluation: null, decision: null })),
    ).getRun(RUN_ID);
    const noComment = await clientReturning(
      json(detailBody({ decision: { ...DECISION, comment: undefined } })),
    ).getRun(RUN_ID);

    for (const detail of [bare, nulls]) {
      expect(detail.result).toBeNull();
      expect(detail.evaluation).toBeNull();
      expect(detail.decision).toBeNull();
    }
    expect(noComment.decision?.comment).toBeNull();
  });

  it('getRunRejectsAMalformedEvaluation', async () => {
    const client = clientReturning(
      json(detailBody({ evaluation: { ...EVALUATION, score: '0.5' } })),
    );

    expect(await failureOf(client.getRun(RUN_ID))).toBeInstanceOf(
      UnexpectedResponseError,
    );
  });

  it('getRunRejectsAScoreOutsideZeroToOne', async () => {
    const client = clientReturning(
      json(detailBody({ evaluation: { ...EVALUATION, score: 1.5 } })),
    );

    expect(await failureOf(client.getRun(RUN_ID))).toBeInstanceOf(
      UnexpectedResponseError,
    );
  });

  it('getRunRejectsAnUnknownDecisionValue', async () => {
    const client = clientReturning(
      json(detailBody({ decision: { ...DECISION, decision: 'maybe' } })),
    );

    expect(await failureOf(client.getRun(RUN_ID))).toBeInstanceOf(
      UnexpectedResponseError,
    );
  });
});

describe('run statistics', () => {
  const STAGE = { stage: 'plan', count: 1, avgMillis: 2, p95Millis: 3 };
  const valid = makeStats({ stages: [{ ...STAGE, stage: 'plan' }] });
  const [bucket, ...rest] = valid.buckets;
  const statsFor = (body: unknown) =>
    clientReturning(
      new Response(
        // A literal too large for a double, which JSON.stringify cannot write.
        JSON.stringify(body).replace('"HUGE"', '1e999'),
      ),
    ).getStats(24, new AbortController().signal);

  it('requestsTheWindowAndReturnsTheStats', async () => {
    const fetchMock = vi.fn<typeof fetch>(async () => json(valid));

    const stats = await createClient(fetchMock).getStats(
      24,
      new AbortController().signal,
    );

    expect(fetchMock.mock.calls[0]![0]).toBe('/api/v1/runs/stats?hours=24');
    expect(stats).toEqual(valid);
  });

  it.each<[string, unknown]>([
    ['notAnObject', null],
    ['bucketsNotAnArray', { ...valid, buckets: { length: 24 } }],
    ['generatedAt', { ...valid, generatedAt: 'yesterday' }],
    ['queueMissing', { ...valid, queue: undefined }],
    ['queueNegative', { ...valid, queue: { ...valid.queue, queued: -1 } }],
    ['totalsString', { ...valid, totals: { ...valid.totals, failed: '1' } }],
    [
      'tokensHuge',
      { ...valid, tokens: { ...valid.tokens, inputTokens: 'HUGE' } },
    ],
    ['bucketCount', { ...valid, buckets: rest }],
    [
      'bucketNegative',
      { ...valid, buckets: [{ ...bucket, held: -1 }, ...rest] },
    ],
    [
      'bucketHourStart',
      { ...valid, buckets: [{ ...bucket, hourStart: 'noon' }, ...rest] },
    ],
    ['stagesMissing', { ...valid, stages: undefined }],
    ['stageNegative', { ...valid, stages: [{ ...STAGE, p95Millis: -1 }] }],
    ['stageName', { ...valid, stages: [{ ...STAGE, stage: 7 }] }],
  ])('refusesMalformedStats (%s)', async (_name, body) => {
    expect(await failureOf(statsFor(body))).toBeInstanceOf(
      UnexpectedResponseError,
    );
  });
});

describe('client list filters', () => {
  const urlFor = async (options: Parameters<Client['listRuns']>[0]) => {
    const fetchMock = vi.fn<typeof fetch>().mockResolvedValue(json(page([])));
    await createClient(fetchMock).listRuns(options);
    return String(fetchMock.mock.calls[0]?.[0]);
  };

  it('sendsTheTagAndSearchEncoded', async () => {
    expect(await urlFor({ status: null, tag: 'ui', q: 'a&limit=1 #' })).toBe(
      '/api/v1/runs?limit=20&tag=ui&q=a%26limit%3D1+%23',
    );
  });

  it('omitsAnEmptyTagAndSearch', async () => {
    expect(await urlFor({ status: null, tag: '', q: '' })).toBe(
      '/api/v1/runs?limit=20',
    );
  });

  it.each([
    ['no tags', { tags: undefined }],
    ['tags as a string', { tags: 'ui' }],
    ['a tag that is not a string', { tags: [1] }],
    ['no priority', { priority: undefined }],
  ])('rejectsARunWith %s', async (_case, override) => {
    const client = clientReturning(
      json({ items: [{ ...makeRun(), ...override }] }),
    );

    expect(await failureOf(client.listRuns(LIST))).toBeInstanceOf(
      UnexpectedResponseError,
    );
  });
});
