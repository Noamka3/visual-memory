import { ChevronDown, ChevronRight, Folder as ClosedFolder, FolderOpen } from 'lucide-react'
import { useState } from 'react'
import { Link } from 'react-router'
import type { Folder } from '../api/folders'
import { findFolder, foldersIn, pathTo } from '../components/folder/folderTree'
import { libraryAddress, useOpenFolderId } from '../components/folder/libraryAddress'
import { VideoDropArea } from '../components/folder/VideoDropArea'
import { FolderMenu } from '../features/library/FolderMenu'
import { SidebarVideos } from './SidebarVideos'

type SidebarFolderProps = {
  folder: Folder
  folders: Folder[]
}

/**
 * One folder of the tree. A click on its name opens its page and shows what is in it; another click
 * hides that again. The arrow only shows or hides, and the page stays.
 */
export function SidebarFolder({ folder, folders }: SidebarFolderProps) {
  const openFolderId = useOpenFolderId()
  const isOnPage = openFolderId === folder.folderId
  const innerFolders = foldersIn(folders, folder.folderId)
  // At first, the way to the folder that is on the page is expanded.
  const [isExpanded, setIsExpanded] = useState(() =>
    pathTo(folders, findFolder(folders, openFolderId)).includes(folder),
  )

  return (
    <li>
      <VideoDropArea folder={folder}>
        <FolderLine
          folder={folder}
          isOnPage={isOnPage}
          isExpanded={isExpanded}
          onToggle={() => setIsExpanded(!isExpanded)}
          onOpen={() => setIsExpanded(!isOnPage || !isExpanded)}
        />
      </VideoDropArea>
      {isExpanded && (
        <ul
          aria-label={`In ${folder.name}`}
          className="ms-4 grid gap-0.5 border-s border-border ps-2"
        >
          {innerFolders.map((innerFolder) => (
            <SidebarFolder key={innerFolder.folderId} folder={innerFolder} folders={folders} />
          ))}
          <SidebarVideos folder={folder} hasInnerFolders={innerFolders.length > 0} />
        </ul>
      )}
    </li>
  )
}

type FolderLineProps = {
  folder: Folder
  isOnPage: boolean
  isExpanded: boolean
  onToggle: () => void
  onOpen: () => void
}

function FolderLine({ folder, isOnPage, isExpanded, onToggle, onOpen }: FolderLineProps) {
  const Arrow = isExpanded ? ChevronDown : ChevronRight
  const FolderIcon = isExpanded ? FolderOpen : ClosedFolder

  return (
    <div className="flex items-center rounded-lg text-sm hover:bg-border has-aria-[current=page]:bg-border">
      <button
        type="button"
        onClick={onToggle}
        aria-expanded={isExpanded}
        aria-label={`Contents of ${folder.name}`}
        className="shrink-0 cursor-pointer rounded-md p-1.5 text-muted"
      >
        <Arrow className="size-4" aria-hidden="true" />
      </button>
      <Link
        to={libraryAddress({ folderId: folder.folderId })}
        onClick={onOpen}
        aria-current={isOnPage ? 'page' : undefined}
        title={folder.name}
        className="flex min-w-0 flex-1 items-center gap-2 rounded-lg py-2 pe-1 aria-[current=page]:font-semibold"
      >
        <FolderIcon className="size-4 shrink-0 text-accent" aria-hidden="true" />
        <span dir="auto" className="truncate">
          {folder.name}
        </span>
      </Link>
      <FolderMenu folder={folder} />
    </div>
  )
}
