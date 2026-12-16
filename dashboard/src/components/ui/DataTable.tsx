import type { ReactNode } from 'react';
import styles from './DataTable.module.css';

interface DataTableProps {
  caption: string;
  children: ReactNode;
}

/** The caption names the table for assistive technology and stays out of sight. */
export function DataTable({ caption, children }: DataTableProps) {
  return (
    <table className={styles.table}>
      <caption className={styles.caption}>{caption}</caption>
      {children}
    </table>
  );
}
