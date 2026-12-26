import { useLayoutEffect, useState } from 'react'

type Theme = 'dark' | 'light'

export const THEME_STORAGE_KEY = 'visual-memory-theme'

/** The current theme, applied to the whole page and remembered for the next visit. */
export function useTheme() {
  const [theme, setTheme] = useState<Theme>(readSavedTheme)

  // Runs before the browser paints, so the page never shows the wrong theme in between.
  useLayoutEffect(() => {
    document.documentElement.classList.toggle('dark', theme === 'dark')
  }, [theme])

  function toggleTheme() {
    const nextTheme = theme === 'dark' ? 'light' : 'dark'
    setTheme(nextTheme)
    saveTheme(nextTheme)
  }

  return { theme, toggleTheme }
}

/** Dark unless light was saved: also when nothing, or something unknown, was saved. */
function readSavedTheme(): Theme {
  try {
    return localStorage.getItem(THEME_STORAGE_KEY) === 'light' ? 'light' : 'dark'
  } catch {
    // The browser blocks storage, so there is no saved choice.
    return 'dark'
  }
}

function saveTheme(theme: Theme) {
  try {
    localStorage.setItem(THEME_STORAGE_KEY, theme)
  } catch {
    // The browser blocks storage: the choice still holds until the page is closed.
  }
}
