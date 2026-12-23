const SECOND_MS = 1000;
const MINUTE_S = 60;
const HOUR_S = 3600;
const DAY_S = 86_400;
export const TASK_PREVIEW_CHARS = 80;

export function formatAge(iso: string, now: number): string {
  const seconds = Math.max(0, Math.floor((now - Date.parse(iso)) / SECOND_MS));
  if (seconds < MINUTE_S) return `${seconds}s`;
  if (seconds < HOUR_S) return `${Math.floor(seconds / MINUTE_S)}m`;
  if (seconds < DAY_S) return `${Math.floor(seconds / HOUR_S)}h`;
  return `${Math.floor(seconds / DAY_S)}d`;
}

export function truncate(text: string, limit: number = TASK_PREVIEW_CHARS) {
  return text.length <= limit ? text : `${text.slice(0, limit)}…`;
}

export function formatTime(iso: string | undefined | null): string {
  return iso ? new Date(iso).toLocaleString() : '—';
}

const HOUR_LABEL: Intl.DateTimeFormatOptions = {
  month: 'short',
  day: 'numeric',
  hour: '2-digit',
  minute: '2-digit',
  timeZoneName: 'short',
};

/** A moment in the reader's time zone, with the zone named. */
export function formatZonedTime(time: string | number): string {
  return new Date(time).toLocaleString(undefined, HOUR_LABEL);
}

export function formatDuration(millis: number): string {
  if (millis < SECOND_MS) return `${Math.round(millis)} ms`;
  const seconds = millis / SECOND_MS;
  // Rounded before the comparison, so 59.96 s is "1m 0s" and never "60 s".
  const rounded = Number(seconds.toFixed(1));
  if (rounded < MINUTE_S) return `${rounded} s`;
  const whole = Math.round(seconds);
  return `${Math.floor(whole / MINUTE_S)}m ${whole % MINUTE_S}s`;
}

const PERCENT = 100;
const SCORE_DECIMALS = 1;

/** A 0..1 score as a percentage with at most one decimal: 0.425 is "42.5%", 0.8 is "80%". */
export function formatScore(score: number): string {
  return `${Number((score * PERCENT).toFixed(SCORE_DECIMALS))}%`;
}

/** A rate that is not quite 0% or 100% says so: one failure in 5,000 runs is still a failure. */
export function formatRate(part: number, whole: number): string {
  if (whole === 0) return '—';
  const text = formatScore(part / whole);
  if (text === '0%' && part > 0) return '<0.1%';
  if (text === '100%' && part < whole) return '>99.9%';
  return text;
}
