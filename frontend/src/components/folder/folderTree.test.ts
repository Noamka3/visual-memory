import { expect, test } from 'vitest'
import type { Folder } from '../../api/folders'
import { countVideos, placeName } from './folderTree'

const course: Folder = { folderId: 'c', name: 'Algebra', parentId: null, videoCount: 2 }
const lectures: Folder = { folderId: 'l', name: 'Lectures', parentId: 'c', videoCount: 3 }
const otherCourse: Folder = { folderId: 'o', name: 'Networks', parentId: null, videoCount: 5 }
const folders = [course, lectures, otherCourse]

test('a course counts the videos of its folders too', () => {
  expect(countVideos(folders, course)).toBe(5)
  expect(countVideos(folders, lectures)).toBe(3)
})

test('a place is named with the course that it is in', () => {
  expect(placeName(folders, 'l')).toBe('Algebra / Lectures')
  expect(placeName(folders, 'c')).toBe('Algebra')
  expect(placeName(folders, null)).toBe('My Library')
})
