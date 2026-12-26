import { render, screen } from '@testing-library/react'
import { expect, test } from 'vitest'
import { App } from './App'

test('shows the name of the application as the main heading', () => {
  render(<App />)

  const heading = screen.getByRole('heading', { level: 1 })

  expect(heading.textContent).toBe('Visual Memory')
})
