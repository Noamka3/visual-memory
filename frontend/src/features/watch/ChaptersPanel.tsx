import { SquarePen } from 'lucide-react'
import type { VideoMoment } from '../../components/study/studyData'
import { Button } from '../../components/ui/Button'
import { EmptyNote } from '../../components/ui/EmptyNote'
import { Panel } from '../../components/ui/Panel'
import { MomentList } from './MomentList'

type ChaptersPanelProps = {
  chapters: VideoMoment[]
  onPlayFrom: (seconds: number) => void
}

/** The parts of the video, and the way to be examined on them. */
export function ChaptersPanel({ chapters, onPlayFrom }: ChaptersPanelProps) {
  return (
    <>
      <Panel title="Chapters">
        <MomentList
          moments={chapters}
          onPlayFrom={onPlayFrom}
          whenEmpty={
            <EmptyNote title="No chapters yet" text="The parts of the video will appear here." />
          }
        />
      </Panel>
      <Button icon={SquarePen} isComingSoon>
        Start exam
      </Button>
    </>
  )
}
