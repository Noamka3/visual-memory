import { fireEvent, screen } from '@testing-library/react'
import { Route, Routes } from 'react-router'
import { beforeEach, expect, test, vi } from 'vitest'
import { ApiError } from '../../api/ApiError'
import { fetchVideo, type VideoDetails } from '../../api/videos'
import type { VideoStudy } from '../../components/study/studyData'
import { renderWithProviders } from '../../test/renderWithProviders'
import { WatchPage } from './WatchPage'
import { WatchView } from './WatchView'

vi.mock('../../api/videos', { spy: true })

const fetchVideoMock = vi.mocked(fetchVideo)

const lecture: VideoDetails = {
  videoId: 'video-1',
  title: 'AVL Trees',
  status: 'UPLOADED',
  sizeBytes: 1024,
  createdAt: '2026-12-22T12:00:00Z',
  folderId: null,
  playbackUrl: '/api/v1/videos/video-1/content',
}

const study: VideoStudy = {
  summary: 'Trees that stay balanced.',
  transcript: [],
  notes: [],
  bookmarks: [],
  chapters: [{ seconds: 95, text: 'Rotations' }],
  answers: [],
}

function renderWatchPage() {
  renderWithProviders(
    <Routes>
      <Route path="videos/:videoId" element={<WatchPage />} />
    </Routes>,
    '/videos/video-1',
  )
}

beforeEach(() => {
  fetchVideoMock.mockReset()
})

test('plays the video from the address that the server gave, and says what is still missing', async () => {
  fetchVideoMock.mockResolvedValue(lecture)

  renderWatchPage()

  const player = await screen.findByLabelText('AVL Trees')
  expect(player.getAttribute('src')).toBe(lecture.playbackUrl)
  expect(fetchVideoMock).toHaveBeenCalledWith('video-1', expect.any(AbortSignal))
  expect(screen.getByText('Waiting for processing')).toBeTruthy()
  expect(screen.getByText('No summary yet')).toBeTruthy()
  expect(screen.getByText('No chapters yet')).toBeTruthy()
  expect(screen.getByRole('button', { name: 'Start exam' }).matches(':disabled')).toBe(true)
})

test.each([
  [404, 'VIDEO_NOT_FOUND'],
  [400, 'INVALID_VIDEO_ID'],
])('status %i shows that there is no such video', async (status, code) => {
  fetchVideoMock.mockRejectedValue(new ApiError(status, code, null))

  renderWatchPage()

  expect(await screen.findByRole('heading', { name: 'Video not found' })).toBeTruthy()
  expect(screen.getByRole('link', { name: 'Back to My Library' })).toBeTruthy()
})

test('a connection failure is not shown as a missing video', async () => {
  fetchVideoMock.mockRejectedValue(new TypeError('Failed to fetch'))

  renderWatchPage()

  expect(await screen.findByRole('button', { name: 'Try again' })).toBeTruthy()
  expect(screen.queryByText('Video not found')).toBeNull()
})

test('a video that cannot be played is explained, and can be tried again', async () => {
  fetchVideoMock.mockResolvedValue(lecture)
  renderWatchPage()

  fireEvent.error(await screen.findByLabelText('AVL Trees'))
  expect(screen.getByRole('heading', { name: 'This video cannot be played' })).toBeTruthy()

  fireEvent.click(screen.getByRole('button', { name: 'Try again' }))
  expect(screen.getByLabelText('AVL Trees')).toBeTruthy()
})

test('with study data, a chapter moves the player to its time', () => {
  const loadedVideo = { data: lecture, error: null, isLoading: false, tryAgain: () => {} }
  renderWithProviders(<WatchView video={loadedVideo} study={study} />, '/')

  fireEvent.click(screen.getByRole('button', { name: 'Go to 1:35' }))

  const player = screen.getByLabelText('AVL Trees') as HTMLVideoElement
  expect(player.currentTime).toBe(95)
  expect(screen.getByText('Trees that stay balanced.')).toBeTruthy()
})
