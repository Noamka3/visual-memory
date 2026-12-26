import type { Folder } from '../../api/folders'
import { foldersWithName } from '../../components/folder/folderTree'
import { libraryAddress, useOpenFolderId } from '../../components/folder/libraryAddress'
import { useVideoPage } from '../../components/video/useVideoPage'
import { EmptyMessage } from './EmptyMessage'
import { FolderList } from './FolderList'
import { VideoList } from './VideoList'

type SearchResultsProps = {
  title: string
  folders: Folder[]
  pageNumber: number
}

/** The folders and the videos whose name contains a text, from the whole library. */
export function SearchResults({ title, folders, pageNumber }: SearchResultsProps) {
  const folderId = useOpenFolderId()
  const videos = useVideoPage(pageNumber, { title })

  return (
    <>
      <FolderList
        label="Matching folders"
        folders={folders}
        shownFolders={foldersWithName(folders, title)}
        showPath
      />
      <VideoList
        videos={videos}
        pageNumber={pageNumber}
        addressOfPage={(number) => libraryAddress({ folderId, title, pageNumber: number })}
        emptyMessage={
          <EmptyMessage
            title="No matching videos"
            text="Only titles are searched, not what is said or shown in the videos."
          />
        }
        foldersToName={folders}
      />
    </>
  )
}
