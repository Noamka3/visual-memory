import type { ReactNode } from 'react'
import { Link } from 'react-router'
import type { Folder } from '../api/folders'
import { libraryAddress } from '../components/folder/libraryAddress'
import { useVideoPage } from '../components/video/useVideoPage'
import { SidebarVideo } from './SidebarVideo'

const FIRST_PAGE = 1

type SidebarVideosProps = {
  folder: Folder
  /** Then the tree already shows something in it, and a lack of videos needs no words. */
  hasInnerFolders: boolean
}

/** The newest videos directly in a folder, as lines of the tree. The library has all of them. */
export function SidebarVideos({ folder, hasInnerFolders }: SidebarVideosProps) {
  const { data: videoPage, error } = useVideoPage(FIRST_PAGE, { folder: folder.folderId })
  if (videoPage === undefined) {
    return <Note>{error ? 'Could not be loaded' : 'Loading…'}</Note>
  }
  if (videoPage.totalItems === 0) {
    return hasInnerFolders ? null : <Note>No videos</Note>
  }
  return (
    <>
      {videoPage.items.map((video) => (
        <SidebarVideo key={video.videoId} video={video} />
      ))}
      {videoPage.totalPages > 1 && (
        <Note>
          <Link to={libraryAddress({ folderId: folder.folderId })} className="underline">
            All {videoPage.totalItems} videos
          </Link>
        </Note>
      )}
    </>
  )
}

function Note({ children }: { children: ReactNode }) {
  return <li className="px-2 py-1.5 text-sm text-muted">{children}</li>
}
