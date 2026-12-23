import { render, screen } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import type { RunStatus } from '../../api/types';
import styles from './StatusBadge.module.css';
import { RUN_STATUSES, StatusBadge } from './StatusBadge';

describe('status badge', () => {
  it.each(RUN_STATUSES)('statusBadgeLabelsEveryStatus (%s)', (status) => {
    render(<StatusBadge status={status} />);

    expect(screen.getByText(status)).toBeTruthy();
  });

  it.each(['paused', 'constructor'])(
    'statusBadgeShowsAnUnknownStatusAsText (%s)',
    (status) => {
      render(<StatusBadge status={status as RunStatus} />);

      expect(screen.getByText(status).className).toBe(
        `${styles.badge} ${styles.neutral}`,
      );
      expect(styles.neutral).not.toBe(styles.danger);
    },
  );
});
