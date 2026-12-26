import { EmptyMessage } from './EmptyMessage'

type EmptyLibraryProps = {
  /** The open folder. Null at the top level. */
  folderId: string | null
  hasFolders: boolean
}

/** Shown when the open place has no videos. */
export function EmptyLibrary({ folderId, hasFolders }: EmptyLibraryProps) {
  if (folderId !== null) {
    return (
      <EmptyMessage
        title="No videos here yet"
        text="Upload a video, or move one into this folder."
      />
    )
  }
  if (hasFolders) {
    return (
      <EmptyMessage
        title="No videos outside your courses"
        text="Videos that are in no folder appear here."
      />
    )
  }
  return <EmptyMessage title="No videos yet" text="Videos that you upload will appear here." />
}
