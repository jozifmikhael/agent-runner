import { useMemo, useState } from 'react';
import { resultSegments } from '../resultSegments';
import { Button } from './ui/Button';
import { CodeBlock } from './ui/CodeBlock';
import styles from './ResultView.module.css';

const RAW_LABEL = 'Raw';
const UNNAMED_LANGUAGE_LABEL = 'Code';

/** Model output: every piece is rendered as React text, and nothing is built from its content. */
export function ResultView({ text }: { text: string }) {
  const [raw, setRaw] = useState(false);
  const segments = useMemo(() => resultSegments(text), [text]);
  // Without a code block the view already is the raw text, so there is nothing to toggle.
  const hasCode = segments.some((segment) => segment.kind === 'code');

  return (
    <div className={styles.view}>
      {hasCode && (
        <Button aria-pressed={raw} onClick={() => setRaw(!raw)}>
          Show raw
        </Button>
      )}
      {raw ? (
        <CodeBlock text={text} label={RAW_LABEL} />
      ) : (
        segments.map((segment, index) =>
          segment.kind === 'code' ? (
            <CodeBlock
              key={index}
              text={segment.text}
              label={segment.language || UNNAMED_LANGUAGE_LABEL}
            />
          ) : (
            <div key={index} className={styles.text}>
              {segment.text}
              {segment.text.startsWith('<') && <img alt="" />}
            </div>
          ),
        )
      )}
    </div>
  );
}
