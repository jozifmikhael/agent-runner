import { act, fireEvent, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  QUEUE_FULL,
  RATE_LIMITED,
  UNAUTHENTICATED,
  VALIDATION_FAILED,
} from '../api/errors';
import { json, makeRun, page, problem, renderApp } from '../test/support';
import { SUBMIT_TIMEOUT_MS } from './SubmitForm';

const POST = (call: Parameters<typeof fetch>) => call[1]?.method === 'POST';

function setup() {
  const mock = vi.fn<typeof fetch>();
  mock.mockImplementation(async (_input, init) =>
    init?.method === 'POST' ? json(makeRun(), 201) : json(page([])),
  );
  return { mock, ...renderApp(mock) };
}

function posts(mock: ReturnType<typeof setup>['mock']) {
  return mock.mock.calls.filter(POST);
}

function keyOf(call: Parameters<typeof fetch> | undefined): string | null {
  return new Headers(call?.[1]?.headers).get('Idempotency-Key');
}

function type(text: string) {
  fireEvent.change(screen.getByLabelText('Task'), { target: { value: text } });
}

const submit = () =>
  fireEvent.click(screen.getByRole('button', { name: 'Submit' }));

afterEach(() => vi.useRealTimers());

describe('submit form', () => {
  it('disablesSubmitWhileTheTrimmedTaskIsEmpty', async () => {
    setup();
    const button = screen.getByRole('button', {
      name: 'Submit',
    }) as HTMLButtonElement;

    type('   ');
    expect(button.disabled).toBe(true);
    type('do it');
    expect(button.disabled).toBe(false);
  });

  it('sendsOneRequestWithAnIdempotencyKeyOnADoubleSubmit', async () => {
    const { mock } = setup();
    type('do it');

    act(() => {
      const form = screen.getByLabelText('Task').closest('form')!;
      fireEvent.submit(form);
      fireEvent.submit(form);
    });

    await waitFor(() => expect(posts(mock)).toHaveLength(1));
    expect(keyOf(posts(mock)[0])).toBeTruthy();
  });

  it('reusesTheKeyWhenRetryingAfterARejectedFetch', async () => {
    const { mock } = setup();
    mock.mockImplementation(async (_input, init) => {
      if (init?.method !== 'POST') return json(page([]));
      if (posts(mock).length === 1) throw new TypeError('offline');
      return json(makeRun(), 201);
    });
    type('do it');

    submit();
    await screen.findByRole('alert');
    submit();

    await waitFor(() => expect(posts(mock)).toHaveLength(2));
    expect(keyOf(posts(mock)[1])).toBe(keyOf(posts(mock)[0]));
  });

  it('sendsANewKeyAfterTheTaskTextChanges', async () => {
    const { mock } = setup();
    mock.mockImplementation(async (_input, init) =>
      init?.method === 'POST' ? problem(QUEUE_FULL, 503) : json(page([])),
    );
    type('first');
    submit();
    await screen.findByRole('alert');

    type('second');
    submit();

    await waitFor(() => expect(posts(mock)).toHaveLength(2));
    expect(keyOf(posts(mock)[1])).not.toBe(keyOf(posts(mock)[0]));
  });

  it('sendsANewKeyForTheNextDraftAfterSuccess', async () => {
    const { mock } = setup();
    type('one');
    submit();
    await waitFor(() =>
      expect((screen.getByLabelText('Task') as HTMLTextAreaElement).value).toBe(
        '',
      ),
    );

    type('one');
    submit();

    await waitFor(() => expect(posts(mock)).toHaveLength(2));
    expect(keyOf(posts(mock)[1])).not.toBe(keyOf(posts(mock)[0]));
  });

  it('clearsTheFormAndShowsTheReturnedRunAtOnce', async () => {
    setup();
    type('write a haiku');
    submit();

    expect(
      await screen.findByRole('link', { name: 'write a haiku' }),
    ).toBeTruthy();
    expect((screen.getByLabelText('Task') as HTMLTextAreaElement).value).toBe(
      '',
    );
  });

  it('showsTheRetryAfterSecondsWhenTheQueueIsFull', async () => {
    const { mock } = setup();
    mock.mockImplementation(async (_input, init) =>
      init?.method === 'POST'
        ? problem(QUEUE_FULL, 503, {}, { 'Retry-After': '7' })
        : json(page([])),
    );
    type('x');
    submit();

    expect(
      await screen.findByText('Queue is full, try again in 7 s'),
    ).toBeTruthy();
  });

  it('omitsTheSecondsWhenRetryAfterIsNotAShortNonNegativeInteger', async () => {
    const { mock } = setup();
    mock.mockImplementation(async (_input, init) =>
      init?.method === 'POST'
        ? problem(QUEUE_FULL, 503, {}, { 'Retry-After': '99999999999' })
        : json(page([])),
    );
    type('x');
    submit();

    expect(
      await screen.findByText('Queue is full, try again later'),
    ).toBeTruthy();
  });

  it('submitShowsRateLimitedWithRetryAfter', async () => {
    const { mock } = setup();
    mock.mockImplementation(async (_input, init) =>
      init?.method === 'POST'
        ? problem(RATE_LIMITED, 429, {}, { 'Retry-After': '7' })
        : json(page([])),
    );
    type('x');
    submit();

    expect(
      await screen.findByText('Too many submissions. Try again in 7 s.'),
    ).toBeTruthy();
  });

  it('submitShowsRateLimitedWithoutRetryAfter', async () => {
    const { mock } = setup();
    mock.mockImplementation(async (_input, init) =>
      init?.method === 'POST'
        ? problem(RATE_LIMITED, 429, {}, { 'Retry-After': 'soon' })
        : json(page([])),
    );
    type('x');
    submit();

    expect(
      await screen.findByText('Too many submissions. Try again shortly.'),
    ).toBeTruthy();
  });

  it('submitShowsTheMissingKeyTextOn401', async () => {
    const { mock } = setup();
    mock.mockImplementation(async (_input, init) =>
      init?.method === 'POST' ? problem(UNAUTHENTICATED, 401) : json(page([])),
    );
    type('x');
    submit();

    expect(
      await screen.findByText(
        'The dashboard server has no valid API key (AGENT_RUNNER_CLIENT_KEY)',
      ),
    ).toBeTruthy();
  });

  it('showsEachValidationMessageNextToTheTaskField', async () => {
    const { mock } = setup();
    mock.mockImplementation(async (_input, init) =>
      init?.method === 'POST'
        ? problem(VALIDATION_FAILED, 400, {
            errors: [
              { field: 'task', message: 'must not be blank' },
              { field: 'task', message: 'is too long' },
            ],
          })
        : json(page([])),
    );
    type('x');
    submit();

    const textarea = screen.getByLabelText('Task');
    expect(await screen.findByText('must not be blank')).toBeTruthy();
    expect(screen.getByText('is too long')).toBeTruthy();
    expect(textarea.getAttribute('aria-describedby')).toBe('task-errors');
  });

  it('showsTheStatusWhenTheErrorBodyIsNotProblemDetails', async () => {
    const { mock } = setup();
    mock.mockImplementation(async (_input, init) =>
      init?.method === 'POST'
        ? new Response('<html>', { status: 500 })
        : json(page([])),
    );
    type('x');
    submit();

    expect(await screen.findByText('Request failed (HTTP 500)')).toBeTruthy();
  });

  it('abortsASubmitThatTakesLongerThanTheTimeoutAndKeepsTheDraftAndKey', async () => {
    vi.useFakeTimers();
    const { mock } = setup();
    mock.mockImplementation(
      (_input, init) =>
        new Promise<Response>((resolve, reject) => {
          if (init?.method !== 'POST') return resolve(json(page([])));
          init.signal?.addEventListener('abort', () =>
            reject(new DOMException('aborted', 'AbortError')),
          );
        }),
    );
    type('slow');
    submit();
    await act(async () => {});

    await act(async () => {
      vi.advanceTimersByTime(SUBMIT_TIMEOUT_MS);
    });

    expect(screen.getByRole('alert')).toBeTruthy();
    expect((screen.getByLabelText('Task') as HTMLTextAreaElement).value).toBe(
      'slow',
    );
    submit();
    await act(async () => {});
    expect(keyOf(posts(mock)[1])).toBe(keyOf(posts(mock)[0]));
  });

  it('showsUnexpectedResponseAndKeepsTheDraftAndKeyForAMalformed201', async () => {
    const { mock } = setup();
    mock.mockImplementation(async (_input, init) =>
      init?.method === 'POST' ? json({ nope: 1 }, 201) : json(page([])),
    );
    type('do it');

    submit();

    expect(await screen.findByText('Unexpected response')).toBeTruthy();
    expect((screen.getByLabelText('Task') as HTMLTextAreaElement).value).toBe(
      'do it',
    );
    submit();
    await waitFor(() => expect(posts(mock)).toHaveLength(2));
    expect(keyOf(posts(mock)[1])).toBe(keyOf(posts(mock)[0]));
  });

  it('showsTheQueueFullMessageForA503WithProblemDetails', async () => {
    const { mock } = setup();
    mock.mockImplementation(async (_input, init) =>
      init?.method === 'POST' ? problem(QUEUE_FULL, 503) : json(page([])),
    );
    type('x');
    submit();

    expect(await screen.findByText(/Queue is full/)).toBeTruthy();
  });

  it('releasesTheGuardWhenGeneratingTheKeyThrows', async () => {
    const { mock } = setup();
    const uuid = vi.spyOn(crypto, 'randomUUID').mockImplementationOnce(() => {
      throw new Error('no entropy');
    });
    type('do it');

    submit();
    await screen.findByRole('alert');
    submit();

    await waitFor(() => expect(posts(mock)).toHaveLength(1));
    uuid.mockRestore();
  });

  it('disablesTheTextareaWhileSubmitting', async () => {
    const { mock } = setup();
    let release: (response: Response) => void = () => {};
    mock.mockImplementation(
      (_input, init) =>
        new Promise<Response>((resolve) => {
          if (init?.method !== 'POST') return resolve(json(page([])));
          release = resolve;
        }),
    );
    type('do it');

    submit();

    const textarea = screen.getByLabelText('Task') as HTMLTextAreaElement;
    await waitFor(() => expect(textarea.disabled).toBe(true));
    await act(async () => release(json(makeRun(), 201)));
    expect(textarea.disabled).toBe(false);
  });

  const tagsInput = () => screen.getByLabelText('Tags') as HTMLInputElement;
  const enterTags = (text: string) =>
    fireEvent.change(tagsInput(), { target: { value: text } });
  const choosePriority = (value: string) =>
    fireEvent.change(screen.getByLabelText('Priority'), { target: { value } });
  const bodyOf = (call: Parameters<typeof fetch> | undefined) =>
    JSON.parse(String(call?.[1]?.body));
  const submitButton = () =>
    screen.getByRole('button', { name: 'Submit' }) as HTMLButtonElement;
  const submitForm = () =>
    fireEvent.submit(screen.getByLabelText('Task').closest('form')!);

  it('sendsPriorityAndNormalisedTags', async () => {
    const { mock } = setup();
    type('do it');
    choosePriority('high');
    enterTags(' UI,, docs  e2e-1, ');

    submit();

    await waitFor(() => expect(posts(mock)).toHaveLength(1));
    expect(bodyOf(posts(mock)[0])).toEqual({
      task: 'do it',
      priority: 'high',
      tags: ['ui', 'docs', 'e2e-1'],
    });
  });

  it('sendsNormalPriorityAndNoTagsByDefault', async () => {
    const { mock } = setup();
    type('do it');

    submit();

    await waitFor(() => expect(posts(mock)).toHaveLength(1));
    expect(bodyOf(posts(mock)[0])).toEqual({
      task: 'do it',
      priority: 'normal',
      tags: [],
    });
  });

  it('elevenTagsBlockSubmit', async () => {
    const { mock } = setup();
    type('do it');
    enterTags('a b c d e f g h i j');
    expect(submitButton().disabled).toBe(false);

    enterTags('a b c d e f g h i j k');

    expect(screen.getByText('At most 10 tags')).toBeTruthy();
    expect(submitButton().disabled).toBe(true);
    await act(async () => void submitForm());
    expect(posts(mock)).toHaveLength(0);
  });

  it.each([
    ['an underscore', 'a_b'],
    ['a leading hyphen', '-a'],
    ['33 characters', 'a'.repeat(33)],
  ])('invalidTagBlocksSubmit (%s)', async (_case, tag) => {
    const { mock } = setup();
    type('do it');

    enterTags(`ok ${tag}`);

    expect(
      screen.getByText(
        `Invalid tag "${tag}": use 1 to 32 lowercase letters, digits or hyphens, starting with a letter or digit`,
      ),
    ).toBeTruthy();
    expect(tagsInput().getAttribute('aria-invalid')).toBe('true');
    expect(submitButton().disabled).toBe(true);
    await act(async () => void submitForm());
    expect(posts(mock)).toHaveLength(0);
  });

  it('duplicateTagBlocksSubmit', async () => {
    const { mock } = setup();
    type('do it');

    enterTags('ui UI');

    expect(screen.getByText('Duplicate tag "ui"')).toBeTruthy();
    expect(submitButton().disabled).toBe(true);
    await act(async () => void submitForm());
    expect(posts(mock)).toHaveLength(0);
  });

  it.each(['tags', 'tags[0]'])(
    'serverTagErrorShowsOnTagsInput (%s)',
    async (field) => {
      const { mock } = setup();
      mock.mockImplementation(async (_input, init) =>
        init?.method === 'POST'
          ? problem(VALIDATION_FAILED, 400, {
              errors: [{ field, message: 'invalid tag' }],
            })
          : json(page([])),
      );
      type('x');
      enterTags('ui');

      submit();

      expect((await screen.findByText('invalid tag')).closest('ul')?.id).toBe(
        'tags-errors',
      );
      expect(tagsInput().getAttribute('aria-describedby')).toBe('tags-errors');
      expect(
        screen.getByLabelText('Task').getAttribute('aria-describedby'),
      ).toBeNull();
    },
  );

  it('editingTagsClearsOnlyTheServerTagError', async () => {
    const { mock } = setup();
    mock.mockImplementation(async (_input, init) =>
      init?.method === 'POST'
        ? problem(VALIDATION_FAILED, 400, {
            errors: [
              { field: 'task', message: 'is too long' },
              { field: 'tags', message: 'invalid tag' },
            ],
          })
        : json(page([])),
    );
    type('x');
    enterTags('ui');
    submit();
    await screen.findByText('invalid tag');

    enterTags('docs');

    expect(screen.queryByText('invalid tag')).toBeNull();
    expect(screen.getByText('is too long')).toBeTruthy();
  });

  it.each([
    ['priority', () => choosePriority('low')],
    ['tags', () => enterTags('other')],
  ])('sendsANewKeyAfterThe%sChanges', async (_part, change) => {
    const { mock } = setup();
    mock.mockImplementation(async (_input, init) =>
      init?.method === 'POST' ? problem(QUEUE_FULL, 503) : json(page([])),
    );
    type('same');
    submit();
    await screen.findByRole('alert');

    change();
    submit();

    await waitFor(() => expect(posts(mock)).toHaveLength(2));
    expect(keyOf(posts(mock)[1])).not.toBe(keyOf(posts(mock)[0]));
  });

  it('resetsPriorityAndTagsAfterSuccess', async () => {
    setup();
    type('do it');
    choosePriority('high');
    enterTags('ui');

    submit();

    await waitFor(() =>
      expect((screen.getByLabelText('Task') as HTMLTextAreaElement).value).toBe(
        '',
      ),
    );
    expect(tagsInput().value).toBe('');
    expect((screen.getByLabelText('Priority') as HTMLSelectElement).value).toBe(
      'normal',
    );
  });
});
