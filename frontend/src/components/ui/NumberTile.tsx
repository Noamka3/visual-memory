import type { LucideIcon } from 'lucide-react'

const UNKNOWN_VALUE = '–'

type NumberTileProps = {
  icon: LucideIcon
  label: string
  /** Null when the number is not known: a dash is shown, never an invented zero. */
  value: number | null
  note: string
}

/** One number with its name and a short explanation. It belongs in a <dl>. */
export function NumberTile({ icon: Icon, label, value, note }: NumberTileProps) {
  return (
    // A <dl> allows only one <div> around <dt> and <dd>, so the icon is placed without another one.
    <div className="relative ps-12">
      <dt className="text-sm text-muted">
        <Icon className="absolute inset-y-0 start-0 my-auto size-8 text-accent" aria-hidden="true" />
        {label}
      </dt>
      <dd className="text-2xl font-bold">{value ?? UNKNOWN_VALUE}</dd>
      <dd className="text-sm text-muted">{note}</dd>
    </div>
  )
}
