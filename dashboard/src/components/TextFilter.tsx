import { useEffect, useRef, useState } from 'react';

export const SEARCH_DEBOUNCE_MS = 300;

interface TextFilterProps {
  id: string;
  label: string;
  /** The applied value, from the URL. */
  value: string;
  maxLength: number;
  normalize?: (text: string) => string;
  isValid?: (text: string) => boolean;
  onApply: (text: string) => void;
}

/** A filter typed by hand. The input is uncontrolled, so a keystroke renders nothing. */
export function TextFilter({
  id,
  label,
  value,
  maxLength,
  normalize = (text) => text,
  isValid = () => true,
  onApply,
}: TextFilterProps) {
  const input = useRef<HTMLInputElement>(null);
  const timer = useRef<ReturnType<typeof setTimeout>>(undefined);
  // What the input last agreed with the URL on, so applying its own text does not rewrite it.
  const agreed = useRef(value);
  // The timer outlives the render that started it, and another filter may change meanwhile.
  const latestApply = useRef(onApply);
  const [invalid, setInvalid] = useState(false);

  useEffect(() => {
    latestApply.current = onApply;
  });

  useEffect(() => () => clearTimeout(timer.current), []);

  useEffect(() => {
    if (value === agreed.current) return;
    agreed.current = value;
    clearTimeout(timer.current);
    input.current!.value = value;
  }, [value]);

  const schedule = (text: string) => {
    clearTimeout(timer.current);
    timer.current = setTimeout(() => {
      const next = normalize(text);
      const valid = isValid(next);
      setInvalid(!valid);
      if (!valid) return;
      agreed.current = next;
      latestApply.current(next);
    }, SEARCH_DEBOUNCE_MS);
  };

  return (
    <>
      <label htmlFor={id}>{label}</label>
      <input
        ref={input}
        id={id}
        type="text"
        defaultValue={value}
        maxLength={maxLength}
        aria-invalid={invalid}
        onChange={(event) => schedule(event.target.value)}
      />
    </>
  );
}
