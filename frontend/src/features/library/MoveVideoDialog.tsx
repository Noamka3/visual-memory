import { useState, type FormEvent } from 'react'
import type { VideoSummary } from '../../api/videos'
import { FolderSelect } from '../../components/folder/FolderSelect'
import { findFolder } from '../../components/folder/folderTree'
import { useFolders } from '../../components/folder/useFolders'
import { useMoveVideo } from '../../components/folder/useMoveVideo'
import { Button } from '../../components/ui/Button'
import { Modal } from '../../components/ui/Modal'

type MoveVideoDialogProps = {
  video: VideoSummary
  isOpen: boolean
  onOpenChange: (isOpen: boolean) => void
}

/** Moves a video without dragging: with the keyboard, or on a phone. */
export function MoveVideoDialog({ video, isOpen, onOpenChange }: MoveVideoDialogProps) {
  return (
    <Modal title={`Move ${video.title}`} isOpen={isOpen} onOpenChange={onOpenChange}>
      <MoveVideoForm video={video} onDone={() => onOpenChange(false)} />
    </Modal>
  )
}

function MoveVideoForm({ video, onDone }: { video: VideoSummary; onDone: () => void }) {
  const folders = useFolders().data ?? []
  const [folderId, setFolderId] = useState(video.folderId)
  const moveVideo = useMoveVideo()

  function submit(event: FormEvent) {
    event.preventDefault()
    moveVideo({ videoId: video.videoId, folder: findFolder(folders, folderId) })
    onDone()
  }

  return (
    <form onSubmit={submit} className="grid gap-6">
      <FolderSelect label="Folder" folders={folders} folderId={folderId} onChange={setFolderId} />
      <Button type="submit" className="justify-self-end">
        Move
      </Button>
    </form>
  )
}
