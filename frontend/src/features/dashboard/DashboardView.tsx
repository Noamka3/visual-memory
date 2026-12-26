import type { ReactNode } from 'react'
import type { VideoPage } from '../../api/videos'
import { LoadError } from '../../components/server/LoadError'
import type { ServerData } from '../../components/server/serverData'
import { CourseList } from '../../components/study/CourseList'
import type { StudyOverview } from '../../components/study/studyData'
import { Panel } from '../../components/ui/Panel'
import { LoadingVideos } from '../../components/video/LoadingVideos'
import { ContinueLearningPanel } from './ContinueLearningPanel'
import { RecentVideos } from './RecentVideos'
import { StudyNumbers } from './StudyNumbers'
import { WeeklyGoalPanel } from './WeeklyGoalPanel'

type DashboardViewProps = {
  videos: ServerData<VideoPage>
  study: StudyOverview
  uploadButton: ReactNode
}

/** The look of the dashboard in each state: loading, no connection, still empty, with data. */
export function DashboardView({ videos, study, uploadButton }: DashboardViewProps) {
  const { data: videoPage, error, isLoading, tryAgain } = videos

  return (
    <>
      <header className="mb-8 flex flex-wrap items-center justify-between gap-4">
        <div>
          <h1 className="text-3xl font-bold">{greeting(videoPage)}</h1>
          <p className="mt-1 text-muted">Your university study video library</p>
        </div>
        {uploadButton}
      </header>

      {isLoading && <LoadingVideos />}
      {error && <LoadError error={error} onTryAgain={tryAgain} />}
      {videoPage && (
        <div className="grid gap-6 lg:grid-cols-3">
          <ContinueLearningPanel lesson={study.continueLearning} className="lg:col-span-2" />
          <WeeklyGoalPanel goal={study.weeklyGoal} />
          <StudyNumbers
            videoCount={videoPage.totalItems}
            studyHours={study.studyHours}
            examCount={study.examCount}
            className="lg:col-span-3"
          />
          <Panel title="My courses" className="lg:col-span-3">
            <CourseList courses={study.courses} />
          </Panel>
          <RecentVideos newestVideos={videoPage.items} className="lg:col-span-3" />
        </div>
      )}
    </>
  )
}

/** Before the server answers, it is not known whether the user is new. */
function greeting(videoPage: VideoPage | undefined): string {
  if (videoPage === undefined) {
    return 'Dashboard'
  }
  return videoPage.totalItems === 0 ? 'Welcome to Visual Memory' : 'Welcome back'
}
