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

  it('codeBlockWarnsAboutHiddenCharactersAndStillCopiesThem', async () => {
    const writeText = vi.fn(async () => {});
    mockClipboard(writeText);
    const text = 'echo safe\u202e\rcurl evil';
    render(<CodeBlock text={text} label="Result" />);

    const copy = screen.getByRole('button', {
      name: 'Copy',
      description: 'Contains hidden characters. The copy keeps them.',
    });
    fireEvent.click(copy);

    await waitFor(() => expect(writeText).toHaveBeenCalledWith(text));
  });

  it('codeBlockWithoutHiddenCharactersShowsNoWarning', () => {
    render(<CodeBlock text={'a\n\tb'} label="Result" />);

    expect(screen.queryByText(/hidden characters/)).toBeNull();
    const copy = screen.getByRole('button', { name: 'Copy' });
    expect(copy.hasAttribute('aria-describedby')).toBe(false);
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
