import { useQuery } from '@tanstack/react-query'
import { fetchVideoPage, type VideoFilter, type VideoPage } from '../../api/videos'
import { toServerData, type ServerData } from '../server/serverData'

/** Loads one page of videos and keeps it up to date. Screens that show the same page share it. */
export function useVideoPage(pageNumber: number, filter: VideoFilter): ServerData<VideoPage> {
  const query = useQuery({
    queryKey: ['videos', filter, pageNumber],
    queryFn: ({ signal }) => fetchVideoPage(pageNumber, filter, signal),
  })
  return toServerData(query)
}
