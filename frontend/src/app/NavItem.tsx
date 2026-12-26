import type { LucideIcon } from 'lucide-react'
import { NavLink } from 'react-router'
import { SidebarLabel } from './SidebarLabel'

type NavItemProps = {
  to: string
  label: string
  icon: LucideIcon
  isCollapsed: boolean
}

/** One line of the sidebar: an icon, a name and the page it opens. */
export function NavItem({ to, label, icon: Icon, isCollapsed }: NavItemProps) {
  return (
    <NavLink
      to={to}
      title={isCollapsed ? label : undefined}
      className="flex items-center gap-3 rounded-lg px-3 py-2.5 hover:bg-border aria-[current=page]:bg-primary aria-[current=page]:text-on-primary"
    >
      <Icon className="size-5 shrink-0" aria-hidden="true" />
      <SidebarLabel text={label} isCollapsed={isCollapsed} />
    </NavLink>
  )
}
