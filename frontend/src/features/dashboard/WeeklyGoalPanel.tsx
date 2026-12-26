import type { WeeklyGoal } from '../../components/study/studyData'
import { EmptyNote } from '../../components/ui/EmptyNote'
import { Panel } from '../../components/ui/Panel'
import { ProgressBar } from '../../components/ui/ProgressBar'

type WeeklyGoalPanelProps = {
  goal: WeeklyGoal | null
}

/** How much of the week's study goal was reached. */
export function WeeklyGoalPanel({ goal }: WeeklyGoalPanelProps) {
  return (
    <Panel title="Weekly study goal">
      {goal === null ? (
        <EmptyNote title="No goal yet" text="Your study hours for the week will appear here." />
      ) : (
        <GoalProgress goal={goal} />
      )}
    </Panel>
  )
}

function GoalProgress({ goal }: { goal: WeeklyGoal }) {
  const reachedPercent = Math.round((goal.studiedHours / goal.goalHours) * 100)
  // Studying more than planned fills the bar, and does not run over it.
  const shownPercent = Math.min(reachedPercent, 100)

  return (
    <>
      <p className="text-3xl font-bold">
        {goal.studiedHours} / {goal.goalHours} h
      </p>
      <p className="mt-1 mb-4 text-sm text-muted">This week</p>
      <ProgressBar label="Weekly goal reached" percent={shownPercent} />
    </>
  )
}
