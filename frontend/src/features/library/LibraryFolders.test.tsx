import { createEvent, fireEvent, screen, waitFor, within } from '@testing-library/react'
import { beforeEach, expect, test, vi } from 'vitest'
import { ApiError } from '../../api/ApiError'
import {
  createFolder,
  deleteEmptyFolder,
  deleteFolderWithContents,
  fetchFolders,
  renameFolder,
  type Folder,
} from '../../api/folders'
import { fetchVideoPage, moveVideo, NO_FOLDER, type VideoSummary } from '../../api/videos'
import { renderWithProviders } from '../../test/renderWithProviders'
import { LibraryPage } from './LibraryPage'

vi.mock('../../api/videos', { spy: true })
vi.mock('../../api/folders', { spy: true })

const algebra: Folder = { folderId: 'algebra', name: 'Algebra', parentId: null, videoCount: 1 }
const lectures: Folder = {
  folderId: 'lectures',
  name: 'Lectures',
  parentId: 'algebra',
  videoCount: 2,
}

const video: VideoSummary = {
  videoId: 'video-1',
  title: 'AVL Trees',
  status: 'UPLOADED',
  sizeBytes: 1024,
  createdAt: '2026-12-22T12:00:00Z',
  folderId: null,
}

function renderLibraryAt(address: string) {
  renderWithProviders(<LibraryPage uploadButton={null} />, address)
}

async function chooseAction(menuName: string, action: string) {
  fireEvent.click(await screen.findByRole('button', { name: menuName }))
  fireEvent.click(await screen.findByRole('menuitem', { name: action }))
}

/** The part of the browser's DataTransfer that dragging a video uses. */
function fakeDataTransfer() {
  const data = new Map<string, string>()
  return {
    get types() {
      return [...data.keys()]
    },
    setData: (type: string, value: string) => data.set(type, value),
    getData: (type: string) => data.get(type) ?? '',
  }
}

beforeEach(() => {
  vi.mocked(fetchFolders).mockReset().mockResolvedValue([algebra, lectures])
  vi.mocked(fetchVideoPage)
    .mockReset()
    .mockResolvedValue({ items: [video], totalItems: 1, totalPages: 1 })
  vi.mocked(moveVideo).mockReset().mockResolvedValue()
  vi.mocked(createFolder).mockReset().mockResolvedValue()
  vi.mocked(renameFolder).mockReset().mockResolvedValue()
  vi.mocked(deleteEmptyFolder).mockReset().mockResolvedValue()
  vi.mocked(deleteFolderWithContents).mockReset().mockResolvedValue()
})

test('the top level shows the courses, and the videos that are in no folder', async () => {
  renderLibraryAt('/library')

  const courses = within(await screen.findByRole('list', { name: 'Courses' }))
  expect(courses.getByRole('link').textContent).toBe('Algebra')
  expect(courses.getByText('3 videos')).toBeTruthy()
  expect(fetchVideoPage).toHaveBeenLastCalledWith(1, { folder: NO_FOLDER }, expect.any(AbortSignal))
})

test('a course opens with its folders and a way back', async () => {
  renderLibraryAt('/library')

  fireEvent.click(await screen.findByRole('link', { name: 'Algebra' }))

  expect(await screen.findByRole('heading', { level: 1, name: 'Algebra' })).toBeTruthy()
  expect(within(screen.getByRole('list', { name: 'Folders' })).getByText('2 videos')).toBeTruthy()
  expect(fetchVideoPage).toHaveBeenLastCalledWith(1, { folder: 'algebra' }, expect.any(AbortSignal))
  const path = within(screen.getByRole('navigation', { name: 'Open folder' }))
  expect(path.getByRole('link', { name: 'My Library' }).getAttribute('href')).toBe('/library')
})

test('the next page stays in the open folder', async () => {
  vi.mocked(fetchVideoPage).mockResolvedValue({ items: [video], totalItems: 41, totalPages: 3 })

  renderLibraryAt('/library?folder=lectures')

  const next = await screen.findByRole('link', { name: 'Next' })
  expect(next.getAttribute('href')).toBe('/library?folder=lectures&page=2')
})

test('a folder inside a course cannot contain another folder', async () => {
  renderLibraryAt('/library?folder=lectures')

  await screen.findByRole('heading', { level: 1, name: 'Lectures' })
  expect(screen.queryByRole('button', { name: 'Create folder' })).toBeNull()
})

test('an address of a folder that is gone leads back to the library', async () => {
  renderLibraryAt('/library?folder=deleted')

  expect(await screen.findByRole('heading', { name: 'This folder does not exist' })).toBeTruthy()
  expect(fetchVideoPage).not.toHaveBeenCalled()
})

