import {
  act,
  fireEvent,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
  FORBIDDEN,
  RUN_NOT_AWAITING_APPROVAL,
  RUN_NOT_FOUND,
  VALIDATION_FAILED,
} from '../api/errors';
import {
  DECISION_TIMEOUT_MS,
  REVIEWER_STORAGE_KEY,
} from '../components/ApprovalPanel';
import { json, makeRun, page, problem, renderApp } from '../test/support';

const RUN = makeRun({ status: 'awaiting_approval' });
const ROUTE = `/runs/${RUN.id}`;
const HELD = {
  ...RUN,
  events: [],
  result: 'the answer',
  evaluation: {
    passed: false,
    score: 0.425,
    reasons: ['too short', 'no tests'],
  },
};
const APPROVED = {
  ...makeRun({ status: 'succeeded' }),
  events: [],
  result: 'the answer',
  evaluation: HELD.evaluation,
  decision: {
    decision: 'approved',
    reviewer: 'other',
    decidedAt: '2026-01-01T00:00:09Z',
    comment: 'looks fine',
  },
};

type Handler = (init: RequestInit | undefined) => Response | Promise<Response>;

function setup(detail: () => unknown, decide: Handler = () => json(RUN)) {
  const mock = vi.fn<typeof fetch>();
  mock.mockImplementation(async (input, init) => {
    const url = String(input);
    if (url.endsWith('/decision')) return decide(init);
    if (url.includes('/runs?')) return json(page([]));
    return json(detail());
  });
  return { mock, ...renderApp(mock, ROUTE) };
}

const decisions = (mock: ReturnType<typeof setup>['mock']) =>
  mock.mock.calls.filter(([url]) => String(url).endsWith('/decision'));
const detailGets = (mock: ReturnType<typeof setup>['mock']) =>
  mock.mock.calls.filter(([url]) => String(url).endsWith(RUN.id));

const reviewer = () => screen.getByLabelText('Reviewer') as HTMLInputElement;
const approve = () =>
  screen.getByRole('button', { name: 'Approve' }) as HTMLButtonElement;
const reject = () =>
  screen.getByRole('button', { name: 'Reject' }) as HTMLButtonElement;

function enter(name: string, comment = '') {
  fireEvent.change(reviewer(), { target: { value: name } });
  fireEvent.change(screen.getByLabelText('Comment'), {
    target: { value: comment },
  });
}

async function openHeld(decide?: Handler) {
  const view = setup(() => HELD, decide);
  await screen.findByRole('form', { name: 'Approval' });
  return view;
}

beforeEach(() => localStorage.clear());
afterEach(() => {
  vi.useRealTimers();
  vi.restoreAllMocks();
});

describe('run detail evaluation and result', () => {
  it('rendersTheScoreAsAPercentagePassedAndEachReason', async () => {
    setup(() => HELD);

    expect(await screen.findByText('42.5%')).toBeTruthy();
    expect(screen.getByText('no')).toBeTruthy();
    const reasons = screen.getByRole('list', { name: 'Reasons' });
    expect(reasons.textContent).toBe('too shortno tests');
  });

  it('rendersAFencedReasonAsACodeBlock', async () => {
    const evaluation = { ...HELD.evaluation, reasons: ['see\n```js\nx\n```'] };
    setup(() => ({ ...HELD, evaluation }));

    const reasons = await screen.findByRole('list', { name: 'Reasons' });

    const block = within(reasons).getByRole('figure', { name: 'js' });
    expect(block.querySelector('pre')?.textContent).toBe('x');
  });

  it('rendersResultContainingMarkupAsPlainText', async () => {
    const markup = '<script>alert(1)</script><b>x</b>';
    const { container } = setup(() => ({ ...HELD, result: markup }));

    const result = await screen.findByLabelText('Result');

    expect(result.textContent).toBe(markup);
    expect(container.querySelector('script')).toBeNull();
    expect(container.querySelector('b')).toBeNull();
  });

  it('showsTheApprovalPanelOnlyWhileAwaitingApproval', async () => {
    const held = setup(() => HELD);
    expect(await screen.findByRole('form', { name: 'Approval' })).toBeTruthy();
    held.unmount();

    setup(() => APPROVED);
    await screen.findByText('Approved by other');
    expect(screen.queryByRole('form', { name: 'Approval' })).toBeNull();
  });

  it('showsWhoDecidedWhatWhenAndTheComment', async () => {
    setup(() => APPROVED);

    expect(await screen.findByText('Approved by other')).toBeTruthy();
    expect(screen.getByText('looks fine')).toBeTruthy();
    const time = document.querySelector(
      'time[datetime="2026-01-01T00:00:09Z"]',
    );
    expect(time).not.toBeNull();
  });
});

