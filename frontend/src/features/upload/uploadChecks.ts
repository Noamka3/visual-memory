const SUPPORTED_TYPES = ['video/mp4', 'video/webm']
const MAX_TITLE_LENGTH = 200

/** What is wrong with the chosen file, or null. The backend checks again, and decides. */
export function findFileProblem(file: File | null): string | null {
  if (file === null) {
    return 'Choose a video file.'
  }
  if (!SUPPORTED_TYPES.includes(file.type)) {
    return 'Only MP4 and WebM videos can be uploaded.'
  }
  if (file.size === 0) {
    return 'This file is empty.'
  }
  return null
}

/** What is wrong with the title, or null. */
export function findTitleProblem(title: string): string | null {
  const length = countCharacters(title.trim())
  if (length === 0) {
    return 'Give the video a title.'
  }
  if (length > MAX_TITLE_LENGTH) {
    return `The title can have up to ${MAX_TITLE_LENGTH} characters.`
  }
  return null
}

/** The title of a video that the user gave none: the file's name without its extension. */
export function titleFromFileName(fileName: string): string {
  const lastDot = fileName.lastIndexOf('.')
  const name = lastDot > 0 ? fileName.slice(0, lastDot) : fileName
  return Array.from(name).slice(0, MAX_TITLE_LENGTH).join('')
}

/** Counts like the backend: an emoji is one character, although its "length" is 2. */
function countCharacters(text: string): number {
  return Array.from(text).length
}
