import { useQueryClient } from '@tanstack/react-query'
import { useRef, useState, type ReactNode } from 'react'
import { uploadVideo } from '../../api/uploadVideo'
import { loadAgain } from '../../components/server/loadAgain'
import { UploadDialog } from './UploadDialog'
import { uploadErrorMessage } from './uploadErrorMessage'
import { UploadStatus } from './UploadStatus'
import { UploadContext, type NewVideo, type Upload } from './useUpload'
import { useWarnBeforeLeaving } from './useWarnBeforeLeaving'

/**
 * After cancelling, the server can still finish saving. It took up to 0.4 seconds in an experiment.
 * A slower server is no problem: the library is loaded again when the message is closed too.
 */
const WAIT_FOR_THE_SERVER_MS = 2000
const FOLDER_IS_GONE = 'The chosen folder no longer exists, so the video is in My Library.'

type UploadProviderProps = {
  children: ReactNode
}

/** Runs the upload, and shows its dialog and its status above every page. */
export function UploadProvider({ children }: UploadProviderProps) {
  const queryClient = useQueryClient()
  const [isDialogOpen, setIsDialogOpen] = useState(false)
  const [upload, setUpload] = useState<Upload | null>(null)
  const abortController = useRef<AbortController | null>(null)

  const isUploading = upload?.step === 'sending' || upload?.step === 'saving'
  useWarnBeforeLeaving(isUploading)

  async function startUpload({ title, file, folderId }: NewVideo) {
    const controller = new AbortController()
    abortController.current = controller
    let wasFullySent = false

    function showProgress(percent: number) {
      wasFullySent = percent === 100
      setUpload(wasFullySent ? { step: 'saving', title } : { step: 'sending', title, percent })
    }

    setIsDialogOpen(false)
    showProgress(0)
    try {
      const savedFolderId = await uploadVideo({
        title,
        file,
        folderId,
        signal: controller.signal,
        onProgress: showProgress,
      })
      const isElsewhere = savedFolderId !== folderId
      setUpload({ step: 'done', title, note: isElsewhere ? FOLDER_IS_GONE : null })
    } catch (error) {
      if (controller.signal.aborted) {
        setUpload({ step: 'cancelled', title })
        await wait(WAIT_FOR_THE_SERVER_MS)
      } else {
        setUpload({ step: 'failed', title, reason: uploadErrorMessage(error, wasFullySent) })
      }
    }
    // Always: the video may have been saved although the answer was lost or not waited for.
    await loadLibraryAgain()
  }

  async function loadLibraryAgain() {
    await Promise.all([loadAgain(queryClient, 'videos'), loadAgain(queryClient, 'folders')])
  }

  function dismissUpload() {
    setUpload(null)
    if (upload?.step === 'cancelled') {
      void loadLibraryAgain()
    }
  }

  const value = {
    upload,
    isUploading,
    startUpload,
    cancelUpload: () => abortController.current?.abort(),
    dismissUpload,
    openDialog: () => setIsDialogOpen(true),
  }

  return (
    <UploadContext value={value}>
      {children}
      <UploadDialog isOpen={isDialogOpen} onOpenChange={setIsDialogOpen} onSubmit={startUpload} />
      {upload && (
        <UploadStatus
          upload={upload}
          onCancel={value.cancelUpload}
          onDismiss={value.dismissUpload}
        />
      )}
    </UploadContext>
  )
}

function wait(milliseconds: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, milliseconds))
}
