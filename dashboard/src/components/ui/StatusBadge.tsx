import type { RunStatus } from '../../api/types';
import styles from './StatusBadge.module.css';

// A `Record` so a status added to the API fails the build until it is shown here.
const BADGES: Record<RunStatus, { label: string; className: string }> = {
  queued: { label: 'queued', className: styles.neutral! },
  running: { label: 'running', className: styles.accent! },
  succeeded: { label: 'succeeded', className: styles.ok! },
  failed: { label: 'failed', className: styles.danger! },
  awaiting_approval: { label: 'awaiting_approval', className: styles.warn! },
  cancelled: { label: 'cancelled', className: styles.neutral! },
};

export const RUN_STATUSES = Object.keys(BADGES) as readonly RunStatus[];

export function StatusBadge({ status }: { status: RunStatus }) {
  // A newer control plane can send a status this build does not know.
  const { label, className } = Object.hasOwn(BADGES, status)
    ? BADGES[status]
    : { label: status, className: styles.neutral! };
  return <span className={`${styles.badge} ${className}`}>{label}</span>;
}
