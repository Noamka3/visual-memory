import { fireEvent, screen } from '@testing-library/react'
import { beforeEach, expect, test, vi } from 'vitest'
import { ApiError } from '../../api/ApiError'
import { deleteVideo, type VideoSummary } from '../../api/videos'
import { renderWithProviders } from '../../test/renderWithProviders'
import { VideoMenu } from './VideoMenu'

vi.mock('../../api/videos', { spy: true })

const video: VideoSummary = {
  videoId: 'video-1',
  title: 'AVL Trees',
  status: 'UPLOADED',
  sizeBytes: 1024,
  createdAt: '2026-12-22T12:00:00Z',
  folderId: null,
}

async function askToDelete() {
  renderWithProviders(<VideoMenu video={video} />, '/library')
  fireEvent.click(screen.getByRole('button', { name: 'Actions for AVL Trees' }))
  fireEvent.click(await screen.findByRole('menuitem', { name: 'Delete' }))
  await screen.findByRole('dialog', { name: 'Delete AVL Trees?' })
}

beforeEach(() => {
  vi.mocked(deleteVideo).mockReset().mockResolvedValue()
})

test('a video is deleted only after the user agrees', async () => {
  await askToDelete()
  expect(deleteVideo).not.toHaveBeenCalled()

  fireEvent.click(screen.getByRole('button', { name: 'Delete video' }))

  expect(await screen.findByText('AVL Trees was deleted')).toBeTruthy()
  expect(deleteVideo).toHaveBeenCalledWith('video-1')
})

test('cancelling keeps the video', async () => {
  await askToDelete()

  fireEvent.click(screen.getByRole('button', { name: 'Cancel' }))

  expect(screen.queryByRole('dialog')).toBeNull()
  expect(deleteVideo).not.toHaveBeenCalled()
})

test('explains why a video was not deleted', async () => {
  vi.mocked(deleteVideo).mockRejectedValue(new ApiError(409, 'VIDEO_IN_PROCESSING', null))
  await askToDelete()

  fireEvent.click(screen.getByRole('button', { name: 'Delete video' }))

  expect(await screen.findByText('The video was not deleted')).toBeTruthy()
  expect(screen.getByText(/It is being processed/)).toBeTruthy()
})
