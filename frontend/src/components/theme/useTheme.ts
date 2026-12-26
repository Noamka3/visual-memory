import { createContext, useContext } from 'react'
import type { Theme } from './savedTheme'

type ThemeContextValue = {
  theme: Theme
  changeTheme: (newTheme: Theme) => void
}

export const ThemeContext = createContext<ThemeContextValue | null>(null)

/** The current theme, and how to change it. */
export function useTheme(): ThemeContextValue {
  const value = useContext(ThemeContext)
  if (value === null) {
    throw new Error('useTheme needs a ThemeProvider around it')
  }
  return value
}
