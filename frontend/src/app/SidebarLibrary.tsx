import { ChevronDown, ChevronRight, SquarePlay } from 'lucide-react'
import { useState } from 'react'
import { useLocation } from 'react-router'
import { libraryAddress } from '../components/folder/libraryAddress'
import { VideoDropArea } from '../components/folder/VideoDropArea'
import { NavItem } from './NavItem'
import { SidebarFolders } from './SidebarFolders'

const LIBRARY = libraryAddress({ folderId: null })

/**
 * "My Library" with the tree of folders below it. It behaves like a folder of the tree: a click
 * opens its page and shows the folders, another click hides them, and the arrow only shows or hides.
 */
export function SidebarLibrary({ isCollapsed }: { isCollapsed: boolean }) {
  const { pathname, search } = useLocation()
  const isOnPage = pathname + search === LIBRARY
  const [isExpanded, setIsExpanded] = useState(true)
  const Arrow = isExpanded ? ChevronDown : ChevronRight

  return (
    <>
      <VideoDropArea folder={null}>
        <div className="relative has-aria-[current=page]:text-on-primary">
          <NavItem
            to={LIBRARY}
            label="My Library"
            icon={SquarePlay}
            isCollapsed={isCollapsed}
            onClick={() => setIsExpanded(!isOnPage || !isExpanded)}
          />
          {!isCollapsed && (
            <button
              type="button"
              onClick={() => setIsExpanded(!isExpanded)}
              aria-expanded={isExpanded}
              aria-label="Contents of My Library"
              className="absolute inset-y-0 end-2 my-auto h-fit cursor-pointer rounded-md p-1.5"
            >
              <Arrow className="size-4" aria-hidden="true" />
            </button>
          )}
        </div>
      </VideoDropArea>
      {!isCollapsed && isExpanded && <SidebarFolders />}
    </>
  )
}
