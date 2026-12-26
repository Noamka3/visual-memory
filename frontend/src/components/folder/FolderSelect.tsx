import type { Folder } from '../../api/folders'
import { foldersIn, placeName, TOP_LEVEL_NAME } from './folderTree'

type FolderSelectProps = {
  label: string
  folders: Folder[]
  /** Null for no folder. */
  folderId: string | null
  onChange: (folderId: string | null) => void
}

/** Chooses a course, a folder, or none. */
export function FolderSelect({ label, folders, folderId, onChange }: FolderSelectProps) {
  // Every course is followed by its folders.
  const inOrder = foldersIn(folders, null).flatMap((course) => [
    course,
    ...foldersIn(folders, course.folderId),
  ])

  return (
    <label className="grid gap-2 font-medium">
      {label}
      <select
        value={folderId ?? ''}
        onChange={(event) => onChange(event.target.value === '' ? null : event.target.value)}
        className="min-w-0 rounded-lg border border-control bg-background px-3 py-2.5 font-normal"
      >
        <option value="">{TOP_LEVEL_NAME}</option>
        {inOrder.map((folder) => (
          <option key={folder.folderId} value={folder.folderId}>
            {placeName(folders, folder.folderId)}
          </option>
        ))}
      </select>
    </label>
  )
}