describe('approval panel', () => {
  it('approveSendsOneRequestWithReviewerAndCommentEvenOnADoubleClick', async () => {
    const { mock } = await openHeld();
    enter('alice', 'ok');

    act(() => {
      fireEvent.click(approve());
      fireEvent.click(approve());
      fireEvent.click(reject());
    });

    await waitFor(() => expect(decisions(mock)).toHaveLength(1));
    const init = decisions(mock)[0]![1];
    expect(init?.method).toBe('POST');
    expect(JSON.parse(String(init?.body))).toEqual({
      decision: 'approved',
      reviewer: 'alice',
      comment: 'ok',
    });
  });

  it('rejectSendsRejected', async () => {
    const { mock } = await openHeld();
    enter('alice');

    fireEvent.click(reject());

    await waitFor(() => expect(decisions(mock)).toHaveLength(1));
    expect(JSON.parse(String(decisions(mock)[0]![1]?.body))).toEqual({
      decision: 'rejected',
      reviewer: 'alice',
    });
  });

  it('pressingEnterInTheReviewerSendsNoRequest', async () => {
    const { mock } = await openHeld();
    enter('alice');

    // jsdom does not turn Enter into a submit, so submit stands in for it.
    fireEvent.submit(screen.getByRole('form', { name: 'Approval' }));

    expect(decisions(mock)).toHaveLength(0);
  });

  it('disablesBothButtonsUntilTheReviewerIsValid', async () => {
    await openHeld();

    for (const invalid of ['', 'a b', ' alice', 'a'.repeat(65)]) {
      enter(invalid);
      expect([approve().disabled, reject().disabled]).toEqual([true, true]);
    }
    enter('alice');
    expect([approve().disabled, reject().disabled]).toEqual([false, false]);
  });

  it('conflictShowsAlreadyDecidedAndRefetchesTheRun', async () => {
    let decided = false;
    const mock = vi.fn<typeof fetch>();
    mock.mockImplementation(async (input) => {
      const url = String(input);
      if (url.endsWith('/decision')) {
        decided = true;
        return problem(RUN_NOT_AWAITING_APPROVAL, 409);
      }
      if (url.includes('/runs?')) return json(page([]));
      return json(decided ? APPROVED : HELD);
    });
    renderApp(mock, ROUTE);
    await screen.findByRole('form', { name: 'Approval' });
    enter('alice');

    fireEvent.click(approve());

    expect((await screen.findByRole('alert')).textContent).toBe(
      'Already decided',
    );
    expect(await screen.findByText('Approved by other')).toBeTruthy();
    expect(screen.queryByRole('form', { name: 'Approval' })).toBeNull();
  });

  it('approvalShowsTheForbiddenTextOn403', async () => {
    const mock = vi.fn<typeof fetch>();
    mock.mockImplementation(async (input) => {
      const url = String(input);
      if (url.endsWith('/decision')) return problem(FORBIDDEN, 403);
      if (url.includes('/runs?')) return json(page([]));
      return json(HELD);
    });
    renderApp(mock, ROUTE);
    await screen.findByRole('form', { name: 'Approval' });
    enter('alice');

    fireEvent.click(approve());

    expect((await screen.findByRole('alert')).textContent).toBe(
      "The dashboard's API key is not allowed to do this",
    );
  });

  it('conflictStillShowsAlreadyDecidedWhenTheStreamUnmountedThePanelFirst', async () => {
    let decided = false;
    let release: () => void = () => {};
    const gate = new Promise<void>((resolve) => (release = resolve));
    const mock = vi.fn<typeof fetch>();
    mock.mockImplementation(async (input) => {
      const url = String(input);
      if (url.endsWith('/decision')) {
        await gate;
        return problem(RUN_NOT_AWAITING_APPROVAL, 409);
      }
      if (url.includes('/runs?')) return json(page([]));
      return json(decided ? APPROVED : HELD);
    });
    const { streams } = renderApp(mock, ROUTE);
    await screen.findByRole('form', { name: 'Approval' });
    enter('alice');
    fireEvent.click(approve());

    decided = true;
    act(() => streams[0]!.emit('run', APPROVED));
    await waitFor(() =>
      expect(screen.queryByRole('form', { name: 'Approval' })).toBeNull(),
    );
    release();

    expect((await screen.findByRole('alert')).textContent).toBe(
      'Already decided',
    );
  });

  it('validationErrorWithoutReadableFieldsShowsTheErrorMessage', async () => {
    await openHeld(() => problem(VALIDATION_FAILED, 400));
    enter('alice');

    fireEvent.click(approve());

    expect((await screen.findByRole('alert')).textContent).toBeTruthy();
  });

  it('validationErrorShowsTheFieldMessage', async () => {
    const { mock } = await openHeld(() =>
      problem(VALIDATION_FAILED, 400, {
        errors: [
          { field: 'comment', message: 'must not contain NUL characters' },
        ],
      }),
    );
    enter('alice', 'bad');

    fireEvent.click(approve());

    const message = await screen.findByText('must not contain NUL characters');
    expect(message.closest('#comment-errors')).not.toBeNull();
    expect(screen.getByLabelText('Comment').getAttribute('aria-invalid')).toBe(
      'true',
    );
    expect(detailGets(mock)).toHaveLength(1);
  });

  it('notFoundShowsRunNotFound', async () => {
    const { mock } = await openHeld(() => problem(RUN_NOT_FOUND, 404));
    enter('alice');

    fireEvent.click(approve());

    expect((await screen.findByRole('alert')).textContent).toBe(
      'Run not found',
    );
    expect(detailGets(mock)).toHaveLength(1);
  });

  it('unexpectedDecisionResponseShowsUnexpectedResponseAndRefetches', async () => {
    const { mock } = await openHeld(() => json({}));
    enter('alice');

    fireEvent.click(approve());

    expect((await screen.findByRole('alert')).textContent).toBe(
      'Unexpected response',
    );
    await waitFor(() => expect(detailGets(mock)).toHaveLength(2));
  });

  it('timeoutShowsTheUnreachableMessageAndRefetches', async () => {
    const { mock } = await openHeld(
      (init) =>
        new Promise<Response>((_resolve, rejectRequest) => {
          init?.signal?.addEventListener('abort', () =>
            rejectRequest(new DOMException('aborted', 'AbortError')),
          );
        }),
    );
    enter('alice', 'keep me');
    vi.useFakeTimers();

    fireEvent.click(approve());
    await act(() => vi.advanceTimersByTimeAsync(DECISION_TIMEOUT_MS));

    expect(screen.getByRole('alert').textContent).toBe(
      'Could not reach the control plane (or the request timed out)',
    );
    expect(detailGets(mock)).toHaveLength(2);
    expect(
      (screen.getByLabelText('Comment') as HTMLTextAreaElement).value,
    ).toBe('keep me');
    expect(approve().disabled).toBe(false);
  });
});

