import { QueryClient } from '@tanstack/react-query'
import { ApiError } from '../api/ApiError'

const MAX_RETRIES = 3

export function shouldTryAgain(failedRetries: number, error: Error): boolean {
  const isClientError = error instanceof ApiError && error.status < 500
  if (isClientError) {
    return false
  }
  return failedRetries < MAX_RETRIES
}

/** Loads and caches the data from the server, for the whole application. */
export const queryClient = new QueryClient({
  defaultOptions: {
    queries: {
      retry: shouldTryAgain,
      // The backend can run on this computer, so requests are sent without an internet connection
      // too. By default they would wait for one, and the page would never stop loading.
      networkMode: 'always',
      // With that setting, loading again when the connection returns has to be asked for.
      refetchOnReconnect: true,
    },
  },
})
