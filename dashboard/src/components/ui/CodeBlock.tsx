import { useState } from 'react';
import { Button } from './Button';
import { Notice } from './Notice';
import styles from './CodeBlock.module.css';

interface CodeBlockProps {
  text: string;
  label: string;
}

export function CodeBlock({ text, label }: CodeBlockProps) {
  const [copyFailed, setCopyFailed] = useState(false);

  const copy = async () => {
    try {
      await navigator.clipboard.writeText(text);
      setCopyFailed(false);
    } catch {
      // Insecure context or denied permission: say so instead of failing silently.
      setCopyFailed(true);
    }
  };

  return (
    <div className={styles.block}>
      <Button variant="secondary" onClick={() => void copy()}>
        Copy
      </Button>
      {copyFailed && <Notice tone="error">Copy failed</Notice>}
      <pre aria-label={label} className={styles.pre}>
        <code>{text}</code>
      </pre>
    </div>
  );
}
