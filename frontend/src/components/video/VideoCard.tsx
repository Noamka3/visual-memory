import type { ReactNode } from 'react'
import type { VideoSummary } from '../../api/videos'
import { startVideoDrag } from '../folder/videoDrag'
import { StatusBadge } from './StatusBadge'
import { VideoFacts } from './VideoFacts'
import { VideoThumbnail } from './VideoThumbnail'
import { VideoTitleLink } from './VideoTitleLink'

type VideoCardProps = {
  video: VideoSummary
  /** The folder that the video is in, if the screen says it. */
  place?: string
  /** A menu or a button for this video, if the screen offers one. */
  actions?: ReactNode
}

/** One video as a card. It can be dragged to a folder. */
export function VideoCard({ video, place, actions }: VideoCardProps) {
  return (
    <li
      draggable
      onDragStart={(event) => startVideoDrag(event, video.videoId)}
      className="relative overflow-hidden rounded-xl border border-border bg-sidebar outline-offset-2 outline-foreground hover:border-control has-[a:focus-visible]:outline-2"
    >
      <VideoThumbnail videoId={video.videoId} />
      <div className="p-4">
        <div className="flex items-start justify-between gap-2">
          <VideoTitleLink video={video} />
          {actions}
        </div>
        <VideoFacts video={video} place={place} />
        <div className="mt-3">
          <StatusBadge status={video.status} />
        </div>
      </div>
    </li>
  )
}
