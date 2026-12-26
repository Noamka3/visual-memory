import { getJson } from './getJson'
import { sendChange } from './sendChange'

export type Folder = {
  folderId: string
  name: string
  /** The course that the folder is in. Null for a course. */
  parentId: string | null
  /** The videos directly in it. Those in a course's folders are not counted. */
  videoCount: number
}

const FOLDERS_URL = '/api/v1/folders'

/** Every course and folder, by name. */
export async function fetchFolders(signal: AbortSignal): Promise<Folder[]> {
  const { items } = await getJson<{ items: Folder[] }>(FOLDERS_URL, signal)
  return items
}

/** Creates a folder in a course, or a course when parentId is null. */
export function createFolder(name: string, parentId: string | null): Promise<void> {
  return sendChange('POST', FOLDERS_URL, { name, parentId })
}

export function renameFolder(folderId: string, name: string): Promise<void> {
  return sendChange('PATCH', folderUrl(folderId), { name })
}

/** Refused with FOLDER_NOT_EMPTY if there is anything in the folder. */
export function deleteEmptyFolder(folderId: string): Promise<void> {
  return sendChange('DELETE', folderUrl(folderId))
}

/** Deletes the folder and the folders in it. Their videos stay, in no folder. */
export function deleteFolderWithContents(folderId: string): Promise<void> {
  return sendChange('DELETE', `${folderUrl(folderId)}?withContents=true`)
}

function folderUrl(folderId: string): string {
  return `${FOLDERS_URL}/${encodeURIComponent(folderId)}`
}
