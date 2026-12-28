import { createContext, useContext } from 'react'

/** The upload that is running, or the last one until the user closes its message. */
export type Upload =
  | { step: 'sending'; title: string; percent: number }
  | { step: 'saving'; title: string }
  | { step: 'done'; title: string; note: string | null }
  | { step: 'failed'; title: string; reason: string }
  | { step: 'cancelled'; title: string }

/** What the user chose in the upload dialog. */
export type NewVideo = {
  title: string
  file: File
  /** Null for no folder. */
  folderId: string | null
}

type UploadContextValue = {
  upload: Upload | null
  isUploading: boolean
  startUpload: (newVideo: NewVideo) => void
  cancelUpload: () => void
  dismissUpload: () => void
  openDialog: () => void
}

export const UploadContext = createContext<UploadContextValue | null>(null)

/** The upload of the application. There is one at a time, and it goes on while the user moves around. */
export function useUpload(): UploadContextValue {
  const value = useContext(UploadContext)
  if (value === null) {
    throw new Error('useUpload needs an UploadProvider around it')
  }
  return value
}
