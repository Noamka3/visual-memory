import { useMutation, useQueryClient } from '@tanstack/react-query'

/**
 * Runs a change of folders or videos, and then loads the folders and the videos
 * again. After a failure too: it can mean that what the screen shows is out of date.
 */
export function useLibraryChange<Input>(change: (input: Input) => Promise<void>) {
  const queryClient = useQueryClient()

  return useMutation({
    mutationFn: change,
    // Like the queries: the backend can be on this computer, without an internet connection.
    networkMode: 'always',
    onSettled: () => {
      void queryClient.invalidateQueries({ queryKey: ['folders'] })
      void queryClient.invalidateQueries({ queryKey: ['videos'] })
      // The video that is open on its own page: its name can be changed from the sidebar.
      void queryClient.invalidateQueries({ queryKey: ['video'] })
    },
  })
}
