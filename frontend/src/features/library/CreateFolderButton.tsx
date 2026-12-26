import { FolderPlus } from 'lucide-react'
import { useState } from 'react'
import { createFolder, type Folder } from '../../api/folders'
import { Button } from '../../components/ui/Button'
import { NameDialog } from './NameDialog'

type CreateFolderButtonProps = {
  /** The course to create the folder in. Null creates a course. */
  course: Folder | null
}

export function CreateFolderButton({ course }: CreateFolderButtonProps) {
  const [isOpen, setIsOpen] = useState(false)

  return (
    <>
      <Button variant="secondary" icon={FolderPlus} onClick={() => setIsOpen(true)}>
        Create folder
      </Button>
      <NameDialog
        title={course === null ? 'New course folder' : `New folder in ${course.name}`}
        submitText="Create"
        currentName=""
        isOpen={isOpen}
        onOpenChange={setIsOpen}
        onSave={(name) => createFolder(name, course?.folderId ?? null)}
      />
    </>
  )
}
