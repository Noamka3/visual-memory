import { Pencil, Trash2 } from 'lucide-react'
import { useState } from 'react'
import { renameFolder, type Folder } from '../../api/folders'
import { ActionMenu } from '../../components/ui/ActionMenu'
import { DeleteFolderDialog } from './DeleteFolderDialog'
import { NameDialog } from './NameDialog'
import { useDeleteFolder } from './useDeleteFolder'

type FolderMenuProps = {
  folder: Folder
}

/** What can be done with a course or a folder. */
export function FolderMenu({ folder }: FolderMenuProps) {
  const [isRenaming, setIsRenaming] = useState(false)
  const deletion = useDeleteFolder(folder)

  return (
    <>
      <ActionMenu
        label={`Actions for ${folder.name}`}
        actions={[
          { text: 'Rename', icon: Pencil, onSelect: () => setIsRenaming(true) },
          { text: 'Delete', icon: Trash2, onSelect: deletion.start },
        ]}
      />
      <NameDialog
        title={`Rename ${folder.name}`}
        submitText="Save"
        currentName={folder.name}
        isOpen={isRenaming}
        onOpenChange={setIsRenaming}
        onSave={(name) => renameFolder(folder.folderId, name)}
      />
      <DeleteFolderDialog
        folder={folder}
        contents={deletion.contentsToConfirm}
        onConfirm={deletion.confirm}
        onCancel={deletion.cancel}
      />
    </>
  )
}
