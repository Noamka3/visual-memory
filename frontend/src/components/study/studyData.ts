/*
 * What the design shows about the user's studies. The backend provides only the courses, so these
 * types are the frontend's own and will be matched to the API when it has the rest.
 */

export type Course = {
  id: string
  name: string
  videoCount: number
  /** Null while watching is not measured. */
  watchedPercent: number | null
}

export type ContinueLearning = {
  videoId: string
  title: string
  watchedSeconds: number
  durationSeconds: number
}

export type WeeklyGoal = {
  studiedHours: number
  goalHours: number
}

export type StudyOverview = {
  continueLearning: ContinueLearning | null
  weeklyGoal: WeeklyGoal | null
  studyHours: number | null
  examCount: number | null
  /** Null while they are not known. */
  courses: Course[] | null
}

export type VideoMoment = {
  seconds: number
  text: string
}

export type Answer = {
  question: string
  text: string
  /** The seconds of the video that the answer relies on. */
  citations: number[]
}

export type VideoStudy = {
  summary: string | null
  transcript: VideoMoment[]
  notes: string[]
  bookmarks: VideoMoment[]
  chapters: VideoMoment[]
  answers: Answer[]
}
