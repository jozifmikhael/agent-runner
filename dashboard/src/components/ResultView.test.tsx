import { fireEvent, render, screen } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import { ResultView } from './ResultView';

const FENCED = 'before\n```js\nlet a = 1;\n```\nafter';

describe('result view', () => {
  it('resultHtmlRendersAsText', () => {
    const text = '<img src=x onerror=alert(1)>\n```\n<b>x</b>\n```';

    const { container } = render(<ResultView text={text} />);

    expect(screen.getByText('<img src=x onerror=alert(1)>')).toBeTruthy();
    expect(container.querySelector('pre')?.textContent).toBe('<b>x</b>');
    expect(container.querySelector('img, b')).toBeNull();
  });

  it('markdownImageLoadsNothing', () => {
    const text = '![x](https://example.invalid/x.png)';

    const { container } = render(<ResultView text={text} />);

    expect(container.textContent).toBe(text);
    expect(container.querySelector('img')).toBeNull();
  });

  it('javascriptLinkRendersNoAnchor', () => {
    const text = '[x](javascript:alert(1))';

    const { container } = render(<ResultView text={text} />);

    expect(container.textContent).toBe(text);
    expect(container.querySelector('a')).toBeNull();
  });

  it('rawToggleShowsExactText', () => {
    render(<ResultView text={FENCED} />);

    fireEvent.click(screen.getByRole('button', { name: 'Show raw' }));

    const raw = screen.getByRole('figure', { name: 'Raw' });
    expect(raw.querySelector('pre')?.textContent).toBe(FENCED);
    expect(screen.queryByRole('figure', { name: 'js' })).toBeNull();
    expect(screen.getAllByRole('button', { name: 'Copy' })).toHaveLength(1);
  });

  it('rawToggleSwitchesBackToTheBlocks', () => {
    render(<ResultView text={FENCED} />);
    const toggle = screen.getByRole('button', { name: 'Show raw' });

    fireEvent.click(toggle);
    expect(toggle.getAttribute('aria-pressed')).toBe('true');
    fireEvent.click(toggle);

    expect(toggle.getAttribute('aria-pressed')).toBe('false');
    expect(screen.getByRole('figure', { name: 'js' })).toBeTruthy();
    expect(screen.queryByRole('figure', { name: 'Raw' })).toBeNull();
  });

  it('fencedCodeHasCopyButton', () => {
    render(<ResultView text={FENCED} />);

    const block = screen.getByRole('figure', { name: 'js' });

    expect(block.querySelector('pre')?.textContent).toBe('let a = 1;');
    expect(block.querySelector('button')?.textContent).toBe('Copy');
  });

  it('unlabelledFenceIsNamedCode', () => {
    render(<ResultView text={'```\nx\n```'} />);

    expect(screen.getByRole('figure', { name: 'Code' })).toBeTruthy();
  });

  it('textWithoutCodeHasNoRawToggle', () => {
    render(<ResultView text="just words" />);

    expect(screen.queryByRole('button')).toBeNull();
  });
});
