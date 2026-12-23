import { expect, type APIRequestContext } from '@playwright/test';
import {
  CLIENT_KEY,
  CONTROL_PLANE_URL,
  E2E_WORKER_ID,
  E2E_WORKER_KEY,
} from './control-plane';

export const CLIENT_AUTH = { Authorization: `Bearer ${CLIENT_KEY}` };
const WORKER_AUTH = { Authorization: `Bearer ${E2E_WORKER_KEY}` };
const WORKER_URL = `${CONTROL_PLANE_URL}/api/v1/workers/${E2E_WORKER_ID}`;

// Mirrors `claimed_run` in worker/tests/contract/conftest.py.
const MAX_CLAIMS_PER_RUN = 50;
export const SUCCEEDED = 'succeeded';
export const PASSING_EVALUATION = { passed: true, score: 1, reasons: ['e2e'] };

export interface ClaimedRun {
  id: string;
  task: string;
  attempt: number;
}

export async function postRun(
  request: APIRequestContext,
  task: string,
): Promise<void> {
  const response = await request.post(`${CONTROL_PLANE_URL}/api/v1/runs`, {
    headers: CLIENT_AUTH,
    data: { task },
  });
  expect(response.status(), `submit rejected: ${response.status()}`).toBe(201);
}

export async function postWorker(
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

export async function claimRunWithTask(
  request: APIRequestContext,
  task: string,
): Promise<ClaimedRun> {
  for (let claims = 0; claims < MAX_CLAIMS_PER_RUN; claims++) {
    const response = await request.post(`${WORKER_URL}/claims?waitSeconds=0`, {
      headers: WORKER_AUTH,
    });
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
