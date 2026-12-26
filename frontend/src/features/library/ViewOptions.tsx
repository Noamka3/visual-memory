import { LayoutGrid, List, type LucideIcon } from 'lucide-react'
import { describeVideoCount } from '../../components/folder/folderTree'

export type Layout = 'cards' | 'rows'

type ViewOptionsProps = {
  videoCount: number
  layout: Layout
  onLayoutChange: (layout: Layout) => void
}

/** How many videos there are, their order, and whether they are shown as cards or as rows. */
export function ViewOptions({ videoCount, layout, onLayoutChange }: ViewOptionsProps) {
  return (
    <div className="mb-6 flex flex-wrap items-center gap-4">
      <p className="me-auto text-muted">{describeVideoCount(videoCount)}</p>
      {/* The API has one order only. */}
      <select
        disabled
        title="Coming soon"
        aria-label="Sort by"
        className="rounded-lg border border-control bg-sidebar px-3 py-2 disabled:cursor-not-allowed disabled:opacity-60"
      >
        <option>Newest first</option>
      </select>
      <div className="flex gap-1 rounded-lg border border-control p-1">
        <LayoutButton
          label="Show as cards"
          icon={LayoutGrid}
          isActive={layout === 'cards'}
          onClick={() => onLayoutChange('cards')}
        />
        <LayoutButton
          label="Show as rows"
          icon={List}
          isActive={layout === 'rows'}
          onClick={() => onLayoutChange('rows')}
        />
      </div>
    </div>
  )
}

type LayoutButtonProps = {
  label: string
  icon: LucideIcon
  isActive: boolean
  onClick: () => void
}

function LayoutButton({ label, icon: Icon, isActive, onClick }: LayoutButtonProps) {
  return (
    <button
      type="button"
      aria-label={label}
      aria-pressed={isActive}
      onClick={onClick}
      className="cursor-pointer rounded-md p-1.5 aria-pressed:bg-primary aria-pressed:text-on-primary"
    >
      <Icon className="size-5" aria-hidden="true" />
    </button>
  )
}
