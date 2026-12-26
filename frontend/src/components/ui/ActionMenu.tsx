import { Menu } from '@base-ui/react/menu'
import { Ellipsis, type LucideIcon } from 'lucide-react'

type Action = {
  text: string
  icon: LucideIcon
  onSelect: () => void
}

type ActionMenuProps = {
  label: string
  actions: Action[]
}

/** Three dots that open a list of actions. */
export function ActionMenu({ label, actions }: ActionMenuProps) {
  return (
    <Menu.Root>
      {/* z-10: above the link that covers the whole card. */}
      <Menu.Trigger
        aria-label={label}
        className="relative z-10 shrink-0 cursor-pointer rounded-md p-1 hover:bg-border"
      >
        <Ellipsis className="size-5" aria-hidden="true" />
      </Menu.Trigger>
      <Menu.Portal>
        <Menu.Positioner align="end" sideOffset={4} className="z-20">
          <Menu.Popup className="rounded-lg border border-control bg-sidebar p-1 text-foreground outline-none">
            {actions.map((action) => (
              <ActionItem key={action.text} {...action} />
            ))}
          </Menu.Popup>
        </Menu.Positioner>
      </Menu.Portal>
    </Menu.Root>
  )
}

function ActionItem({ text, icon: Icon, onSelect }: Action) {
  return (
    <Menu.Item
      onClick={onSelect}
      className="flex cursor-pointer items-center gap-3 rounded-md px-3 py-2 outline-none data-highlighted:bg-border"
    >
      <Icon className="size-4" aria-hidden="true" />
      {text}
    </Menu.Item>
  )
}
