import { act, fireEvent, screen, within } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { RUN_NOT_FOUND } from '../api/errors';
import type { RunEvent } from '../api/types';
import { MAX_DIFF_LINES } from '../diff';
import { STREAM_RELOAD_TIMEOUT_MS } from '../state/RunsProvider';
import {
  json,
  makeEvent,
  makeRun,
  page,
  problem,
  renderApp,
} from '../test/support';

const RUN = makeRun({ status: 'running' });
const ROUTE = `/runs/${RUN.id}`;
const SOURCE_ID = '00000000-0000-4000-8000-000000000002';
const USAGE = {
  model: 'fake-model',
  inputTokens: 11,
  outputTokens: 12,
  cacheReadInputTokens: 13,
  cacheCreationInputTokens: 14,
};

function completed(
  id: number,
  stage: RunEvent['stage'],
  attempt: unknown,
  output: unknown,
  extra: Record<string, unknown> = {},
): RunEvent {
  return makeEvent({
    id,
    kind: 'stage_completed',
    stage,
    attempt: attempt as number,
    output: output as string,
    usage: USAGE,
    ...extra,
  });
}

/** A detail response for the open run; `events` is read on every request. */
function detailOf(events: RunEvent[], extra: Record<string, unknown> = {}) {
  return { ...RUN, ...extra, events };
}

type Responder = () => Response | Promise<Response>;

function setup(run: Responder, source?: Responder) {
  const mock = vi.fn<typeof fetch>();
  mock.mockImplementation(async (input) => {
    const url = String(input);
    if (url.includes('/runs?')) return json(page([]));
    if (url.endsWith(SOURCE_ID)) return source!();
    return run();
  });
  const view = renderApp(mock, ROUTE);
  const gets = (id: string) =>
    mock.mock.calls.filter(([url]) => String(url).endsWith(id)).length;
  return { ...view, gets };
}

/** A fetch that only ends when its request is aborted. */
function hung(signal: AbortSignal | null | undefined) {
  return new Promise<Response>((_resolve, reject) => {
    signal?.addEventListener('abort', () =>
      reject(new DOMException('aborted', 'AbortError')),
    );
  });
}

function held() {
  let release: (response: Response) => void = () => {};
  const response = new Promise<Response>((resolve) => (release = resolve));
  return { response, release };
}

const stage = (name: string) => screen.findByRole('region', { name });
const select = (name: string) =>
  screen.getByRole('combobox', { name }) as HTMLSelectElement;
const choose = (name: string, label: string) => {
  const box = select(name);
  const option = within(box).getByRole('option', { name: label });
  fireEvent.change(box, {
    target: { value: (option as HTMLOptionElement).value },
  });
};
const optionsOf = (name: string) =>
  within(select(name))
    .getAllByRole('option')
    .map((option) => option.textContent);
/** Each diff line as [element, text]. */
const changes = (region: HTMLElement) =>
  [...within(region).getByRole('group', { name: 'Changes' }).children].map(
    (line) => [line.tagName.toLowerCase(), line.textContent],
  );

const TWO_ATTEMPTS = [
  completed(1, 'implement', 1, 'keep\nold'),
  completed(2, 'implement', 2, 'keep\nnew'),
];

