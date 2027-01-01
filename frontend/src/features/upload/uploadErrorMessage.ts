import { ApiError } from '../../api/ApiError'

const MESSAGES: Record<string, string> = {
  INVALID_TITLE: 'The server did not accept the title.',
  EMPTY_FILE: 'This file is empty.',
  UNSUPPORTED_CONTENT_TYPE: 'Only MP4 and WebM videos can be uploaded.',
  UNRECOGNIZED_CONTENT: 'This file is not a real MP4 or WebM video.',
  CONTENT_TYPE_MISMATCH: 'The content of this file does not match its type.',
  UPLOAD_TOO_LARGE: 'This file is larger than the server accepts.',
  TOO_MANY_UPLOADS: 'The server is busy with other uploads. Try again in a moment.',
  TOO_MANY_REQUESTS: 'The server is busy. Try again in a moment.',
  NOT_ENOUGH_DISK_SPACE: 'The server does not have enough free disk space for this video.',
  REQUEST_TOO_SLOW: 'The upload was too slow, or it stopped. Try again with a better connection.',
  UPLOAD_OUTCOME_UNKNOWN:
    'It is not certain that the video was saved. Check your library before you upload it again.',
}

/** Explains to the user why an upload failed. */
export function uploadErrorMessage(error: unknown, wasFullySent: boolean): string {
  if (error instanceof ApiError && error.code !== null) {
    return MESSAGES[error.code] ?? serverErrorMessage(error)
  }
  if (wasFullySent) {
    return 'The connection was lost after the file was sent. Check your library before you upload it again.'
  }
  return 'The connection was lost. Check that the server is running, and that the file is not too large.'
}

function serverErrorMessage(error: ApiError): string {
  const requestId = error.requestId === null ? '' : ` Request ID: ${error.requestId}`
  return `The server could not save the video.${requestId}`
}
