import {
  expect,
  test,
  type APIRequestContext,
  type Page,
} from '@playwright/test';
import {
  CLIENT_KEY,
  CONTROL_PLANE_URL,
  E2E_WORKER_ID,
  E2E_WORKER_KEY,
} from './control-plane';

const WORKER_URL = `${CONTROL_PLANE_URL}/api/v1/workers/${E2E_WORKER_ID}`;
const WORKER_AUTH = { Authorization: `Bearer ${E2E_WORKER_KEY}` };
const MAX_CLAIMS_PER_RUN = 50;
// STATS_REFRESH_MS in src/pages/OverviewPage.tsx, plus time for the answer to render.
const ONE_REFRESH_MS = 10_000 + 5_000;
const COMPLETION = {
  status: 'succeeded',
  evaluation: { passed: true, score: 1, reasons: ['e2e'] },
};

async function submitAndFinishRun(request: APIRequestContext): Promise<void> {
  const task = `e2e-${crypto.randomUUID()}`;
  const url = `${CONTROL_PLANE_URL}/api/v1/runs`;
  const submitted = await request.post(url, {
    headers: { Authorization: `Bearer ${CLIENT_KEY}` },
    data: { task },
  });
  console.log(`POST ${url} -> ${submitted.status()}`);
  expect(submitted.status()).toBe(201);
  for (let claims = 0; claims < MAX_CLAIMS_PER_RUN; claims++) {
    const claim = await request.post(`${WORKER_URL}/claims?waitSeconds=0`, {
      headers: WORKER_AUTH,
    });
    expect(claim.status(), 'queue empty before the run was claimed').toBe(200);
    const run = (await claim.json()) as {
      id: string;
      task: string;
      attempt: number;
    };
    // Runs left by others are finished too, so they cannot block this one.
    const completion = `${WORKER_URL}/runs/${run.id}/completion`;
    const completed = await request.post(completion, {
      headers: WORKER_AUTH,
      data: { attempt: run.attempt, ...COMPLETION },
    });
    expect(completed.ok(), `completion: ${completed.status()}`).toBe(true);
    if (run.task !== task) continue;
    console.log(`POST ${completion} -> ${completed.status()}`);
    return;
  }
  throw new Error(`run not claimed within ${MAX_CLAIMS_PER_RUN} claims`);
}

/** The window's total of one column of the chart's data table. */
async function windowTotal(page: Page, column: string): Promise<number> {
  return page
    .getByRole('table', { name: 'Runs per hour' })
    .evaluate((table: HTMLTableElement, name) => {
      const [head, ...rows] = [...table.rows];
      const index = [...head!.cells].findIndex(
        (cell) => cell.textContent === name,
      );
      return rows.reduce(
        (sum, row) => sum + Number(row.cells[index]!.textContent),
        0,
      );
    }, column);
}

test('overviewCountsASubmittedAndFinishedRun', async ({ page, request }) => {
  const answers: string[] = [];
  page.on('response', async (response) => {
    if (!response.url().includes('/api/v1/runs/stats')) return;
    const line = `GET ${response.url()} -> ${response.status()} ${await response.text()}`;
    answers.push(line);
  });
  // An earlier run keeps the window from being empty, so the chart is there to read.
  await submitAndFinishRun(request);
  await page.goto('/overview');
  await expect(
    page.getByRole('table', { name: 'Runs per hour' }),
  ).toBeAttached();
  const submitted = await windowTotal(page, 'Submitted');
  const succeeded = await windowTotal(page, 'Succeeded');
  console.log(`before: submitted ${submitted}, succeeded ${succeeded}`);
  console.log(answers.at(-1));

  await submitAndFinishRun(request);

  const options = { timeout: ONE_REFRESH_MS };
  await expect
    .poll(() => windowTotal(page, 'Submitted'), options)
    .toBeGreaterThanOrEqual(submitted + 1);
  await expect
    .poll(() => windowTotal(page, 'Succeeded'), options)
    .toBeGreaterThanOrEqual(succeeded + 1);
  console.log(
    `after: submitted ${await windowTotal(page, 'Submitted')}, succeeded ${await windowTotal(page, 'Succeeded')}`,
  );
  console.log(answers.at(-1));
});
