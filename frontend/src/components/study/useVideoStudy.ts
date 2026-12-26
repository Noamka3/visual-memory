import type { VideoStudy } from './studyData'

const NOTHING_YET: VideoStudy = {
  summary: null,
  transcript: [],
  notes: [],
  bookmarks: [],
  chapters: [],
  answers: [],
}

/** What is known about the content of a video. Always empty today: load it here when the API has it. */
export function useVideoStudy(): VideoStudy {
  return NOTHING_YET
}
