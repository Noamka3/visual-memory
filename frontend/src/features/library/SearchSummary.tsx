import { Link } from 'react-router'
import type { Folder } from '../../api/folders'
import { libraryAddress } from '../../components/folder/libraryAddress'

type SearchSummaryProps = {
  title: string
  /** The folder that was open when the search began. Null at the top level. */
  openFolder: Folder | null
}

/** Says what is searched for and where, and leads back to the open folder. */
export function SearchSummary({ title, openFolder }: SearchSummaryProps) {
  return (
    <div className="my-6 flex flex-wrap items-center gap-x-4 gap-y-1 border-b border-border pb-4">
      <p className="min-w-0 wrap-anywhere">
        Names in the whole library that contain “<bdi className="font-medium">{title}</bdi>”
      </p>
      <Link
        to={libraryAddress({ folderId: openFolder?.folderId ?? null })}
        className="text-accent underline"
      >
        Clear search
      </Link>
    </div>
  )
}
