import type { Folder } from '../../api/folders'

/*
 * The API sends the courses and folders as one list. There are two levels: a course has no parent,
 * and a folder is in a course.
 */

/** The name of the place for videos that are in no folder. */
export const TOP_LEVEL_NAME = 'My Library'

/** The folders of a course, or the courses themselves for null. */
export function foldersIn(folders: Folder[], parentId: string | null): Folder[] {
  return folders.filter((folder) => folder.parentId === parentId)
}

/** The courses and folders whose name contains the text, in any letter case. */
export function foldersWithName(folders: Folder[], text: string): Folder[] {
  const searchedText = text.toLowerCase()
  return folders.filter((folder) => folder.name.toLowerCase().includes(searchedText))
}

export function findFolder(folders: Folder[], folderId: string | null): Folder | null {
  return folders.find((folder) => folder.folderId === folderId) ?? null
}

/** The way to a folder: its course, if it is in one, and the folder itself. */
export function pathTo(folders: Folder[], folder: Folder | null): Folder[] {
  if (folder === null) {
    return []
  }
  const course = findFolder(folders, folder.parentId)
  return course === null ? [folder] : [course, folder]
}

/** For example "Algebra / Lectures", or "My Library" for no folder. */
export function placeName(folders: Folder[], folderId: string | null): string {
  const path = pathTo(folders, findFolder(folders, folderId))
  if (path.length === 0) {
    return TOP_LEVEL_NAME
  }
  return path.map((folder) => folder.name).join(' / ')
}

/** The videos in a folder. For a course, the videos in its folders count too. */
export function countVideos(folders: Folder[], folder: Folder): number {
  const innerFolders = foldersIn(folders, folder.folderId)
  return innerFolders.reduce((sum, inner) => sum + inner.videoCount, folder.videoCount)
}

export function describeVideoCount(count: number): string {
  return count === 1 ? '1 video' : `${count} videos`
}
