import { Upload } from 'lucide-react'
import { Button } from '../../components/ui/Button'
import { useUpload } from './useUpload'

/** Opens the upload dialog. */
export function UploadButton() {
  const { isUploading, openDialog } = useUpload()

  return (
    <Button
      icon={Upload}
      onClick={openDialog}
      disabled={isUploading}
      title={isUploading ? 'Another video is being uploaded' : undefined}
    >
      Upload video
    </Button>
  )
}
