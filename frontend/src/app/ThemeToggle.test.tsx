import { cleanup, fireEvent, render, screen } from '@testing-library/react'
import { afterEach, beforeEach, expect, test, vi } from 'vitest'
import { THEME_STORAGE_KEY } from '../components/theme/savedTheme'
import { ThemeProvider } from '../components/theme/ThemeProvider'
import { ThemeToggle } from './ThemeToggle'

function renderToggle() {
  render(
    <ThemeProvider>
      <ThemeToggle isCollapsed={false} />
    </ThemeProvider>,
  )
}

function darkModeSwitch() {
  return screen.getByRole('switch', { name: 'Dark mode' })
}

function pageIsDark() {
  return document.documentElement.classList.contains('dark')
}

beforeEach(() => {
  localStorage.clear()
})

afterEach(() => {
  vi.restoreAllMocks()
})

test('starts in dark mode when nothing was saved', () => {
  renderToggle()

  expect(darkModeSwitch().getAttribute('aria-checked')).toBe('true')
  expect(pageIsDark()).toBe(true)
})

test('switches to light mode and remembers the choice', () => {
  renderToggle()

  fireEvent.click(darkModeSwitch())

  expect(darkModeSwitch().getAttribute('aria-checked')).toBe('false')
  expect(pageIsDark()).toBe(false)

  // The same as opening the page again.
  cleanup()
  renderToggle()

  expect(darkModeSwitch().getAttribute('aria-checked')).toBe('false')
  expect(pageIsDark()).toBe(false)
})

test('a saved value that is not a theme is treated as dark mode', () => {
  localStorage.setItem(THEME_STORAGE_KEY, 'purple')

  renderToggle()

  expect(pageIsDark()).toBe(true)
})

test('still switches when the browser blocks storage', () => {
  function refuseAccess(): never {
    throw new DOMException('storage is blocked', 'SecurityError')
  }
  vi.spyOn(Storage.prototype, 'getItem').mockImplementation(refuseAccess)
  vi.spyOn(Storage.prototype, 'setItem').mockImplementation(refuseAccess)

  renderToggle()
  fireEvent.click(darkModeSwitch())

  expect(pageIsDark()).toBe(false)
})
