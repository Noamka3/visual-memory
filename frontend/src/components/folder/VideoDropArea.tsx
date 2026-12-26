import { useState, type DragEvent, type ReactNode } from 'react'
import type { Folder } from '../../api/folders'
import { useMoveVideo } from './useMoveVideo'
import { droppedVideoId, isVideoDrag } from './videoDrag'

type VideoDropAreaProps = {
  /** Where a dropped video goes. Null takes it out of its folder. */
  folder: Folder | null
  children: ReactNode
}

/** Moves a video that is dropped on it, and is marked while one is over it. */
export function VideoDropArea({ folder, children }: VideoDropAreaProps) {
  const [isVideoOver, setIsVideoOver] = useState(false)
  const moveVideo = useMoveVideo()

  function acceptVideo(event: DragEvent) {
    if (isVideoDrag(event)) {
      event.preventDefault()
      setIsVideoOver(true)
    }
  }

  function leave(event: DragEvent) {
    // The browser also reports leaving when the pointer moves to an element inside this one.
    const isStillInside = event.currentTarget.contains(event.relatedTarget as Node | null)
    if (!isStillInside) {
      setIsVideoOver(false)
    }
  }

  function drop(event: DragEvent) {
    if (!isVideoDrag(event)) {
      return
    }
    event.preventDefault()
    setIsVideoOver(false)
    moveVideo({ videoId: droppedVideoId(event), folder })
  }

  return (
    <div
      onDragOver={acceptVideo}
      onDragLeave={leave}
      onDrop={drop}
      className={isVideoOver ? 'rounded-xl outline-2 outline-offset-2 outline-accent' : undefined}
    >
      {children}
    </div>
  )
}
