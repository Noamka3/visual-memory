import { act, fireEvent, screen } from '@testing-library/react'
import { afterEach, beforeEach, expect, test, vi } from 'vitest'
import { ApiError } from '../../api/ApiError'
import { fetchFolders, type Folder } from '../../api/folders'
import { uploadVideo } from '../../api/uploadVideo'
import { fetchVideoPage, type VideoPage } from '../../api/videos'
import { useVideoPage } from '../../components/video/useVideoPage'
import { renderWithProviders } from '../../test/renderWithProviders'
import { UploadButton } from './UploadButton'
import { UploadProvider } from './UploadProvider'

vi.mock('../../api/uploadVideo')
vi.mock('../../api/folders', { spy: true })
vi.mock('../../api/videos', { spy: true })

const uploadVideoMock = vi.mocked(uploadVideo)
const lectureFile = new File(['content'], 'AVL Trees.mp4', { type: 'video/mp4' })

// The list is loaded again two seconds after cancelling, and the answer needs a moment.
const LONG_ENOUGH_MS = 2100

const algebra: Folder = {
  folderId: 'algebra',
  name: 'Algebra',
  parentId: null,
  videoCount: 0,
}

function pageWith(totalItems: number): VideoPage {
  return { items: [], totalItems, totalPages: 1 }
}

/** Stands for every list of videos. */
function VideoCount() {
  const { data } = useVideoPage(1, {})
  return <p>Videos: {data?.totalItems}</p>
}

async function openDialog(address = '/') {
  renderWithProviders(
    <UploadProvider>
      <UploadButton />
      <VideoCount />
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
  vi.mocked(fetchVideoPage).mockReset()
  vi.mocked(fetchVideoPage).mockResolvedValue(pageWith(0))
  uploadVideoMock.mockReset()
  uploadVideoMock.mockReturnValue(new Promise(() => {}))
})

afterEach(() => {
  vi.useRealTimers()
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

/** Starts an upload that runs until it is cancelled, and cancels it. */
async function cancelAnUpload() {
  uploadVideoMock.mockImplementation(({ signal }) => {
    return new Promise((_resolve, reject) => {
      signal.addEventListener('abort', () => reject(new Error('cancelled')))
    })
  })
  choose(lectureFile)
  submit()
  await act(async () => {
    fireEvent.click(screen.getByRole('button', { name: 'Cancel upload' }))
  })
}

test('cancelling stops the request and says that the video may still have been saved', async () => {
  await openDialog()

  await cancelAnUpload()

  expect(lastUpload().signal.aborted).toBe(true)
  expect(screen.getByRole('status').textContent).toBe('Upload cancelled')
  expect(screen.getByText(/the video may still appear in your library/)).toBeTruthy()
  expect(screen.getByRole('button', { name: 'Upload video' }).matches(':disabled')).toBe(false)

  fireEvent.click(screen.getByRole('button', { name: 'Close' }))
  expect(screen.queryByRole('region', { name: 'Upload status' })).toBeNull()
})

test('a video that the server saves just after the cancelling is shown without closing the message', async () => {
  let videosOnTheServer = 0
  vi.mocked(fetchVideoPage).mockImplementation(() => Promise.resolve(pageWith(videosOnTheServer)))
  await openDialog()
  vi.useFakeTimers()
  await cancelAnUpload()

  videosOnTheServer = 1
  await act(() => vi.advanceTimersByTimeAsync(LONG_ENOUGH_MS))

  expect(screen.getByText('Videos: 1')).toBeTruthy()
  expect(screen.getByRole('status').textContent).toBe('Upload cancelled')
})

test('a video that a slow server saves after the list was loaded again is shown on closing', async () => {
  let videosOnTheServer = 0
  vi.mocked(fetchVideoPage).mockImplementation(() => Promise.resolve(pageWith(videosOnTheServer)))
  await openDialog()
  vi.useFakeTimers()
  await cancelAnUpload()
  await act(() => vi.advanceTimersByTimeAsync(LONG_ENOUGH_MS))
  expect(screen.getByText('Videos: 0')).toBeTruthy()

  videosOnTheServer = 1
  await act(async () => {
    fireEvent.click(screen.getByRole('button', { name: 'Close' }))
    await vi.advanceTimersByTimeAsync(0)
  })

  expect(screen.getByText('Videos: 1')).toBeTruthy()
})

test.each([
  [413, 'UPLOAD_TOO_LARGE', 'This file is larger than the server accepts.'],
  [503, 'TOO_MANY_UPLOADS', 'The server is busy with other uploads. Try again in a moment.'],
  [503, 'TOO_MANY_REQUESTS', 'The server is busy. Try again in a moment.'],
  [507, 'NOT_ENOUGH_DISK_SPACE', 'The server does not have enough free disk space for this video.'],
  [408, 'REQUEST_TOO_SLOW', 'The upload was too slow, or it stopped. Try again with a better connection.'],
])('explains why the server refused the video (%i %s)', async (status, code, message) => {
  uploadVideoMock.mockRejectedValue(new ApiError(status, code, null))
  await openDialog()
  choose(lectureFile)
  submit()

  expect(await screen.findByText(message)).toBeTruthy()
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
