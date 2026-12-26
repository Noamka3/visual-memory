import { ApiError } from '../../api/ApiError'
import type { VideoDetails } from '../../api/videos'
import { LoadError } from '../../components/server/LoadError'
import type { ServerData } from '../../components/server/serverData'
import type { VideoStudy } from '../../components/study/studyData'
import { VideoNotFound } from './VideoNotFound'
import { VideoWorkspace } from './VideoWorkspace'

type WatchViewProps = {
  video: ServerData<VideoDetails>
  study: VideoStudy
}

/** The watch page in each state: loading, no such video, no connection, or the video itself. */
export function WatchView({ video, study }: WatchViewProps) {
  const { data, error, isLoading, tryAgain } = video

  if (error && isNotFound(error)) {
    return <VideoNotFound />
  }
  return (
    <>
      {isLoading && <p role="status">Loading the video…</p>}
      {error && <LoadError error={error} onTryAgain={tryAgain} />}
      {data && <VideoWorkspace video={data} study={study} />}
    </>
  )
}

/** 404: no such video. 400: the address does not even hold a valid video id. */
function isNotFound(error: Error): boolean {
  return error instanceof ApiError && (error.status === 404 || error.status === 400)
}
