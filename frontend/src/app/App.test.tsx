import { fireEvent, screen } from '@testing-library/react'
import { afterEach, beforeEach, expect, test, vi } from 'vitest'
import { fetchVideoPage } from '../api/videos'
import { renderWithProviders } from '../test/renderWithProviders'
import { App } from './App'

vi.mock('../api/videos', { spy: true })

const WIDE_SCREEN = 1440
const NARROW_SCREEN = 600

function renderAppAt(path: string) {
  renderWithProviders(<App />, path)
}

beforeEach(() => {
  vi.mocked(fetchVideoPage).mockResolvedValue({ items: [], totalItems: 0, totalPages: 0 })
})

afterEach(() => {
  vi.unstubAllGlobals()
})

test('opens on the welcome page, which leads to the dashboard', () => {
  renderAppAt('/')

  expect(screen.queryByRole('navigation', { name: 'Main' })).toBeNull()

  fireEvent.click(screen.getByRole('link', { name: 'Get started' }))

  const dashboardLink = screen.getByRole('link', { name: 'Dashboard' })
  expect(dashboardLink.getAttribute('aria-current')).toBe('page')
})

test('the sidebar leads to the library and marks it as the current page', () => {
  renderAppAt('/dashboard')

  fireEvent.click(screen.getByRole('link', { name: 'My Library' }))

  expect(screen.getByRole('heading', { level: 1 }).textContent).toBe('My Library')
  const libraryLink = screen.getByRole('link', { name: 'My Library' })
  expect(libraryLink.getAttribute('aria-current')).toBe('page')
})

test('an unknown address shows a not-found page with a way back', async () => {
  renderAppAt('/no-such-page')

  expect(screen.getByRole('heading', { level: 1 }).textContent).toBe('Page not found')

  fireEvent.click(screen.getByRole('link', { name: 'Go to the dashboard' }))

  expect(await screen.findByRole('heading', { name: 'Welcome to Visual Memory' })).toBeTruthy()
})

test('the sidebar collapses and expands, and its links keep their names', () => {
  vi.stubGlobal('innerWidth', WIDE_SCREEN)
  renderAppAt('/dashboard')

  fireEvent.click(screen.getByRole('button', { name: 'Collapse sidebar' }))

  const expandButton = screen.getByRole('button', { name: 'Expand sidebar' })
  expect(expandButton.getAttribute('aria-expanded')).toBe('false')
  expect(screen.getByRole('link', { name: 'My Library' })).toBeTruthy()

  fireEvent.click(expandButton)

  expect(screen.getByRole('button', { name: 'Collapse sidebar' })).toBeTruthy()
})

test('the sidebar starts collapsed on a narrow screen', () => {
  vi.stubGlobal('innerWidth', NARROW_SCREEN)
  renderAppAt('/dashboard')

  expect(screen.getByRole('button', { name: 'Expand sidebar' })).toBeTruthy()
})

test('the theme chosen in the settings is the one that the sidebar shows', () => {
  localStorage.clear()
  renderAppAt('/settings')

  fireEvent.click(screen.getByRole('radio', { name: 'Light' }))

  const darkModeSwitch = screen.getByRole('switch', { name: 'Dark mode' })
  expect(darkModeSwitch.getAttribute('aria-checked')).toBe('false')
  expect(document.documentElement.classList.contains('dark')).toBe(false)
})
