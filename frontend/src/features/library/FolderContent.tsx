import type { Folder } from '../../api/folders'
import { NO_FOLDER } from '../../api/videos'
import { foldersIn } from '../../components/folder/folderTree'
import { libraryAddress } from '../../components/folder/libraryAddress'
import { useVideoPage } from '../../components/video/useVideoPage'
import { EmptyLibrary } from './EmptyLibrary'
import { FolderList } from './FolderList'
import { VideoList } from './VideoList'

type FolderContentProps = {
  folders: Folder[]
  /** Null at the top level. */
  openFolderId: string | null
  pageNumber: number
}

/** The folders and the videos of the open place. */
export function FolderContent({ folders, openFolderId, pageNumber }: FolderContentProps) {
  // At the top level, only the videos that are in no folder: the others are in the courses above.
  const videos = useVideoPage(pageNumber, { folder: openFolderId ?? NO_FOLDER })

  return (
    <>
      <FolderList
        label={openFolderId === null ? 'Courses' : 'Folders'}
        folders={folders}
        shownFolders={foldersIn(folders, openFolderId)}
      />
      <VideoList
        videos={videos}
        pageNumber={pageNumber}
        addressOfPage={(number) => libraryAddress({ folderId: openFolderId, pageNumber: number })}
        emptyMessage={<EmptyLibrary folderId={openFolderId} hasFolders={folders.length > 0} />}
      />
    </>
  )
}
