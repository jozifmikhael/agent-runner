import { expect, test, type APIRequestContext } from '@playwright/test';
import { CLIENT_KEY, CONTROL_PLANE_URL } from './control-plane';

const TAG = 'e2e-x';

async function postRun(
  request: APIRequestContext,
  task: string,
  tags: string[],
): Promise<void> {
  const response = await request.post(`${CONTROL_PLANE_URL}/api/v1/runs`, {
    headers: { Authorization: `Bearer ${CLIENT_KEY}` },
    data: { task, tags },
  });
  expect(response.status(), `submit rejected: ${response.status()}`).toBe(201);
}

test('taggedHighPriorityRunIsFoundByTagAndSearch', async ({
  page,
  request,
}) => {
  const marker = crypto.randomUUID();
  const task = `e2e-wanted-${marker}`;
  // Each differs from the wanted run in one way: no tag, or no match for the search.
  const untagged = `e2e-untagged-${marker}`;
  const unmatched = `e2e-other-${crypto.randomUUID()}`;
  await postRun(request, untagged, []);
  await postRun(request, unmatched, [TAG]);
  const rows = page.getByRole('table', { name: 'Runs' }).getByRole('row');
  const rowOf = (text: string) => rows.filter({ hasText: text });

  await page.goto('/');
  await expect(page.getByRole('status')).toHaveText('live');
  await page.getByLabel('Task').fill(task);
  await page.getByLabel('Priority').selectOption('high');
  await page.getByLabel('Tags').fill(TAG.toUpperCase());
  await page.getByRole('button', { name: 'Submit' }).click();
  await expect(rowOf(task)).toBeVisible();
  await expect(rowOf(untagged)).toBeVisible();
  await expect(rowOf(unmatched)).toBeVisible();

  const listed = (matches: (params: URLSearchParams) => boolean) =>
    page.waitForResponse((response) => {
      const url = new URL(response.url());
      return url.pathname === '/api/v1/runs' && matches(url.searchParams);
    });
  const byTag = listed((params) => !params.has('q') && params.has('limit'));
  await rowOf(task).getByRole('button', { name: TAG }).click();
  const tagResponse = await byTag;
  console.log(tagResponse.url(), await tagResponse.text());

  await expect(page.getByLabel('Tag', { exact: true })).toHaveValue(TAG);
  await expect(rowOf(unmatched)).toBeVisible();
  await expect(rowOf(untagged)).toHaveCount(0);

  const bySearch = listed((params) => params.has('q'));
  // Uppercase, so only a case-insensitive match finds it.
  await page.getByLabel('Search').fill(`WANTED-${marker}`);
  const searchResponse = await bySearch;
  console.log(searchResponse.url(), await searchResponse.text());

  await expect(rowOf(unmatched)).toHaveCount(0);
  await expect(rowOf(task).getByRole('cell').nth(2)).toHaveText('high');
  await expect(rowOf(task).getByRole('cell').nth(3)).toHaveText(TAG);
  await expect(page).toHaveURL(`/?tag=${TAG}&q=WANTED-${marker}`);
});
