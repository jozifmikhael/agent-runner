import type { components } from './schema';

type Schemas = components['schemas'];

// The generated schema marks every response field optional; these are the ones the
// server always sends, which the client verifies before trusting them.
export type Run = Schemas['RunResponse'] &
  Required<
    Pick<
      Schemas['RunResponse'],
      | 'id'
      | 'task'
      | 'status'
      | 'priority'
      | 'tags'
      | 'attempt'
      | 'createdAt'
      | 'updatedAt'
    >
  >;

export type RunEvent = Schemas['RunEventResponse'] &
  Required<
    Pick<Schemas['RunEventResponse'], 'id' | 'runId' | 'kind' | 'createdAt'>
  >;

export type RunStatus = Run['status'];
export type RunPriority = Run['priority'];
export type RunRequest = Schemas['RunRequest'];

export const AWAITING_APPROVAL: RunStatus = 'awaiting_approval';
export type ProblemType = NonNullable<Schemas['ProblemResponse']['type']>;
export type FieldViolation = Schemas['FieldViolation'];

// The client verifies every item and normalizes an absent cursor to null.
export type RunPage = Omit<
  Schemas['RunPageResponse'],
  'items' | 'nextCursor'
> & {
  items: Run[];
  nextCursor: string | null;
};

export type DecisionValue = Schemas['RunDecisionRequest']['decision'];

export type Evaluation = Schemas['EvaluationResponse'] &
  Required<Pick<Schemas['EvaluationResponse'], 'passed' | 'score' | 'reasons'>>;

export interface Decision {
  decision: DecisionValue;
  reviewer: string;
  decidedAt: string;
  comment: string | null;
}

export type StatsQueue = Required<Schemas['StatsQueueResponse']>;
export type StatsBucket = Required<Schemas['StatsBucketResponse']>;
export type StatsTotals = Required<Schemas['StatsTotalsResponse']>;
export type StatsTokens = Required<Schemas['StatsTokensResponse']>;
export type StageTiming = Required<Schemas['StageTimingResponse']>;
export type RunStats = Omit<
  Required<Schemas['RunStatsResponse']>,
  'queue' | 'buckets' | 'totals' | 'stages' | 'tokens'
> & {
  queue: StatsQueue;
  buckets: StatsBucket[];
  totals: StatsTotals;
  stages: StageTiming[];
  tokens: StatsTokens;
};

export interface RunDetail {
  run: Run;
  events: RunEvent[];
  result: string | null;
  evaluation: Evaluation | null;
  decision: Decision | null;
}
