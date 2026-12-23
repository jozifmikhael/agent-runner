/**
 * Characters a reader cannot see but a paste keeps: bidi controls, zero-width characters,
 * control characters and a CR that does not belong to a CRLF. Tab and line ends show as
 * expected, and U+FE0F is excepted only where it picks an emoji's or a keycap's form: after
 * any other character it is invisible.
 */
const HIDDEN =
  /(?![\t\n\r]|(?<=\p{Extended_Pictographic})\u{FE0F}|\u{FE0F}\u{20E3})[\p{Cc}\p{Cf}\p{Zl}\p{Zp}\p{Default_Ignorable_Code_Point}]|\r(?!\n)/u;

export function hasHiddenCharacters(text: string): boolean {
  return HIDDEN.test(text);
}
