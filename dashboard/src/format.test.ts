import { describe, expect, it } from 'vitest';
import { formatScore } from './format';

describe('formatScore', () => {
  it('formatScoreShowsAtMostOneDecimal', () => {
    expect(formatScore(0.425)).toBe('42.5%');
    expect(formatScore(0.8)).toBe('80%');
    expect(formatScore(0.575)).toBe('57.5%');
    expect(formatScore(0)).toBe('0%');
    expect(formatScore(1)).toBe('100%');
  });
});
