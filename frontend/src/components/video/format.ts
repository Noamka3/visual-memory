const LANGUAGE = 'en-US'
const BYTES_PER_UNIT = 1024
const UNITS_ABOVE_BYTES = ['KB', 'MB', 'GB']

const numberFormat = new Intl.NumberFormat(LANGUAGE, { maximumFractionDigits: 1 })
const dateFormat = new Intl.DateTimeFormat(LANGUAGE, { dateStyle: 'medium' })

/** For example "25 MB". */
export function formatFileSize(sizeBytes: number): string {
  let size = sizeBytes
  let unit = 'bytes'
  for (const largerUnit of UNITS_ABOVE_BYTES) {
    if (size < BYTES_PER_UNIT) {
      break
    }
    size = size / BYTES_PER_UNIT
    unit = largerUnit
  }
  return `${numberFormat.format(size)} ${unit}`
}

/** For example "Dec 22, 2026", in the user's time zone. */
export function formatDate(isoDate: string): string {
  return dateFormat.format(new Date(isoDate))
}

/** A position in a video or its length, for example "21:35" or "1:02:03". */
export function formatTime(totalSeconds: number): string {
  const hours = Math.floor(totalSeconds / 3600)
  const minutes = Math.floor((totalSeconds % 3600) / 60)
  const seconds = Math.floor(totalSeconds % 60)

  const paddedSeconds = String(seconds).padStart(2, '0')
  if (hours === 0) {
    return `${minutes}:${paddedSeconds}`
  }
  const paddedMinutes = String(minutes).padStart(2, '0')
  return `${hours}:${paddedMinutes}:${paddedSeconds}`
}
