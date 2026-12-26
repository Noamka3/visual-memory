import { Link } from 'react-router'
import type { ContinueLearning } from '../../components/study/studyData'
import { EmptyNote } from '../../components/ui/EmptyNote'
import { Panel } from '../../components/ui/Panel'
import { ProgressBar } from '../../components/ui/ProgressBar'
import { formatTime } from '../../components/video/format'

type ContinueLearningPanelProps = {
  lesson: ContinueLearning | null
  className?: string
}

/** The video that the user stopped in the middle of. */
export function ContinueLearningPanel({ lesson, className }: ContinueLearningPanelProps) {
  return (
    <Panel title="Continue learning" className={className}>
      {lesson === null ? (
        <EmptyNote
          title="Nothing to continue yet"
          text="The last video that you watched will wait here."
        />
      ) : (
        <LessonProgress lesson={lesson} />
      )}
    </Panel>
  )
}

function LessonProgress({ lesson }: { lesson: ContinueLearning }) {
  const { title, watchedSeconds, durationSeconds } = lesson
  const watchedPercent = Math.round((watchedSeconds / durationSeconds) * 100)

  return (
    <>
      <p dir="auto" className="text-lg font-medium">
        {title}
      </p>
      <p className="mt-1 mb-3 text-sm text-muted">
        {formatTime(watchedSeconds)} / {formatTime(durationSeconds)} ({watchedPercent}%)
      </p>
      <ProgressBar label={`${title} watched`} percent={watchedPercent} />
      <Link
        to={`/videos/${lesson.videoId}`}
        className="mt-5 inline-block rounded-lg bg-primary px-6 py-2.5 font-medium text-on-primary"
      >
        Resume
      </Link>
    </>
  )
}
