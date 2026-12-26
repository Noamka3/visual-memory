import { Folder as FolderIcon } from 'lucide-react'
import { foldersIn } from '../components/folder/folderTree'
import { useFolders } from '../components/folder/useFolders'
import { SidebarFolder } from './SidebarFolder'

/** The courses as a tree: each opens to show the folders and the videos in it. */
export function SidebarFolders() {
  const { data: folders } = useFolders()
  if (folders === undefined) {
    // Loading, or no connection: the page itself says which.
    return null
  }
  if (folders.length === 0) {
    return (
      <p className="flex items-center gap-3 py-2 ps-8 text-sm text-muted">
        <FolderIcon className="size-4 shrink-0" aria-hidden="true" />
        No folders yet
      </p>
    )
  }
  return (
    <ul aria-label="Courses" className="grid gap-0.5 ps-5">
      {foldersIn(folders, null).map((course) => (
        <SidebarFolder key={course.folderId} folder={course} folders={folders} />
      ))}
    </ul>
  )
}
