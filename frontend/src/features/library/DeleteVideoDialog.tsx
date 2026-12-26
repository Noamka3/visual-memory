import type { VideoSummary } from '../../api/videos'
import { Button } from '../../components/ui/Button'
import { Modal } from '../../components/ui/Modal'
import { useDeleteVideo } from './useDeleteVideo'

type DeleteVideoDialogProps = {
  video: VideoSummary
  isOpen: boolean
  onOpenChange: (isOpen: boolean) => void
}

/** Always asks before deleting a video, because it cannot be brought back. */
export function DeleteVideoDialog({ video, isOpen, onOpenChange }: DeleteVideoDialogProps) {
  const deleteVideo = useDeleteVideo()

  function confirm() {
    onOpenChange(false)
    deleteVideo(video)
  }

  return (
    <Modal title={`Delete ${video.title}?`} isOpen={isOpen} onOpenChange={onOpenChange}>
      <p className="mb-6 text-muted">
        The video and its file will be deleted for good. This cannot be undone.
      </p>
      <div className="flex flex-wrap justify-end gap-3">
        <Button variant="secondary" onClick={() => onOpenChange(false)}>
          Cancel
        </Button>
        <Button onClick={confirm}>Delete video</Button>
      </div>
    </Modal>
  )
}
