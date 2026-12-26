import axios from 'axios'
import { ApiError } from './ApiError'
import { VIDEOS_URL } from './videos'

type VideoUpload = {
  title: string
  file: File
  /** Where to put the video. Null for no folder. */
  folderId: string | null
  signal: AbortSignal
  /** Called with 100 only when every byte was sent. The video is not saved yet at that point. */
  onProgress: (percent: number) => void
}

/**
 * Sends a video and returns the id of the folder that it was saved in. That is null when the chosen
 * folder was deleted meanwhile. Uses Axios, because fetch cannot report how much was sent.
 */
export async function uploadVideo({
  title,
  file,
  folderId,
  signal,
  onProgress,
}: VideoUpload): Promise<string | null> {
  const form = new FormData()
  form.append('title', title)
  if (folderId !== null) {
    form.append('folderId', folderId)
  }
  form.append('file', file)

  try {
    const response = await axios.post<{ folderId: string | null }>(VIDEOS_URL, form, {
      signal,
      onUploadProgress: ({ loaded, total }) => {
        if (total !== undefined) {
          onProgress(Math.floor((loaded / total) * 100))
        }
      },
    })
    return response.data.folderId
  } catch (error) {
    throw toApiError(error)
  }
}

/** An answer with an error status becomes an ApiError. A lost connection stays as it is. */
function toApiError(error: unknown): unknown {
  if (!axios.isAxiosError(error) || error.response === undefined) {
    return error
  }
  const { status, data, headers } = error.response
  const code = typeof data?.code === 'string' ? data.code : null
  const requestId = headers['x-request-id'] ?? null
  return new ApiError(status, code, requestId)
}
