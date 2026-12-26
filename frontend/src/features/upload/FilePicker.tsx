import { Upload } from 'lucide-react'
import type { DragEvent } from 'react'
import { formatFileSize } from '../../components/video/format'

type FilePickerProps = {
  file: File | null
  onChoose: (files: File[]) => void
}

/** Takes a file that is dropped on it, or chosen after a click. */
export function FilePicker({ file, onChoose }: FilePickerProps) {
  function allowDrop(event: DragEvent) {
    event.preventDefault()
  }

  function drop(event: DragEvent) {
    // Otherwise the browser leaves the application and opens the file.
    event.preventDefault()
    onChoose(Array.from(event.dataTransfer.files))
  }

  return (
    <label
      onDragOver={allowDrop}
      onDrop={drop}
      className="grid cursor-pointer justify-items-center gap-2 rounded-xl border border-dashed border-control p-8 text-center outline-offset-2 outline-foreground hover:bg-border has-focus-visible:outline-2"
    >
      <Upload className="size-8 text-accent" aria-hidden="true" />
      {file === null ? (
        <span className="font-medium">Drop a video here, or click to choose one</span>
      ) : (
        <span className="font-medium wrap-anywhere">
          {file.name} ({formatFileSize(file.size)})
        </span>
      )}
      <span className="text-sm text-muted">MP4 or WebM</span>
      <input
        type="file"
        aria-label="Video file"
        accept="video/mp4,video/webm"
        onChange={(event) => onChoose(Array.from(event.target.files ?? []))}
        className="sr-only"
      />
    </label>
  )
}
