import type { ReactNode, Ref } from 'react'
import type { Folder } from '../../api/folders'
import { TOP_LEVEL_NAME } from '../../components/folder/folderTree'
import { LibraryPath } from './LibraryPath'
import { LibraryToolbar } from './LibraryToolbar'
import { SearchSummary } from './SearchSummary'

type LibraryHeaderProps = {
  headingRef?: Ref<HTMLHeadingElement>
  /** The course and the folder that are open, from the outside in. Empty at the top level. */
  path: Folder[]
  /** What is searched for now. Empty when nothing is. */
  searchedTitle: string
  uploadButton: ReactNode
}

/** The top of the library: the name of the open place, the actions and the way back. */
export function LibraryHeader({
  headingRef,
  path,
  searchedTitle,
  uploadButton,
}: LibraryHeaderProps) {
  const openFolder = path.at(-1) ?? null
  const isSearching = searchedTitle !== ''
  const placeName = openFolder?.name ?? TOP_LEVEL_NAME

  return (
    <>
      <h1 ref={headingRef} tabIndex={-1} className="text-3xl font-bold wrap-anywhere outline-none">
        <bdi>{isSearching ? 'Search results' : placeName}</bdi>
      </h1>
      <p className="mt-1 mb-6 text-muted">Your university study video library</p>
      <LibraryToolbar
        openFolder={openFolder}
        searchedTitle={searchedTitle}
        uploadButton={uploadButton}
      />
      {isSearching ? (
        <SearchSummary title={searchedTitle} openFolder={openFolder} />
      ) : (
        <LibraryPath path={path} />
      )}
    </>
  )
}
