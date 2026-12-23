import { expect, test, type APIRequestContext } from '@playwright/test';
import { CONTROL_PLANE_URL } from './control-plane';
import {
  CLIENT_AUTH,
  PASSING_EVALUATION,
  SUCCEEDED,
  claimRunWithTask,
  postRun,
  postWorker,
  type ClaimedRun,
} from './support';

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
  const task = `e2e-${crypto.randomUUID()}`;
  await postRun(request, task);
  const original = await claimRunWithTask(request, task);
  await completeStages(request, original, 'shared line\nold line');
  await postWorker(request, original, 'completion', {
    status: SUCCEEDED,
    evaluation: PASSING_EVALUATION,
  });
  const retried = await request.post(
    `${CONTROL_PLANE_URL}/api/v1/runs/${original.id}/retry`,
    { headers: CLIENT_AUTH },
  );
  expect(retried.status(), 'retry rejected').toBe(201);
  const retryId = ((await retried.json()) as { id: string }).id;
  const retry = await claimRunWithTask(request, task);

  // Open before the stages land: their outputs can only arrive by the detail reload.
  await page.goto(`/runs/${retryId}`);
  await expect(page.getByRole('status')).toHaveText('live');
  await completeStages(request, retry, 'shared line\nnew line');
  const implement = page.getByRole('region', { name: 'Implement' });
  await expect(implement).toContainText('new line');
  await expect(implement).toContainText('Cache write tokens14');
  await postWorker(request, retry, 'completion', {
    status: SUCCEEDED,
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
  for (const id of [original.id, retryId]) {
    const detail = await request.get(`${CONTROL_PLANE_URL}/api/v1/runs/${id}`, {
      headers: CLIENT_AUTH,
    });
    console.log(`GET /api/v1/runs/${id} ${detail.status()}`);
    console.log(await detail.text());
  }
});
