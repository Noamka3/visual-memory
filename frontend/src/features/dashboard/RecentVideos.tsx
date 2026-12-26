import { Link } from 'react-router'
import type { VideoSummary } from '../../api/videos'
import { EmptyNote } from '../../components/ui/EmptyNote'
import { Panel } from '../../components/ui/Panel'
import { VideoCard } from '../../components/video/VideoCard'
import { VideoGrid } from '../../components/video/VideoGrid'

const SHOWN_VIDEOS = 3

type RecentVideosProps = {
  newestVideos: VideoSummary[]
  className?: string
}

/** The few videos that were uploaded last. */
export function RecentVideos({ newestVideos, className }: RecentVideosProps) {
  const shownVideos = newestVideos.slice(0, SHOWN_VIDEOS)

  if (shownVideos.length === 0) {
    return (
      <Panel title="Recent videos" className={className}>
        <EmptyNote title="No videos yet" text="Videos that you upload will appear here." />
      </Panel>
    )
  }
  return (
    <Panel title="Recent videos" className={className}>
      <VideoGrid>
        {shownVideos.map((video) => (
          <VideoCard key={video.videoId} video={video} />
        ))}
      </VideoGrid>
      <Link to="/library" className="mt-6 inline-block text-accent underline">
        View all videos
      </Link>
    </Panel>
  )
}
