import { Outlet } from 'react-router'
import { Sidebar } from './Sidebar'

/** The frame of every screen: the sidebar at the side and the current page next to it. */
export function AppLayout() {
  return (
    <div className="flex h-dvh">
      <Sidebar />
      <main className="min-w-0 flex-1 overflow-y-auto p-4 sm:p-8">
        <Outlet />
      </main>
    </div>
  )
}
