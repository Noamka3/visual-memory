import { afterEach, expect, test, vi } from 'vitest'
import { createFolder, deleteEmptyFolder, deleteFolderWithContents } from './folders'

function stubResponse(response: Response) {
  const fetchStub = vi.fn().mockResolvedValue(response)
  vi.stubGlobal('fetch', fetchStub)
  return fetchStub
}

afterEach(() => {
  vi.unstubAllGlobals()
})

test('a folder is created with its name and its course', async () => {
  const fetchStub = stubResponse(new Response(null, { status: 201 }))

  await createFolder('Lectures', 'algebra')

  expect(fetchStub).toHaveBeenCalledWith('/api/v1/folders', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: '{"name":"Lectures","parentId":"algebra"}',
  })
})

test('only deleting with contents tells the server to delete them', async () => {
  const fetchStub = stubResponse(new Response(null, { status: 204 }))

  await deleteEmptyFolder('algebra')
  await deleteFolderWithContents('algebra')

  const urls = fetchStub.mock.calls.map(([url]) => url)
  expect(urls).toEqual(['/api/v1/folders/algebra', '/api/v1/folders/algebra?withContents=true'])
})

test('a refusal keeps the counts that the server sent', async () => {
  const problem = { code: 'FOLDER_NOT_EMPTY', videoCount: 4, folderCount: 1 }
  stubResponse(Response.json(problem, { status: 409 }))

  await expect(deleteEmptyFolder('algebra')).rejects.toMatchObject({
    code: 'FOLDER_NOT_EMPTY',
    problem: { videoCount: 4, folderCount: 1 },
  })
})
