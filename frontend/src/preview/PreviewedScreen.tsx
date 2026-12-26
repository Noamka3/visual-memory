import { foldersIn } from '../components/folder/folderTree'
import type { ServerData } from '../components/server/serverData'
import { useVideoStudy } from '../components/study/useVideoStudy'
import { DashboardView } from '../features/dashboard/DashboardView'
import { EmptyLibrary } from '../features/library/EmptyLibrary'
import { FolderList } from '../features/library/FolderList'
import { LibraryHeader } from '../features/library/LibraryHeader'
import { VideoList } from '../features/library/VideoList'
import { ProgressView } from '../features/progress/ProgressView'
import { UploadButton } from '../features/upload/UploadButton'
import { UploadStatus } from '../features/upload/UploadStatus'
import type { Upload } from '../features/upload/useUpload'
import { WatchView } from '../features/watch/WatchView'
import type { ScreenName, StateName } from './previewChoices'
import {
  emptyOverview,
  emptyVideoPage,
  sampleFolders,
  sampleOverview,
  sampleStudy,
  sampleVideoDetails,
  sampleVideoPage,
} from './sampleData'

type PreviewedScreenProps = {
  screenName: ScreenName
  stateName: StateName
}

/** The real components of a screen, with made-up data for the chosen state. */
export function PreviewedScreen({ screenName, stateName }: PreviewedScreenProps) {
  const emptyStudy = useVideoStudy()
  const hasData = stateName === 'With data'
  const overview = hasData ? sampleOverview : emptyOverview
  const videos = inState(stateName, hasData ? sampleVideoPage : emptyVideoPage)

  switch (screenName) {
    case 'Dashboard':
      return <DashboardView videos={videos} study={overview} uploadButton={<UploadButton />} />
    case 'Library':
      return (
        <>
          <LibraryHeader path={[]} searchedTitle="" uploadButton={<UploadButton />} />
          {hasData && (
            <FolderList
              label="Courses"
              folders={sampleFolders}
              shownFolders={foldersIn(sampleFolders, null)}
            />
          )}
          <VideoList
            videos={videos}
            pageNumber={1}
            addressOfPage={() => '/preview'}
            emptyMessage={<EmptyLibrary folderId={null} hasFolders={false} />}
          />
        </>
      )
    case 'Watch':
      return (
        <WatchView
          video={inState(stateName, sampleVideoDetails)}
          study={hasData ? sampleStudy : emptyStudy}
        />
      )
    case 'Progress':
      return <ProgressView study={overview} />
    case 'Upload':
      return <UploadStatus upload={UPLOADS[stateName]} onCancel={ignore} onDismiss={ignore} />
  }
}

const SAMPLE_TITLE = 'Understanding AVL Trees'

const UPLOADS: Record<StateName, Upload> = {
  Loading: { step: 'sending', title: SAMPLE_TITLE, percent: 45 },
  'No connection': { step: 'failed', title: SAMPLE_TITLE, reason: 'The connection was lost.' },
  Empty: { step: 'saving', title: SAMPLE_TITLE },
  'With data': { step: 'done', title: SAMPLE_TITLE, note: null },
}

function inState<Data>(stateName: StateName, data: Data): ServerData<Data> {
  const isLoading = stateName === 'Loading'
  const hasFailed = stateName === 'No connection'
  return {
    data: isLoading || hasFailed ? undefined : data,
    error: hasFailed ? new TypeError('Failed to fetch') : null,
    isLoading,
    tryAgain: ignore,
  }
}

function ignore() {
  // The preview has no server to ask.
}
