import { expect, test } from 'vitest'
import { ApiError } from '../api/ApiError'
import { shouldTryAgain } from './queryClient'

const connectionError = new TypeError('Failed to fetch')
const serverError = new ApiError(503, 'SERVICE_UNAVAILABLE', null)
const clientError = new ApiError(400, 'INVALID_PAGINATION', null)

test('a connection failure and a server error are tried again, three times at most', () => {
  expect(shouldTryAgain(0, connectionError)).toBe(true)
  expect(shouldTryAgain(2, serverError)).toBe(true)
  expect(shouldTryAgain(3, serverError)).toBe(false)
})

test('a client error is not tried again, because the answer would be the same', () => {
  expect(shouldTryAgain(0, clientError)).toBe(false)
})
