import type { ReactNode } from 'react'

type VideoGridProps = {
  children: ReactNode
}

/** Places the cards in as many columns as fit the screen. */
export function VideoGrid({ children }: VideoGridProps) {
  return (
    <ul className="grid grid-cols-[repeat(auto-fill,minmax(min(100%,16rem),1fr))] gap-6">
      {children}
    </ul>
  )
}
