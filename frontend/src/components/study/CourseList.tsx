import { Folder } from 'lucide-react'
import { Link } from 'react-router'
import { describeVideoCount } from '../folder/folderTree'
import { libraryAddress } from '../folder/libraryAddress'
import { EmptyNote } from '../ui/EmptyNote'
import { ProgressBar } from '../ui/ProgressBar'
import type { Course } from './studyData'

type CourseListProps = {
  /** Null while they are not known. */
  courses: Course[] | null
}

/** The user's courses and, when it is measured, how much of each was watched. */
export function CourseList({ courses }: CourseListProps) {
  if (courses === null) {
    return <EmptyNote title="Courses are not loaded" text="They appear when the server answers." />
  }
  if (courses.length === 0) {
    return <EmptyNote title="No courses yet" text="Create a folder in My Library for each course." />
  }
  return (
    <ul className="grid gap-6 sm:grid-cols-2">
      {courses.map((course) => (
        <CourseItem key={course.id} course={course} />
      ))}
    </ul>
  )
}

function CourseItem({ course }: { course: Course }) {
  const { id, name, videoCount, watchedPercent } = course
  const isMeasured = watchedPercent !== null

  return (
    <li className="flex items-center gap-4">
      <Folder className="size-8 shrink-0 text-accent" aria-hidden="true" />
      <div className="min-w-0 flex-1">
        <Link to={libraryAddress({ folderId: id })} className="block truncate font-medium underline">
          <bdi>{name}</bdi>
        </Link>
        <p className="mb-2 text-sm text-muted">
          {describeVideoCount(videoCount)}
          {isMeasured && ` · ${watchedPercent}% watched`}
        </p>
        {isMeasured && <ProgressBar label={`${name} watched`} percent={watchedPercent} />}
      </div>
    </li>
  )
}
