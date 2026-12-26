import { Link } from 'react-router'

type MissingPageProps = {
  /** The address of the first page. */
  firstPage: string
}

/** Shown when the address asks for a page that the list does not have. */
export function MissingPage({ firstPage }: MissingPageProps) {
  return (
    <>
      <h2 className="text-xl font-semibold">This page does not exist</h2>
      <p className="mt-2 text-muted">There are no videos on this page.</p>
      <Link to={firstPage} className="mt-6 inline-block text-accent underline">
        Go to the first page
      </Link>
    </>
  )
}
