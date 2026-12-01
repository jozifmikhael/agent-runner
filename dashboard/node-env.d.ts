// The one Node global playwright.config.ts reads; @types/node is not a dependency of the dashboard,
// only tsconfig.node.json includes this, never src/.
declare const process: { env: Record<string, string | undefined> };
