export const MAX_SEGMENTS = 200;
const FENCE = '```';
// Bounded and anchored, and applied to a trimmed string, so it cannot backtrack on hostile text.
const LANGUAGE = /^[\w+#.-]{0,32}$/;

export type Segment =
  | { kind: 'text'; text: string }
  | { kind: 'code'; language: string; text: string };

interface Fence {
  start: number;
  contentStart: number;
  language: string;
}

/** Splits model output on fenced blocks in one pass over its lines. */
export function resultSegments(text: string): Segment[] {
  const segments: Segment[] = [];
  let textStart = 0;
  let open: Fence | null = null;

  const pushText = (end: number) => {
    if (end > textStart) {
      segments.push({ kind: 'text', text: text.slice(textStart, end) });
    }
  };
  const pushCode = (fence: Fence, content: string) => {
    segments.push({ kind: 'code', language: fence.language, text: content });
  };

  for (let lineStart = 0, next = 0; lineStart < text.length; lineStart = next) {
    const newline = text.indexOf('\n', lineStart);
    next = newline === -1 ? text.length : newline + 1;
    if (!text.startsWith(FENCE, lineStart)) continue;
    const rest = text.slice(lineStart + FENCE.length, next).trim();

    if (open === null) {
      if (!LANGUAGE.test(rest)) continue;
      // Two slots for this block and its leading text, one kept for the remainder.
      const needed = lineStart > textStart ? 2 : 1;
      if (segments.length + needed >= MAX_SEGMENTS) break;
      open = { start: lineStart, contentStart: next, language: rest };
    } else if (rest === '') {
      pushText(open.start);
      // The line break before the closing fence belongs to the fence.
      const content = text.slice(open.contentStart, lineStart);
      pushCode(open, content.replace(/\r?\n$/, ''));
      open = null;
      textStart = next;
    }
  }

  if (open !== null) {
    pushText(open.start);
    pushCode(open, text.slice(open.contentStart));
  } else {
    pushText(text.length);
  }
  return segments;
}
