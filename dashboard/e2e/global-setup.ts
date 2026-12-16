import { CLIENT_KEY, CONTROL_PLANE_URL, E2E_WORKER_KEY } from './control-plane';

// An unknown run id answers 404 only once the app and its database are up. Never skips:
// a suite that cannot reach the control plane must fail, not pass by doing nothing.
export default async function globalSetup(): Promise<void> {
  if (!CLIENT_KEY || !E2E_WORKER_KEY) {
    throw new Error(
      'AGENT_RUNNER_CLIENT_KEY and AGENT_RUNNER_E2E_WORKER_KEY must be set for the e2e suite',
    );
  }
  const url = `${CONTROL_PLANE_URL}/api/v1/runs/${crypto.randomUUID()}`;
  let outcome: string;
  try {
    const { status } = await fetch(url, {
      headers: { Authorization: `Bearer ${CLIENT_KEY}` },
    });
    if (status === 404) return;
    if (status === 401 || status === 403) {
      throw new KeyRefusedError(status);
    }
    outcome = `got ${status}`;
  } catch (error) {
    if (error instanceof KeyRefusedError) throw error;
    outcome = String(error instanceof Error ? (error.cause ?? error) : error);
  }
  throw new Error(
    `control plane not reachable at ${CONTROL_PLANE_URL} (${outcome})`,
  );
}

class KeyRefusedError extends Error {
  constructor(status: number) {
    super(
      `control plane at ${CONTROL_PLANE_URL} refused AGENT_RUNNER_CLIENT_KEY (HTTP ${status})`,
    );
  }
}
