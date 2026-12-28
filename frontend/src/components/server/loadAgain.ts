import type { QueryClient } from '@tanstack/react-query'

/** The first part of the query keys: all the data of one kind. */
type DataKind = 'folders' | 'videos' | 'video'

/**
 * Loads all the data of one kind again, after a change on the server.
 *
 * A request that is still running can carry an answer from before the change. While data loads for
 * the first time, invalidateQueries would wait for that old answer and send no new request. So the
 * running requests are cancelled first.
 */
export async function loadAgain(queryClient: QueryClient, kind: DataKind): Promise<void> {
  await queryClient.cancelQueries({ queryKey: [kind] })
  await queryClient.invalidateQueries({ queryKey: [kind] })
}
