import type { Folder } from '../../api/folders'
import type { VideoSummary } from '../../api/videos'
import { placeName } from '../../components/folder/folderTree'
import { VideoCard } from '../../components/video/VideoCard'
import { VideoGrid } from '../../components/video/VideoGrid'
import { VideoMenu } from './VideoMenu'
import { VideoRow } from './VideoRow'
import type { Layout } from './ViewOptions'

type VideoItemsProps = {
  videos: VideoSummary[]
  layout: Layout
  /** When given, every video says which of these folders it is in. */
  foldersToName?: Folder[]
}

/** The videos themselves, as cards or as rows. */
export function VideoItems({ videos, layout, foldersToName }: VideoItemsProps) {
  const VideoItem = layout === 'rows' ? VideoRow : VideoCard
  const items = videos.map((video) => (
    <VideoItem
      key={video.videoId}
      video={video}
      place={foldersToName && placeName(foldersToName, video.folderId)}
      actions={<VideoMenu video={video} />}
    />
  ))

  if (layout === 'rows') {
    return <ul className="grid gap-3">{items}</ul>
  }
  return <VideoGrid>{items}</VideoGrid>
}
