import { render, screen } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import { RUN_STATUSES, StatusBadge } from './StatusBadge';

describe('status badge', () => {
  it.each(RUN_STATUSES)('statusBadgeLabelsEveryStatus (%s)', (status) => {
    render(<StatusBadge status={status} />);

    expect(screen.getByText(status)).toBeTruthy();
  });
});
