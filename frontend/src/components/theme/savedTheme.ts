export type Theme = 'dark' | 'light'

export const THEME_STORAGE_KEY = 'visual-memory-theme'

/** Dark unless light was saved: also when nothing, or something unknown, was saved. */
export function readSavedTheme(): Theme {
  try {
    return localStorage.getItem(THEME_STORAGE_KEY) === 'light' ? 'light' : 'dark'
  } catch {
    // The browser blocks storage, so there is no saved choice.
    return 'dark'
  }
}

export function saveTheme(theme: Theme) {
  try {
    localStorage.setItem(THEME_STORAGE_KEY, theme)
  } catch {
    // The browser blocks storage: the choice still holds until the page is closed.
  }
}
