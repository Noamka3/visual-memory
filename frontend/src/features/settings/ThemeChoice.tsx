import type { Theme } from '../../components/theme/savedTheme'
import { useTheme } from '../../components/theme/useTheme'

/** Chooses between dark and light mode. */
export function ThemeChoice() {
  return (
    <fieldset className="flex flex-wrap gap-4">
      <legend className="sr-only">Theme</legend>
      <ThemeOption value="dark" label="Dark" />
      <ThemeOption value="light" label="Light" />
    </fieldset>
  )
}

type ThemeOptionProps = {
  value: Theme
  label: string
}

function ThemeOption({ value, label }: ThemeOptionProps) {
  const { theme, changeTheme } = useTheme()

  return (
    <label className="flex cursor-pointer items-center gap-3 rounded-lg border border-control px-4 py-2.5 has-checked:border-accent">
      <input
        type="radio"
        name="theme"
        checked={theme === value}
        onChange={() => changeTheme(value)}
        className="size-4 accent-primary"
      />
      {label}
    </label>
  )
}
