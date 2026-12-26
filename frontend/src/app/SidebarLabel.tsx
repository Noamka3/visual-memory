type SidebarLabelProps = {
  text: string
  isCollapsed: boolean
}

/** Text in the sidebar. When the sidebar is collapsed only screen readers get it. */
export function SidebarLabel({ text, isCollapsed }: SidebarLabelProps) {
  return <span className={isCollapsed ? 'sr-only' : 'truncate'}>{text}</span>
}
