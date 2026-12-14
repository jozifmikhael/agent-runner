import { CLIENT_KEY, CONTROL_PLANE_URL } from '../control-plane-url';

export { CLIENT_KEY, CONTROL_PLANE_URL };

// Declared here, not in control-plane-url.ts: only the e2e suite acts as a worker.
declare const process: { env: Record<string, string | undefined> };

export const E2E_WORKER_KEY = process.env.AGENT_RUNNER_E2E_WORKER_KEY;
// A fixed id: the control plane binds each worker key to one id.
export const E2E_WORKER_ID = process.env.E2E_WORKER_ID || 'e2e-worker';
