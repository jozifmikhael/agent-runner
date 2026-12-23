// Mirrors `TaskTag.PATTERN` and `TextLimits.MAX_TAGS` in the control plane.
const TAG_PATTERN = /^[a-z0-9][a-z0-9-]{0,31}$/;
export const MAX_TAGS = 10;
export const TAG_MAX_LENGTH = 32;
const SEPARATORS = /[,\s]+/;

export function isValidTag(tag: string): boolean {
  return TAG_PATTERN.test(tag);
}

/** The tags typed into one field, lowercased, with what is wrong with them. */
export function parseTags(text: string): { tags: string[]; errors: string[] } {
  const tags = text.toLowerCase().split(SEPARATORS).filter(Boolean);
  const errors = tags
    .filter((tag) => !isValidTag(tag))
    .map(
      (tag) =>
        `Invalid tag "${tag}": use 1 to ${TAG_MAX_LENGTH} lowercase letters, digits or hyphens, starting with a letter or digit`,
    );
  if (tags.length > MAX_TAGS) errors.push(`At most ${MAX_TAGS} tags`);
  const repeated = new Set(tags.filter((tag, i) => tags.indexOf(tag) !== i));
  errors.push(...[...repeated].map((tag) => `Duplicate tag "${tag}"`));
  return { tags, errors: [...new Set(errors)] };
}
