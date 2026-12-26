/** The server answered a request with an error. */
export class ApiError extends Error {
  readonly status: number
  /** The backend's name for the error. Null when the answer did not come from the backend. */
  readonly code: string | null
  /** Finds the request in the backend's log. */
  readonly requestId: string | null
  /** The whole body of the error. Some errors carry more than a code, for example counts. */
  readonly problem: Record<string, unknown>

  constructor(
    status: number,
    code: string | null,
    requestId: string | null,
    problem: Record<string, unknown> = {},
  ) {
    super(`The server answered with status ${status}`)
    this.name = 'ApiError'
    this.status = status
    this.code = code
    this.requestId = requestId
    this.problem = problem
  }
}
