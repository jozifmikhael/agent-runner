import { expect, test, type APIRequestContext } from '@playwright/test';
import {
  CLIENT_KEY,
  CONTROL_PLANE_URL,
  E2E_WORKER_ID,
  E2E_WORKER_KEY,
} from './control-plane';

const CLIENT_AUTH = { Authorization: `Bearer ${CLIENT_KEY}` };
const WORKER_AUTH = { Authorization: `Bearer ${E2E_WORKER_KEY}` };
const WORKER_URL = `${CONTROL_PLANE_URL}/api/v1/workers/${E2E_WORKER_ID}`;

// Mirrors `claimed_run` in worker/tests/contract/conftest.py.
const MAX_CLAIMS_PER_RUN = 50;
const PASSING_EVALUATION = { passed: true, score: 1, reasons: ['e2e'] };

interface ClaimedRun {
  id: string;
  task: string;
  attempt: number;
}

async function postWorker(
  request: APIRequestContext,
  run: ClaimedRun,
  path: 'events' | 'completion',
  body: Record<string, unknown>,
): Promise<void> {
  const response = await request.post(`${WORKER_URL}/runs/${run.id}/${path}`, {
    headers: WORKER_AUTH,
    data: { attempt: run.attempt, ...body },
  });
  expect(response.ok(), `${path} rejected: ${response.status()}`).toBe(true);
}

async function claimRun(
  request: APIRequestContext,
  id: string,
): Promise<ClaimedRun> {
  for (let claims = 0; claims < MAX_CLAIMS_PER_RUN; claims++) {
    const response = await request.post(`${WORKER_URL}/claims?waitSeconds=0`, {
      headers: WORKER_AUTH,
    });
    expect(response.status(), 'queue empty before the run was claimed').toBe(
      200,
    );
    const run = (await response.json()) as ClaimedRun;
    if (run.id === id) return run;
    // Left by other tests or earlier suite runs: finish it so it cannot block ours.
    await postWorker(request, run, 'completion', {
      status: 'succeeded',
      evaluation: PASSING_EVALUATION,
    });
  }
  throw new Error(`run not claimed within ${MAX_CLAIMS_PER_RUN} claims`);
}

async function completeStages(
  request: APIRequestContext,
  run: ClaimedRun,
  implement: string,
): Promise<void> {
  const outputs = { plan: 'the plan', implement, verify: 'looks right' };
  for (const [stage, output] of Object.entries(outputs)) {
    await postWorker(request, run, 'events', {
      kind: 'stage_completed',
      stage,
      message: `Completed ${stage}`,
      output,
      usage: {
        model: 'fake-model',
        inputTokens: 11,
        outputTokens: 12,
        cacheReadInputTokens: 13,
        cacheCreationInputTokens: 14,
      },
    });
  }
}

test('retriedRunComparesStagesWithOriginal', async ({ page, request }) => {
  const submitted = await request.post(`${CONTROL_PLANE_URL}/api/v1/runs`, {
    headers: CLIENT_AUTH,
    data: { task: `e2e-${crypto.randomUUID()}` },
  });
  expect(submitted.status(), 'submit rejected').toBe(201);
  const originalId = ((await submitted.json()) as { id: string }).id;
  const original = await claimRun(request, originalId);
  await completeStages(request, original, 'shared line\nold line');
  await postWorker(request, original, 'completion', {
    status: 'succeeded',
    evaluation: PASSING_EVALUATION,
  });
  const retried = await request.post(
    `${CONTROL_PLANE_URL}/api/v1/runs/${originalId}/retry`,
    { headers: CLIENT_AUTH },
  );
  expect(retried.status(), 'retry rejected').toBe(201);
  const retryId = ((await retried.json()) as { id: string }).id;
  const retry = await claimRun(request, retryId);

  // Open before the stages land: their outputs can only arrive by the detail reload.
  await page.goto(`/runs/${retryId}`);
  await expect(page.getByRole('status')).toHaveText('live');
  await completeStages(request, retry, 'shared line\nnew line');
  const implement = page.getByRole('region', { name: 'Implement' });
  await expect(implement).toContainText('new line');
  await expect(implement).toContainText('Cache write tokens14');
  await postWorker(request, retry, 'completion', {
    status: 'succeeded',
    evaluation: PASSING_EVALUATION,
  });
  await page
    .getByRole('combobox', { name: 'Compare with' })
    .selectOption({ label: 'Retried run' });

  const changes = implement.getByRole('group', { name: 'Changes' });
  await expect(changes.locator('del')).toHaveText('old line');
  await expect(changes.locator('ins')).toHaveText('new line');
  await expect(changes.locator('span')).toHaveText('shared line');

  // For the record: the two detail responses the page was built from.
  for (const id of [originalId, retryId]) {
    const detail = await request.get(`${CONTROL_PLANE_URL}/api/v1/runs/${id}`, {
      headers: CLIENT_AUTH,
    });
    console.log(`GET /api/v1/runs/${id} ${detail.status()}`);
    console.log(await detail.text());
  }
});
