import { memo, useEffect, useMemo, useState } from 'react';
import { describeError } from '../api/errors';
import type { RunEvent } from '../api/types';
import { diffLines } from '../diff';
import {
  STAGES,
  attemptLabel,
  groupStages,
  type Attempt,
  type Stage,
  type StageResult,
} from '../stages';
import { useRuns } from '../state/RunsProvider';
import { UUID_PATTERN } from '../uuid';
import { ResultView } from './ResultView';
import { Card } from './ui/Card';
import { Notice } from './ui/Notice';
import styles from './StageViewer.module.css';

const NOTHING = 'none';
const RETRIED = 'retried';
const STAGE_TITLES: Record<Stage, string> = {
  plan: 'Plan',
  implement: 'Implement',
  verify: 'Verify',
};

const keyOf = (attempt: Attempt) => String(attempt.number);

export function StageViewer({
  events,
  retryOf,
}: {
  events: readonly RunEvent[];
  retryOf: string | undefined;
}) {
  const { client } = useRuns();
  const attempts = useMemo(() => groupStages(events), [events]);
  const [picked, setPicked] = useState<string | null>(null);
  const [compare, setCompare] = useState(NOTHING);
  // The latest attempt of the retried run, once fetched.
  const [retried, setRetried] = useState<Attempt | null>(null);
  const [retriedError, setRetriedError] = useState<string | null>(null);
  const sourceId =
    typeof retryOf === 'string' && UUID_PATTERN.test(retryOf) ? retryOf : null;
  const wanted = compare === RETRIED && retried === null ? sourceId : null;

  useEffect(() => {
    if (wanted === null) return;
    // Cleared when the selection moves on, so a late response is dropped.
    let current = true;
    client.getRun(wanted).then(
      (detail) => {
        if (!current) return;
        const latest = groupStages(detail.events).at(-1);
        setRetried(latest ?? { number: null, stages: {} });
      },
      (error: unknown) => {
        if (!current) return;
        setRetriedError(describeError(error));
        setCompare(NOTHING);
      },
    );
    return () => {
      current = false;
    };
  }, [client, wanted]);

  const latest = attempts.at(-1);
  if (!latest) return null;
  const selected =
    attempts.find((attempt) => keyOf(attempt) === picked) ?? latest;
  const others = attempts.filter((attempt) => attempt !== selected);
  const offersRetried = sourceId !== null && retriedError === null;
  const other =
    compare === RETRIED
      ? retried
      : others.find((attempt) => keyOf(attempt) === compare);

  return (
    <Card>
      <h2>Stages</h2>
      <div className={styles.controls}>
        <label>
          Attempt{' '}
          <select
            value={keyOf(selected)}
            onChange={(event) => setPicked(event.target.value)}
          >
            {attempts.map((attempt) => (
              <option key={keyOf(attempt)} value={keyOf(attempt)}>
                {attemptLabel(attempt)}
              </option>
            ))}
          </select>
        </label>
        {(others.length > 0 || offersRetried) && (
          <label>
            Compare with{' '}
            <select
              value={compare === RETRIED || other ? compare : NOTHING}
              onChange={(event) => setCompare(event.target.value)}
            >
              <option value={NOTHING}>Nothing</option>
              {others.map((attempt) => (
                <option key={keyOf(attempt)} value={keyOf(attempt)}>
                  {attemptLabel(attempt)}
                </option>
              ))}
              {offersRetried && <option value={RETRIED}>Retried run</option>}
            </select>
          </label>
        )}
      </div>
      {retriedError !== null && (
        <Notice tone="error">
          <p>Could not load the retried run: {retriedError}</p>
        </Notice>
      )}
      {other === null && <p>Loading the retried run…</p>}
      <div className={styles.columns}>
        {STAGES.map((stage) => (
          <StageColumn
            key={stage}
            title={STAGE_TITLES[stage]}
            result={selected.stages[stage]}
            against={other ? (other.stages[stage] ?? null) : undefined}
          />
        ))}
      </div>
    </Card>
  );
}

/** `against` is undefined when not comparing, null when the other side lacks the stage. */
function StageColumn({
  title,
  result,
  against,
}: {
  title: string;
  result: StageResult | undefined;
  against: StageResult | null | undefined;
}) {
  return (
    <section aria-label={title} className={styles.column}>
      <h3>{title}</h3>
      {!result && <p>Not completed.</p>}
      {result && (
        <>
          <UsageList usage={result.usage} />
          {against === undefined ? (
            <Output output={result.output} />
          ) : (
            <Comparison
              before={against ? against.output : null}
              after={result.output}
            />
          )}
        </>
      )}
    </section>
  );
}

function UsageList({ usage }: { usage: StageResult['usage'] }) {
  if (!usage) return <p className={styles.muted}>No usage recorded.</p>;
  return (
    <dl className={styles.usage}>
      <dt>Model</dt>
      <dd>{usage.model}</dd>
      <dt>Input tokens</dt>
      <dd>{usage.inputTokens}</dd>
      <dt>Output tokens</dt>
      <dd>{usage.outputTokens}</dd>
      <dt>Cache read tokens</dt>
      <dd>{usage.cacheReadInputTokens}</dd>
      <dt>Cache write tokens</dt>
      <dd>{usage.cacheCreationInputTokens}</dd>
    </dl>
  );
}

function Output({ output }: { output: StageResult['output'] }) {
  if (output === undefined) return <p>Loading output…</p>;
  if (output === null) return <p>No output recorded.</p>;
  return <ResultView text={output} />;
}

function Comparison({
  before,
  after,
}: {
  before: StageResult['output'];
  after: StageResult['output'];
}) {
  if (typeof before === 'string' && typeof after === 'string') {
    return <Diff before={before} after={after} />;
  }
  if (before === undefined || after === undefined) {
    return <Output output={undefined} />;
  }
  return (
    <>
      <p>Nothing to compare for this stage.</p>
      <Output output={after} />
    </>
  );
}

// Memoized: every stream event renders the page, and a diff can have thousands of lines.
const Diff = memo(function Diff({
  before,
  after,
}: {
  before: string;
  after: string;
}) {
  const lines = useMemo(() => diffLines(before, after), [before, after]);
  if (lines === null) {
    return (
      <>
        <p>Too large to compare here</p>
        <div role="group" aria-label="Compared with">
          <h4>Compared with</h4>
          <ResultView text={before} />
        </div>
        <div role="group" aria-label="Selected">
          <h4>Selected</h4>
          <ResultView text={after} />
        </div>
      </>
    );
  }
  return (
    <div role="group" aria-label="Changes" className={styles.diff}>
      {lines.map((line, index) => {
        const Line =
          line.kind === 'added'
            ? 'ins'
            : line.kind === 'removed'
              ? 'del'
              : 'span';
        return (
          <Line key={index} className={styles[line.kind]}>
            {line.text}
          </Line>
        );
      })}
    </div>
  );
});
