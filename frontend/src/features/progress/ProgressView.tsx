import { Clock, FileText } from 'lucide-react'
import { CourseList } from '../../components/study/CourseList'
import type { StudyOverview } from '../../components/study/studyData'
import { NumberTile } from '../../components/ui/NumberTile'
import { Panel } from '../../components/ui/Panel'

type ProgressViewProps = {
  study: StudyOverview
}

/** The look of the progress page, still empty or with data. */
export function ProgressView({ study }: ProgressViewProps) {
  return (
    <>
      <h1 className="text-3xl font-bold">My Progress</h1>
      <p className="mt-1 mb-8 text-muted">How your studies are going</p>

      <div className="grid gap-6">
        <Panel title="Your studies">
          <dl className="grid gap-6 sm:grid-cols-2">
            <NumberTile
              icon={Clock}
              label="Study hours"
              value={study.studyHours}
              note={study.studyHours === null ? 'Not measured yet' : 'This month'}
            />
            <NumberTile
              icon={FileText}
              label="Exams"
              value={study.examCount}
              note={study.examCount === null ? 'No practice exams yet' : 'Practice exams'}
            />
          </dl>
        </Panel>
        <Panel title="My courses">
          <CourseList courses={study.courses} />
        </Panel>
      </div>
    </>
  )
}
