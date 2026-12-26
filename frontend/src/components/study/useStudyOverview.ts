import type { Folder } from '../../api/folders'
import { countVideos, foldersIn } from '../folder/folderTree'
import { useFolders } from '../folder/useFolders'
import type { Course, StudyOverview } from './studyData'

/**
 * The user's studies. Only the courses come from the server. The rest is always empty today: this is
 * the place to load it when the API has it.
 */
export function useStudyOverview(): StudyOverview {
  const { data: folders } = useFolders()

  return {
    continueLearning: null,
    weeklyGoal: null,
    studyHours: null,
    examCount: null,
    courses: folders === undefined ? null : toCourses(folders),
  }
}

function toCourses(folders: Folder[]): Course[] {
  return foldersIn(folders, null).map((course) => ({
    id: course.folderId,
    name: course.name,
    videoCount: countVideos(folders, course),
    watchedPercent: null,
  }))
}
