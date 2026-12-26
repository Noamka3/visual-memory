export const SCREENS = ['Dashboard', 'Library', 'Watch', 'Progress', 'Upload'] as const
export const STATES = ['Loading', 'No connection', 'Empty', 'With data'] as const

export type ScreenName = (typeof SCREENS)[number]
export type StateName = (typeof STATES)[number]
