import type { DragEvent } from 'react'

/** Our own type, so that a dragged file, link or text is never taken for a video of the library. */
const VIDEO_TYPE = 'application/x-visual-memory-video'

export function startVideoDrag(event: DragEvent, videoId: string) {
  // React also reports a drag in a dialog that the video has opened, such as of text in a field.
  const isInDialog = !event.currentTarget.contains(event.target as Node)
  if (isInDialog) {
    return
  }
  event.dataTransfer.setData(VIDEO_TYPE, videoId)
  event.dataTransfer.effectAllowed = 'move'
}

/** While dragging, the browser tells only the type. The id can be read after the drop. */
export function isVideoDrag(event: DragEvent): boolean {
  return event.dataTransfer.types.includes(VIDEO_TYPE)
}

export function droppedVideoId(event: DragEvent): string {
  return event.dataTransfer.getData(VIDEO_TYPE)
}
