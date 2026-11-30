import { CONTROL_PLANE_URL } from './control-plane';

// An unknown run id answers 404 only once the app and its database are up. Never skips:
// a suite that cannot reach the control plane must fail, not pass by doing nothing.
export default async function globalSetup(): Promise<void> {
  const url = `${CONTROL_PLANE_URL}/api/v1/runs/${crypto.randomUUID()}`;
  let outcome: string;
  try {
    const { status } = await fetch(url);
    if (status === 404) return;
    outcome = `got ${status}`;
  } catch (error) {
    outcome = String(error instanceof Error ? (error.cause ?? error) : error);
  }
  throw new Error(
    `control plane not reachable at ${CONTROL_PLANE_URL} (${outcome})`,
  );
}
