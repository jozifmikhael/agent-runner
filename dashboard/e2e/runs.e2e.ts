import {
  expect,
  test,
  type APIRequestContext,
  type Locator,
  type Page,
} from '@playwright/test';
import { CONTROL_PLANE_URL } from './control-plane';

// Mirrors `claimed_run` in worker/tests/contract/conftest.py.
const MAX_CLAIMS_PER_RUN = 50;
const SUCCEEDED = 'succeeded';
const PASSING_EVALUATION = { passed: true, score: 1, reasons: ['e2e'] };
const STAGES = ['plan', 'implement', 'verify'] as const;

interface ClaimedRun {
  id: string;
  task: string;
  attempt: number;
}

async function submitTask(page: Page): Promise<{ task: string; row: Locator }> {
  const task = `e2e-${crypto.randomUUID()}`;
  await page.goto('/');
  // Wait for the stream so the row can only arrive through it or the submit response.
  await expect(page.getByRole('status')).toHaveText('live');
  await page.getByLabel('Task').fill(task);
  await page.getByRole('button', { name: 'Submit' }).click();
  const row = page
    .getByRole('table', { name: 'Runs' })
    .getByRole('row')
    .filter({ hasText: task });
  // The click returns before the POST lands; a claim sent now can find the queue empty.
  await expect(row).toBeVisible();
  return { task, row };
}

async function postWorker(
  request: APIRequestContext,
  workerId: string,
  run: ClaimedRun,
  path: 'events' | 'completion',
  body: Record<string, unknown>,
): Promise<void> {
  const response = await request.post(
    `${CONTROL_PLANE_URL}/api/v1/workers/${workerId}/runs/${run.id}/${path}`,
    { data: { attempt: run.attempt, ...body } },
  );
  expect(response.ok(), `${path} rejected: ${response.status()}`).toBe(true);
}

async function claimRunWithTask(
  request: APIRequestContext,
  task: string,
  workerId: string,
): Promise<ClaimedRun> {
  for (let claims = 0; claims < MAX_CLAIMS_PER_RUN; claims++) {
    const response = await request.post(
      `${CONTROL_PLANE_URL}/api/v1/workers/${workerId}/claims?waitSeconds=0`,
    );
    expect(response.status(), 'queue empty before the run was claimed').toBe(
      200,
    );
    const run = (await response.json()) as ClaimedRun;
    if (run.task === task) return run;
    // Left by other tests or earlier suite runs: finish it so it cannot block ours.
    await postWorker(request, workerId, run, 'completion', {
      status: SUCCEEDED,
      evaluation: PASSING_EVALUATION,
    });
  }
  throw new Error(`run not claimed within ${MAX_CLAIMS_PER_RUN} claims`);
}

test('submittedTaskAppearsQueuedWithoutReload', async ({ page }) => {
  const { row } = await submitTask(page);

  await expect(row.getByRole('cell', { name: 'queued' })).toBeVisible();
});

test('claimedRunShowsItsStagesLiveUntilSucceeded', async ({
  page,
  request,
}) => {
  const workerId = `e2e-${crypto.randomUUID().slice(0, 12)}`;
  const { task, row } = await submitTask(page);
  await expect(row.getByRole('cell', { name: 'queued' })).toBeVisible();

  const run = await claimRunWithTask(request, task, workerId);

  await expect(row.getByRole('cell', { name: 'running' })).toBeVisible();
  await row.getByRole('link').click();
  const items = page
    .getByRole('list', { name: 'Events' })
    .getByRole('listitem');
  // A claim appends no event, so the timeline starts empty.
  await expect(page.getByText('No events yet.')).toBeVisible();
  let seen = 0;
  for (const stage of STAGES) {
    await postWorker(request, workerId, run, 'events', {
      stage,
      message: `Started ${stage}`,
    });
    seen += 1;
    await expect(items).toHaveCount(seen);
    await expect(items.last()).toContainText(`Started ${stage}`);
  }
  await postWorker(request, workerId, run, 'completion', {
    status: SUCCEEDED,
    evaluation: PASSING_EVALUATION,
  });
  await expect(
    page
      .locator('dl > div')
      .filter({ has: page.getByText('Status', { exact: true }) })
      .locator('dd'),
  ).toHaveText(SUCCEEDED);
});

