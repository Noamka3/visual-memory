import { useLayoutEffect, useState, type ReactNode } from 'react'
import { readSavedTheme, saveTheme, type Theme } from './savedTheme'
import { ThemeContext } from './useTheme'

type ThemeProviderProps = {
  children: ReactNode
}

/** Holds the theme of the whole page, so that every control that changes it stays in step. */
export function ThemeProvider({ children }: ThemeProviderProps) {
  const [theme, setTheme] = useState<Theme>(readSavedTheme)

  // Runs before the browser paints, so the page never shows the wrong theme in between.
  useLayoutEffect(() => {
    document.documentElement.classList.toggle('dark', theme === 'dark')
  }, [theme])

  function changeTheme(newTheme: Theme) {
    setTheme(newTheme)
    saveTheme(newTheme)
  }

  return <ThemeContext value={{ theme, changeTheme }}>{children}</ThemeContext>
}
