import { useState, type Ref } from 'react'
import { Button } from '../../components/ui/Button'

type VideoPlayerProps = {
  ref: Ref<HTMLVideoElement>
  title: string
  url: string
}

/** The browser's own player, or an explanation when the video cannot be played. */
export function VideoPlayer({ ref, title, url }: VideoPlayerProps) {
  const [hasFailed, setHasFailed] = useState(false)

  if (hasFailed) {
    return (
      <div role="alert" className="rounded-xl border border-control p-6">
        <h2 className="text-xl font-semibold">This video cannot be played</h2>
        <p className="mt-2 mb-4 text-muted">
          The file may be damaged or unavailable, the connection may be down, or your browser may
          not support its format.
        </p>
        <Button onClick={() => setHasFailed(false)}>Try again</Button>
      </div>
    )
  }
  return (
    <video
      ref={ref}
      src={url}
      controls
      preload="metadata"
      aria-label={title}
      onError={() => setHasFailed(true)}
      className="aspect-video w-full rounded-xl bg-black"
    />
  )
}
