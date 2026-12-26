import { fireEvent, screen, waitFor } from '@testing-library/react'
import { beforeEach, expect, test, vi } from 'vitest'
import { ApiError } from '../../api/ApiError'
import { renameVideo, type VideoSummary } from '../../api/videos'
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

/** Opens the dialog, which starts with the present title, and saves another one. */
async function renameTo(newTitle: string) {
  renderWithProviders(<VideoMenu video={video} />, '/library')
  fireEvent.click(screen.getByRole('button', { name: 'Actions for AVL Trees' }))
  fireEvent.click(await screen.findByRole('menuitem', { name: 'Rename' }))
  fireEvent.change(await screen.findByDisplayValue('AVL Trees'), { target: { value: newTitle } })
  fireEvent.click(screen.getByRole('button', { name: 'Save' }))
}

beforeEach(() => {
  vi.mocked(renameVideo).mockReset().mockResolvedValue()
})

test('saves the new title and closes the dialog', async () => {
  await renameTo('Balanced trees')

  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
  expect(renameVideo).toHaveBeenCalledWith('video-1', 'Balanced trees')
})

test('explains why a title was refused, and keeps what the user wrote', async () => {
  vi.mocked(renameVideo).mockRejectedValue(new ApiError(400, 'INVALID_TITLE', null))

  await renameTo(' ')

  expect((await screen.findByRole('alert')).textContent).toBe('A title needs 1 to 200 characters.')
  expect(screen.getByRole<HTMLInputElement>('textbox').value).toBe(' ')
})
