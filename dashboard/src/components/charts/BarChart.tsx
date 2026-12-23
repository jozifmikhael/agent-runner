import { DataTable } from '../ui/DataTable';
import styles from './BarChart.module.css';

export type Tone = 'ok' | 'danger' | 'muted' | 'accent' | 'faded';

export interface Series {
  label: string;
  tone: Tone;
  /** One per category. */
  values: readonly number[];
}

interface BarChartProps {
  title: string;
  categoryHeading: string;
  categories: readonly string[];
  bars: readonly Series[];
  layout: 'stacked' | 'grouped';
  line?: Series;
  /** Spread evenly under the plot. */
  axisLabels: readonly string[];
  formatValue: (value: number) => string;
}

const SLOT_WIDTH = 10;
const BARS_WIDTH = 8;
const PLOT_HEIGHT = 100;

/** Negative and non-finite values count as zero, so none of them reaches the SVG. */
function safe(value: number | undefined): number {
  return value !== undefined && Number.isFinite(value) && value > 0 ? value : 0;
}

export function BarChart({
  title,
  categoryHeading,
  categories,
  bars,
  layout,
  line,
  axisLabels,
  formatValue,
}: BarChartProps) {
  const series = line ? [...bars, line] : bars;
  const stacked = layout === 'stacked';
  const totals = categories.map((_, index) =>
    bars.reduce((sum, { values }) => sum + safe(values[index]), 0),
  );
  const tallest = series
    .flatMap(({ values }) => values.map(safe))
    .concat(stacked ? totals : [])
    .reduce((max, value) => Math.max(max, value), 0);
  // A sum of huge counts can overflow to Infinity, which would turn every height into NaN.
  const max = Math.min(tallest, Number.MAX_VALUE);
  const heightOf = (value: number) =>
    max === 0 ? 0 : (Math.min(value, max) / max) * PLOT_HEIGHT;
  const barWidth = stacked ? BARS_WIDTH : BARS_WIDTH / bars.length;
  const gutter = (SLOT_WIDTH - BARS_WIDTH) / 2;
  const summaryOf = (index: number) =>
    `${categories[index]}: ${series
      .map(
        ({ label, values }) => `${label} ${formatValue(safe(values[index]))}`,
      )
      .join(', ')}`;

  return (
    <figure className={styles.chart}>
      <figcaption className={styles.heading}>{title}</figcaption>
      <ul className={styles.legend} aria-hidden="true">
        {series.map(({ label, tone }) => (
          <li key={label}>
            <span
              className={`${line?.label === label ? styles.lineKey : styles.key} ${styles[tone]}`}
            />
            {label}
          </li>
        ))}
      </ul>
      <p className={styles.peak}>Peak: {formatValue(max)}</p>
      <svg
        role="img"
        className={styles.plot}
        viewBox={`0 0 ${categories.length * SLOT_WIDTH} ${PLOT_HEIGHT}`}
        preserveAspectRatio="none"
      >
        <title>{title}</title>
        {categories.map((_, index) => {
          let below = 0;
          return (
            <g key={index}>
              {bars.map(({ label, tone, values }, position) => {
                const value = safe(values[index]);
                const height = heightOf(value);
                const bottom = stacked ? heightOf(below) : 0;
                const top = stacked ? heightOf(below + value) : height;
                below += value;
                return (
                  <rect
                    key={label}
                    data-series={label}
                    className={styles[tone]}
                    x={
                      index * SLOT_WIDTH +
                      gutter +
                      (stacked ? 0 : position * barWidth)
                    }
                    y={PLOT_HEIGHT - top}
                    width={barWidth}
                    height={top - bottom}
                  />
                );
              })}
              {/* The whole slot answers the pointer, however short its bars are. */}
              <rect
                className={styles.hit}
                x={index * SLOT_WIDTH}
                y={0}
                width={SLOT_WIDTH}
                height={PLOT_HEIGHT}
              >
                <title>{summaryOf(index)}</title>
              </rect>
            </g>
          );
        })}
        {line && (
          <polyline
            className={styles.line}
            points={categories
              .map(
                (_, index) =>
                  `${index * SLOT_WIDTH + SLOT_WIDTH / 2},${PLOT_HEIGHT - heightOf(safe(line.values[index]))}`,
              )
              .join(' ')}
          />
        )}
      </svg>
      <div
        className={`${styles.axis} ${stacked ? styles.ends : ''}`}
        aria-hidden="true"
      >
        {axisLabels.map((label, index) => (
          <span key={index}>{label}</span>
        ))}
      </div>
      <div className={styles.hidden}>
        <DataTable caption={title}>
          <thead>
            <tr>
              <th scope="col">{categoryHeading}</th>
              {series.map(({ label }) => (
                <th key={label} scope="col">
                  {label}
                </th>
              ))}
            </tr>
          </thead>
          <tbody>
            {categories.map((category, index) => (
              <tr key={index}>
                <th scope="row">{category}</th>
                {series.map(({ label, values }) => (
                  <td key={label}>{formatValue(safe(values[index]))}</td>
                ))}
              </tr>
            ))}
          </tbody>
        </DataTable>
      </div>
    </figure>
  );
}
