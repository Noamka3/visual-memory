import { Moon, Sun } from 'lucide-react'
import { useTheme } from '../components/theme/useTheme'
import { SidebarLabel } from './SidebarLabel'

type ThemeToggleProps = {
  isCollapsed: boolean
}

/** Switches between dark and light mode. */
export function ThemeToggle({ isCollapsed }: ThemeToggleProps) {
  const { theme, changeTheme } = useTheme()
  const isDark = theme === 'dark'
  const ThemeIcon = isDark ? Moon : Sun

  return (
    <button
      type="button"
      role="switch"
      aria-checked={isDark}
      onClick={() => changeTheme(isDark ? 'light' : 'dark')}
      title={isCollapsed ? 'Dark mode' : undefined}
      className="flex w-full items-center gap-3 rounded-lg px-3 py-2.5 hover:bg-border"
    >
      <ThemeIcon className="size-5 shrink-0" aria-hidden="true" />
      <SidebarLabel text="Dark mode" isCollapsed={isCollapsed} />
      {!isCollapsed && <SwitchTrack isOn={isDark} />}
    </button>
  )
}

/** The drawing of the switch. The button around it says its state to screen readers. */
function SwitchTrack({ isOn }: { isOn: boolean }) {
  const track = isOn ? 'justify-end bg-primary' : 'justify-start bg-control'

  return (
    <span className={`${track} ms-auto flex w-10 rounded-full p-0.5`} aria-hidden="true">
      <span className="size-4.5 rounded-full bg-on-primary" />
    </span>
  )
}
