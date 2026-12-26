import { useEffect, useRef } from 'react'

/**
 * Moves the focus to the heading when another folder, page or search of the library opens. The link that
 * was clicked is gone by then, so without this the keyboard position would be lost and the list would
 * open scrolled to its end.
 */
export function useFocusOnPageChange(openPage: string) {
  const headingRef = useRef<HTMLHeadingElement>(null)
  const previousPage = useRef(openPage)

  useEffect(() => {
    if (previousPage.current !== openPage) {
      previousPage.current = openPage
      headingRef.current?.focus()
    }
  }, [openPage])

  return headingRef
}
