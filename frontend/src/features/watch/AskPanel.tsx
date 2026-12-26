import type { Answer } from '../../components/study/studyData'
import { Button } from '../../components/ui/Button'
import { EmptyNote } from '../../components/ui/EmptyNote'
import { TabbedPanels } from '../../components/ui/TabbedPanels'
import { TimeButton } from './TimeButton'

type AskPanelProps = {
  answers: Answer[]
  onPlayFrom: (seconds: number) => void
}

/** Questions about the video, and practice on it. Asking waits for the backend. */
export function AskPanel({ answers, onPlayFrom }: AskPanelProps) {
  const panels = [
    { name: 'Ask AI', content: <Conversation answers={answers} onPlayFrom={onPlayFrom} /> },
    {
      name: 'Practice',
      content: <EmptyNote title="No practice yet" text="Practice questions will appear here." />,
    },
  ]

  return (
    <section aria-label="Assistant" className="rounded-xl border border-border bg-sidebar p-6">
      <TabbedPanels label="Assistant" panels={panels} />
    </section>
  )
}

function Conversation({ answers, onPlayFrom }: AskPanelProps) {
  return (
    <>
      {answers.length === 0 ? (
        <EmptyNote title="No questions yet" text="Answers about the video will appear here." />
      ) : (
        answers.map((answer) => (
          <AnsweredQuestion key={answer.question} answer={answer} onPlayFrom={onPlayFrom} />
        ))
      )}
      <div className="mt-6 flex flex-wrap gap-3">
        <input
          disabled
          title="Coming soon"
          aria-label="Your question"
          placeholder="Ask a question about this lecture..."
          className="min-w-0 flex-1 basis-40 rounded-lg border border-control bg-background px-3 py-2.5 text-ellipsis placeholder:text-muted disabled:cursor-not-allowed disabled:opacity-60"
        />
        <Button isComingSoon>Ask</Button>
      </div>
    </>
  )
}

type AnsweredQuestionProps = {
  answer: Answer
  onPlayFrom: (seconds: number) => void
}

function AnsweredQuestion({ answer, onPlayFrom }: AnsweredQuestionProps) {
  return (
    <article className="mb-6">
      <h3 dir="auto" className="font-semibold">
        {answer.question}
      </h3>
      <p dir="auto" className="mt-2">
        {answer.text}
      </p>
      <div className="mt-3 flex flex-wrap items-center gap-2 text-sm text-muted">
        Sources:
        {answer.citations.map((seconds) => (
          <TimeButton key={seconds} seconds={seconds} onPlayFrom={onPlayFrom} />
        ))}
      </div>
    </article>
  )
}
