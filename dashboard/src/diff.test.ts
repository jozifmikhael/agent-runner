import { describe, expect, it } from 'vitest';
import { MAX_DIFF_LINES, diffLines } from './diff';

const numbered = (count: number) =>
  Array.from({ length: count }, (_, i) => `line ${i}`).join('\n');

describe('diffLines', () => {
  it('identicalTextHasNoChanges', () => {
    expect(diffLines('a\nb', 'a\nb')).toEqual([
      { kind: 'same', text: 'a' },
      { kind: 'same', text: 'b' },
    ]);
  });

  it('insertedAndRemovedLinesAreMarked', () => {
    expect(diffLines('a\nold\nb\nc', 'a\nb\nnew\nc')).toEqual([
      { kind: 'same', text: 'a' },
      { kind: 'removed', text: 'old' },
      { kind: 'same', text: 'b' },
      { kind: 'added', text: 'new' },
      { kind: 'same', text: 'c' },
    ]);
  });

  it('repeatedLinesAtBothEndsAreCountedOnce', () => {
    expect(diffLines('a\na', 'a\na\na')).toEqual([
      { kind: 'same', text: 'a' },
      { kind: 'same', text: 'a' },
      { kind: 'added', text: 'a' },
    ]);
  });

  it('emptyTextHasNoLines', () => {
    expect(diffLines('', 'a')).toEqual([{ kind: 'added', text: 'a' }]);
  });

  it('finalLineBreakIsNotALine', () => {
    expect(diffLines('a\n', 'a')).toEqual([{ kind: 'same', text: 'a' }]);
  });

  it('diffOverLimitReturnsNull', () => {
    const atLimit = `${numbered(MAX_DIFF_LINES)}\n`;
    const over = numbered(MAX_DIFF_LINES + 1);

    expect(diffLines(atLimit, atLimit)).toHaveLength(MAX_DIFF_LINES);
    expect(diffLines(over, 'a')).toBeNull();
    expect(diffLines('a', over)).toBeNull();
  });
});
