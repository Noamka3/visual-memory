import { useQuery } from '@tanstack/react-query'
import { fetchVideo, type VideoDetails } from '../../api/videos'
import { toServerData, type ServerData } from '../../components/server/serverData'

/** Loads the details of one video. */
export function useVideo(videoId: string): ServerData<VideoDetails> {
  const query = useQuery({
    queryKey: ['video', videoId],
    queryFn: ({ signal }) => fetchVideo(videoId, signal),
  })
  return toServerData(query)
}
