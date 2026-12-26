import { useState, type FormEvent } from 'react'
import { FolderSelect } from '../../components/folder/FolderSelect'
import { findFolder } from '../../components/folder/folderTree'
import { useOpenFolderId } from '../../components/folder/libraryAddress'
import { useFolders } from '../../components/folder/useFolders'
import { Button } from '../../components/ui/Button'
import { FilePicker } from './FilePicker'
import { FutureUploadOptions } from './FutureUploadOptions'
import { findFileProblem, findTitleProblem, titleFromFileName } from './uploadChecks'
import type { NewVideo } from './useUpload'

type UploadFormProps = {
  onSubmit: (newVideo: NewVideo) => void
}

/**
 * Chooses a file, a folder and, if the user wants, a title. Without a title the video gets the name
 * of its file. Problems are shown before anything is sent.
 */
export function UploadForm({ onSubmit }: UploadFormProps) {
  const [file, setFile] = useState<File | null>(null)
  const [title, setTitle] = useState('')
  const [problem, setProblem] = useState<string | null>(null)
  // The open folder is offered first. It can be gone by now: then no folder is chosen.
  const [folderId, setFolderId] = useState(useOpenFolderId())
  const folders = useFolders().data ?? []
  const chosenFolder = findFolder(folders, folderId)
  const titleFromFile = file === null ? '' : titleFromFileName(file.name)

  function chooseFiles(files: File[]) {
    const [chosenFile, ...otherFiles] = files
    if (chosenFile === undefined) {
      return
    }
    if (otherFiles.length > 0) {
      setProblem('Choose one video at a time.')
      return
    }
    setFile(chosenFile)
    setProblem(findFileProblem(chosenFile))
  }

  function submit(event: FormEvent) {
    event.preventDefault()
    const finalTitle = title.trim() === '' ? titleFromFile : title.trim()
    const foundProblem = findFileProblem(file) ?? findTitleProblem(finalTitle)
    setProblem(foundProblem)
    if (foundProblem === null && file !== null) {
      onSubmit({ title: finalTitle, file, folderId: chosenFolder?.folderId ?? null })
    }
  }

  return (
    <form onSubmit={submit} className="grid gap-5">
      <FilePicker file={file} onChoose={chooseFiles} />
      <label className="grid gap-2 font-medium">
        Title (optional)
        <input
          dir="auto"
          value={title}
          placeholder={titleFromFile}
          onChange={(event) => setTitle(event.target.value)}
          className="rounded-lg border border-control bg-background px-3 py-2.5 font-normal placeholder:text-muted"
        />
      </label>
      <FolderSelect
        label="Destination folder"
        folders={folders}
        folderId={chosenFolder?.folderId ?? null}
        onChange={setFolderId}
      />
      <FutureUploadOptions />
      {problem && (
        <p role="alert" className="font-medium">
          {problem}
        </p>
      )}
      <div className="flex justify-end">
        <Button type="submit">Upload</Button>
      </div>
    </form>
  )
}
