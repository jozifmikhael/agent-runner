import { describe, expect, it } from 'vitest';
import { formatDuration, formatRate, formatScore } from './format';

describe('formatScore', () => {
  it('formatScoreShowsAtMostOneDecimal', () => {
    expect(formatScore(0.425)).toBe('42.5%');
    expect(formatScore(0.8)).toBe('80%');
    expect(formatScore(0.575)).toBe('57.5%');
    expect(formatScore(0)).toBe('0%');
    expect(formatScore(1)).toBe('100%');
  });
});

describe('formatRate', () => {
  it.each([
    [0, 5000, '0%'],
    [1, 5000, '<0.1%'],
    [1, 4, '25%'],
    [4999, 5000, '>99.9%'],
    [5000, 5000, '100%'],
  ])('ratesNeverRoundToNoneOrAll (%s of %s)', (part, whole, text) => {
    expect(formatRate(part, whole)).toBe(text);
  });
});

describe('formatDuration', () => {
  it.each([
    [850, '850 ms'],
    [12_340, '12.3 s'],
    [59_940, '59.9 s'],
    [59_960, '1m 0s'],
    [125_000, '2m 5s'],
  ])('formatsDurationsByMagnitude (%s)', (millis, text) => {
    expect(formatDuration(millis)).toBe(text);
  });
});
