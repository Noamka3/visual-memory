import { Tabs } from '@base-ui/react/tabs'
import type { ReactNode } from 'react'

export type TabbedPanel = {
  name: string
  content: ReactNode
}

type TabbedPanelsProps = {
  label: string
  panels: TabbedPanel[]
}

/** Several panels in one place. The tabs above choose which one is shown; the first one is at start. */
export function TabbedPanels({ label, panels }: TabbedPanelsProps) {
  return (
    <Tabs.Root defaultValue={panels[0]?.name}>
      <Tabs.List aria-label={label} className="mb-4 flex flex-wrap gap-1 border-b border-border">
        {panels.map(({ name }) => (
          <Tabs.Tab
            key={name}
            value={name}
            className="cursor-pointer border-b-2 border-transparent px-4 py-2.5 font-medium text-muted data-active:border-accent data-active:text-foreground"
          >
            {name}
          </Tabs.Tab>
        ))}
      </Tabs.List>
      {panels.map(({ name, content }) => (
        <Tabs.Panel key={name} value={name}>
          {content}
        </Tabs.Panel>
      ))}
    </Tabs.Root>
  )
}
