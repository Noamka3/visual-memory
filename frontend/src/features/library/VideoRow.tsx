import type { ReactNode } from 'react'
import type { VideoSummary } from '../../api/videos'
import { startVideoDrag } from '../../components/folder/videoDrag'
import { StatusBadge } from '../../components/video/StatusBadge'
import { VideoFacts } from '../../components/video/VideoFacts'
import { VideoThumbnail } from '../../components/video/VideoThumbnail'
import { VideoTitleLink } from '../../components/video/VideoTitleLink'

type VideoRowProps = {
  video: VideoSummary
  /** The folder that the video is in, if the screen says it. */
  place?: string
  actions: ReactNode
}

/** One video as a line of a list. It can be dragged to a folder. */
export function VideoRow({ video, place, actions }: VideoRowProps) {
  return (
    <li
      draggable
      onDragStart={(event) => startVideoDrag(event, video.videoId)}
      className="relative flex items-center gap-4 rounded-xl border border-border bg-sidebar p-3 outline-offset-2 outline-foreground hover:border-control has-[a:focus-visible]:outline-2"
    >
      <div className="hidden w-28 shrink-0 overflow-hidden rounded-lg sm:block">
        <VideoThumbnail videoId={video.videoId} />
      </div>
      <div className="min-w-0 flex-1">
        <VideoTitleLink video={video} />
        <VideoFacts video={video} place={place} />
      </div>
      <div className="hidden sm:block">
        <StatusBadge status={video.status} />
      </div>
      {actions}
    </li>
  )
}
