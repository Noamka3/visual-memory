import { useRef } from 'react'
import { Link } from 'react-router'
import type { VideoDetails } from '../../api/videos'
import type { VideoStudy } from '../../components/study/studyData'
import { StatusBadge } from '../../components/video/StatusBadge'
import { VideoFacts } from '../../components/video/VideoFacts'
import { AskPanel } from './AskPanel'
import { ChaptersPanel } from './ChaptersPanel'
import { StudyTabs } from './StudyTabs'
import { VideoPlayer } from './VideoPlayer'

type VideoWorkspaceProps = {
  video: VideoDetails
  study: VideoStudy
}

/** The player, with everything that helps to study the video around it. */
export function VideoWorkspace({ video, study }: VideoWorkspaceProps) {
  const playerRef = useRef<HTMLVideoElement>(null)

  function playFrom(seconds: number) {
    const player = playerRef.current
    if (player !== null) {
      player.currentTime = seconds
      player.focus()
    }
  }

  return (
    <div className="grid grid-cols-1 gap-6 xl:grid-cols-3">
      <div className="min-w-0 xl:col-span-2">
        <nav aria-label="Path" className="mb-3 text-sm text-muted">
          <Link to="/library" className="underline">
            My Library
          </Link>
        </nav>
        <h1 className="text-3xl font-bold wrap-anywhere">
          <bdi>{video.title}</bdi>
        </h1>
        <div className="mt-2 mb-6 flex flex-wrap items-center gap-x-4 gap-y-2">
          <VideoFacts video={video} />
          <StatusBadge status={video.status} />
        </div>
        <VideoPlayer ref={playerRef} title={video.title} url={video.playbackUrl} />
        <StudyTabs study={study} onPlayFrom={playFrom} />
      </div>
      <div className="grid min-w-0 grid-cols-1 content-start gap-6">
        <AskPanel answers={study.answers} onPlayFrom={playFrom} />
        <ChaptersPanel chapters={study.chapters} onPlayFrom={playFrom} />
      </div>
    </div>
  )
}
