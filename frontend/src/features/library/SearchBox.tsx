import { Search } from 'lucide-react'
import type { FormEvent } from 'react'
import { useNavigate } from 'react-router'
import { libraryAddress, useOpenFolderId } from '../../components/folder/libraryAddress'

/** The longest title that a video can have. */
const MAX_TITLE_LENGTH = 200

type SearchBoxProps = {
  /** What is searched for now. Empty when nothing is. */
  searchedTitle: string
}

/** Searches the whole library when the user presses Enter. An empty text ends the search. */
export function SearchBox({ searchedTitle }: SearchBoxProps) {
  const navigate = useNavigate()
  // Kept in the address, so that ending the search returns to the folder that was open.
  const folderId = useOpenFolderId()

  function search(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    const title = String(new FormData(event.currentTarget).get('title')).trim()
    navigate(libraryAddress({ folderId, title }))
  }

  return (
    <form role="search" onSubmit={search} className="relative min-w-0 flex-1 basis-72">
      {/* The key shows the text of the address again after "Back" or "Clear search". */}
      <input
        key={searchedTitle}
        type="search"
        name="title"
        dir="auto"
        defaultValue={searchedTitle}
        maxLength={MAX_TITLE_LENGTH}
        aria-label="Search videos and folders by name"
        placeholder="Search videos and folders by name"
        className="w-full rounded-lg border border-control bg-sidebar py-2.5 ps-12 pe-4 text-ellipsis placeholder:text-muted"
      />
      <button
        type="submit"
        aria-label="Search"
        className="absolute inset-y-0 start-1.5 my-auto h-fit cursor-pointer rounded-md p-2 text-muted hover:bg-border"
      >
        <Search className="size-5" aria-hidden="true" />
      </button>
    </form>
  )
}
