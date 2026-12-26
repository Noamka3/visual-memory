import { useState, type ReactNode } from 'react'
import type { Folder } from '../../api/folders'
import { lastReachablePage, type VideoPage } from '../../api/videos'
import { LoadError } from '../../components/server/LoadError'
import type { ServerData } from '../../components/server/serverData'
import { LoadingVideos } from '../../components/video/LoadingVideos'
import { MissingPage } from './MissingPage'
import { Pagination } from './Pagination'
import { VideoItems } from './VideoItems'
import { ViewOptions, type Layout } from './ViewOptions'

type VideoListProps = {
  videos: ServerData<VideoPage>
  pageNumber: number
  addressOfPage: (pageNumber: number) => string
  emptyMessage: ReactNode
  /** When given, every video says which of these folders it is in. */
  foldersToName?: Folder[]
}

/** One page of videos in each state: loading, no connection, still empty, with videos. */
export function VideoList({ videos, ...contentProps }: VideoListProps) {
  const { data: videoPage, error, isLoading, tryAgain } = videos
  // Kept here and not deeper, so that the choice stays while another page is loading.
  const [layout, setLayout] = useState<Layout>('cards')

  return (
    <>
      {isLoading && <LoadingVideos />}
      {error && <LoadError error={error} onTryAgain={tryAgain} />}
      {videoPage && (
        <VideoPageContent
          {...contentProps}
          videoPage={videoPage}
          layout={layout}
          onLayoutChange={setLayout}
        />
      )}
    </>
  )
}

type VideoPageContentProps = Omit<VideoListProps, 'videos'> & {
  videoPage: VideoPage
  layout: Layout
  onLayoutChange: (layout: Layout) => void
}

function VideoPageContent({
  videoPage,
  pageNumber,
  addressOfPage,
  emptyMessage,
  foldersToName,
  layout,
  onLayoutChange,
}: VideoPageContentProps) {
  if (videoPage.totalItems === 0) {
    return emptyMessage
  }
  if (videoPage.items.length === 0) {
    return <MissingPage firstPage={addressOfPage(1)} />
  }
  return (
    <>
      <ViewOptions
        videoCount={videoPage.totalItems}
        layout={layout}
        onLayoutChange={onLayoutChange}
      />
      <VideoItems videos={videoPage.items} layout={layout} foldersToName={foldersToName} />
      <Pagination
        pageNumber={pageNumber}
        lastPage={lastReachablePage(videoPage.totalPages)}
        addressOfPage={addressOfPage}
      />
    </>
  )
}
