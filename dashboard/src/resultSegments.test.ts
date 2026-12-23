import { describe, expect, it } from 'vitest';
import { MAX_SEGMENTS, resultSegments } from './resultSegments';

// Far above what a single pass needs, far below what a backtracking pattern would take.
const PARSE_BUDGET_MS = 1000;
const HOSTILE_LENGTH = 100_000;

const code = (text: string, language = '') => ({
  kind: 'code',
  language,
  text,
});
const prose = (text: string) => ({ kind: 'text', text });

describe('result segments', () => {
  it('splitsTextAndFencedCode', () => {
    expect(resultSegments('before\n```\n  x = 1\n\ny\n```\nafter')).toEqual([
      prose('before\n'),
      code('  x = 1\n\ny'),
      prose('after'),
    ]);
  });

  it('keepsLanguageLabel', () => {
    expect(resultSegments('```python\npass\n```')).toEqual([
      code('pass', 'python'),
    ]);
  });

  it('acceptsCarriageReturnLineEndings', () => {
    expect(resultSegments('```js\r\nlet a;\r\n```\r\nafter')).toEqual([
      code('let a;', 'js'),
      prose('after'),
    ]);
  });

  it('unclosedFenceRendersRestAsCode', () => {
    expect(resultSegments('intro\n```sh\nls\n\nrm x\n')).toEqual([
      prose('intro\n'),
      code('ls\n\nrm x\n', 'sh'),
    ]);
  });

  it('fenceFollowedByMoreThanOneWordStaysText', () => {
    const text = '```not a fence\nx';

    expect(resultSegments(text)).toEqual([prose(text)]);
  });

  it('inlineBackticksStayText', () => {
    const text = '```inline```\nx';

    expect(resultSegments(text)).toEqual([prose(text)]);
  });

  it('overlongLanguageWordStaysText', () => {
    const text = `\`\`\`${'a'.repeat(33)}\nx`;

    expect(resultSegments(text)).toEqual([prose(text)]);
  });

  it('fenceWithAWordDoesNotCloseABlock', () => {
    expect(resultSegments('```\n```js\n```')).toEqual([code('```js')]);
  });

  it('manyFencesAreCapped', () => {
    const block = '```\nb\n```\na\n';

    const segments = resultSegments(block.repeat(1000));

    expect(segments).toHaveLength(MAX_SEGMENTS);
    // Nothing is dropped: everything past the 100th block is in the one last segment.
    expect(segments[MAX_SEGMENTS - 1]).toEqual(
      prose(`a\n${block.repeat(900)}`),
    );
  });

  it('capHoldsWhenABlockWithLeadingTextWouldCrossIt', () => {
    const block = '```\nb\n```\na\n';

    const segments = resultSegments(`a\n${block.repeat(1000)}`);

    expect(segments).toHaveLength(MAX_SEGMENTS - 1);
  });

  it('hostileFenceLinesAreParsedQuickly', () => {
    const text = `\`\`\`${' '.repeat(HOSTILE_LENGTH)}\`x\n${'`'.repeat(HOSTILE_LENGTH)}`;
    const started = performance.now();

    const segments = resultSegments(text);

    expect(performance.now() - started).toBeLessThan(PARSE_BUDGET_MS);
    expect(segments).toEqual([prose(text)]);
  });
});
