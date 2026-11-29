// @vitest-environment node
import { ESLint } from 'eslint';
import { describe, expect, it } from 'vitest';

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
