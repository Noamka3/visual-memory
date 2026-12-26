import { Modal } from '../../components/ui/Modal'
import { UploadForm } from './UploadForm'
import type { NewVideo } from './useUpload'

type UploadDialogProps = {
  isOpen: boolean
  onOpenChange: (isOpen: boolean) => void
  onSubmit: (newVideo: NewVideo) => void
}

/** The window in which a video is chosen for upload. */
export function UploadDialog({ isOpen, onOpenChange, onSubmit }: UploadDialogProps) {
  return (
    <Modal title="Upload video" isOpen={isOpen} onOpenChange={onOpenChange}>
      <UploadForm onSubmit={onSubmit} />
    </Modal>
  )
}
