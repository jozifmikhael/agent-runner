// The control plane the dev and preview proxies forward /api to, and the one the e2e
// suite checks before it starts. CONTROL_PLANE_URL overrides it for both, so they cannot differ.
// CLIENT_KEY is the key those proxies add to every /api request, and the e2e suite sends it on
// its direct calls. It is read here, node-side only: nothing reachable from src/main.tsx may
// import it, because the bundle would then carry it to every visitor.
// Module-scoped, so src/ (which imports vite.config.ts in a test) gets no global `process`.
declare const process: { env: Record<string, string | undefined> };

export const CONTROL_PLANE_URL =
  process.env.CONTROL_PLANE_URL ?? 'http://127.0.0.1:8080';

// Printable ASCII without space: anything else (CR/LF above all) could split the header.
const HEADER_VALUE_PATTERN = /^[\x21-\x7e]+$/;

function readClientKey(): string | undefined {
  const key = process.env.AGENT_RUNNER_CLIENT_KEY;
  if (key === undefined || key === '') return undefined;
  if (!HEADER_VALUE_PATTERN.test(key)) {
    // Never include the value: it is a credential.
    throw new Error('AGENT_RUNNER_CLIENT_KEY is not a valid header value');
  }
  return key;
}

export const CLIENT_KEY = readClientKey();
