import type { ReactNode } from 'react'
import { useSearchParams } from 'react-router'
import type { Folder } from '../../api/folders'
import { findFolder, pathTo } from '../../components/folder/folderTree'
import { libraryAddress, useOpenFolderId } from '../../components/folder/libraryAddress'
import { useFolders } from '../../components/folder/useFolders'
import { LoadError } from '../../components/server/LoadError'
import { LoadingVideos } from '../../components/video/LoadingVideos'
import { FolderContent } from './FolderContent'
import { LibraryHeader } from './LibraryHeader'
import { MissingFolder } from './MissingFolder'
import { MissingPage } from './MissingPage'
import { readPageNumber } from './pageNumber'
import { SearchResults } from './SearchResults'
import { useFocusOnPageChange } from './useFocusOnPageChange'

type LibraryPageProps = {
  uploadButton: ReactNode
}

/**
 * The user's courses, folders and videos. The address says which folder and page are open, and what
 * is searched for.
 */
export function LibraryPage({ uploadButton }: LibraryPageProps) {
  const [searchParams] = useSearchParams()
  const pageNumber = readPageNumber(searchParams)
  const searchedTitle = searchParams.get('title')?.trim() ?? ''
  const openFolderId = useOpenFolderId()
  const headingRef = useFocusOnPageChange(searchParams.toString())

  const { data: folders, error, isLoading, tryAgain } = useFolders()
  const openFolder = findFolder(folders ?? [], openFolderId)

  return (
    <>
      <LibraryHeader
        headingRef={headingRef}
        path={pathTo(folders ?? [], openFolder)}
        searchedTitle={searchedTitle}
        uploadButton={uploadButton}
      />
      {isLoading && <LoadingVideos />}
      {/* When only a refresh fails, the video list below reports it. */}
      {error && !folders && <LoadError error={error} onTryAgain={tryAgain} />}
      {folders && (
        <LibraryContent
          folders={folders}
          openFolderId={openFolderId}
          searchedTitle={searchedTitle}
          pageNumber={pageNumber}
        />
      )}
    </>
  )
}

type LibraryContentProps = {
  folders: Folder[]
  openFolderId: string | null
  searchedTitle: string
  pageNumber: number | null
}

function LibraryContent({
  folders,
  openFolderId,
  searchedTitle,
  pageNumber,
}: LibraryContentProps) {
  if (pageNumber === null) {
    const firstPage = libraryAddress({ folderId: openFolderId, title: searchedTitle })
    return <MissingPage firstPage={firstPage} />
  }
  if (searchedTitle !== '') {
    return <SearchResults title={searchedTitle} folders={folders} pageNumber={pageNumber} />
  }
  if (openFolderId !== null && findFolder(folders, openFolderId) === null) {
    return <MissingFolder />
  }
  return <FolderContent folders={folders} openFolderId={openFolderId} pageNumber={pageNumber} />
}
