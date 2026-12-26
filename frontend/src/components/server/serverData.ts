import type { UseQueryResult } from '@tanstack/react-query'

/**
 * Data that comes from the server, in one of the states that a screen has to show: loading, failed
 * or loaded. Data and an error can come together, when refreshing data that is already shown fails.
 */
export type ServerData<Data> = {
  data: Data | undefined
  error: Error | null
  isLoading: boolean
  tryAgain: () => void
}

export function toServerData<Data>(query: UseQueryResult<Data>): ServerData<Data> {
  return {
    data: query.data,
    // While another attempt runs, the error of the previous one is not shown.
    error: query.isFetching ? null : query.error,
    isLoading: query.isPending,
    tryAgain: () => void query.refetch(),
  }
}
