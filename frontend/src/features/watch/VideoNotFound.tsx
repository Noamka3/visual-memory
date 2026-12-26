import { Link } from 'react-router'

/** Shown when the address leads to a video that does not exist. */
export function VideoNotFound() {
  return (
    <>
      <h1 className="text-3xl font-bold">Video not found</h1>
      <p className="mt-2 text-muted">There is no video at this address.</p>
      <Link to="/library" className="mt-6 inline-block text-accent underline">
        Back to My Library
      </Link>
    </>
  )
}
