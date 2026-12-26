import { expect, test } from 'vitest'
import { findFileProblem, findTitleProblem, titleFromFileName } from './uploadChecks'

test('an MP4 or WebM file with content is accepted', () => {
  expect(findFileProblem(new File(['x'], 'a.mp4', { type: 'video/mp4' }))).toBeNull()
  expect(findFileProblem(new File(['x'], 'a.webm', { type: 'video/webm' }))).toBeNull()
})

test('a missing, unsupported or empty file is a problem', () => {
  const textFile = new File(['x'], 'a.txt', { type: 'text/plain' })
  const emptyFile = new File([], 'a.mp4', { type: 'video/mp4' })

  expect(findFileProblem(null)).toBe('Choose a video file.')
  expect(findFileProblem(textFile)).toBe('Only MP4 and WebM videos can be uploaded.')
  expect(findFileProblem(emptyFile)).toBe('This file is empty.')
})

test('a title has 1 to 200 characters, and an emoji is one character', () => {
  expect(findTitleProblem('   ')).toBe('Give the video a title.')
  expect(findTitleProblem('🎬'.repeat(200))).toBeNull()
  expect(findTitleProblem('a'.repeat(201))).toBe('The title can have up to 200 characters.')
})

test('the title taken from a file is its name without its extension', () => {
  expect(titleFromFileName('lecture.07.mp4')).toBe('lecture.07')
  expect(titleFromFileName('lecture')).toBe('lecture')
  expect(titleFromFileName(`${'a'.repeat(250)}.mp4`)).toHaveLength(200)
})
