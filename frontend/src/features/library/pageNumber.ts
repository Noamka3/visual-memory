import { MAX_PAGE_NUMBER } from '../../api/videos'

const FIRST_PAGE = 1
const DIGITS_ONLY = /^[0-9]+$/

/** Reads "?page=2" from the address. Returns null when no such page can exist. */
export function readPageNumber(searchParams: URLSearchParams): number | null {
  const text = searchParams.get('page')
  if (text === null) {
    return FIRST_PAGE
  }

  const pageNumber = Number(text)
  const isInRange = pageNumber >= FIRST_PAGE && pageNumber <= MAX_PAGE_NUMBER
  if (!DIGITS_ONLY.test(text) || !isInRange) {
    return null
  }
  return pageNumber
}
