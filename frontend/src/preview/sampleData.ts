import type { Folder } from '../api/folders'
import type { VideoDetails, VideoPage, VideoStatus, VideoSummary } from '../api/videos'
import type { StudyOverview, VideoStudy } from '../components/study/studyData'
import sampleVideoUrl from './sample.mp4'

function sampleVideo(title: string, status: VideoStatus): VideoSummary {
  return {
    videoId: title,
    title,
    status,
    sizeBytes: 250 * 1024 * 1024,
    createdAt: '2026-12-22T12:00:00Z',
    folderId: null,
  }
}

export const sampleFolders: Folder[] = [
  { folderId: 'course-1', name: 'Data Structures', parentId: null, videoCount: 4 },
  { folderId: 'folder-1', name: 'Lectures', parentId: 'course-1', videoCount: 8 },
  { folderId: 'course-2', name: 'רשתות מחשבים', parentId: null, videoCount: 1 },
]

export const emptyVideoPage: VideoPage = { items: [], totalItems: 0, totalPages: 0 }

export const sampleVideoPage: VideoPage = {
  items: [
    sampleVideo('Understanding AVL Trees', 'INDEXED'),
    sampleVideo('Hash Tables and Collision Handling', 'PROCESSING'),
    sampleVideo('הרצאה 5: חיפוש בינארי', 'UPLOADED'),
    sampleVideo('TCP vs. UDP: When to Use Each?', 'FAILED'),
  ],
  totalItems: 44,
  totalPages: 3,
}

export const sampleVideoDetails: VideoDetails = {
  ...sampleVideo('Understanding AVL Trees', 'INDEXED'),
  playbackUrl: sampleVideoUrl,
}

export const emptyOverview: StudyOverview = {
  continueLearning: null,
  weeklyGoal: null,
  studyHours: null,
  examCount: null,
  courses: [],
}

export const sampleOverview: StudyOverview = {
  continueLearning: {
    videoId: 'sample',
    title: 'Understanding AVL Trees',
    watchedSeconds: 1107,
    durationSeconds: 2530,
  },
  weeklyGoal: { studiedHours: 7.5, goalHours: 10 },
  studyHours: 24.6,
  examCount: 5,
  courses: [
    { id: '1', name: 'Data Structures', videoCount: 12, watchedPercent: 67 },
    { id: '2', name: 'Python', videoCount: 8, watchedPercent: 38 },
    { id: '3', name: 'Computer Networks', videoCount: 14, watchedPercent: 5 },
  ],
}

export const sampleStudy: VideoStudy = {
  summary: 'AVL trees keep themselves balanced: the heights of two subtrees differ by one at most.',
  transcript: [
    { seconds: 0, text: 'Today we talk about balanced search trees.' },
    { seconds: 12, text: 'The balance factor is the difference between the heights.' },
  ],
  notes: ['Repeat the LR rotation before the exam.'],
  bookmarks: [{ seconds: 35, text: 'Example of an LL rotation' }],
  chapters: [
    { seconds: 0, text: 'Basics and balance factor' },
    { seconds: 20, text: 'Why rotations are needed' },
    { seconds: 40, text: 'Complexity' },
  ],
  answers: [
    {
      question: 'Why do AVL trees need rotations?',
      text: 'To restore the balance after an insertion or a deletion, so that the height stays O(log n).',
      citations: [20, 35],
    },
  ],
}
