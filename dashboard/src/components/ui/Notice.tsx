import type { ReactNode } from 'react';
import styles from './Notice.module.css';

export type NoticeTone = 'info' | 'error';

interface NoticeProps {
  tone: NoticeTone;
  children: ReactNode;
}

export function Notice({ tone, children }: NoticeProps) {
  return (
    <div
      role={tone === 'error' ? 'alert' : 'status'}
      className={`${styles.notice} ${styles[tone]}`}
    >
      {children}
    </div>
  );
}
