import { Route, Routes } from 'react-router'
import { DashboardPage } from '../features/dashboard/DashboardPage'
import { LibraryPage } from '../features/library/LibraryPage'
import { ProgressPage } from '../features/progress/ProgressPage'
import { SettingsPage } from '../features/settings/SettingsPage'
import { UploadButton } from '../features/upload/UploadButton'
import { UploadProvider } from '../features/upload/UploadProvider'
import { WatchPage } from '../features/watch/WatchPage'
import { AppLayout } from './AppLayout'
import { NotFoundPage } from './NotFoundPage'
import { previewRoute } from './previewRoute'
import { WelcomePage } from './WelcomePage'

/**
 * Connects each address to its page. Every page except the welcome page is inside AppLayout.
 * Features do not know each other, so the pages get the upload button from here.
 */
export function App() {
  return (
    <UploadProvider>
      <Routes>
        <Route index element={<WelcomePage />} />
        <Route element={<AppLayout />}>
          <Route path="dashboard" element={<DashboardPage uploadButton={<UploadButton />} />} />
          <Route path="library" element={<LibraryPage uploadButton={<UploadButton />} />} />
          <Route path="videos/:videoId" element={<WatchPage />} />
          <Route path="progress" element={<ProgressPage />} />
          <Route path="settings" element={<SettingsPage />} />
          {previewRoute}
          <Route path="*" element={<NotFoundPage />} />
        </Route>
      </Routes>
    </UploadProvider>
  )
}
