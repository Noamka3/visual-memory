import type { ReactNode } from 'react'
import type { VideoMoment } from '../../components/study/studyData'
import { TimeButton } from './TimeButton'

type MomentListProps = {
  moments: VideoMoment[]
  onPlayFrom: (seconds: number) => void
  whenEmpty: ReactNode
}

/** Moments of the video with their text. Clicking a time plays from there. */
export function MomentList({ moments, onPlayFrom, whenEmpty }: MomentListProps) {
  if (moments.length === 0) {
    return whenEmpty
  }
  return (
    <ul className="grid gap-3">
      {moments.map((moment) => (
        <li key={moment.seconds} className="flex items-baseline gap-4">
          <TimeButton seconds={moment.seconds} onPlayFrom={onPlayFrom} />
          <span dir="auto">{moment.text}</span>
        </li>
      ))}
    </ul>
  )
}
