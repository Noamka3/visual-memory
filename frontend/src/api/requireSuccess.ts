import { ApiError } from './ApiError'

/** Throws an ApiError if the server answered with an error status. */
export async function requireSuccess(response: Response): Promise<void> {
  if (response.ok) {
    return
  }
  const problem = await readProblem(response)
  const code = typeof problem.code === 'string' ? problem.code : null
  throw new ApiError(response.status, code, response.headers.get('X-Request-ID'), problem)
}

async function readProblem(response: Response): Promise<Record<string, unknown>> {
  try {
    return await response.json()
  } catch {
    // Not JSON: for example the empty answer of the proxy when the backend is down.
    return {}
  }
}
