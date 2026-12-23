import {
  expect,
  test,
  type APIRequestContext,
  type APIResponse,
  type Locator,
  type Page,
} from '@playwright/test';
import {
  CLIENT_KEY,
  CONTROL_PLANE_URL,
  E2E_WORKER_ID,
  E2E_WORKER_KEY,
} from './control-plane';

const WORKER_AUTH = { Authorization: `Bearer ${E2E_WORKER_KEY}` };

// Mirrors `claimed_run` in worker/tests/contract/conftest.py.
const MAX_CLAIMS_PER_RUN = 50;
const SUCCEEDED = 'succeeded';
const PASSING_EVALUATION = { passed: true, score: 1, reasons: ['e2e'] };
const HELD_EVALUATION = { passed: false, score: 0.2, reasons: ['e2e: held'] };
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
  run: ClaimedRun,
  path: 'events' | 'completion',
  body: Record<string, unknown>,
): Promise<void> {
  const response = await request.post(
    `${CONTROL_PLANE_URL}/api/v1/workers/${E2E_WORKER_ID}/runs/${run.id}/${path}`,
    { headers: WORKER_AUTH, data: { attempt: run.attempt, ...body } },
  );
  expect(response.ok(), `${path} rejected: ${response.status()}`).toBe(true);
}

async function postRun(
  request: APIRequestContext,
  task: string,
): Promise<void> {
  const response = await request.post(`${CONTROL_PLANE_URL}/api/v1/runs`, {
    headers: { Authorization: `Bearer ${CLIENT_KEY}` },
    data: { task },
  });
  expect(response.status(), `submit rejected: ${response.status()}`).toBe(201);
}

async function createHeldRun(
  request: APIRequestContext,
  task: string,
): Promise<ClaimedRun> {
  await postRun(request, task);
  const run = await claimRunWithTask(request, task);
  await postWorker(request, run, 'completion', {
    status: SUCCEEDED,
    result: 'held for the queue',
    evaluation: HELD_EVALUATION,
  });
  return run;
}

