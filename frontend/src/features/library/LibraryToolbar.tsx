import type { ReactNode } from 'react'
import type { Folder } from '../../api/folders'
import { CreateFolderButton } from './CreateFolderButton'
import { SearchBox } from './SearchBox'

type LibraryToolbarProps = {
  /** Null at the top level. */
  openFolder: Folder | null
  searchedTitle: string
  uploadButton: ReactNode
}

/** The actions of the library. */
export function LibraryToolbar({ openFolder, searchedTitle, uploadButton }: LibraryToolbarProps) {
  const isInsideCourse = openFolder !== null && openFolder.parentId !== null

  return (
    <div className="flex flex-wrap gap-4">
      <SearchBox searchedTitle={searchedTitle} />
      {/* There are two levels: a folder of a course cannot contain another. */}
      {!isInsideCourse && <CreateFolderButton course={openFolder} />}
      {uploadButton}
    </div>
  )
}
