import { Clock, FileText, SquarePlay } from 'lucide-react'
import { NumberTile } from '../../components/ui/NumberTile'
import { Panel } from '../../components/ui/Panel'

type StudyNumbersProps = {
  videoCount: number
  studyHours: number | null
  examCount: number | null
  className?: string
}

/** The user's numbers at a glance. */
export function StudyNumbers({ videoCount, studyHours, examCount, className }: StudyNumbersProps) {
  return (
    <Panel title="Your numbers" className={className}>
      <dl className="grid gap-6 sm:grid-cols-3">
        <NumberTile
          icon={Clock}
          label="Study hours"
          value={studyHours}
          note={studyHours === null ? 'Not measured yet' : 'This month'}
        />
        <NumberTile icon={SquarePlay} label="Videos" value={videoCount} note="In your library" />
        <NumberTile
          icon={FileText}
          label="Exams"
          value={examCount}
          note={examCount === null ? 'No practice exams yet' : 'Practice exams'}
        />
      </dl>
    </Panel>
  )
}