async function claimRunWithTask(
  request: APIRequestContext,
  task: string,
): Promise<ClaimedRun> {
  for (let claims = 0; claims < MAX_CLAIMS_PER_RUN; claims++) {
    const response = await request.post(
      `${CONTROL_PLANE_URL}/api/v1/workers/${E2E_WORKER_ID}/claims?waitSeconds=0`,
      { headers: WORKER_AUTH },
    );
    expect(response.status(), 'queue empty before the run was claimed').toBe(
      200,
    );
    const run = (await response.json()) as ClaimedRun;
    if (run.task === task) return run;
    // Left by other tests or earlier suite runs: finish it so it cannot block ours.
    await postWorker(request, run, 'completion', {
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
  const { task, row } = await submitTask(page);
  await expect(row.getByRole('cell', { name: 'queued' })).toBeVisible();

  const run = await claimRunWithTask(request, task);

  await expect(row.getByRole('cell', { name: 'running' })).toBeVisible();
  await row.getByRole('link').click();
  const items = page
    .getByRole('list', { name: 'Events' })
    .getByRole('listitem');
  // A claim appends no event, so the timeline starts empty.
  await expect(page.getByText('No events yet.')).toBeVisible();
  let seen = 0;
  for (const stage of STAGES) {
    await postWorker(request, run, 'events', {
      stage,
      message: `Started ${stage}`,
    });
    seen += 1;
    await expect(items).toHaveCount(seen);
    await expect(items.last()).toContainText(`Started ${stage}`);
  }
  await postWorker(request, run, 'completion', {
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
  const { task, row } = await submitTask(page);
  await expect(row.getByRole('cell', { name: 'queued' })).toBeVisible();
  const run = await claimRunWithTask(request, task);
  await postWorker(request, run, 'completion', {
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
  const submitter = await browser.newContext();
  const { task } = await submitTask(await submitter.newPage());
  const run = await claimRunWithTask(request, task);
  await postWorker(request, run, 'completion', {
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
  const run = await claimRunWithTask(request, task);

  await postWorker(request, run, 'completion', {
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
    {
      headers: { Authorization: `Bearer ${CLIENT_KEY}` },
      data: { decision: 'approved', reviewer: 'e2e-reviewer' },
    },
  );
  expect(decision.ok(), `decision rejected: ${decision.status()}`).toBe(true);
  await expect(row).toHaveCount(0);
  await expect(header).toHaveText(`Needs approval (${before})`);
});

test('runCreatedDuringAReconnectRefetchStaysListed', async ({
  page,
  request,
}) => {
  // The stream's `open` handler refetches the list while the table stays on screen, which
  // a filter change would not do. Every run here comes from another client, so only the
  // stream can deliver it: a submit response could put back a row a broken merge dropped.
  const runsRows = page.getByRole('table', { name: 'Runs' }).getByRole('row');
  const seed = `e2e-${crypto.randomUUID()}`;
  const marker = `e2e-${crypto.randomUUID()}`;
  const task = `e2e-${crypto.randomUUID()}`;
  await postRun(request, seed);
  let openStream: () => void = () => {};
  const streamGate = new Promise<void>((resolve) => (openStream = resolve));
  await page.route(
    '**/api/v1/runs/stream',
    async (route) => {
      await streamGate;
      await route.continue();
    },
    { times: 1 },
  );
  await page.goto('/');
  await expect(runsRows.filter({ hasText: seed })).toBeVisible();

  // The stream is held and the first list has answered: the marker can only reach the
  // page through the next snapshot.
  await postRun(request, marker);
  let release: () => void = () => {};
  const released = new Promise<void>((resolve) => (release = resolve));
  let snapshotRead: (response: APIResponse) => void = () => {};
  const snapshot = new Promise<APIResponse>(
    (resolve) => (snapshotRead = resolve),
  );
  await page.route(
    (url) =>
      url.pathname === '/api/v1/runs' &&
      !url.searchParams.has('status') &&
      !url.searchParams.has('cursor'),
    async (route) => {
      const response = await route.fetch();
      snapshotRead(response);
      await released;
      await route.fulfill({ response });
    },
    { times: 1 },
  );
  openStream();
  await expect(page.getByRole('status')).toHaveText('live');
  expect((await snapshot).status()).toBe(200);

  await postRun(request, task);
  await expect(runsRows.filter({ hasText: task })).toBeVisible();
  release();

  await expect(runsRows.filter({ hasText: marker })).toBeVisible();
  await expect(runsRows.filter({ hasText: task })).toHaveCount(1);
});

test('decidedRunStaysOutOfTheQueueAfterAReconnectRefetch', async ({
  page,
  request,
}) => {
  // The decision lands after the refetch's snapshot was read but before its response
  // arrives, so the snapshot still lists the run the stream already removed.
  const rowOf = (task: string) =>
    page
      .getByRole('table', { name: 'Awaiting approval' })
      .getByRole('row')
      .filter({ hasText: task });
  const heldTask = `e2e-${crypto.randomUUID()}`;
  const marker = `e2e-${crypto.randomUUID()}`;
  const held = await createHeldRun(request, heldTask);
  let openStream: () => void = () => {};
  const streamGate = new Promise<void>((resolve) => (openStream = resolve));
  await page.route(
    '**/api/v1/runs/stream',
    async (route) => {
      await streamGate;
      await route.continue();
    },
    { times: 1 },
  );
  await page.goto('/approvals');
  await expect(rowOf(heldTask)).toBeVisible();

  // The stream is held and the first queue has answered: the marker can only reach the
  // page through the next snapshot.
  await createHeldRun(request, marker);
  let release: () => void = () => {};
  const released = new Promise<void>((resolve) => (release = resolve));
  let snapshotRead: (response: APIResponse) => void = () => {};
  const snapshot = new Promise<APIResponse>(
    (resolve) => (snapshotRead = resolve),
  );
  await page.route(
    (url) =>
      url.pathname === '/api/v1/runs' &&
      url.searchParams.get('status') === 'awaiting_approval' &&
      !url.searchParams.has('cursor'),
    async (route) => {
      const response = await route.fetch();
      snapshotRead(response);
      await released;
      await route.fulfill({ response });
    },
    { times: 1 },
  );
  openStream();
  await expect(page.getByRole('status')).toHaveText('live');
  expect((await snapshot).status()).toBe(200);

  const decision = await request.post(
    `${CONTROL_PLANE_URL}/api/v1/runs/${held.id}/decision`,
    {
      headers: { Authorization: `Bearer ${CLIENT_KEY}` },
      data: { decision: 'approved', reviewer: 'e2e-reviewer' },
    },
  );
  expect(decision.ok(), `decision rejected: ${decision.status()}`).toBe(true);
  await expect(rowOf(heldTask)).toHaveCount(0);
  release();

  await expect(rowOf(marker)).toBeVisible();
  await expect(rowOf(heldTask)).toHaveCount(0);
});

test('runLeavingTheFilterDuringLoadMoreStaysOut', async ({ page, request }) => {
  // Mirrors DEFAULT_PAGE_SIZE in src/api/client.ts: one more run than a page holds, so the
  // oldest (B) is alone on page 2 and the second oldest (A) is on page 1.
  const RUNS = 21;
  const tasks = Array.from(
    { length: RUNS },
    () => `e2e-${crypto.randomUUID()}`,
  );
  const [taskB, taskA] = tasks as [string, string];
  const rowOf = (task: string) =>
    page
      .getByRole('table', { name: 'Runs' })
      .getByRole('row')
      .filter({ hasText: task });
  for (const task of tasks) await postRun(request, task);
  await page.goto('/');
  await expect(page.getByRole('status')).toHaveText('live');
  await page.getByLabel('Status').selectOption('queued');
  await expect(rowOf(taskA)).toBeVisible();
  await expect(rowOf(taskB)).toHaveCount(0);
  let release: () => void = () => {};
  const released = new Promise<void>((resolve) => (release = resolve));
  let pageRead: (response: APIResponse) => void = () => {};
  const stalePage = new Promise<APIResponse>((resolve) => (pageRead = resolve));
  await page.route(
    (url) =>
      url.pathname === '/api/v1/runs' &&
      url.searchParams.get('status') === 'queued' &&
      url.searchParams.has('cursor'),
    async (route) => {
      // Fetched before the claims, so the held page still lists B as queued.
      const response = await route.fetch();
      pageRead(response);
      await released;
      await route.fulfill({ response });
    },
    { times: 1 },
  );

  await page.getByRole('button', { name: 'Load more' }).click();
  expect((await stalePage).status()).toBe(200);
  await claimRunWithTask(request, taskB);
  await claimRunWithTask(request, taskA);
  // The stream is ordered, so B's event was delivered before A's row leaves.
  await expect(rowOf(taskA)).toHaveCount(0);
  release();

  await expect(page.getByRole('button', { name: 'Load more' })).toHaveCount(0);
  await expect(rowOf(taskB)).toHaveCount(0);
});

test('proxyKeyOverridesABrowserSentAuthorizationHeader', async ({ page }) => {
  // The proxy replaces any browser-sent Authorization with its own key, so a wrong one
  // cannot make the dashboard's requests fail.
  const response = await page.request.get('/api/v1/runs', {
    headers: { Authorization: 'Bearer ar_wrong' },
  });
  expect(response.status()).toBe(200);
});

test('listShowsTheMissingKeyTextOnARealRefusal', async ({ page }) => {
  // Fetching the control plane directly skips the proxy that adds the key, so the
  // refusal is the real 401 rather than a canned one.
  await page.route(
    (url) => url.pathname === '/api/v1/runs',
    async (route) => {
      const url = new URL(route.request().url());
      const response = await route.fetch({
        url: CONTROL_PLANE_URL + url.pathname + url.search,
      });
      await route.fulfill({ response });
    },
  );
  await page.goto('/');
  await expect(
    page.getByText(
      'The dashboard server has no valid API key (AGENT_RUNNER_CLIENT_KEY)',
    ),
  ).toBeVisible();
});

test('navReachesRunsAndApprovalsByKeyboard', async ({ page }) => {
  await page.goto('/');
  const nav = page.getByRole('navigation', { name: 'Main' });
  const approvals = nav.getByRole('link', { name: /^Needs approval/ });
  const runs = nav.getByRole('link', { name: 'Runs' });

  // Brand link, then Overview, Runs, then Approvals.
  for (let tabs = 0; tabs < 4; tabs++) await page.keyboard.press('Tab');
  await expect(approvals).toBeFocused();
  await page.keyboard.press('Enter');
  await expect(page).toHaveURL(/\/approvals$/);
  await expect(approvals).toHaveAttribute('aria-current', 'page');

  await page.keyboard.press('Shift+Tab');
  await expect(runs).toBeFocused();
  await page.keyboard.press('Enter');
  await expect(page).toHaveURL(/\/$/);
  await expect(runs).toHaveAttribute('aria-current', 'page');
});

test('resultWithCodeBlockShowsCopyButton', async ({ page, request }) => {
  const task = `e2e-${crypto.randomUUID()}`;
  await postRun(request, task);
  const run = await claimRunWithTask(request, task);
  const markup =
    '<img src=x onerror=alert(1)> ![x](https://example.invalid/x.png)';
  await postWorker(request, run, 'completion', {
    status: SUCCEEDED,
    result: `${markup}\n\`\`\`python\nprint('hi')\n\`\`\`\n`,
    evaluation: PASSING_EVALUATION,
  });

  await page.goto(`/runs/${run.id}`);

  const result = page.getByRole('group', { name: 'Result' });
  await expect(result.getByText(markup)).toBeVisible();
  const block = result.getByRole('figure', { name: 'python' });
  await expect(block.locator('pre')).toHaveText("print('hi')");
  await expect(block.getByRole('button', { name: 'Copy' })).toBeVisible();
  await expect(page.locator('img')).toHaveCount(0);
});
