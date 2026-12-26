import { Toast } from '@base-ui/react/toast'

/** Returns a function that shows the user a short message, which disappears by itself. */
export function useNotice(): (title: string, description?: string) => void {
  const { add } = Toast.useToastManager()
  return (title, description) => void add({ title, description })
}
