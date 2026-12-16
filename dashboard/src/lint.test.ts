// @vitest-environment node
import { ESLint } from 'eslint';
import { describe, expect, it } from 'vitest';
import indexHtml from '../index.html?raw';

const stylesheets = import.meta.glob<string>('./**/*.css', {
  query: '?raw',
  import: 'default',
  eager: true,
});

describe('eslint config', () => {
  it('rejectsDangerouslySetInnerHTML', async () => {
    const eslint = new ESLint();
    const source = `export const X = () => <div dangerouslySetInnerHTML={{ __html: 'x' }} />;\n`;

    const [result] = await eslint.lintText(source, {
      filePath: 'src/Unsafe.tsx',
    });

    expect(result?.messages.map((message) => message.ruleId)).toContain(
      'no-restricted-syntax',
    );
  });

  it('acceptsPlainTextChildren', async () => {
    const eslint = new ESLint();
    const source = `export const X = () => <div>{'x'}</div>;\n`;

    const [result] = await eslint.lintText(source, {
      filePath: 'src/Safe.tsx',
    });

    expect(result?.messages).toEqual([]);
  });
});

describe('asset sources', () => {
  const FOREIGN_HOST =
    /https?:\/\/|url\(\s*['"]?\/\/|@import|(?:src|href)=["']?\/\//;

  it('noAssetIsLoadedFromAnotherHost', () => {
    const sources = { 'index.html': indexHtml, ...stylesheets };

    const offenders = Object.entries(sources)
      .filter(([, text]) => FOREIGN_HOST.test(text))
      .map(([path]) => path);

    expect(Object.keys(stylesheets).length).toBeGreaterThan(0);
    expect(offenders).toEqual([]);
  });
});
