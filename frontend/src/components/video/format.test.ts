import { expect, test } from 'vitest'
import { formatDate, formatFileSize, formatTime } from './format'

test('a file size is shown in the largest unit that fits', () => {
  expect(formatFileSize(500)).toBe('500 bytes')
  expect(formatFileSize(1536)).toBe('1.5 KB')
  expect(formatFileSize(25 * 1024 * 1024)).toBe('25 MB')
  expect(formatFileSize(1024 * 1024 * 1024)).toBe('1 GB')
  expect(formatFileSize(5000 * 1024 * 1024 * 1024)).toBe('5,000 GB')
})

test('a date is shown without its time', () => {
  expect(formatDate('2026-12-22T12:00:00.032851Z')).toBe('Dec 22, 2026')
})

test('a time shows hours only when there are any', () => {
  expect(formatTime(0)).toBe('0:00')
  expect(formatTime(1295)).toBe('21:35')
  expect(formatTime(3723.9)).toBe('1:02:03')
})
