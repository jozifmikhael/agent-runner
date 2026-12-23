/**
 * Characters a reader cannot see but a paste keeps: bidi controls, zero-width characters,
 * control characters and a CR that does not belong to a CRLF. Tab and line ends show as
 * expected, and U+FE0F only picks an emoji's colour form.
 */
const HIDDEN =
  /(?![\t\n\r]|\u{FE0F})[\p{Cc}\p{Cf}\p{Zl}\p{Zp}\p{Default_Ignorable_Code_Point}]|\r(?!\n)/u;

export function hasHiddenCharacters(text: string): boolean {
  return HIDDEN.test(text);
}
