import { useState } from 'react'
import { VideoFrame } from './VideoFrame'

type VideoThumbnailProps = {
  videoId: string
}

/** A frame of the video, with its length in the corner. */
export function VideoThumbnail({ videoId }: VideoThumbnailProps) {
  const [length, setLength] = useState<string | null>(null)

  return (
    <div className="relative">
      <VideoFrame videoId={videoId} onLengthKnown={setLength} />
      {length !== null && (
        <span className="absolute end-2 bottom-2 rounded-md bg-black/75 px-1.5 py-0.5 text-xs text-white">
          {length}
        </span>
      )}
    </div>
  )
}
