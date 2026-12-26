import { fireEvent, screen } from '@testing-library/react'
import { beforeEach, expect, test, vi } from 'vitest'
import { fetchFolders } from '../api/folders'
import { renderWithProviders } from '../test/renderWithProviders'
import { SidebarLibrary } from './SidebarLibrary'

vi.mock('../api/folders', { spy: true })

beforeEach(() => {
  vi.mocked(fetchFolders)
    .mockReset()
    .mockResolvedValue([{ folderId: 'algebra', name: 'Algebra', parentId: null, videoCount: 0 }])
})

test('the arrow hides and shows the folders without leaving the page', async () => {
  renderWithProviders(<SidebarLibrary isCollapsed={false} />, '/dashboard')
  await screen.findByRole('link', { name: 'Algebra' })
  const arrow = screen.getByRole('button', { name: 'Contents of My Library' })

  fireEvent.click(arrow)
  expect(screen.queryByRole('link', { name: 'Algebra' })).toBeNull()
  expect(arrow.getAttribute('aria-expanded')).toBe('false')

  fireEvent.click(arrow)
  expect(screen.getByRole('link', { name: 'Algebra' })).toBeTruthy()
  expect(screen.getByRole('link', { name: 'My Library' }).getAttribute('aria-current')).toBeNull()
})

test('a click on the name opens the library, and another click hides the folders', async () => {
  renderWithProviders(<SidebarLibrary isCollapsed={false} />, '/dashboard')
  await screen.findByRole('link', { name: 'Algebra' })
  const libraryLink = screen.getByRole('link', { name: 'My Library' })

  fireEvent.click(libraryLink)
  expect(libraryLink.getAttribute('aria-current')).toBe('page')
  expect(screen.getByRole('link', { name: 'Algebra' })).toBeTruthy()

  fireEvent.click(libraryLink)
  expect(screen.queryByRole('link', { name: 'Algebra' })).toBeNull()
})
