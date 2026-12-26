import { Link } from 'react-router'
import { libraryAddress } from '../../components/folder/libraryAddress'

/** Shown when the address asks for a folder that does not exist, or no longer does. */
export function MissingFolder() {
  return (
    <>
      <h2 className="text-xl font-semibold">This folder does not exist</h2>
      <p className="mt-2 text-muted">It may have been deleted.</p>
      <Link to={libraryAddress({ folderId: null })} className="mt-6 inline-block text-accent underline">
        Go to My Library
      </Link>
    </>
  )
}