test('a new folder is created in the open course', async () => {
  renderLibraryAt('/library?folder=algebra')
  await screen.findByRole('heading', { level: 1, name: 'Algebra' })

  fireEvent.click(screen.getByRole('button', { name: 'Create folder' }))
  fireEvent.change(await screen.findByLabelText('Name'), { target: { value: 'Exercises' } })
  fireEvent.click(screen.getByRole('button', { name: 'Create' }))

  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
  expect(createFolder).toHaveBeenCalledWith('Exercises', 'algebra')
  expect(fetchFolders).toHaveBeenCalledTimes(2)
})

test('a name that is taken is explained, and what the user wrote stays', async () => {
  vi.mocked(renameFolder).mockRejectedValue(new ApiError(409, 'FOLDER_NAME_TAKEN', null))
  renderLibraryAt('/library')

  await chooseAction('Actions for Algebra', 'Rename')
  const nameField = await screen.findByLabelText<HTMLInputElement>('Name')
  expect(nameField.value).toBe('Algebra')
  fireEvent.change(nameField, { target: { value: 'Networks' } })
  fireEvent.click(screen.getByRole('button', { name: 'Save' }))

  const alert = await screen.findByRole('alert')
  expect(alert.textContent).toBe('There is already a folder with this name here.')
  expect(nameField.value).toBe('Networks')
})

test('an empty folder is deleted at once', async () => {
  renderLibraryAt('/library')

  await chooseAction('Actions for Algebra', 'Delete')

  expect(await screen.findByText('Algebra was deleted')).toBeTruthy()
  expect(deleteFolderWithContents).not.toHaveBeenCalled()
})

test('a folder with contents is deleted only after the user agrees', async () => {
  const contents = { videoCount: 3, folderCount: 1 }
  vi.mocked(deleteEmptyFolder).mockRejectedValue(
    new ApiError(409, 'FOLDER_NOT_EMPTY', null, contents),
  )
  renderLibraryAt('/library?folder=algebra')

  await chooseAction('Actions for Algebra', 'Delete')

  const dialog = within(await screen.findByRole('dialog', { name: 'Delete Algebra?' }))
  expect(dialog.getByText('It contains 3 videos and 1 folder.')).toBeTruthy()
  expect(deleteFolderWithContents).not.toHaveBeenCalled()
  fireEvent.click(dialog.getByRole('button', { name: 'Delete folder' }))

  // The open folder is gone, so its parent opens.
  expect(await screen.findByRole('heading', { level: 1, name: 'My Library' })).toBeTruthy()
  expect(deleteFolderWithContents).toHaveBeenCalledTimes(1)
})

test('cancelling keeps the folder', async () => {
  vi.mocked(deleteEmptyFolder).mockRejectedValue(
    new ApiError(409, 'FOLDER_NOT_EMPTY', null, { videoCount: 1, folderCount: 0 }),
  )
  renderLibraryAt('/library')

  await chooseAction('Actions for Algebra', 'Delete')
  fireEvent.click(await screen.findByRole('button', { name: 'Cancel' }))

  expect(screen.queryByRole('dialog')).toBeNull()
  expect(deleteFolderWithContents).not.toHaveBeenCalled()
})

test('a video is moved through its menu', async () => {
  renderLibraryAt('/library')

  await chooseAction('Actions for AVL Trees', 'Move to folder')
  const folderBox = await screen.findByLabelText('Folder')
  fireEvent.change(folderBox, { target: { value: 'lectures' } })
  fireEvent.click(screen.getByRole('button', { name: 'Move' }))

  expect(await screen.findByText('The video is in Lectures')).toBeTruthy()
  expect(moveVideo).toHaveBeenCalledWith('video-1', 'lectures')
})

test('a video can be dragged to a course', async () => {
  renderLibraryAt('/library')
  const dataTransfer = fakeDataTransfer()

  fireEvent.dragStart(await screen.findByRole('link', { name: 'AVL Trees' }), { dataTransfer })
  fireEvent.drop(screen.getByRole('link', { name: 'Algebra' }), { dataTransfer })

  expect(await screen.findByText('The video is in Algebra')).toBeTruthy()
  expect(moveVideo).toHaveBeenCalledWith('video-1', 'algebra')
})

test('a file from the computer cannot be dropped on a course', async () => {
  renderLibraryAt('/library')
  const course = await screen.findByRole('link', { name: 'Algebra' })

  const dragOver = createEvent.dragOver(course, { dataTransfer: { types: ['Files'] } })
  fireEvent(course, dragOver)

  expect(dragOver.defaultPrevented).toBe(false)
})

test('a move that fails is explained', async () => {
  vi.mocked(moveVideo).mockRejectedValue(new ApiError(404, 'FOLDER_NOT_FOUND', null))
  renderLibraryAt('/library')

  await chooseAction('Actions for AVL Trees', 'Move to folder')
  fireEvent.click(await screen.findByRole('button', { name: 'Move' }))

  expect(await screen.findByText('The video was not moved')).toBeTruthy()
  expect(screen.getByText('This folder no longer exists.')).toBeTruthy()
})
