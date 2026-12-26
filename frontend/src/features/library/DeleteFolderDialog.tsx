import type { Folder } from '../../api/folders'
import { describeVideoCount } from '../../components/folder/folderTree'
import { Button } from '../../components/ui/Button'
import { Modal } from '../../components/ui/Modal'
import type { FolderContents } from './useDeleteFolder'

type DeleteFolderDialogProps = {
  folder: Folder
  /** What is in the folder. Null while there is nothing to confirm: the dialog is closed then. */
  contents: FolderContents | null
  onConfirm: () => void
  onCancel: () => void
}

/** Asks before deleting a folder that is not empty. */
export function DeleteFolderDialog({
  folder,
  contents,
  onConfirm,
  onCancel,
}: DeleteFolderDialogProps) {
  return (
    <Modal title={`Delete ${folder.name}?`} isOpen={contents !== null} onOpenChange={onCancel}>
      {contents && <p className="font-medium">It contains {describeContents(contents)}.</p>}
      <p className="mt-2 mb-6 text-muted">
        {contents?.videoCount === 0
          ? 'Everything in it will be deleted too.'
          : 'No video will be deleted: the videos will move back to My Library.'}
      </p>
      <div className="flex flex-wrap justify-end gap-3">
        <Button variant="secondary" onClick={onCancel}>
          Cancel
        </Button>
        <Button onClick={onConfirm}>Delete folder</Button>
      </div>
    </Modal>
  )
}

function describeContents({ videoCount, folderCount }: FolderContents): string {
  const parts = []
  if (videoCount > 0) {
    parts.push(describeVideoCount(videoCount))
  }
  if (folderCount > 0) {
    parts.push(folderCount === 1 ? '1 folder' : `${folderCount} folders`)
  }
  return parts.join(' and ')
}
