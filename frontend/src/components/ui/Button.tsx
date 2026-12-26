import type { LucideIcon } from 'lucide-react'
import type { ComponentProps } from 'react'

const VARIANT_STYLES = {
  primary: 'bg-primary text-on-primary',
  secondary: 'border border-control',
}

type ButtonProps = ComponentProps<'button'> & {
  variant?: keyof typeof VARIANT_STYLES
  icon?: LucideIcon
  /** The function behind the button does not exist yet: it is shown, but disabled. */
  isComingSoon?: boolean
}

export function Button({
  variant = 'primary',
  icon: Icon,
  isComingSoon = false,
  disabled = false,
  title,
  className = '',
  children,
  ...buttonProps
}: ButtonProps) {
  return (
    <button
      type="button"
      {...buttonProps}
      disabled={disabled || isComingSoon}
      title={isComingSoon ? 'Coming soon' : title}
      className={`${VARIANT_STYLES[variant]} ${className} inline-flex cursor-pointer items-center justify-center gap-3 rounded-lg px-4 py-2.5 font-medium disabled:cursor-not-allowed disabled:opacity-60`}
    >
      {Icon && <Icon className="size-5" aria-hidden="true" />}
      {children}
    </button>
  )
}
