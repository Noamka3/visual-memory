import { expect, test } from 'vitest'
import { readPageNumber } from './pageNumber'

test('an address without a page number means the first page', () => {
  expect(readPageNumber(new URLSearchParams(''))).toBe(1)
})

test('a page number that can exist is accepted', () => {
  expect(readPageNumber(new URLSearchParams('page=7'))).toBe(7)
  expect(readPageNumber(new URLSearchParams('page=501'))).toBe(501)
})

test.each(['0', '-1', '1.5', 'abc', '', '502', '99999999999999999999'])(
  'the page number "%s" is not valid',
  (page) => {
    expect(readPageNumber(new URLSearchParams({ page }))).toBeNull()
  },
)
