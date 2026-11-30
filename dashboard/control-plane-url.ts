// The control plane the dev and preview proxies forward /api to, and the one the e2e
// suite checks before it starts. CONTROL_PLANE_URL overrides it for both, so they cannot differ.
// Module-scoped, so src/ (which imports vite.config.ts in a test) gets no global `process`.
declare const process: { env: Record<string, string | undefined> };

export const CONTROL_PLANE_URL =
  process.env.CONTROL_PLANE_URL ?? 'http://127.0.0.1:8080';
