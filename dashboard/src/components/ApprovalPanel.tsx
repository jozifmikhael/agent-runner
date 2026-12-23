import { useEffect, useRef, useState } from 'react';
import {
  ApiError,
  RUN_NOT_AWAITING_APPROVAL,
  RUN_NOT_FOUND,
  UnexpectedResponseError,
  VALIDATION_FAILED,
  describeError,
} from '../api/errors';
import type { DecisionValue } from '../api/types';
import { useRuns } from '../state/RunsProvider';
import { Button } from './ui/Button';
import styles from './SubmitForm.module.css';

export const DECISION_TIMEOUT_MS = 10_000;
// Mirrors TextLimits.MAX_COMMENT_LENGTH in the control plane.
export const DECISION_COMMENT_MAX_LENGTH = 1000;
// Mirrors the reviewer rule on RunDecisionRequest (`@Reviewer`) in the control plane.
const REVIEWER_PATTERN = /^[A-Za-z0-9-]{1,64}$/;
export const REVIEWER_STORAGE_KEY = 'agent-runner.reviewer';
const REVIEWER_FIELD = 'reviewer';
const COMMENT_FIELD = 'comment';

export const ALREADY_DECIDED = 'Already decided';
export const RUN_MISSING = 'Run not found';
export const UNREACHABLE =
  'Could not reach the control plane (or the request timed out)';

interface FieldMessages {
  reviewer: string[];
  comment: string[];
}

interface Failure {
  notice: string | null;
  reload: boolean;
  fields: FieldMessages;
}

const NO_FIELD_MESSAGES: FieldMessages = { reviewer: [], comment: [] };

function readRememberedReviewer(): string {
  try {
    const stored = localStorage.getItem(REVIEWER_STORAGE_KEY);
    return stored !== null && REVIEWER_PATTERN.test(stored) ? stored : '';
  } catch {
    return '';
  }
}

function rememberReviewer(reviewer: string): void {
  try {
    localStorage.setItem(REVIEWER_STORAGE_KEY, reviewer);
  } catch {
    // Storage disabled or full: the reviewer is simply not remembered.
  }
}

function toValidationFailure(error: ApiError): Failure {
  const fields: FieldMessages = { reviewer: [], comment: [] };
  const other: string[] = [];
  for (const { field, message } of error.violations) {
    if (!message) continue;
    if (field === REVIEWER_FIELD) fields.reviewer.push(message);
    else if (field === COMMENT_FIELD) fields.comment.push(message);
    else other.push(field ? `${field}: ${message}` : message);
  }
  const hasFieldMessages = fields.reviewer.length + fields.comment.length > 0;
  // A body with no readable violations would otherwise show nothing at all.
  const notice =
    other.length > 0
      ? other.join('; ')
      : hasFieldMessages
        ? null
        : describeError(error);
  return { notice, reload: false, fields };
}

function toFailure(error: unknown): Failure {
  if (error instanceof ApiError && error.type === VALIDATION_FAILED) {
    return toValidationFailure(error);
  }
  if (error instanceof ApiError && error.type === RUN_NOT_AWAITING_APPROVAL) {
    return { notice: ALREADY_DECIDED, reload: true, fields: NO_FIELD_MESSAGES };
  }
  if (error instanceof ApiError && error.type === RUN_NOT_FOUND) {
    return { notice: RUN_MISSING, reload: false, fields: NO_FIELD_MESSAGES };
  }
  // A 2xx we cannot read, or an unexpected status: the decision may have been applied.
  if (error instanceof ApiError || error instanceof UnexpectedResponseError) {
    return {
      notice: describeError(error),
      reload: true,
      fields: NO_FIELD_MESSAGES,
    };
  }
  return { notice: UNREACHABLE, reload: true, fields: NO_FIELD_MESSAGES };
}

export function ApprovalPanel({
  runId,
  onNotice,
}: {
  runId: string;
  onNotice(message: string | null): void;
}) {
  const { client, reloadDetail } = useRuns();
  const [reviewer, setReviewer] = useState(readRememberedReviewer);
  const [comment, setComment] = useState('');
  const [submitting, setSubmitting] = useState(false);
  const [fields, setFields] = useState<FieldMessages>(NO_FIELD_MESSAGES);
  // State updates are asynchronous, so a double click needs a synchronous guard.
  const inFlight = useRef(false);
  const mounted = useRef(true);

  useEffect(() => {
    mounted.current = true;
    return () => {
      mounted.current = false;
    };
  }, []);

  const canDecide = REVIEWER_PATTERN.test(reviewer) && !submitting;

  const decide = async (decision: DecisionValue) => {
    if (inFlight.current || !REVIEWER_PATTERN.test(reviewer)) return;
    inFlight.current = true;
    setSubmitting(true);
    setFields(NO_FIELD_MESSAGES);
    onNotice(null);
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), DECISION_TIMEOUT_MS);
    try {
      await client.decide(
        runId,
        { decision, reviewer, comment },
        controller.signal,
      );
      rememberReviewer(reviewer);
      if (mounted.current) setComment('');
      reloadDetail();
    } catch (error) {
      const failure = toFailure(error);
      // The page owns the notice by run id, so it is set even if the stream unmounted this panel.
      onNotice(failure.notice);
      if (mounted.current) setFields(failure.fields);
      if (failure.reload) reloadDetail();
    } finally {
      clearTimeout(timer);
      inFlight.current = false;
      if (mounted.current) setSubmitting(false);
    }
  };

  return (
    <form
      aria-label="Approval"
      className={styles.form}
      onSubmit={(event) => event.preventDefault()}
    >
      <label htmlFor="reviewer">Reviewer</label>
      <input
        id="reviewer"
        value={reviewer}
        aria-invalid={fields.reviewer.length > 0}
        aria-describedby={
          fields.reviewer.length > 0 ? 'reviewer-errors' : undefined
        }
        onChange={(event) => setReviewer(event.target.value)}
      />
      {fields.reviewer.length > 0 && (
        <ul id="reviewer-errors" className={styles.error}>
          {fields.reviewer.map((message, index) => (
            <li key={index}>{message}</li>
          ))}
        </ul>
      )}
      <label htmlFor="comment">Comment</label>
      <textarea
        id="comment"
        value={comment}
        maxLength={DECISION_COMMENT_MAX_LENGTH}
        rows={3}
        aria-invalid={fields.comment.length > 0}
        aria-describedby={
          fields.comment.length > 0 ? 'comment-errors' : undefined
        }
        onChange={(event) => setComment(event.target.value)}
      />
      {fields.comment.length > 0 && (
        <ul id="comment-errors" className={styles.error}>
          {fields.comment.map((message, index) => (
            <li key={index}>{message}</li>
          ))}
        </ul>
      )}
      <div>
        <Button
          variant="primary"
          disabled={!canDecide}
          onClick={() => void decide('approved')}
        >
          Approve
        </Button>{' '}
        <Button
          variant="danger"
          disabled={!canDecide}
          onClick={() => void decide('rejected')}
        >
          Reject
        </Button>
      </div>
    </form>
  );
}
