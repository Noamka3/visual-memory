import { fireEvent, screen, within } from '@testing-library/react'
import { beforeEach, expect, test, vi } from 'vitest'
import { fetchFolders, type Folder } from '../../api/folders'
import { fetchVideoPage, type VideoSummary } from '../../api/videos'
import { renderWithProviders } from '../../test/renderWithProviders'
import { LibraryPage } from './LibraryPage'

vi.mock('../../api/videos', { spy: true })
vi.mock('../../api/folders', { spy: true })

const algebra: Folder = { folderId: 'algebra', name: 'Algebra', parentId: null, videoCount: 0 }
const treeLectures: Folder = {
  folderId: 'trees',
  name: 'Tree lectures',
  parentId: 'algebra',
  videoCount: 1,
}

const video: VideoSummary = {
  videoId: 'video-1',
  title: 'AVL Trees',
  status: 'UPLOADED',
  sizeBytes: 1024,
  createdAt: '2026-12-22T12:00:00Z',
  folderId: 'trees',
}

function renderLibraryAt(address: string) {
  renderWithProviders(<LibraryPage uploadButton={null} />, address)
}

function searchBox() {
  return screen.getByRole<HTMLInputElement>('searchbox')
}

function searchFor(text: string) {
  fireEvent.change(searchBox(), { target: { value: text } })
  fireEvent.click(screen.getByRole('button', { name: 'Search' }))
}

beforeEach(() => {
  vi.mocked(fetchFolders).mockReset().mockResolvedValue([algebra, treeLectures])
  vi.mocked(fetchVideoPage)
    .mockReset()
    .mockResolvedValue({ items: [video], totalItems: 1, totalPages: 1 })
})

test('a search shows the matching folders, and where each video is', async () => {
  renderLibraryAt('/library')

  searchFor(' tree ')

  expect(await screen.findByRole('heading', { name: 'Search results' })).toBeTruthy()
  const folders = within(await screen.findByRole('list', { name: 'Matching folders' }))
  expect(folders.getAllByRole('link').map((link) => link.textContent)).toEqual([
    'Algebra / Tree lectures',
  ])
  const foundVideo = (await screen.findByRole('link', { name: 'AVL Trees' })).closest('li')
  expect(foundVideo?.textContent).toContain('Algebra / Tree lectures')
  expect(fetchVideoPage).toHaveBeenLastCalledWith(1, { title: 'tree' }, expect.any(AbortSignal))
})

test('clearing the search returns to the folder that was open', async () => {
  renderLibraryAt('/library?folder=algebra')
  await screen.findByRole('heading', { level: 1, name: 'Algebra' })

  searchFor('tree')
  fireEvent.click(await screen.findByRole('link', { name: 'Clear search' }))

  expect(await screen.findByRole('heading', { level: 1, name: 'Algebra' })).toBeTruthy()
  expect(searchBox().value).toBe('')
})

test('the next page stays in the search', async () => {
  vi.mocked(fetchVideoPage).mockResolvedValue({ items: [video], totalItems: 41, totalPages: 3 })

  renderLibraryAt('/library?title=tree')

  const next = await screen.findByRole('link', { name: 'Next' })
  expect(next.getAttribute('href')).toBe('/library?title=tree&page=2')
  expect(searchBox().value).toBe('tree')
})

test('says that nothing was found, and what is searched', async () => {
  vi.mocked(fetchVideoPage).mockResolvedValue({ items: [], totalItems: 0, totalPages: 0 })

  renderLibraryAt('/library?title=heaps')

  expect(await screen.findByRole('heading', { name: 'No matching videos' })).toBeTruthy()
  expect(screen.getByText(/Only titles are searched/)).toBeTruthy()
})
