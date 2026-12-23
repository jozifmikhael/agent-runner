import { useId, useMemo, useState } from 'react';
import { hasHiddenCharacters } from '../../hiddenCharacters';
import { Button } from './Button';
import { Notice } from './Notice';
import styles from './CodeBlock.module.css';

interface CodeBlockProps {
  text: string;
  label: string;
}

export function CodeBlock({ text, label }: CodeBlockProps) {
  const captionId = useId();
  const hiddenId = useId();
  const [copyFailed, setCopyFailed] = useState(false);
  const hasHidden = useMemo(() => hasHiddenCharacters(text), [text]);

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
      <Button
        variant="secondary"
        aria-describedby={hasHidden ? hiddenId : undefined}
        onClick={() => void copy()}
      >
        Copy
      </Button>
      {hasHidden && (
        <p id={hiddenId} className={styles.hidden}>
          Contains hidden characters. The copy keeps them.
        </p>
      )}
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
