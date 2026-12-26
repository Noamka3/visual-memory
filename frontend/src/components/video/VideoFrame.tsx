import { Film } from 'lucide-react'
import { useState } from 'react'
import { videoContentUrl } from '../../api/videos'
import { formatTime } from './format'

/**
 * Videos often open with a dark screen, so a later frame is shown. In a video that is shorter than
 * this, the browser shows the last frame.
 */
const SHOWN_SECOND = 15

type VideoFrameProps = {
  videoId: string
  /** Gets the length of the video, for example "21:35", once the browser knows it. */
  onLengthKnown: (length: string) => void
}

/**
 * A frame of the video. The API has no image and no length, so the browser reads both from the
 * video file. The icon behind the frame is seen until it arrives, or if it never does.
 */
export function VideoFrame({ videoId, onLengthKnown }: VideoFrameProps) {
  const [hasFailed, setHasFailed] = useState(false)

  function reportLength(seconds: number) {
    // Some WebM files do not tell their length: it is then infinite.
    if (Number.isFinite(seconds)) {
      onLengthKnown(formatTime(seconds))
    }
  }

  return (
    <div className="relative flex aspect-video items-center justify-center bg-border">
      <Film className="size-1/4 min-w-4 max-w-10 text-muted" aria-hidden="true" />
      {!hasFailed && (
        <video
          src={`${videoContentUrl(videoId)}#t=${SHOWN_SECOND}`}
          preload="metadata"
          muted
          playsInline
          tabIndex={-1}
          aria-hidden="true"
          onLoadedMetadata={(event) => reportLength(event.currentTarget.duration)}
          onError={() => setHasFailed(true)}
          className="absolute inset-0 size-full object-cover"
        />
      )}
    </div>
  )
}
