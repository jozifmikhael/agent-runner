import { render, screen } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import type { RunStatus } from '../../api/types';
import { StatusBadge } from './StatusBadge';

const STATUSES: readonly RunStatus[] = [
  'queued',
  'running',
  'succeeded',
  'failed',
  'awaiting_approval',
];

describe('status badge', () => {
  it.each(STATUSES)('statusBadgeLabelsEveryStatus (%s)', (status) => {
    render(<StatusBadge status={status} />);

    expect(screen.getByText(status)).toBeTruthy();
  });
});
