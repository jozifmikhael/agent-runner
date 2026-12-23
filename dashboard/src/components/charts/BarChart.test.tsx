import { render, screen, within } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import { BarChart } from './BarChart';

function renderChart(values: number[], others?: number[]) {
  const categories = values.map((_, index) => `c${index}`);
  return render(
    <BarChart
      title="Chart"
      categoryHeading="Category"
      categories={categories}
      layout="stacked"
      bars={[
        { label: 'First', tone: 'ok', values },
        ...(others
          ? [{ label: 'Second', tone: 'danger' as const, values: others }]
          : []),
      ]}
      axisLabels={categories}
      formatValue={String}
    />,
  );
}

const barsOf = (container: HTMLElement, series: string) =>
  [...container.querySelectorAll(`rect[data-series="${series}"]`)].map(
    (rect) => [rect.getAttribute('y'), rect.getAttribute('height')],
  );

describe('bar chart', () => {
  it('chartIsAnImageNamedByItsTitle', () => {
    renderChart([1]);

    expect(screen.getByRole('img', { name: 'Chart' })).toBeTruthy();
  });

  it('negativeValueClampsToZero', () => {
    const { container } = renderChart([-5, 10, NaN, Infinity]);

    expect(barsOf(container, 'First')).toEqual([
      ['100', '0'],
      ['0', '100'],
      ['100', '0'],
      ['100', '0'],
    ]);
  });

  it('stacksEachBarOnTheOnesBelowIt', () => {
    const { container } = renderChart([3, 1], [1, 0]);

    expect(barsOf(container, 'First')).toEqual([
      ['25', '75'],
      ['75', '25'],
    ]);
    expect(barsOf(container, 'Second')).toEqual([
      ['0', '25'],
      ['75', '0'],
    ]);
  });

  it('overflowingStackStaysWithinThePlot', () => {
    const { container } = renderChart([1e308], [1e308]);

    const attributes = [...barsOf(container, 'First')].concat(
      barsOf(container, 'Second'),
    );
    expect(attributes.flat().filter((value) => value === 'NaN')).toEqual([]);
  });

  it('rendersHiddenDataTable', () => {
    renderChart([3, 1], [1, 0]);

    const table = screen.getByRole('table', { name: 'Chart' });
    const cells = within(table)
      .getAllByRole('row')
      .map((row) => [...row.children].map((cell) => cell.textContent));
    expect(cells).toEqual([
      ['Category', 'First', 'Second'],
      ['c0', '3', '1'],
      ['c1', '1', '0'],
    ]);
    expect(table.parentElement?.className).toContain('hidden');
  });
});
