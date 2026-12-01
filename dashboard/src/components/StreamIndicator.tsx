import { useRuns } from '../state/RunsProvider';
import styles from './StreamIndicator.module.css';

export function StreamIndicator() {
  const { connected } = useRuns().state;
  return (
    <span
      role="status"
      className={connected ? styles.live : styles.reconnecting}
    >
      {connected ? 'live' : 'reconnecting'}
    </span>
  );
}
