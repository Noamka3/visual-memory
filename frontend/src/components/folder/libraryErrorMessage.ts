import { ApiError } from '../../api/ApiError'

const MESSAGES: Record<string, string> = {
  TOO_MANY_REQUESTS: 'The server is busy. Try again in a moment.',
  INVALID_FOLDER_NAME: 'A name needs 1 to 100 characters.',
  INVALID_TITLE: 'A title needs 1 to 200 characters.',
  FOLDER_NAME_TAKEN: 'There is already a folder with this name here.',
  FOLDER_NOT_FOUND: 'This folder no longer exists.',
  VIDEO_IN_PROCESSING: 'It is being processed. Try again when the processing has ended.',
  VIDEO_NOT_FOUND: 'This video no longer exists.',
}

/** Explains to the user why a change of the library failed. */
export function libraryErrorMessage(error: unknown): string {
  if (error instanceof ApiError && error.code !== null) {
    return MESSAGES[error.code] ?? 'The server could not complete the request.'
  }
  return 'The server could not be reached. Check that it is running.'
}
