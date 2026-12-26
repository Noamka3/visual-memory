import { useLocation } from 'react-router'

type LibraryPlace = {
  /** The open folder. Null at the top level. */
  folderId: string | null
  pageNumber?: number
  /** The title that is searched for. */
  title?: string
}

/** The address of a folder in the library, or of a search. */
export function libraryAddress({ folderId, pageNumber = 1, title = '' }: LibraryPlace): string {
  const parameters = new URLSearchParams()
  if (folderId !== null) {
    parameters.set('folder', folderId)
  }
  if (title !== '') {
    parameters.set('title', title)
  }
  if (pageNumber > 1) {
    parameters.set('page', `${pageNumber}`)
  }
  const query = parameters.toString()
  return query === '' ? '/library' : `/library?${query}`
}

/** The folder that is open in the library, by the address. Null at its top level and elsewhere. */
export function useOpenFolderId(): string | null {
  const { pathname, search } = useLocation()
  if (pathname !== '/library') {
    return null
  }
  return new URLSearchParams(search).get('folder')
}
