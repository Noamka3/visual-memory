import { useStudyOverview } from '../../components/study/useStudyOverview'
import { ProgressView } from './ProgressView'

/** How the user's studies go, with the user's data. */
export function ProgressPage() {
  const study = useStudyOverview()
  return <ProgressView study={study} />
}
