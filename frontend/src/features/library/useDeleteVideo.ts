import { deleteVideo, type VideoSummary } from '../../api/videos'
import { libraryErrorMessage } from '../../components/folder/libraryErrorMessage'
import { useLibraryChange } from '../../components/folder/useLibraryChange'
import { useNotice } from '../../components/ui/useNotice'

/** Deletes a video, and tells the user how it went. */
export function useDeleteVideo(): (video: VideoSummary) => void {
  const showNotice = useNotice()

  // The notices are part of the change itself, so they are shown even if the video has left the list.
  async function deleteAndTell(video: VideoSummary) {
    try {
      await deleteVideo(video.videoId)
      showNotice(`${video.title} was deleted`)
    } catch (error) {
      showNotice('The video was not deleted', libraryErrorMessage(error))
    }
  }

  return useLibraryChange(deleteAndTell).mutate
}
