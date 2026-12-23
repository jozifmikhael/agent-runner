import { describe, expect, it } from 'vitest';
import { formatDuration, formatScore } from './format';

describe('formatScore', () => {
  it('formatScoreShowsAtMostOneDecimal', () => {
    expect(formatScore(0.425)).toBe('42.5%');
    expect(formatScore(0.8)).toBe('80%');
    expect(formatScore(0.575)).toBe('57.5%');
    expect(formatScore(0)).toBe('0%');
    expect(formatScore(1)).toBe('100%');
  });
});

describe('formatDuration', () => {
  it.each([
    [850, '850 ms'],
    [12_340, '12.3 s'],
    [125_000, '2m 5s'],
  ])('formatsDurationsByMagnitude (%s)', (millis, text) => {
    expect(formatDuration(millis)).toBe(text);
  });
});
