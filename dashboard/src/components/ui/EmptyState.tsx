import styles from './EmptyState.module.css';

interface EmptyStateProps {
  title: string;
  nextStep: string;
}

export function EmptyState({ title, nextStep }: EmptyStateProps) {
  return (
    <div className={styles.empty}>
      <p className={styles.title}>{title}</p>
      <p className={styles.next}>{nextStep}</p>
    </div>
  );
}
