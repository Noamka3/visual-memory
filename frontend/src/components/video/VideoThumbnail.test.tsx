import { fireEvent, render } from '@testing-library/react'
import { expect, test } from 'vitest'
import { VideoThumbnail } from './VideoThumbnail'

function renderThumbnail() {
  const { container } = render(<VideoThumbnail videoId="video-1" />)
  return container
}

function videoIn(container: HTMLElement): HTMLVideoElement {
  const video = container.querySelector('video')
  if (video === null) {
    throw new Error('the thumbnail has no video')
  }
  return video
}

function reportDuration(video: HTMLVideoElement, seconds: number) {
  Object.defineProperty(video, 'duration', { value: seconds })
  fireEvent.loadedMetadata(video)
}

test('shows a frame of the stored video, and its length once that is known', () => {
  const container = renderThumbnail()
  const video = videoIn(container)
  expect(video.getAttribute('src')).toBe('/api/v1/videos/video-1/content#t=15')
  expect(container.textContent).toBe('')

  reportDuration(video, 1295)

  expect(container.textContent).toBe('21:35')
})

test('leaves the length out when the file does not tell it', () => {
  const container = renderThumbnail()

  reportDuration(videoIn(container), Infinity)

  expect(container.textContent).toBe('')
})

test('shows only the icon when the browser cannot show the video', () => {
  const container = renderThumbnail()

  fireEvent.error(videoIn(container))

  expect(container.querySelector('video')).toBeNull()
  expect(container.querySelector('svg')).toBeTruthy()
})
