import { Route, Routes } from 'react-router'
import { LibraryPage } from '../features/library/LibraryPage'
import { AppLayout } from './AppLayout'
import { NotFoundPage } from './NotFoundPage'

/** Connects each address to its page. Every page is shown inside AppLayout. */
export function App() {
  return (
    <Routes>
      <Route element={<AppLayout />}>
        <Route index element={<LibraryPage />} />
        <Route path="*" element={<NotFoundPage />} />
      </Route>
    </Routes>
  )
}
