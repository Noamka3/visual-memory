import { requireSuccess } from './requireSuccess'

/** Sends a request that changes something. An error status becomes an ApiError. */
export async function sendChange(
  method: 'POST' | 'PUT' | 'PATCH' | 'DELETE',
  url: string,
  body?: unknown,
): Promise<void> {
  const response = await fetch(url, {
    method,
    headers: { 'Content-Type': 'application/json' },
    body: body === undefined ? undefined : JSON.stringify(body),
  })
  await requireSuccess(response)
}
