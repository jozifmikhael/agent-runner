import { describe, expect, it } from 'vitest';
import { hasHiddenCharacters } from './hiddenCharacters';

const LONG_TEXT_LENGTH = 100_000;

describe('hasHiddenCharacters', () => {
  it.each([
    ['right-to-left override', '\u202e'],
    ['bidi isolate', '\u2066'],
    ['zero-width space', '\u200b'],
    ['byte order mark', '\ufeff'],
    ['tag character', '\u{e0041}'],
    ['Hangul filler', '\u3164'],
    ['line separator', '\u2028'],
    ['paragraph separator', '\u2029'],
    ['interlinear annotation', '\ufff9'],
    ['escape', '\u001b'],
    ['C1 control', '\u009b'],
    ['lone CR', '\r'],
    ['emoji form selector after a letter', '\ufe0f'],
  ])('findsAHiddenCharacter (%s)', (_name, character) => {
    expect(hasHiddenCharacters(`echo a${character}b`)).toBe(true);
  });

  it.each([
    ['empty text', ''],
    ['tab and line ends', 'a\tb\nc\r\nd\r\n'],
    ['accents and other scripts', 'é ß 漢字 עברית'],
    ['emoji with a colour form', '⚠\ufe0f 😀'],
    ['keycap', '1\ufe0f\u20e3'],
  ])('ignoresVisibleText (%s)', (_name, text) => {
    expect(hasHiddenCharacters(text)).toBe(false);
  });

  it('findsAHiddenCharacterAtTheEndOfALongText', () => {
    const text = '\r\n'.repeat(LONG_TEXT_LENGTH / 2);

    expect(hasHiddenCharacters(text)).toBe(false);
    expect(hasHiddenCharacters(`${text}\r`)).toBe(true);
  });
});
