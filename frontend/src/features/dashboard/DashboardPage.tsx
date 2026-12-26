import type { ReactNode } from 'react'
import { useStudyOverview } from '../../components/study/useStudyOverview'
import { useVideoPage } from '../../components/video/useVideoPage'
import { DashboardView } from './DashboardView'

const NEWEST_PAGE = 1

type DashboardPageProps = {
  uploadButton: ReactNode
}

/** The overview after entering, with the user's data. */
export function DashboardPage({ uploadButton }: DashboardPageProps) {
  const videos = useVideoPage(NEWEST_PAGE, {})
  const study = useStudyOverview()
  return <DashboardView videos={videos} study={study} uploadButton={uploadButton} />
}
