import { ChevronLeft, ChevronRight, SquarePlay } from 'lucide-react'
import { useState } from 'react'
import { Logo } from './Logo'
import { NavItem } from './NavItem'
import { ThemeToggle } from './ThemeToggle'

/** Below this width, in pixels, an open sidebar leaves too little room for the page. */
const NARROW_SCREEN_WIDTH = 1024

/** The main navigation. Collapsed, it shows icons only. */
export function Sidebar() {
  const [isCollapsed, setIsCollapsed] = useState(() => window.innerWidth < NARROW_SCREEN_WIDTH)

  const width = isCollapsed ? 'w-17' : 'w-64'
  const headerDirection = isCollapsed ? 'flex-col' : 'flex-row'
  const CollapseIcon = isCollapsed ? ChevronRight : ChevronLeft

  return (
    <aside className={`${width} flex shrink-0 flex-col border-e border-border bg-sidebar p-3`}>
      <div className={`${headerDirection} mb-6 flex items-center gap-3 py-2`}>
        <Logo />
        {!isCollapsed && <span className="flex-1 truncate text-lg font-semibold">Visual Memory</span>}
        <button
          type="button"
          onClick={() => setIsCollapsed(!isCollapsed)}
          aria-label={isCollapsed ? 'Expand sidebar' : 'Collapse sidebar'}
          aria-expanded={!isCollapsed}
          className="rounded-lg border border-border p-1.5 hover:bg-border"
        >
          <CollapseIcon className="size-4" aria-hidden="true" />
        </button>
      </div>

      <nav aria-label="Main" className="flex-1">
        <NavItem to="/" label="My Library" icon={SquarePlay} isCollapsed={isCollapsed} />
      </nav>

      <div className="border-t border-border pt-3">
        <ThemeToggle isCollapsed={isCollapsed} />
      </div>
    </aside>
  )
}
