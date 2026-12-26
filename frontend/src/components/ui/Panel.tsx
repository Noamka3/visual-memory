import type { ReactNode } from 'react'

type PanelProps = {
  title: string
  className?: string
  children: ReactNode
}

/** A titled box: one part of a page. */
export function Panel({ title, className = '', children }: PanelProps) {
  return (
    <section
      aria-label={title}
      className={`${className} rounded-xl border border-border bg-sidebar p-6`}
    >
      <h2 className="mb-4 text-xl font-semibold">{title}</h2>
      {children}
    </section>
  )
}
