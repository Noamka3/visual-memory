import type { VideoSummary } from '../../api/videos'
import { formatDate, formatFileSize } from './format'

type VideoFactsProps = {
  video: VideoSummary
  /** The folder that the video is in, if the screen says it. */
  place?: string
}

/** When a video was uploaded how large it is, and where. */
export function VideoFacts({ video, place }: VideoFactsProps) {
  return (
    <p className="mt-2 flex flex-wrap gap-x-4 text-sm text-muted">
      <time dateTime={video.createdAt}>{formatDate(video.createdAt)}</time>
      <span>{formatFileSize(video.sizeBytes)}</span>
      {place && <bdi className="wrap-anywhere">{place}</bdi>}
    </p>
  )
}
