import { Link } from 'react-router'

type PaginationProps = {
  pageNumber: number
  lastPage: number
  addressOfPage: (pageNumber: number) => string
}

/** Moves between the pages of a list. Shows nothing when there is only one. */
export function Pagination({ pageNumber, lastPage, addressOfPage }: PaginationProps) {
  if (lastPage <= 1) {
    return null
  }
  const hasPrevious = pageNumber > 1
  const hasNext = pageNumber < lastPage

  return (
    <nav aria-label="Library pages" className="mt-8 flex flex-wrap items-center justify-center gap-x-6 gap-y-3">
      {hasPrevious && <PageLink address={addressOfPage(pageNumber - 1)} text="Previous" />}
      <span className="text-muted">
        Page {pageNumber} of {lastPage}
      </span>
      {hasNext && <PageLink address={addressOfPage(pageNumber + 1)} text="Next" />}
    </nav>
  )
}

type PageLinkProps = {
  address: string
  text: string
}

function PageLink({ address, text }: PageLinkProps) {
  return (
    <Link
      to={address}
      className="rounded-lg border border-control px-4 py-2 hover:bg-border"
    >
      {text}
    </Link>
  )
}
