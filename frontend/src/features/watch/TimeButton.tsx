import { formatTime } from '../../components/video/format'

type TimeButtonProps = {
  seconds: number
  onPlayFrom: (seconds: number) => void
}

/** A time in the video that can be clicked. */
export function TimeButton({ seconds, onPlayFrom }: TimeButtonProps) {
  const time = formatTime(seconds)
  return (
    <button
      type="button"
      aria-label={`Go to ${time}`}
      onClick={() => onPlayFrom(seconds)}
      className="shrink-0 cursor-pointer rounded-md border border-control px-2 py-0.5 text-sm text-accent tabular-nums hover:bg-border"
    >
      {time}
    </button>
  )
}
