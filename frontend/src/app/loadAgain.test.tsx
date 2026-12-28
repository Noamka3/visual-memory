import { fireEvent, screen } from '@testing-library/react'
import { beforeEach, expect, test, vi } from 'vitest'
import { uploadVideo } from '../api/uploadVideo'
import { fetchVideoPage, NO_FOLDER, type VideoPage } from '../api/videos'
import { UploadProvider } from '../features/upload/UploadProvider'
import { useUpload } from '../features/upload/useUpload'
import { renderWithProviders } from '../test/renderWithProviders'
import { useLibraryChange } from '../components/folder/useLibraryChange'
import { useVideoPage } from '../components/video/useVideoPage'

vi.mock('../api/uploadVideo')
vi.mock('../api/videos', { spy: true })
vi.mock('../api/folders')

const emptyPage: VideoPage = { items: [], totalItems: 0, totalPages: 0 }
const pageWithOneVideo: VideoPage = { items: [], totalItems: 1, totalPages: 1 }

function VideoCount() {
  const { data } = useVideoPage(1, { folder: NO_FOLDER })
  return <p>{data === undefined ? 'Loading' : `Videos: ${data.totalItems}`}</p>
}

function UploadNow() {
  const { startUpload } = useUpload()
  const newVideo = { title: 'Lecture', file: new File(['content'], 'a.mp4'), folderId: null }
  return <button onClick={() => void startUpload(newVideo)}>Change</button>
}

function ChangeNow() {
  const change = useLibraryChange(() => Promise.resolve())
  return <button onClick={() => change.mutate(undefined)}>Change</button>
}

beforeEach(() => {
  vi.mocked(uploadVideo).mockResolvedValue(null)
  vi.mocked(fetchVideoPage).mockReset()
})

test.each([
  ['an upload', <UploadNow />],
  ['a change in the library', <ChangeNow />],
])('%s is shown although the list was still loading for the first time', async (_name, button) => {
  let answerFirstRequest: (page: VideoPage) => void = () => {}
  const firstAnswer = new Promise<VideoPage>((resolve) => {
    answerFirstRequest = resolve
  })
  vi.mocked(fetchVideoPage).mockReturnValueOnce(firstAnswer).mockResolvedValue(pageWithOneVideo)
  renderWithProviders(
    <UploadProvider>
      <VideoCount />
      {button}
    </UploadProvider>,
    '/library',
  )
  expect(screen.getByText('Loading')).toBeTruthy()

  fireEvent.click(screen.getByRole('button', { name: 'Change' }))
  expect(await screen.findByText('Videos: 1')).toBeTruthy()

  // The old answer arrives last, and must not replace the new one.
  answerFirstRequest(emptyPage)
  await firstAnswer
  expect(screen.getByText('Videos: 1')).toBeTruthy()
})
