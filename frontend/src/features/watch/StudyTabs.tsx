import type { VideoStudy } from '../../components/study/studyData'
import { EmptyNote } from '../../components/ui/EmptyNote'
import { TabbedPanels } from '../../components/ui/TabbedPanels'
import { MomentList } from './MomentList'

type StudyTabsProps = {
  study: VideoStudy
  onPlayFrom: (seconds: number) => void
}

/** What is written about the video: by the system (summary, transcript) and by the user. */
export function StudyTabs({ study, onPlayFrom }: StudyTabsProps) {
  const panels = [
    { name: 'Summary', content: <Summary text={study.summary} /> },
    {
      name: 'Transcript',
      content: (
        <MomentList
          moments={study.transcript}
          onPlayFrom={onPlayFrom}
          whenEmpty={
            <EmptyNote title="No transcript yet" text="What is said in the video will appear here." />
          }
        />
      ),
    },
    { name: 'Notes', content: <Notes notes={study.notes} /> },
    {
      name: 'Bookmarks',
      content: (
        <MomentList
          moments={study.bookmarks}
          onPlayFrom={onPlayFrom}
          whenEmpty={
            <EmptyNote title="No bookmarks yet" text="Moments that you mark will appear here." />
          }
        />
      ),
    },
  ]

  return (
    <section
      aria-label="Study material"
      className="mt-6 rounded-xl border border-border bg-sidebar p-6"
    >
      <TabbedPanels label="Study material" panels={panels} />
    </section>
  )
}

function Summary({ text }: { text: string | null }) {
  if (text === null) {
    return <EmptyNote title="No summary yet" text="A summary of the video will appear here." />
  }
  return (
    <p dir="auto" className="whitespace-pre-line">
      {text}
    </p>
  )
}

function Notes({ notes }: { notes: string[] }) {
  if (notes.length === 0) {
    return <EmptyNote title="No notes yet" text="Notes that you write will appear here." />
  }
  return (
    <ul className="grid list-disc gap-2 ps-5">
      {notes.map((note) => (
        <li key={note} dir="auto">
          {note}
        </li>
      ))}
    </ul>
  )
}