test('heldRunIsApprovedFromItsDetailPage', async ({ page, request }) => {
  const workerId = `e2e-${crypto.randomUUID().slice(0, 12)}`;
  const { task, row } = await submitTask(page);
  await expect(row.getByRole('cell', { name: 'queued' })).toBeVisible();
  const run = await claimRunWithTask(request, task, workerId);
  await postWorker(request, workerId, run, 'completion', {
    status: SUCCEEDED,
    result: '<b>model output</b>',
    evaluation: { passed: false, score: 0.2, reasons: ['e2e: held'] },
  });
  const status = page
    .locator('dl > div')
    .filter({ has: page.getByText('Status', { exact: true }) })
    .locator('dd');

  await row.getByRole('link').click();

  await expect(status).toHaveText('awaiting_approval');
  await expect(page.getByLabel('Result')).toHaveText('<b>model output</b>');
  await page.getByLabel('Reviewer').fill('e2e-reviewer');
  await page.getByRole('button', { name: 'Approve' }).click();
  await expect(status).toHaveText(SUCCEEDED);
  await expect(page.getByText('Approved by e2e-reviewer')).toBeVisible();
});

test('secondTabLosesThePanelAndABlindTabGetsAlreadyDecided', async ({
  browser,
  request,
}) => {
  const workerId = `e2e-${crypto.randomUUID().slice(0, 12)}`;
  const submitter = await browser.newContext();
  const { task } = await submitTask(await submitter.newPage());
  const run = await claimRunWithTask(request, task, workerId);
  await postWorker(request, workerId, run, 'completion', {
    status: SUCCEEDED,
    result: 'held for a decision',
    evaluation: { passed: false, score: 0.2, reasons: ['e2e: held'] },
  });
  await submitter.close();
  const open = async (blockStream: boolean) => {
    const context = await browser.newContext();
    const tab = await context.newPage();
    // Set before the approval: this tab never hears the status change.
    if (blockStream) {
      await tab.route('**/api/v1/runs/stream', (route) => route.abort());
    }
    await tab.goto('/');
    await tab
      .getByRole('table', { name: 'Runs' })
      .getByRole('row')
      .filter({ hasText: task })
      .getByRole('link')
      .click();
    await expect(tab.getByRole('form', { name: 'Approval' })).toBeVisible();
    return tab;
  };
  const first = await open(false);
  const second = await open(false);
  const blind = await open(true);

  await first.getByLabel('Reviewer').fill('first-reviewer');
  await first.getByRole('button', { name: 'Approve' }).click();

  await expect(first.getByText('Approved by first-reviewer')).toBeVisible();
  await expect(second.getByText('Approved by first-reviewer')).toBeVisible();
  await expect(second.getByRole('form', { name: 'Approval' })).toHaveCount(0);
  await blind.getByLabel('Reviewer').fill('blind-reviewer');
  await blind.getByRole('button', { name: 'Reject' }).click();
  await expect(blind.getByRole('alert')).toHaveText('Already decided');
  await expect(blind.getByText('Approved by first-reviewer')).toBeVisible();
});

test('heldRunAppearsInNeedsApprovalAndLeavesWhenDecided', async ({
  page,
  request,
}) => {
  const workerId = `e2e-${crypto.randomUUID().slice(0, 12)}`;
  await page.goto('/approvals');
  await expect(page.getByRole('status')).toHaveText('live');
  const header = page.getByRole('link', {
    name: /^Needs approval \(\d+\+?\)$/,
  });
  await expect(header).toBeVisible();
  const before = Number(
    /\((\d+)\+?\)/.exec((await header.textContent()) ?? '')?.[1],
  );
  const submitter = await page.context().newPage();
  const { task } = await submitTask(submitter);
  const run = await claimRunWithTask(request, task, workerId);

  await postWorker(request, workerId, run, 'completion', {
    status: SUCCEEDED,
    result: 'held for the queue',
    evaluation: { passed: false, score: 0.2, reasons: ['e2e: held'] },
  });

  const row = page
    .getByRole('table', { name: 'Awaiting approval' })
    .getByRole('row')
    .filter({ hasText: task });
  await expect(row).toBeVisible();
  await expect(header).toHaveText(`Needs approval (${before + 1})`);
  const decision = await request.post(
    `${CONTROL_PLANE_URL}/api/v1/runs/${run.id}/decision`,
    { data: { decision: 'approved', reviewer: 'e2e-reviewer' } },
  );
  expect(decision.ok(), `decision rejected: ${decision.status()}`).toBe(true);
  await expect(row).toHaveCount(0);
  await expect(header).toHaveText(`Needs approval (${before})`);
});
