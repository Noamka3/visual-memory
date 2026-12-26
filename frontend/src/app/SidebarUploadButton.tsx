import { Upload } from 'lucide-react'
import { useUpload } from '../features/upload/useUpload'
import { SidebarLabel } from './SidebarLabel'

type SidebarUploadButtonProps = {
  isCollapsed: boolean
}

/** Opens the upload dialog from every page. */
export function SidebarUploadButton({ isCollapsed }: SidebarUploadButtonProps) {
  const { isUploading, openDialog } = useUpload()
  const label = 'Upload video'

  return (
    <button
      type="button"
      onClick={openDialog}
      disabled={isUploading}
      title={isCollapsed ? label : undefined}
      className="flex cursor-pointer items-center gap-3 rounded-lg px-3 py-2.5 hover:bg-border disabled:cursor-not-allowed disabled:opacity-60"
    >
      <Upload className="size-5 shrink-0" aria-hidden="true" />
      <SidebarLabel text={label} isCollapsed={isCollapsed} />
    </button>
  )
}
