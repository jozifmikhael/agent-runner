import type { RunEvent } from './api/types';

export const STAGES = ['plan', 'implement', 'verify'] as const;
export type Stage = (typeof STAGES)[number];

export interface Usage {
  model: string;
  inputTokens: number;
  outputTokens: number;
  cacheReadInputTokens: number;
  cacheCreationInputTokens: number;
}

export interface StageResult {
  /** Undefined until a detail response brings it (stream events carry none); null when there is none. */
  output: string | null | undefined;
  usage: Usage | null;
}

export interface Attempt {
  /** Null for events written before attempts were recorded. */
  number: number | null;
  stages: Partial<Record<Stage, StageResult>>;
}

export function attemptLabel({ number }: Attempt): string {
  return number === null ? 'earlier' : `Attempt ${number}`;
}

function isStage(value: unknown): value is Stage {
  return (STAGES as readonly unknown[]).includes(value);
}

function toAttemptNumber(value: unknown): number | null {
  return typeof value === 'number' && Number.isInteger(value) && value > 0
    ? value
    : null;
}

function isCount(value: unknown): value is number {
  return typeof value === 'number';
}

function toUsage(usage: RunEvent['usage']): Usage | null {
  if (!usage) return null;
  const {
    model,
    inputTokens,
    outputTokens,
    cacheReadInputTokens,
    cacheCreationInputTokens,
  } = usage;
  if (
    typeof model !== 'string' ||
    !isCount(inputTokens) ||
    !isCount(outputTokens) ||
    !isCount(cacheReadInputTokens) ||
    !isCount(cacheCreationInputTokens)
  ) {
    return null;
  }
  return {
    model,
    inputTokens,
    outputTokens,
    cacheReadInputTokens,
    cacheCreationInputTokens,
  };
}

/** Completed stages by attempt, "earlier" first and the latest attempt last. */
export function groupStages(events: readonly RunEvent[]): Attempt[] {
  const byNumber = new Map<number | null, Attempt>();
  for (const event of events) {
    if (event.kind !== 'stage_completed' || !isStage(event.stage)) continue;
    const number = toAttemptNumber(event.attempt);
    const attempt = byNumber.get(number) ?? { number, stages: {} };
    byNumber.set(number, attempt);
    // Events come in id order, so a repeated stage keeps its newest report.
    attempt.stages[event.stage] = {
      output: event.output,
      usage: toUsage(event.usage),
    };
  }
  return [...byNumber.values()].sort(
    (a, b) => (a.number ?? 0) - (b.number ?? 0),
  );
}
