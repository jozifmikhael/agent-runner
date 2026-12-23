export const MAX_DIFF_LINES = 2000;

export interface DiffLine {
  kind: 'same' | 'added' | 'removed';
  text: string;
}

/** A final line break ends the last line rather than opening an empty one. */
function toLines(text: string): string[] {
  return text === '' ? [] : text.replace(/\n$/, '').split('\n');
}

/** Table cell (i, j): the LCS length of a[i..] and b[j..]; it never exceeds MAX_DIFF_LINES. */
function lcsTable(a: readonly string[], b: readonly string[]): Uint16Array {
  const width = b.length + 1;
  const table = new Uint16Array((a.length + 1) * width);
  for (let i = a.length - 1; i >= 0; i--) {
    for (let j = b.length - 1; j >= 0; j--) {
      table[i * width + j] =
        a[i] === b[j]
          ? table[(i + 1) * width + j + 1]! + 1
          : Math.max(table[(i + 1) * width + j]!, table[i * width + j + 1]!);
    }
  }
  return table;
}

function lcsDiff(a: readonly string[], b: readonly string[]): DiffLine[] {
  const table = lcsTable(a, b);
  const width = b.length + 1;
  const lines: DiffLine[] = [];
  let i = 0;
  let j = 0;
  while (i < a.length || j < b.length) {
    if (i < a.length && j < b.length && a[i] === b[j]) {
      lines.push({ kind: 'same', text: a[i]! });
      i++;
      j++;
    } else if (
      j === b.length ||
      (i < a.length && table[(i + 1) * width + j]! >= table[i * width + j + 1]!)
    ) {
      lines.push({ kind: 'removed', text: a[i++]! });
    } else {
      lines.push({ kind: 'added', text: b[j++]! });
    }
  }
  return lines;
}

/** Line diff from `a` to `b`, or null when either side is too long to compare. */
export function diffLines(a: string, b: string): DiffLine[] | null {
  const left = toLines(a);
  const right = toLines(b);
  if (left.length > MAX_DIFF_LINES || right.length > MAX_DIFF_LINES) {
    return null;
  }
  // Attempts mostly agree: only the part between the shared ends needs the table.
  let start = 0;
  const shared = Math.min(left.length, right.length);
  while (start < shared && left[start] === right[start]) start++;
  let end = 0;
  while (
    end < shared - start &&
    left[left.length - 1 - end] === right[right.length - 1 - end]
  ) {
    end++;
  }
  const same = (text: string): DiffLine => ({ kind: 'same', text });
  return [
    ...left.slice(0, start).map(same),
    ...lcsDiff(
      left.slice(start, left.length - end),
      right.slice(start, right.length - end),
    ),
    ...left.slice(left.length - end).map(same),
  ];
}
