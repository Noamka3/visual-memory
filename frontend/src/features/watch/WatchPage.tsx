import { useParams } from 'react-router'
import { useVideoStudy } from '../../components/study/useVideoStudy'
import { useVideo } from './useVideo'
import { WatchView } from './WatchView'

/** Plays one video. The address says which. */
export function WatchPage() {
  const { videoId = '' } = useParams()
  const video = useVideo(videoId)
  const study = useVideoStudy()
  // The key starts the page afresh for another video: its player, tabs and errors.
  return <WatchView key={videoId} video={video} study={study} />
}
