import {
  expect,
  test,
  type APIRequestContext,
  type Page,
} from '@playwright/test';
import {
  PASSING_EVALUATION,
  SUCCEEDED,
  claimRunWithTask,
  postRun,
  postWorker,
} from './support';

// STATS_REFRESH_MS in src/pages/OverviewPage.tsx, plus time for the answer to render.
const ONE_REFRESH_MS = 10_000 + 5_000;

async function submitAndFinishRun(request: APIRequestContext): Promise<void> {
  const task = `e2e-${crypto.randomUUID()}`;
  await postRun(request, task);
  const run = await claimRunWithTask(request, task);
  await postWorker(request, run, 'completion', {
    status: SUCCEEDED,
    evaluation: PASSING_EVALUATION,
  });
  console.log(`run ${run.id} submitted and completed`);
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
