import { ChevronRight, Folder as FolderIcon } from 'lucide-react'
import { Link } from 'react-router'
import type { Folder } from '../../api/folders'
import { TOP_LEVEL_NAME } from '../../components/folder/folderTree'
import { libraryAddress } from '../../components/folder/libraryAddress'
import { FolderMenu } from './FolderMenu'

type LibraryPathProps = {
  /** The course and the folder that are open, from the outside in. Empty at the top level. */
  path: Folder[]
}

/** Where the user is in the library, with a way back to every level above. */
export function LibraryPath({ path }: LibraryPathProps) {
  const openFolder = path.at(-1)

  return (
    <div className="my-6 flex items-center gap-3 border-b border-border pb-4 font-medium">
      <FolderIcon className="size-5 shrink-0 text-muted" aria-hidden="true" />
      <nav aria-label="Open folder" className="min-w-0">
        <ol className="flex flex-wrap items-center gap-x-2 gap-y-1">
          <Level name={TOP_LEVEL_NAME} folderId={null} isOpen={openFolder === undefined} />
          {path.map((folder) => (
            <Level
              key={folder.folderId}
              name={folder.name}
              folderId={folder.folderId}
              isOpen={folder === openFolder}
            />
          ))}
        </ol>
      </nav>
      {openFolder && <FolderMenu folder={openFolder} />}
    </div>
  )
}

type LevelProps = {
  name: string
  folderId: string | null
  isOpen: boolean
}

function Level({ name, folderId, isOpen }: LevelProps) {
  const isTopLevel = folderId === null

  return (
    <li className="flex min-w-0 items-center gap-2">
      {!isTopLevel && <ChevronRight className="size-4 shrink-0 text-muted" aria-hidden="true" />}
      {isOpen ? (
        <span dir="auto" aria-current="page" className="wrap-anywhere">
          {name}
        </span>
      ) : (
        <Link dir="auto" to={libraryAddress({ folderId })} className="wrap-anywhere text-accent underline">
          {name}
        </Link>
      )}
    </li>
  )
}