describe('stage viewer', () => {
  it('showsThreeStagesWithUsage', async () => {
    setup(() =>
      json(
        detailOf([
          completed(1, 'plan', 1, 'the plan'),
          completed(2, 'implement', 1, 'the code'),
          completed(3, 'verify', 1, 'the check'),
        ]),
      ),
    );

    for (const [name, output] of [
      ['Plan', 'the plan'],
      ['Implement', 'the code'],
      ['Verify', 'the check'],
    ] as const) {
      const region = await stage(name);
      expect(within(region).getByText(output)).toBeTruthy();
      expect(region.querySelector('dl')!.textContent).toBe(
        'Modelfake-modelInput tokens11Output tokens12' +
          'Cache read tokens13Cache write tokens14',
      );
    }
  });

  it('attemptPickerSwitchesOutputs', async () => {
    // Attempt 10 is reported first, so neither arrival order nor text order gives the answer.
    setup(() =>
      json(
        detailOf([
          completed(1, 'plan', 10, 'tenth'),
          completed(2, 'plan', 2, 'second'),
        ]),
      ),
    );
    const region = await stage('Plan');

    expect(optionsOf('Attempt')).toEqual(['Attempt 2', 'Attempt 10']);
    expect(within(region).getByText('tenth')).toBeTruthy();
    choose('Attempt', 'Attempt 2');

    expect(within(region).getByText('second')).toBeTruthy();
    expect(within(region).queryByText('tenth')).toBeNull();
  });

  it('nullAttemptGroupedAsEarlier', async () => {
    setup(() =>
      json(
        detailOf([
          completed(1, 'plan', null, 'no attempt'),
          completed(2, 'implement', 0, 'zero'),
          completed(3, 'verify', 1.5, 'fraction'),
          completed(4, 'plan', 1, 'first'),
        ]),
      ),
    );
    await stage('Plan');

    expect(optionsOf('Attempt')).toEqual(['earlier', 'Attempt 1']);
    choose('Attempt', 'earlier');

    expect(screen.getByText('no attempt')).toBeTruthy();
    expect(screen.getByText('zero')).toBeTruthy();
    expect(screen.getByText('fraction')).toBeTruthy();
  });

  it('onlyCompletedKnownStagesMakeAnAttempt', async () => {
    setup(() =>
      json(
        detailOf([
          completed(1, 'plan', 1, 'first'),
          makeEvent({ id: 2, stage: 'plan', attempt: 2 }),
          completed(3, 'deploy' as RunEvent['stage'], 3, 'unknown stage'),
        ]),
      ),
    );
    await stage('Plan');

    expect(optionsOf('Attempt')).toEqual(['Attempt 1']);
  });

  it('nonTextOutputShowsNoOutput', async () => {
    setup(() => json(detailOf([completed(1, 'plan', 1, 5)])));

    const region = await stage('Plan');

    expect(within(region).getByText('No output recorded.')).toBeTruthy();
  });

  it.each([
    ['model', {}],
    ['inputTokens', '1'],
    ['outputTokens', {}],
    ['cacheReadInputTokens', null],
    ['cacheCreationInputTokens', undefined],
  ])('malformedUsageIsNotShown (%s)', async (field, value) => {
    setup(() =>
      json(
        detailOf([
          completed(1, 'plan', 1, 'the plan', {
            usage: { ...USAGE, [field]: value },
          }),
        ]),
      ),
    );

    const region = await stage('Plan');

    expect(within(region).getByText('No usage recorded.')).toBeTruthy();
  });

  it('aStageWithoutUsageSaysSo', async () => {
    setup(() =>
      json(
        detailOf([completed(1, 'plan', 1, 'the plan', { usage: undefined })]),
      ),
    );

    const region = await stage('Plan');

    expect(within(region).getByText('No usage recorded.')).toBeTruthy();
  });

  it('aRepeatedStageShowsItsNewestReport', async () => {
    setup(() =>
      json(
        detailOf([
          completed(1, 'plan', 1, 'first report'),
          completed(2, 'plan', 1, 'second report'),
        ]),
      ),
    );

    const region = await stage('Plan');

    expect(within(region).getByText('second report')).toBeTruthy();
  });

  it('compareWithAnotherAttemptMarksRemovedAndAddedLines', async () => {
    setup(() => json(detailOf(TWO_ATTEMPTS)));
    const region = await stage('Implement');

    choose('Compare with', 'Attempt 1');

    expect(changes(region)).toEqual([
      ['span', 'keep'],
      ['del', 'old'],
      ['ins', 'new'],
    ]);
  });

  it('pickingTheComparedAttemptStopsComparing', async () => {
    setup(() => json(detailOf(TWO_ATTEMPTS)));
    const region = await stage('Implement');
    choose('Compare with', 'Attempt 1');

    choose('Attempt', 'Attempt 1');

    expect(within(region).queryByRole('group', { name: 'Changes' })).toBeNull();
    expect(select('Compare with').value).toBe('none');
  });

  it('compareWithRetrySourceDiffsStages', async () => {
    const source = {
      ...makeRun({ id: SOURCE_ID, status: 'succeeded' }),
      events: [
        completed(1, 'implement', 1, 'stale'),
        completed(2, 'implement', 2, 'keep\nold'),
      ],
    };
    const { gets } = setup(
      () =>
        json(
          detailOf([completed(3, 'implement', 1, 'keep\nnew')], {
            retryOf: SOURCE_ID,
          }),
        ),
      () => json(source),
    );
    const region = await stage('Implement');
    expect(gets(SOURCE_ID)).toBe(0);

    choose('Compare with', 'Retried run');

    await within(region).findByRole('group', { name: 'Changes' });
    expect(changes(region)).toEqual([
      ['span', 'keep'],
      ['del', 'old'],
      ['ins', 'new'],
    ]);
    expect(gets(SOURCE_ID)).toBe(1);
    choose('Compare with', 'Nothing');
    choose('Compare with', 'Retried run');
    expect(gets(SOURCE_ID)).toBe(1);
  });

  it('aRetrySourceWithoutStagesLeavesNothingToCompare', async () => {
    setup(
      () => json(detailOf(TWO_ATTEMPTS, { retryOf: SOURCE_ID })),
      () => json({ ...makeRun({ id: SOURCE_ID }), events: [] }),
    );
    const region = await stage('Implement');

    choose('Compare with', 'Retried run');

    await within(region).findByText('Nothing to compare for this stage.');
    expect(screen.queryByText('Loading the retried run…')).toBeNull();
  });

  it('aStageTheOtherSideLacksShowsItsOwnOutput', async () => {
    setup(() =>
      json(
        detailOf([
          completed(1, 'plan', 1, 'first plan'),
          completed(2, 'implement', 2, 'only here'),
        ]),
      ),
    );
    const region = await stage('Implement');

    choose('Compare with', 'Attempt 1');

    expect(
      within(region).getByText('Nothing to compare for this stage.'),
    ).toBeTruthy();
    expect(within(region).getByText('only here')).toBeTruthy();
  });

  it('tooLargeToDiffShowsBothSides', async () => {
    const long = 'x\n'.repeat(MAX_DIFF_LINES + 1);
    setup(() =>
      json(
        detailOf([
          completed(1, 'plan', 1, 'short one'),
          completed(2, 'plan', 2, long),
        ]),
      ),
    );
    const region = await stage('Plan');

    choose('Compare with', 'Attempt 1');

    expect(within(region).getByText('Too large to compare here')).toBeTruthy();
    const before = within(region).getByRole('group', { name: 'Compared with' });
    expect(within(before).getByText('short one')).toBeTruthy();
    const after = within(region).getByRole('group', { name: 'Selected' });
    expect(after.textContent).toBe(`Selected${long}`);
  });

  it('missingRetrySourceShowsNotice', async () => {
    setup(
      () => json(detailOf(TWO_ATTEMPTS, { retryOf: SOURCE_ID })),
      () => problem(RUN_NOT_FOUND, 404),
    );
    await stage('Plan');

    choose('Compare with', 'Retried run');

    expect((await screen.findByRole('alert')).textContent).toBe(
      'Could not load the retried run: Request failed (HTTP 404)',
    );
    expect(optionsOf('Compare with')).toEqual(['Nothing', 'Attempt 1']);
    expect(select('Compare with').value).toBe('none');
  });

  it('lateRetrySourceFailureIsDroppedAfterTheSelectionChanged', async () => {
    const source = held();
    const { gets } = setup(
      () => json(detailOf(TWO_ATTEMPTS, { retryOf: SOURCE_ID })),
      () => source.response,
    );
    const region = await stage('Implement');
    choose('Compare with', 'Retried run');
    expect(screen.getByText('Loading the retried run…')).toBeTruthy();
    expect(gets(SOURCE_ID)).toBe(1);
    choose('Compare with', 'Attempt 1');

    await act(async () => source.release(problem(RUN_NOT_FOUND, 404)));

    expect(screen.queryByRole('alert')).toBeNull();
    expect(select('Compare with').value).toBe('1');
    expect(within(region).getByRole('group', { name: 'Changes' })).toBeTruthy();
  });

  it('lateRetrySourceIsDroppedAfterTheSelectionChanged', async () => {
    const source = held();
    const { gets } = setup(
      () => json(detailOf(TWO_ATTEMPTS, { retryOf: SOURCE_ID })),
      () => source.response,
    );
    await stage('Implement');
    choose('Compare with', 'Retried run');
    choose('Compare with', 'Nothing');
    await act(async () =>
      source.release(json({ ...makeRun({ id: SOURCE_ID }), events: [] })),
    );

    choose('Compare with', 'Retried run');

    // A kept response would be shown instead of being asked for again.
    expect(gets(SOURCE_ID)).toBe(2);
  });

  it('retryOfThatIsNotAUuidIsNotOffered', async () => {
    setup(() => json(detailOf(TWO_ATTEMPTS, { retryOf: '../workers?x=1' })));
    await stage('Plan');

    expect(optionsOf('Compare with')).toEqual(['Nothing', 'Attempt 1']);
  });
});

