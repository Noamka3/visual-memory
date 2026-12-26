import { fireEvent, render, screen } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, expect, test, vi } from 'vitest'
import { App } from './App'

const WIDE_SCREEN = 1440
const NARROW_SCREEN = 600

function renderAppAt(path: string) {
  render(
    <MemoryRouter initialEntries={[path]}>
      <App />
    </MemoryRouter>,
  )
}

afterEach(() => {
  vi.unstubAllGlobals()
})

test('opens on the library and marks it as the current page', () => {
  renderAppAt('/')

  expect(screen.getByRole('heading', { level: 1 }).textContent).toBe('My Library')
  const libraryLink = screen.getByRole('link', { name: 'My Library' })
  expect(libraryLink.getAttribute('aria-current')).toBe('page')
})

test('an unknown address shows a not-found page with a way back to the library', () => {
  renderAppAt('/no-such-page')

  expect(screen.getByRole('heading', { level: 1 }).textContent).toBe('Page not found')

  fireEvent.click(screen.getByRole('link', { name: 'Back to My Library' }))

  expect(screen.getByRole('heading', { level: 1 }).textContent).toBe('My Library')
})

test('the sidebar collapses and expands, and its links keep their names', () => {
  vi.stubGlobal('innerWidth', WIDE_SCREEN)
  renderAppAt('/')

  fireEvent.click(screen.getByRole('button', { name: 'Collapse sidebar' }))

  const expandButton = screen.getByRole('button', { name: 'Expand sidebar' })
  expect(expandButton.getAttribute('aria-expanded')).toBe('false')
  expect(screen.getByRole('link', { name: 'My Library' })).toBeTruthy()

  fireEvent.click(expandButton)

  expect(screen.getByRole('button', { name: 'Collapse sidebar' })).toBeTruthy()
})

test('the sidebar starts collapsed on a narrow screen', () => {
  vi.stubGlobal('innerWidth', NARROW_SCREEN)
  renderAppAt('/')

  expect(screen.getByRole('button', { name: 'Expand sidebar' })).toBeTruthy()
})
