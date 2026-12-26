import { Folder as FolderIcon } from 'lucide-react'
import { Link } from 'react-router'
import type { Folder } from '../../api/folders'
import { countVideos, describeVideoCount, placeName } from '../../components/folder/folderTree'
import { libraryAddress } from '../../components/folder/libraryAddress'
import { VideoDropArea } from '../../components/folder/VideoDropArea'
import { FolderMenu } from './FolderMenu'

type FolderListProps = {
  label: string
  /** Every folder: a course counts the videos of its folders too. */
  folders: Folder[]
  shownFolders: Folder[]
  /** Names a folder together with its course: "Algebra / Lectures". */
  showPath?: boolean
}

/** Folders as cards. A video can be dropped on each. */
export function FolderList({ label, folders, shownFolders, showPath = false }: FolderListProps) {
  if (shownFolders.length === 0) {
    return null
  }

  return (
    <ul
      aria-label={label}
      className="mb-8 grid grid-cols-[repeat(auto-fill,minmax(min(100%,16rem),1fr))] gap-4"
    >
      {shownFolders.map((folder) => (
        <li key={folder.folderId}>
          <VideoDropArea folder={folder}>
            <FolderCard
              folder={folder}
              name={showPath ? placeName(folders, folder.folderId) : folder.name}
              videoCount={countVideos(folders, folder)}
            />
          </VideoDropArea>
        </li>
      ))}
    </ul>
  )
}

type FolderCardProps = {
  folder: Folder
  name: string
  videoCount: number
}

function FolderCard({ folder, name, videoCount }: FolderCardProps) {
  return (
    <div className="relative flex items-center gap-3 rounded-xl border border-border bg-sidebar p-4 outline-offset-2 outline-foreground hover:border-control has-[a:focus-visible]:outline-2">
      <FolderIcon className="size-8 shrink-0 text-accent" aria-hidden="true" />
      <div className="min-w-0 flex-1">
        <Link
          to={libraryAddress({ folderId: folder.folderId })}
          title={name}
          className="block truncate font-semibold outline-none after:absolute after:inset-0"
        >
          <bdi>{name}</bdi>
        </Link>
        <p className="text-sm text-muted">{describeVideoCount(videoCount)}</p>
      </div>
      <FolderMenu folder={folder} />
    </div>
  )
}