/** The open run whose detail answers can be held; each request reads `current`. */
function liveSetup() {
  const current = {
    events: [completed(1, 'plan', 1, 'the plan')],
    hold: null as Promise<Response> | null,
  };
  const view = setup(() => current.hold ?? json(detailOf([...current.events])));
  const emit = (id: number, extra: Partial<RunEvent> = {}) => {
    const event = completed(id, 'implement', 1, undefined, extra);
    act(() => view.streams[0]!.emit('run-event', event));
  };
  return { ...view, current, emit };
}

describe('stage viewer live updates', () => {
  afterEach(() => vi.useRealTimers());

  it('aReloadThatNeverAnswersLetsTheQueuedOneRun', async () => {
    let hanging = false;
    let detail = detailOf([completed(1, 'plan', 1, 'the plan')]);
    const mock = vi.fn<typeof fetch>();
    mock.mockImplementation(async (input, init) => {
      if (String(input).includes('/runs?')) return json(page([]));
      return hanging ? hung(init?.signal) : json(detail);
    });
    const { streams } = renderApp(mock, ROUTE);
    await stage('Plan');
    hanging = true;
    vi.useFakeTimers();
    act(() =>
      streams[0]!.emit('run-event', completed(2, 'implement', 1, undefined)),
    );
    const finished = {
      status: 'succeeded',
      result: 'the result',
      updatedAt: '2026-07-24T10:00:00Z',
    } as const;
    act(() => streams[0]!.emit('run', { ...RUN, ...finished, result: null }));
    expect(screen.queryByText('the result')).toBeNull();
    hanging = false;
    detail = detailOf([completed(1, 'plan', 1, 'the plan')], finished);

    await act(() => vi.advanceTimersByTimeAsync(STREAM_RELOAD_TIMEOUT_MS));

    expect(screen.getByText('the result')).toBeTruthy();
  });

  it('comparingWithAStageStillLoadingSaysSo', async () => {
    const { current, emit } = liveSetup();
    current.events.push(completed(2, 'implement', 1, 'old'));
    await stage('Implement');
    current.hold = held().response;
    emit(3, { attempt: 2 });

    choose('Compare with', 'Attempt 1');

    const region = await stage('Implement');
    expect(within(region).getByText('Loading output…')).toBeTruthy();
    expect(
      within(region).queryByText('Nothing to compare for this stage.'),
    ).toBeNull();
  });

  it('streamedStageCompletedTriggersOneReload', async () => {
    const { current, emit, gets } = liveSetup();
    await stage('Plan');
    const reload = held();
    current.hold = reload.response;

    emit(2);

    const region = await stage('Implement');
    expect(within(region).getByText('Loading output…')).toBeTruthy();
    expect(gets(RUN.id)).toBe(2);
    current.events.push(completed(2, 'implement', 1, 'the code'));
    await act(async () => reload.release(json(detailOf([...current.events]))));
    expect(within(region).getByText('the code')).toBeTruthy();
    expect(gets(RUN.id)).toBe(2);
  });

  it('eventsDuringAReloadCauseExactlyOneMore', async () => {
    const { current, emit, gets } = liveSetup();
    await stage('Plan');
    const reload = held();
    current.hold = reload.response;

    emit(2);
    emit(3, { stage: 'verify' });
    emit(4, { stage: 'verify' });

    expect(gets(RUN.id)).toBe(2);
    current.hold = null;
    current.events.push(completed(2, 'implement', 1, 'the code'));
    await act(async () =>
      reload.release(json(detailOf([completed(1, 'plan', 1, 'the plan')]))),
    );
    await screen.findByText('the code');
    expect(gets(RUN.id)).toBe(3);
  });

  it('anEventAfterAReloadFinishedReloadsAgain', async () => {
    const { current, emit, gets } = liveSetup();
    await stage('Plan');
    current.events.push(completed(2, 'implement', 1, 'the code'));
    emit(2);
    await screen.findByText('the code');

    emit(3, { stage: 'verify' });

    expect(gets(RUN.id)).toBe(3);
  });

  it('aStageWithoutOutputIsNotReloadedAgain', async () => {
    const { current, emit, gets } = liveSetup();
    await stage('Plan');
    current.events.push(completed(2, 'implement', 1, null));

    emit(2);

    const region = await stage('Implement');
    await within(region).findByText('No output recorded.');
    expect(gets(RUN.id)).toBe(2);
  });

  it('onlyACompletedStageOfTheOpenRunReloads', async () => {
    const { emit, gets } = liveSetup();
    await stage('Plan');

    emit(2, { runId: SOURCE_ID });
    emit(3, { kind: 'stage_started' });

    expect(gets(SOURCE_ID)).toBe(0);
    expect(gets(RUN.id)).toBe(1);
  });

  it('aQueuedReloadIsNotSentAfterLeavingThePage', async () => {
    const { current, emit, gets } = liveSetup();
    await stage('Plan');
    const reload = held();
    current.hold = reload.response;
    emit(2);
    emit(3);

    fireEvent.click(screen.getByRole('link', { name: 'Back to runs' }));
    await act(async () => reload.release(json(detailOf([...current.events]))));

    expect(gets(RUN.id)).toBe(2);
  });

  it('aReopenedRunReloadsWhileTheAbandonedReloadHangs', async () => {
    const listed = { ...RUN };
    const hang = held();
    let hanging = false;
    const mock = vi.fn<typeof fetch>();
    mock.mockImplementation(async (input) => {
      if (String(input).includes('/runs?')) return json(page([listed]));
      if (hanging) return hang.response;
      return json(detailOf([completed(1, 'plan', 1, 'the plan')]));
    });
    const { streams } = renderApp(mock, ROUTE);
    const gets = () =>
      mock.mock.calls.filter(([url]) => String(url).endsWith(RUN.id)).length;
    const emit = () =>
      act(() =>
        streams[0]!.emit('run-event', completed(2, 'implement', 1, undefined)),
      );
    await stage('Plan');
    hanging = true;
    emit();
    hanging = false;
    fireEvent.click(screen.getByRole('link', { name: 'Back to runs' }));
    fireEvent.click(await screen.findByRole('link', { name: /write a haiku/ }));
    await stage('Plan');
    expect(gets()).toBe(3);

    emit();

    expect(gets()).toBe(4);
  });

  it('anAbandonedReloadDoesNotLetASecondOneStart', async () => {
    const abandoned = held();
    const second = held();
    let answer: Promise<Response> | null = null;
    const mock = vi.fn<typeof fetch>();
    mock.mockImplementation(async (input) => {
      if (String(input).includes('/runs?')) return json(page([{ ...RUN }]));
      return answer ?? json(detailOf([completed(1, 'plan', 1, 'the plan')]));
    });
    const { streams } = renderApp(mock, ROUTE);
    const gets = () =>
      mock.mock.calls.filter(([url]) => String(url).endsWith(RUN.id)).length;
    const emit = () =>
      act(() =>
        streams[0]!.emit('run-event', completed(2, 'implement', 1, undefined)),
      );
    await stage('Plan');
    answer = abandoned.response;
    emit();
    answer = null;
    fireEvent.click(screen.getByRole('link', { name: 'Back to runs' }));
    fireEvent.click(await screen.findByRole('link', { name: /write a haiku/ }));
    await stage('Plan');
    answer = second.response;
    emit();
    await act(async () => abandoned.release(json(detailOf([]))));

    emit();

    expect(gets()).toBe(4);
  });
});
