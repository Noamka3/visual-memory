import { Link } from 'react-router'
import type { VideoSummary } from '../../api/videos'

type VideoTitleLinkProps = {
  video: VideoSummary
}

/** The title of a video. Its link covers the whole card or row, which must be "relative". */
export function VideoTitleLink({ video }: VideoTitleLinkProps) {
  // dir="auto": a title can be in Hebrew or in English.
  return (
    <h3 dir="auto" title={video.title} className="line-clamp-2 font-semibold wrap-anywhere">
      <Link to={`/videos/${video.videoId}`} className="outline-none after:absolute after:inset-0">
        {video.title}
      </Link>
    </h3>
  )
}
