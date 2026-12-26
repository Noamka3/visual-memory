import { afterEach, expect, test, vi } from 'vitest'
import { ApiError } from './ApiError'
import { fetchVideoPage, lastReachablePage } from './videos'

const signal = new AbortController().signal

function stubResponse(response: Response) {
  const fetchStub = vi.fn().mockResolvedValue(response)
  vi.stubGlobal('fetch', fetchStub)
  return fetchStub
}

async function errorOfFetchVideoPage(): Promise<unknown> {
  try {
    await fetchVideoPage(1, {}, signal)
  } catch (error) {
    return error
  }
  throw new Error('fetchVideoPage was expected to fail')
}

afterEach(() => {
  vi.unstubAllGlobals()
})

test('the first page of the interface is page 0 of the API', async () => {
  const page = { items: [], page: 0, size: 20, totalItems: 0, totalPages: 0 }
  const fetchStub = stubResponse(Response.json(page))

  const result = await fetchVideoPage(1, {}, signal)

  expect(result).toEqual(page)
  expect(fetchStub).toHaveBeenCalledWith('/api/v1/videos?page=0&size=20', { signal })
})

test('the videos of one folder can be asked for', async () => {
  const fetchStub = stubResponse(Response.json({ items: [], totalItems: 0, totalPages: 0 }))

  await fetchVideoPage(2, { folder: 'folder-1' }, signal)

  expect(fetchStub).toHaveBeenCalledWith('/api/v1/videos?page=1&size=20&folder=folder-1', {
    signal,
  })
})

test('a searched title is encoded for the address', async () => {
  const fetchStub = stubResponse(Response.json({ items: [], totalItems: 0, totalPages: 0 }))

  await fetchVideoPage(1, { title: 'a & b' }, signal)

  const url = '/api/v1/videos?page=0&size=20&title=a+%26+b'
  expect(fetchStub).toHaveBeenCalledWith(url, { signal })
})

test('a problem document becomes an ApiError with its code and request id', async () => {
  const problem = { status: 503, code: 'SERVICE_UNAVAILABLE' }
  stubResponse(Response.json(problem, { status: 503, headers: { 'X-Request-ID': 'request-1' } }))

  const error = await errorOfFetchVideoPage()

  expect(error).toBeInstanceOf(ApiError)
  expect(error).toMatchObject({ status: 503, code: 'SERVICE_UNAVAILABLE', requestId: 'request-1' })
})

test('an error with an empty body becomes an ApiError without a code', async () => {
  stubResponse(new Response('', { status: 502 }))

  const error = await errorOfFetchVideoPage()

  expect(error).toBeInstanceOf(ApiError)
  expect(error).toMatchObject({ status: 502, code: null, requestId: null })
})

test('the last page is limited by how far the API can page', () => {
  expect(lastReachablePage(3)).toBe(3)
  expect(lastReachablePage(501)).toBe(501)
  expect(lastReachablePage(9000)).toBe(501)
})
