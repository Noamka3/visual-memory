import { requireSuccess } from './requireSuccess'

/** Sends a GET request and returns the JSON of the answer. An error status becomes an ApiError. */
export async function getJson<Result>(url: string, signal: AbortSignal): Promise<Result> {
  const response = await fetch(url, { signal })
  await requireSuccess(response)
  return response.json()
}
