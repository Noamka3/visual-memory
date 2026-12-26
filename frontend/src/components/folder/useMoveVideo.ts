import type { Folder } from '../../api/folders'
import { moveVideo } from '../../api/videos'
import { useNotice } from '../ui/useNotice'
import { libraryErrorMessage } from './libraryErrorMessage'
import { TOP_LEVEL_NAME } from './folderTree'
import { useLibraryChange } from './useLibraryChange'

type Move = {
  videoId: string
  /** Null takes the video out of its folder. */
  folder: Folder | null
}

/** Moves a video, and tells the user how it went. The video stays in its place until the server agrees. */
export function useMoveVideo(): (move: Move) => void {
  const showNotice = useNotice()

  // The notices are part of the change itself, so they are shown even if the dialog has closed.
  async function moveAndTell({ videoId, folder }: Move) {
    try {
      await moveVideo(videoId, folder?.folderId ?? null)
      showNotice(`The video is in ${folder?.name ?? TOP_LEVEL_NAME}`)
    } catch (error) {
      showNotice('The video was not moved', libraryErrorMessage(error))
    }
  }

  return useLibraryChange(moveAndTell).mutate
}
