import { useRef, useState, type FormEvent } from 'react';
import {
  ApiError,
  QUEUE_FULL,
  RATE_LIMITED,
  UnexpectedResponseError,
  VALIDATION_FAILED,
  describeError,
} from '../api/errors';
import type { RunPriority } from '../api/types';
import { useRuns } from '../state/RunsProvider';
import { parseTags } from '../tags';
import { Button } from './ui/Button';
import { Notice } from './ui/Notice';
import styles from './SubmitForm.module.css';

export const SUBMIT_TIMEOUT_MS = 10_000;
// Matches `maxLength` on RunRequest.task in the OpenAPI description.
export const TASK_MAX_LENGTH = 3000;
const TASK_FIELD = 'task';
// The server names a bad entry `tags[<i>]` and a bad list `tags`.
const TAGS_FIELD = /^tags(\[\d+\])?$/;
const PRIORITIES = [
  'low',
  'normal',
  'high',
] as const satisfies readonly RunPriority[];
const DEFAULT_PRIORITY: RunPriority = 'normal';

function isPriority(value: string): value is RunPriority {
  return PRIORITIES.some((priority) => priority === value);
}

interface Failure {
  general: string | null;
  taskMessages: string[];
  tagMessages?: string[];
}

function toFailure(error: unknown): Failure {
  if (error instanceof ApiError && error.type === VALIDATION_FAILED) {
    const taskMessages: string[] = [];
    const tagMessages: string[] = [];
    for (const { field, message } of error.violations) {
      if (!message) continue;
      if (field && TAGS_FIELD.test(field)) tagMessages.push(message);
      else if (field && field !== TASK_FIELD) {
        taskMessages.push(`${field}: ${message}`);
      } else taskMessages.push(message);
    }
    return { general: null, taskMessages, tagMessages };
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
  const [priority, setPriority] = useState<RunPriority>(DEFAULT_PRIORITY);
  const [tagsText, setTagsText] = useState('');
  const [submitting, setSubmitting] = useState(false);
  const [failure, setFailure] = useState<Failure | null>(null);
  // One key per draft: kept across retries, dropped when the text changes or succeeds.
  const draftKey = useRef<string | null>(null);
  // State updates are asynchronous, so a double click needs a synchronous guard.
  const inFlight = useRef(false);

  const { tags, errors: invalidTags } = parseTags(tagsText);
  const sendable = task.trim() !== '' && invalidTags.length === 0;
  const canSubmit = sendable && !submitting;

  const submit = async (event: FormEvent) => {
    event.preventDefault();
    if (inFlight.current || !sendable) return;
    inFlight.current = true;
    setSubmitting(true);
    setFailure(null);
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), SUBMIT_TIMEOUT_MS);
    try {
      draftKey.current ??= crypto.randomUUID();
      const run = await client.createRun(
        { task, priority, tags },
        draftKey.current,
        controller.signal,
      );
      draftKey.current = null;
      setTask('');
      setPriority(DEFAULT_PRIORITY);
      setTagsText('');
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
  const tagErrors = [...invalidTags, ...(failure?.tagMessages ?? [])];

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
      <label htmlFor="priority">Priority</label>
      <select
        id="priority"
        value={priority}
        disabled={submitting}
        onChange={(event) => {
          if (isPriority(event.target.value)) setPriority(event.target.value);
          draftKey.current = null;
        }}
      >
        {PRIORITIES.map((value) => (
          <option key={value} value={value}>
            {value}
          </option>
        ))}
      </select>
      <label htmlFor="tags">Tags</label>
      <input
        id="tags"
        type="text"
        value={tagsText}
        disabled={submitting}
        aria-invalid={tagErrors.length > 0}
        aria-describedby={tagErrors.length > 0 ? 'tags-errors' : undefined}
        onChange={(event) => {
          setTagsText(event.target.value);
          // The server's messages were about the old tags.
          setFailure((last) => last && { ...last, tagMessages: [] });
          draftKey.current = null;
        }}
      />
      {tagErrors.length > 0 && (
        <ul id="tags-errors" className={styles.error}>
          {tagErrors.map((message, index) => (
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
