import { FolderInput, Pencil, Trash2 } from 'lucide-react'
import { useState } from 'react'
import { renameVideo, type VideoSummary } from '../../api/videos'
import { ActionMenu } from '../../components/ui/ActionMenu'
import { DeleteVideoDialog } from './DeleteVideoDialog'
import { MoveVideoDialog } from './MoveVideoDialog'
import { NameDialog } from './NameDialog'

type VideoMenuProps = {
  video: VideoSummary
}

/** What can be done with a video. */
export function VideoMenu({ video }: VideoMenuProps) {
  const [isRenaming, setIsRenaming] = useState(false)
  const [isMoving, setIsMoving] = useState(false)
  const [isDeleting, setIsDeleting] = useState(false)

  return (
    <>
      <ActionMenu
        label={`Actions for ${video.title}`}
        actions={[
          { text: 'Rename', icon: Pencil, onSelect: () => setIsRenaming(true) },
          { text: 'Move to folder', icon: FolderInput, onSelect: () => setIsMoving(true) },
          { text: 'Delete', icon: Trash2, onSelect: () => setIsDeleting(true) },
        ]}
      />
      <NameDialog
        title={`Rename ${video.title}`}
        submitText="Save"
        currentName={video.title}
        isOpen={isRenaming}
        onOpenChange={setIsRenaming}
        onSave={(title) => renameVideo(video.videoId, title)}
      />
      <MoveVideoDialog video={video} isOpen={isMoving} onOpenChange={setIsMoving} />
      <DeleteVideoDialog video={video} isOpen={isDeleting} onOpenChange={setIsDeleting} />
    </>
  )
}
