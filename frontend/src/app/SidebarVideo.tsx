import { useState } from 'react'
import { NavLink } from 'react-router'
import type { VideoSummary } from '../api/videos'
import { startVideoDrag } from '../components/folder/videoDrag'
import { VideoFrame } from '../components/video/VideoFrame'
import { VideoMenu } from '../features/library/VideoMenu'

/**
 * One video of the tree: a small frame, the title and the length. A click opens it, and it can be
 * dragged to another folder.
 */
export function SidebarVideo({ video }: { video: VideoSummary }) {
  const [length, setLength] = useState<string | null>(null)

  return (
    <li
      draggable
      onDragStart={(event) => startVideoDrag(event, video.videoId)}
      className="flex items-center rounded-lg text-sm hover:bg-border has-aria-[current=page]:bg-border"
    >
      <NavLink
        to={`/videos/${video.videoId}`}
        title={video.title}
        aria-label={video.title}
        className="flex min-w-0 flex-1 items-center gap-2 rounded-lg p-1.5"
      >
        <div className="w-14 shrink-0 overflow-hidden rounded-md">
          <VideoFrame videoId={video.videoId} onLengthKnown={setLength} />
        </div>
        <span className="min-w-0">
          <bdi className="block truncate">{video.title}</bdi>
          {length !== null && <span className="block text-xs text-muted">{length}</span>}
        </span>
      </NavLink>
      <VideoMenu video={video} />
    </li>
  )
}
