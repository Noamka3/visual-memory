import { useEffect } from 'react'

/** While active, the browser asks before it closes or reloads the page. */
export function useWarnBeforeLeaving(isActive: boolean) {
  useEffect(() => {
    if (!isActive) {
      return
    }
    function askFirst(event: BeforeUnloadEvent) {
      event.preventDefault()
    }
    window.addEventListener('beforeunload', askFirst)
    return () => window.removeEventListener('beforeunload', askFirst)
  }, [isActive])
}
