import { VideoGrid } from './VideoGrid'

const PLACEHOLDERS = ['first', 'second', 'third', 'fourth']

/** Empty cards in the place of the videos, until they arrive. */
export function LoadingVideos() {
  return (
    <>
      <p role="status" className="sr-only">
        Loading videos…
      </p>
      <div aria-hidden="true">
        <VideoGrid>
          {PLACEHOLDERS.map((name) => (
            <li key={name} className="h-72 rounded-xl bg-border motion-safe:animate-pulse" />
          ))}
        </VideoGrid>
      </div>
    </>
  )
}
