import { ApiError } from '../../api/ApiError'
import { Button } from '../ui/Button'

type LoadErrorProps = {
  error: Error
  onTryAgain: () => void
}

/** Says why the data of a screen could not be loaded, and lets the user try again. */
export function LoadError({ error, onTryAgain }: LoadErrorProps) {
  return (
    <div role="alert" className="mb-8 rounded-xl border border-control p-6">
      <h2 className="text-xl font-semibold">This could not be loaded</h2>
      <p className="mt-2 mb-4 text-muted">{explain(error)}</p>
      <Button onClick={onTryAgain}>Try again</Button>
    </div>
  )
}

function explain(error: Error): string {
  if (error instanceof ApiError && error.code !== null) {
    const requestId = error.requestId === null ? '' : ` Request ID: ${error.requestId}`
    return `The server could not complete the request.${requestId}`
  }
  if (!navigator.onLine) {
    return 'You are offline. Check your internet connection.'
  }
  return 'The server could not be reached. Check that it is running.'
}
