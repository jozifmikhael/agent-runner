import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { CodeBlock } from './CodeBlock';

function mockClipboard(writeText: (text: string) => Promise<void>) {
  Object.defineProperty(navigator, 'clipboard', {
    value: { writeText },
    configurable: true,
  });
}

afterEach(() => {
  Reflect.deleteProperty(navigator, 'clipboard');
});

describe('code block', () => {
  it('codeBlockCopiesItsExactText', async () => {
    const writeText = vi.fn(async () => {});
    mockClipboard(writeText);
    const text = '  <b>exact</b>\n\ttext  ';
    render(<CodeBlock text={text} label="Result" />);

    fireEvent.click(screen.getByRole('button', { name: 'Copy' }));

    await waitFor(() => expect(writeText).toHaveBeenCalledWith(text));
    expect(screen.queryByRole('alert')).toBeNull();
    const figure = screen.getByRole('figure', { name: 'Result' });
    expect(figure.querySelector('pre')?.textContent).toBe(text);
  });

  it('codeBlockShowsCopyFailedWhenClipboardRejects', async () => {
    mockClipboard(async () => {
      throw new DOMException('denied', 'NotAllowedError');
    });
    render(<CodeBlock text="x" label="Result" />);

    fireEvent.click(screen.getByRole('button', { name: 'Copy' }));

    expect((await screen.findByRole('alert')).textContent).toBe('Copy failed');
  });

  it('codeBlockShowsCopyFailedWhenClipboardIsUnavailable', async () => {
    render(<CodeBlock text="x" label="Result" />);

    fireEvent.click(screen.getByRole('button', { name: 'Copy' }));

    expect((await screen.findByRole('alert')).textContent).toBe('Copy failed');
  });
});
