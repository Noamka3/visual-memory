import { useQuery } from '@tanstack/react-query'
import { fetchFolders, type Folder } from '../../api/folders'
import { toServerData, type ServerData } from '../server/serverData'

/** Loads the courses and folders and keeps them up to date. All screens share them. */
export function useFolders(): ServerData<Folder[]> {
  const query = useQuery({
    queryKey: ['folders'],
    queryFn: ({ signal }) => fetchFolders(signal),
  })
  return toServerData(query)
}
