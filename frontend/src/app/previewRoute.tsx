import { lazy, Suspense } from 'react'
import { Route } from 'react-router'

/** The preview of every screen with sample data. It exists only while developing. */
export const previewRoute = import.meta.env.DEV ? createPreviewRoute() : null

function createPreviewRoute() {
  const PreviewPage = lazy(() => import('../preview/PreviewPage'))
  return (
    <Route
      path="preview"
      element={
        <Suspense>
          <PreviewPage />
        </Suspense>
      }
    />
  )
}
