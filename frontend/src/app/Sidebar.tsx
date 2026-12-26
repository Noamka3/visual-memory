import { ChartColumn, ChevronLeft, ChevronRight, House, Settings } from 'lucide-react'
import { useState } from 'react'
import { Logo } from './Logo'
import { NavItem } from './NavItem'
import { SidebarLibrary } from './SidebarLibrary'
import { SidebarUploadButton } from './SidebarUploadButton'
import { ThemeToggle } from './ThemeToggle'

/** Below this width, in pixels, an open sidebar leaves too little room for the page. */
const NARROW_SCREEN_WIDTH = 1024

/** The main navigation. Collapsed, it shows icons only. */
export function Sidebar() {
  const [isCollapsed, setIsCollapsed] = useState(() => window.innerWidth < NARROW_SCREEN_WIDTH)
  const width = isCollapsed ? 'w-17' : 'w-64'

  return (
    <aside
      className={`${width} flex shrink-0 flex-col overflow-y-auto border-e border-border bg-sidebar p-3`}
    >
      <SidebarHeader isCollapsed={isCollapsed} onToggle={() => setIsCollapsed(!isCollapsed)} />

      <nav aria-label="Main" className="flex flex-1 flex-col gap-1">
        <NavItem to="/dashboard" label="Dashboard" icon={House} isCollapsed={isCollapsed} />
        <SidebarLibrary isCollapsed={isCollapsed} />
        <hr className="my-3 border-border" />
        <SidebarUploadButton isCollapsed={isCollapsed} />
        <NavItem to="/progress" label="My Progress" icon={ChartColumn} isCollapsed={isCollapsed} />
        <NavItem to="/settings" label="Settings" icon={Settings} isCollapsed={isCollapsed} />
      </nav>

      <div className="mt-3 border-t border-border pt-3">
        <ThemeToggle isCollapsed={isCollapsed} />
      </div>
    </aside>
  )
}

type SidebarHeaderProps = {
  isCollapsed: boolean
  onToggle: () => void
}

function SidebarHeader({ isCollapsed, onToggle }: SidebarHeaderProps) {
  const direction = isCollapsed ? 'flex-col' : 'flex-row'
  const ToggleIcon = isCollapsed ? ChevronRight : ChevronLeft

  return (
    <div className={`${direction} mb-6 flex items-center gap-3 py-2`}>
      <Logo />
      {!isCollapsed && <span className="flex-1 truncate text-lg font-semibold">Visual Memory</span>}
      <button
        type="button"
        onClick={onToggle}
        aria-label={isCollapsed ? 'Expand sidebar' : 'Collapse sidebar'}
        aria-expanded={!isCollapsed}
        className="rounded-lg border border-border p-1.5 hover:bg-border"
      >
        <ToggleIcon className="size-4" aria-hidden="true" />
      </button>
    </div>
  )
}
