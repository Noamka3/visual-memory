import { act, fireEvent, screen } from '@testing-library/react'
import { beforeEach, expect, test, vi } from 'vitest'
import { ApiError } from '../../api/ApiError'
import { fetchFolders, type Folder } from '../../api/folders'
import { uploadVideo } from '../../api/uploadVideo'
import { renderWithProviders } from '../../test/renderWithProviders'
import { UploadButton } from './UploadButton'
import { UploadProvider } from './UploadProvider'

vi.mock('../../api/uploadVideo')
vi.mock('../../api/folders', { spy: true })

const uploadVideoMock = vi.mocked(uploadVideo)
const lectureFile = new File(['content'], 'AVL Trees.mp4', { type: 'video/mp4' })

const algebra: Folder = {
  folderId: 'algebra',
  name: 'Algebra',
  parentId: null,
  videoCount: 0,
}

async function openDialog(address = '/') {
  renderWithProviders(
    <UploadProvider>
      <UploadButton />
    </UploadProvider>,
    address,
  )
  fireEvent.click(screen.getByRole('button', { name: 'Upload video' }))
  await screen.findByRole('dialog', { name: 'Upload video' })
}

function choose(...files: File[]) {
  fireEvent.change(screen.getByLabelText('Video file'), { target: { files } })
}

function writeTitle(title: string) {
  fireEvent.change(screen.getByLabelText('Title (optional)'), { target: { value: title } })
}

function submit() {
  fireEvent.click(screen.getByRole('button', { name: 'Upload' }))
}

/** What the last call of uploadVideo was given: its progress is reported by hand in the tests. */
function lastUpload() {
  const lastCall = uploadVideoMock.mock.lastCall
  if (lastCall === undefined) {
    throw new Error('no upload was started')
  }
  return lastCall[0]
}

beforeEach(() => {
  vi.mocked(fetchFolders).mockResolvedValue([algebra])
  uploadVideoMock.mockReset()
  uploadVideoMock.mockReturnValue(new Promise(() => {}))
})

test('without a title the video gets the name of its file, and each step is shown', async () => {
  let finishUpload: (folderId: string | null) => void = () => {}
  uploadVideoMock.mockReturnValue(
    new Promise((resolve) => {
      finishUpload = resolve
    }),
  )
  await openDialog()

  choose(lectureFile)
  submit()

  expect(lastUpload()).toMatchObject({ title: 'AVL Trees', file: lectureFile })
  expect(screen.queryByRole('dialog')).toBeNull()

  act(() => lastUpload().onProgress(45))
  expect(screen.getByText('45%')).toBeTruthy()

  act(() => lastUpload().onProgress(100))
  expect(screen.getByText('Saving the video…')).toBeTruthy()
  expect(screen.queryByRole('button', { name: 'Cancel upload' })).toBeNull()

  finishUpload(null)
  expect(await screen.findByText('The video is in your library')).toBeTruthy()
})

test('a problem is shown in the dialog and nothing is sent', async () => {
  await openDialog()

  submit()
  expect(screen.getByRole('alert').textContent).toBe('Choose a video file.')

  choose(lectureFile, lectureFile)
  expect(screen.getByRole('alert').textContent).toBe('Choose one video at a time.')

  choose(lectureFile)
  writeTitle('a'.repeat(201))
  submit()
  expect(screen.getByRole('alert').textContent).toBe('The title can have up to 200 characters.')
  expect(uploadVideoMock).not.toHaveBeenCalled()
})

test('a title that the user wrote is used', async () => {
  await openDialog()
  choose(lectureFile)
  writeTitle('  Lecture 7 ')
  submit()
  expect(lastUpload().title).toBe('Lecture 7')
})

test('spaces alone are not a title', async () => {
  await openDialog()
  choose(lectureFile)
  writeTitle('   ')
  submit()
  expect(lastUpload().title).toBe('AVL Trees')
})

test('a file can be dropped', async () => {
  await openDialog()

  fireEvent.drop(screen.getByText(/Drop a video here/), { dataTransfer: { files: [lectureFile] } })

  expect(screen.getByText(/AVL Trees\.mp4/)).toBeTruthy()
})

test('cancelling stops the request and removes the status', async () => {
  uploadVideoMock.mockImplementation(({ signal }) => {
    return new Promise((_resolve, reject) => {
      signal.addEventListener('abort', () => reject(new Error('cancelled')))
    })
  })
  await openDialog()
  choose(lectureFile)
  submit()

  await act(async () => {
    fireEvent.click(screen.getByRole('button', { name: 'Cancel upload' }))
  })

  expect(screen.queryByRole('region', { name: 'Upload status' })).toBeNull()
  expect(screen.getByRole('button', { name: 'Upload video' }).matches(':disabled')).toBe(false)
})

test('explains why the server refused the video', async () => {
  uploadVideoMock.mockRejectedValue(new ApiError(413, 'UPLOAD_TOO_LARGE', null))
  await openDialog()
  choose(lectureFile)
  submit()

  expect(await screen.findByText('This file is larger than the server accepts.')).toBeTruthy()
})

test('a connection lost after sending asks to check the library first', async () => {
  uploadVideoMock.mockImplementation(({ onProgress }) => {
    onProgress(100)
    return Promise.reject(new Error('Network Error'))
  })
  await openDialog()
  choose(lectureFile)
  submit()

  expect(await screen.findByText(/Check your library before you upload it again/)).toBeTruthy()
})

test('the open folder is offered as the destination, and another can be chosen', async () => {
  await openDialog('/library?folder=algebra')
  await screen.findByRole('option', { name: 'Algebra' })
  const destination = screen.getByLabelText<HTMLSelectElement>('Destination folder')
  expect(destination.value).toBe('algebra')

  fireEvent.change(destination, { target: { value: '' } })
  choose(lectureFile)
  submit()

  expect(lastUpload().folderId).toBeNull()
})

test('says where the video is when the chosen folder was deleted meanwhile', async () => {
  uploadVideoMock.mockResolvedValue(null)
  await openDialog('/library?folder=algebra')
  await screen.findByRole('option', { name: 'Algebra' })
  choose(lectureFile)
  submit()

  expect(lastUpload().folderId).toBe('algebra')
  expect(await screen.findByText(/The chosen folder no longer exists/)).toBeTruthy()
})
