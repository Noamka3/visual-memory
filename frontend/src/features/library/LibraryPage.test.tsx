import { fireEvent, screen } from '@testing-library/react'
import { afterEach, beforeEach, expect, test, vi } from 'vitest'
import { ApiError } from '../../api/ApiError'
import { fetchFolders } from '../../api/folders'
import { fetchVideoPage, NO_FOLDER, type VideoPage, type VideoSummary } from '../../api/videos'
import { renderWithProviders } from '../../test/renderWithProviders'
import { LibraryPage } from './LibraryPage'

vi.mock('../../api/videos', { spy: true })
vi.mock('../../api/folders', { spy: true })

const fetchVideoPageMock = vi.mocked(fetchVideoPage)

const lecture: VideoSummary = {
  videoId: '7b0f3c1e-0000-4000-8000-000000000001',
  title: 'AVL Trees',
  status: 'UPLOADED',
  sizeBytes: 25 * 1024 * 1024,
  createdAt: '2026-12-22T12:00:00Z',
  folderId: null,
}

const emptyLibrary: VideoPage = { items: [], totalItems: 0, totalPages: 0 }
const onlyPage: VideoPage = { items: [lecture], totalItems: 1, totalPages: 1 }
const oneOfThreePages: VideoPage = { items: [lecture], totalItems: 41, totalPages: 3 }

function renderLibraryAt(address: string) {
  renderWithProviders(<LibraryPage uploadButton={null} />, address)
}

beforeEach(() => {
  fetchVideoPageMock.mockReset()
  vi.mocked(fetchFolders).mockResolvedValue([])
})

afterEach(() => {
  vi.restoreAllMocks()
})

test('shows what is known about each video', async () => {
  fetchVideoPageMock.mockResolvedValue(onlyPage)

  renderLibraryAt('/library')

  expect(await screen.findByRole('heading', { name: 'AVL Trees' })).toBeTruthy()
  expect(screen.getByText('Waiting for processing')).toBeTruthy()
  expect(screen.getByText('Dec 22, 2026')).toBeTruthy()
  expect(screen.getByText('25 MB')).toBeTruthy()
  expect(screen.queryByRole('navigation', { name: 'Library pages' })).toBeNull()
})

test('says that it is loading until the answer arrives', () => {
  fetchVideoPageMock.mockReturnValue(new Promise(() => {}))

  renderLibraryAt('/library')

  expect(screen.getByRole('status').textContent).toBe('Loading videos…')
})

test('explains an empty library', async () => {
  fetchVideoPageMock.mockResolvedValue(emptyLibrary)

  renderLibraryAt('/library')

  expect(await screen.findByRole('heading', { name: 'No videos yet' })).toBeTruthy()
})

test('after a connection failure, "Try again" loads the videos', async () => {
  fetchVideoPageMock.mockRejectedValueOnce(new TypeError('Failed to fetch'))
  fetchVideoPageMock.mockResolvedValueOnce(onlyPage)
  renderLibraryAt('/library')

  const alert = await screen.findByRole('alert')
  expect(alert.textContent).toContain('The server could not be reached')
  fireEvent.click(screen.getByRole('button', { name: 'Try again' }))

  expect(await screen.findByRole('heading', { name: 'AVL Trees' })).toBeTruthy()
  expect(screen.queryByRole('alert')).toBeNull()
})

test('a server error shows the request id, to find it in the log', async () => {
  fetchVideoPageMock.mockRejectedValue(new ApiError(500, 'INTERNAL_ERROR', 'request-1'))

  renderLibraryAt('/library')

  const alert = await screen.findByRole('alert')
  expect(alert.textContent).toContain('The server could not complete the request')
  expect(alert.textContent).toContain('request-1')
})

test('videos that are already shown stay when refreshing them fails', async () => {
  fetchVideoPageMock.mockResolvedValueOnce(onlyPage)
  fetchVideoPageMock.mockRejectedValueOnce(new TypeError('Failed to fetch'))
  renderLibraryAt('/library')
  await screen.findByRole('heading', { name: 'AVL Trees' })

  // Returning to the browser tab refreshes the list.
  window.dispatchEvent(new Event('visibilitychange'))

  expect(await screen.findByRole('alert')).toBeTruthy()
  expect(screen.getByRole('heading', { name: 'AVL Trees' })).toBeTruthy()
})

test('moves between pages and returns the focus to the heading', async () => {
  fetchVideoPageMock.mockResolvedValue(oneOfThreePages)
  renderLibraryAt('/library')

  expect(await screen.findByText('Page 1 of 3')).toBeTruthy()
  expect(screen.queryByRole('link', { name: 'Previous' })).toBeNull()
  fireEvent.click(screen.getByRole('link', { name: 'Next' }))

  expect(await screen.findByText('Page 2 of 3')).toBeTruthy()
  expect(fetchVideoPageMock).toHaveBeenLastCalledWith(2, { folder: NO_FOLDER }, expect.any(AbortSignal))
  expect(document.activeElement).toBe(screen.getByRole('heading', { level: 1 }))
  expect(screen.getByRole('link', { name: 'Previous' })).toBeTruthy()
})

test('the last page has no link to a next one', async () => {
  fetchVideoPageMock.mockResolvedValue(oneOfThreePages)

  renderLibraryAt('/library?page=3')

  expect(await screen.findByText('Page 3 of 3')).toBeTruthy()
  expect(screen.queryByRole('link', { name: 'Next' })).toBeNull()
})

test('a page after the last one leads back to the first page', async () => {
  fetchVideoPageMock.mockResolvedValue({ items: [], totalItems: 41, totalPages: 3 })

  renderLibraryAt('/library?page=9')

  expect(await screen.findByRole('heading', { name: 'This page does not exist' })).toBeTruthy()
  expect(screen.getByRole('link', { name: 'Go to the first page' })).toBeTruthy()
})

test('a page number that is not valid is not sent to the server', async () => {
  renderLibraryAt('/library?page=abc')

  expect(await screen.findByRole('heading', { name: 'This page does not exist' })).toBeTruthy()
  expect(fetchVideoPageMock).not.toHaveBeenCalled()
})

test('sorting is shown, but cannot be used until it works', async () => {
  fetchVideoPageMock.mockResolvedValue(onlyPage)

  renderLibraryAt('/library')

  const sortBox = await screen.findByRole('combobox', { name: 'Sort by' })
  expect(sortBox.matches(':disabled')).toBe(true)
})

test('a video leads to its page', async () => {
  fetchVideoPageMock.mockResolvedValue(onlyPage)

  renderLibraryAt('/library')

  const link = await screen.findByRole('link', { name: 'AVL Trees' })
  expect(link.getAttribute('href')).toBe(`/videos/${lecture.videoId}`)
})

test('the choice of rows stays when another page opens', async () => {
  fetchVideoPageMock.mockResolvedValue(oneOfThreePages)
  renderLibraryAt('/library')

  fireEvent.click(await screen.findByRole('button', { name: 'Show as rows' }))
  fireEvent.click(screen.getByRole('link', { name: 'Next' }))
  await screen.findByText('Page 2 of 3')

  const rowsButton = screen.getByRole('button', { name: 'Show as rows' })
  expect(rowsButton.getAttribute('aria-pressed')).toBe('true')
})

test('without an internet connection the message says so', async () => {
  vi.spyOn(navigator, 'onLine', 'get').mockReturnValue(false)
  fetchVideoPageMock.mockRejectedValue(new TypeError('Failed to fetch'))

  renderLibraryAt('/library')

  const alert = await screen.findByRole('alert')
  expect(alert.textContent).toContain('You are offline')
})
