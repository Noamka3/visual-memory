import { fireEvent, screen } from '@testing-library/react'
import { beforeEach, expect, test, vi } from 'vitest'
import { fetchFolders, type Folder } from '../api/folders'
import { fetchVideoPage, type VideoSummary } from '../api/videos'
import { renderWithProviders } from '../test/renderWithProviders'
import { SidebarFolders } from './SidebarFolders'

vi.mock('../api/folders', { spy: true })
vi.mock('../api/videos', { spy: true })

const algebra: Folder = { folderId: 'algebra', name: 'Algebra', parentId: null, videoCount: 1 }
const lectures: Folder = {
  folderId: 'lectures',
  name: 'Lectures',
  parentId: 'algebra',
  videoCount: 0,
}

const video: VideoSummary = {
  videoId: 'video-1',
  title: 'Matrices',
  status: 'UPLOADED',
  sizeBytes: 1024,
  createdAt: '2026-12-22T12:00:00Z',
  folderId: 'algebra',
}

beforeEach(() => {
  vi.mocked(fetchFolders).mockReset().mockResolvedValue([algebra, lectures])
  vi.mocked(fetchVideoPage)
    .mockReset()
    .mockResolvedValue({ items: [video], totalItems: 1, totalPages: 1 })
})

test('a click on a folder shows what is in it, and another click hides it', async () => {
  renderWithProviders(<SidebarFolders />, '/library')
  const folderLink = await screen.findByRole('link', { name: 'Algebra' })
  expect(screen.queryByRole('link', { name: 'Lectures' })).toBeNull()
  expect(fetchVideoPage).not.toHaveBeenCalled()

  fireEvent.click(folderLink)

  const videoLink = await screen.findByRole('link', { name: 'Matrices' })
  expect(videoLink.getAttribute('href')).toBe('/videos/video-1')
  expect(screen.getByRole('link', { name: 'Lectures' })).toBeTruthy()
  expect(folderLink.getAttribute('aria-current')).toBe('page')

  fireEvent.click(folderLink)
  expect(screen.queryByRole('link', { name: 'Matrices' })).toBeNull()
})

test('the arrow shows what is in a folder without leaving the page', async () => {
  renderWithProviders(<SidebarFolders />, '/library')
  const arrow = await screen.findByRole('button', { name: 'Contents of Algebra' })
  expect(arrow.getAttribute('aria-expanded')).toBe('false')

  fireEvent.click(arrow)

  expect(await screen.findByRole('link', { name: 'Matrices' })).toBeTruthy()
  expect(arrow.getAttribute('aria-expanded')).toBe('true')
  const folderLink = screen.getByRole('link', { name: 'Algebra' })
  expect(folderLink.getAttribute('aria-current')).toBeNull()
})

test('the way to the folder that is on the page is expanded at first', async () => {
  vi.mocked(fetchVideoPage).mockResolvedValue({ items: [], totalItems: 0, totalPages: 0 })

  renderWithProviders(<SidebarFolders />, '/library?folder=lectures')

  const folderLink = await screen.findByRole('link', { name: 'Lectures' })
  expect(folderLink.getAttribute('aria-current')).toBe('page')
  expect(await screen.findByText('No videos')).toBeTruthy()
})

test('a video shows its length once the browser knows it, and can be renamed', async () => {
  renderWithProviders(<SidebarFolders />, '/library?folder=algebra')
  const videoLink = await screen.findByRole('link', { name: 'Matrices' })
  const frame = videoLink.querySelector('video')!
  expect(frame.getAttribute('src')).toBe('/api/v1/videos/video-1/content#t=15')

  Object.defineProperty(frame, 'duration', { value: 734 })
  fireEvent.loadedMetadata(frame)
  expect(videoLink.textContent).toBe('Matrices12:14')

  fireEvent.click(screen.getByRole('button', { name: 'Actions for Matrices' }))
  fireEvent.click(await screen.findByRole('menuitem', { name: 'Rename' }))
  expect(await screen.findByRole('dialog', { name: 'Rename Matrices' })).toBeTruthy()
})

test('a folder with many videos leads to all of them', async () => {
  vi.mocked(fetchVideoPage).mockResolvedValue({ items: [video], totalItems: 41, totalPages: 3 })

  renderWithProviders(<SidebarFolders />, '/library?folder=algebra')

  const allVideos = await screen.findByRole('link', { name: 'All 41 videos' })
  expect(allVideos.getAttribute('href')).toBe('/library?folder=algebra')
})

test('says that there are no folders yet', async () => {
  vi.mocked(fetchFolders).mockResolvedValue([])

  renderWithProviders(<SidebarFolders />, '/library')

  expect(await screen.findByText('No folders yet')).toBeTruthy()
})