describe('remembered reviewer', () => {
  it('prefillsTheRememberedReviewer', async () => {
    localStorage.setItem(REVIEWER_STORAGE_KEY, 'alice');

    await openHeld();

    expect(reviewer().value).toBe('alice');
  });

  it('ignoresAStoredReviewerThatDoesNotMatchThePattern', async () => {
    localStorage.setItem(REVIEWER_STORAGE_KEY, 'a b');

    await openHeld();

    expect(reviewer().value).toBe('');
  });

  it('savesTheReviewerOnlyAfterASuccessfulDecision', async () => {
    let status = 409;
    await openHeld(() =>
      status === 409 ? problem(RUN_NOT_AWAITING_APPROVAL, 409) : json(RUN),
    );
    enter('alice');

    fireEvent.click(approve());
    await screen.findByRole('alert');
    expect(localStorage.getItem(REVIEWER_STORAGE_KEY)).toBeNull();

    status = 200;
    fireEvent.click(approve());
    await waitFor(() =>
      expect(localStorage.getItem(REVIEWER_STORAGE_KEY)).toBe('alice'),
    );
  });

  it('worksWhenStorageThrows', async () => {
    vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
      throw new DOMException('denied', 'SecurityError');
    });
    vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
      throw new DOMException('denied', 'SecurityError');
    });
    const { mock } = await openHeld();
    enter('alice');

    fireEvent.click(approve());

    await waitFor(() => expect(decisions(mock)).toHaveLength(1));
    await waitFor(() => expect(detailGets(mock)).toHaveLength(2));
    expect(screen.queryByRole('alert')).toBeNull();
  });
});
