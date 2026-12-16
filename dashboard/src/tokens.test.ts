// @vitest-environment node
import css from './tokens.css?raw';
import { describe, expect, it } from 'vitest';

const MIN_CONTRAST = 4.5;
const TOKEN_NAMES = [
  'surface',
  'surface-raised',
  'text',
  'muted',
  'border',
  'accent',
  'danger',
  'ok',
  'warn',
  'focus',
];
const DARK_BLOCK =
  /@media \(prefers-color-scheme: dark\) \{\s*:root \{([^}]*)\}/;

function tokensIn(block: string): Map<string, string> {
  return new Map(
    [...block.matchAll(/--([\w-]+):\s*(#[0-9a-fA-F]{6});/g)].map((match) => [
      match[1]!,
      match[2]!,
    ]),
  );
}

function luminance(hex: string): number {
  const [r, g, b] = [1, 3, 5].map((start) => {
    const channel = parseInt(hex.slice(start, start + 2), 16) / 255;
    return channel <= 0.03928
      ? channel / 12.92
      : ((channel + 0.055) / 1.055) ** 2.4;
  });
  return 0.2126 * r! + 0.7152 * g! + 0.0722 * b!;
}

function contrast(a: string, b: string): number {
  const [light, dark] = [luminance(a), luminance(b)].sort((x, y) => y - x);
  return (light! + 0.05) / (dark! + 0.05);
}

describe('design tokens', () => {
  const light = tokensIn(css.replace(DARK_BLOCK, ''));
  const dark = new Map([
    ...light,
    ...tokensIn(DARK_BLOCK.exec(css)?.[1] ?? ''),
  ]);

  it.each([
    ['light', light],
    ['dark', dark],
  ])('textAndMutedMeetAaContrastInLightAndDark (%s)', (_name, tokens) => {
    for (const foreground of ['text', 'muted']) {
      for (const background of ['surface', 'surface-raised']) {
        expect(
          contrast(tokens.get(foreground)!, tokens.get(background)!),
        ).toBeGreaterThanOrEqual(MIN_CONTRAST);
      }
    }
  });

  it.each([
    ['light', (): Map<string, string> => light],
    [
      'dark',
      (): Map<string, string> => tokensIn(DARK_BLOCK.exec(css)?.[1] ?? ''),
    ],
  ])('definesEveryTokenInBothSets (%s)', (_name, tokensOf) => {
    expect([...tokensOf().keys()].sort()).toEqual([...TOKEN_NAMES].sort());
  });
});
