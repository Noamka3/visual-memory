import { Link } from 'react-router'

/** Shown for an address that has no page. */
export function NotFoundPage() {
  return (
    <>
      <h1 className="text-3xl font-bold">Page not found</h1>
      <p className="mt-2 text-muted">This address does not lead to any page.</p>
      <Link to="/dashboard" className="mt-6 inline-block text-accent underline">
        Go to the dashboard
      </Link>
    </>
  )
}
