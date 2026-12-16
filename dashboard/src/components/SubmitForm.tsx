import { useRef, useState, type FormEvent } from 'react';
import {
  ApiError,
  QUEUE_FULL,
  RATE_LIMITED,
  UnexpectedResponseError,
  VALIDATION_FAILED,
  describeError,
} from '../api/errors';
import { useRuns } from '../state/RunsProvider';
import { Button } from './ui/Button';
import { Notice } from './ui/Notice';
import styles from './SubmitForm.module.css';

export const SUBMIT_TIMEOUT_MS = 10_000;
// Matches `maxLength` on RunRequest.task in the OpenAPI description.
export const TASK_MAX_LENGTH = 3000;
const TASK_FIELD = 'task';

interface Failure {
  general: string | null;
  taskMessages: string[];
}

function toFailure(error: unknown): Failure {
  if (error instanceof ApiError && error.type === VALIDATION_FAILED) {
    const taskMessages = error.violations.flatMap(({ field, message }) => {
      if (!message) return [];
      return [field && field !== TASK_FIELD ? `${field}: ${message}` : message];
    });
    return { general: null, taskMessages };
  }
  if (error instanceof ApiError && error.type === QUEUE_FULL) {
    const wait =
      error.retryAfterSeconds === undefined
        ? 'try again later'
        : `try again in ${error.retryAfterSeconds} s`;
    return { general: `Queue is full, ${wait}`, taskMessages: [] };
  }
  if (error instanceof ApiError && error.type === RATE_LIMITED) {
    const wait =
      error.retryAfterSeconds === undefined
        ? 'shortly'
        : `in ${error.retryAfterSeconds} s`;
    return {
      general: `Too many submissions. Try again ${wait}.`,
      taskMessages: [],
    };
  }
  // A 2xx we cannot read: the run may exist, so the draft and key stay for a safe replay.
  if (error instanceof ApiError || error instanceof UnexpectedResponseError) {
    return { general: describeError(error), taskMessages: [] };
  }
  return {
    general: 'Could not reach the control plane (or the request timed out)',
    taskMessages: [],
  };
}

export function SubmitForm() {
  const { client, runSubmitted } = useRuns();
  const [task, setTask] = useState('');
  const [submitting, setSubmitting] = useState(false);
  const [failure, setFailure] = useState<Failure | null>(null);
  // One key per draft: kept across retries, dropped when the text changes or succeeds.
  const draftKey = useRef<string | null>(null);
  // State updates are asynchronous, so a double click needs a synchronous guard.
  const inFlight = useRef(false);

  const canSubmit = task.trim() !== '' && !submitting;

  const submit = async (event: FormEvent) => {
    event.preventDefault();
    if (inFlight.current || task.trim() === '') return;
    inFlight.current = true;
    setSubmitting(true);
    setFailure(null);
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), SUBMIT_TIMEOUT_MS);
    try {
      draftKey.current ??= crypto.randomUUID();
      const run = await client.createRun(
        task,
        draftKey.current,
        controller.signal,
      );
      draftKey.current = null;
      setTask('');
      runSubmitted(run);
    } catch (error) {
      setFailure(toFailure(error));
    } finally {
      clearTimeout(timer);
      inFlight.current = false;
      setSubmitting(false);
    }
  };

  const taskErrors = failure?.taskMessages ?? [];

  return (
    <form className={styles.form} onSubmit={(event) => void submit(event)}>
      <label htmlFor="task">Task</label>
      <textarea
        id="task"
        value={task}
        maxLength={TASK_MAX_LENGTH}
        rows={4}
        disabled={submitting}
        aria-invalid={taskErrors.length > 0}
        aria-describedby={taskErrors.length > 0 ? 'task-errors' : undefined}
        onChange={(event) => {
          setTask(event.target.value);
          draftKey.current = null;
        }}
      />
      {taskErrors.length > 0 && (
        <ul id="task-errors" className={styles.error}>
          {taskErrors.map((message, index) => (
            <li key={index}>{message}</li>
          ))}
        </ul>
      )}
      {failure?.general && <Notice tone="error">{failure.general}</Notice>}
      <Button type="submit" variant="primary" disabled={!canSubmit}>
        Submit
      </Button>
    </form>
  );
}
