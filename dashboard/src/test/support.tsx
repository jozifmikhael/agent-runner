import { render } from '@testing-library/react';
import type { ReactNode } from 'react';
import { MemoryRouter } from 'react-router';
import { vi } from 'vitest';
import { App } from '../App';
import { createClient } from '../api/client';
import type { Run, RunEvent, RunStats, StatsBucket } from '../api/types';
import { RunsProvider, type StreamSource } from '../state/RunsProvider';

export const READY_STATE_OPEN = 1;
export const READY_STATE_CLOSED = 2;

export class FakeStream implements StreamSource {
  readyState = READY_STATE_OPEN;
  closed = false;
  private listeners = new Map<string, ((event: Event) => void)[]>();

  addEventListener(type: string, listener: (event: Event) => void): void {
    this.listeners.set(type, [...(this.listeners.get(type) ?? []), listener]);
  }

  close(): void {
    this.closed = true;
  }

  emit(type: string, data?: unknown): void {
    const event = new MessageEvent(type, {
      data: typeof data === 'string' ? data : JSON.stringify(data),
    });
    this.listeners.get(type)?.forEach((listener) => listener(event));
  }

  open(): void {
    this.readyState = READY_STATE_OPEN;
    this.emit('open');
  }

  fail(readyState: number): void {
    this.readyState = readyState;
    this.emit('error');
  }
}

export function makeRun(overrides: Partial<Run> = {}): Run {
  return {
    id: '00000000-0000-4000-8000-000000000001',
    task: 'write a haiku',
    status: 'queued',
    attempt: 0,
    priority: 'normal',
    tags: [],
    createdAt: '2026-01-01T00:00:00Z',
    updatedAt: '2026-01-01T00:00:00Z',
    ...overrides,
  };
}

export function makeEvent(overrides: Partial<RunEvent> = {}): RunEvent {
  return {
    id: 1,
    runId: '00000000-0000-4000-8000-000000000001',
    kind: 'stage_started',
    stage: 'plan',
    createdAt: '2026-01-01T00:00:01Z',
    ...overrides,
  };
}

const HOUR_MS = 3_600_000;
const FIRST_HOUR = Date.parse('2026-01-01T00:00:00Z');

/** Stats for a window of `hours` with nothing in it. */
export function makeStats(
  overrides: Partial<RunStats> = {},
  hours = 24,
): RunStats {
  const none = {
    submitted: 0,
    succeeded: 0,
    failed: 0,
    cancelled: 0,
    held: 0,
  };
  const buckets: StatsBucket[] = Array.from({ length: hours }, (_, index) => ({
    hourStart: new Date(FIRST_HOUR + index * HOUR_MS).toISOString(),
    ...none,
  }));
  return {
    generatedAt: '2026-01-02T00:00:00Z',
    hours,
    queue: { queued: 0, running: 0, awaitingApproval: 0 },
    buckets,
    totals: none,
    stages: [],
    tokens: {
      inputTokens: 0,
      outputTokens: 0,
      cacheReadInputTokens: 0,
      cacheCreationInputTokens: 0,
      runsWithUsage: 0,
      avgTokensPerRun: 0,
    },
    ...overrides,
  };
}

export function json(
  body: unknown,
  status = 200,
  headers: Record<string, string> = {},
): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json', ...headers },
  });
}

export function problem(
  type: string,
  status: number,
  extra: Record<string, unknown> = {},
  headers: Record<string, string> = {},
): Response {
  return json({ type, title: type, status, ...extra }, status, headers);
}

export function page(items: Run[], nextCursor: string | null = null) {
  return { items, nextCursor };
}

/** Renders the whole app against a fetch double and a fake stream. */
export function renderApp(
  fetchMock: ReturnType<typeof vi.fn<typeof fetch>>,
  route = '/',
  onCreateStream: () => void = () => {},
  extra: ReactNode = null,
) {
  const streams: FakeStream[] = [];
  const createStream = () => {
    onCreateStream();
    const stream = new FakeStream();
    streams.push(stream);
    return stream;
  };
  const view = render(
    <MemoryRouter initialEntries={[route]}>
      <RunsProvider
        client={createClient(fetchMock)}
        createStream={createStream}
      >
        <App />
        {extra}
      </RunsProvider>
    </MemoryRouter>,
  );
  return { ...view, streams };
}
