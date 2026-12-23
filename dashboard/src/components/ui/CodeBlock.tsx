import { useId, useState } from 'react';
import { Button } from './Button';
import { Notice } from './Notice';
import styles from './CodeBlock.module.css';

interface CodeBlockProps {
  text: string;
  label: string;
}

export function CodeBlock({ text, label }: CodeBlockProps) {
  const captionId = useId();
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
    <figure aria-labelledby={captionId} className={styles.block}>
      <Button variant="secondary" hidden onClick={() => void copy()}>
        Copy
      </Button>
      {copyFailed && <Notice tone="error">Copy failed</Notice>}
      <figcaption id={captionId} className={styles.caption}>
        {label}
      </figcaption>
      <pre className={styles.pre}>
        <code>{text}</code>
      </pre>
    </figure>
  );
}
