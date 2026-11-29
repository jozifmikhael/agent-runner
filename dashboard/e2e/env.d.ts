// The one Node global the e2e files read; @types/node is not a dependency of the dashboard.
declare const process: { env: Record<string, string | undefined> };
