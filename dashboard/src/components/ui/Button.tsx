import type { ButtonHTMLAttributes } from 'react';
import styles from './Button.module.css';

export type ButtonVariant = 'primary' | 'secondary' | 'danger';

interface ButtonProps extends Omit<
  ButtonHTMLAttributes<HTMLButtonElement>,
  'className'
> {
  variant?: ButtonVariant;
}

export function Button({
  variant = 'secondary',
  type = 'button',
  ...rest
}: ButtonProps) {
  return <button type={type} className={styles[variant]} {...rest} />;
}
