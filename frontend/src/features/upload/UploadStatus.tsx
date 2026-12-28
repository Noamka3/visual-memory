import { X } from 'lucide-react'
import { ProgressBar } from '../../components/ui/ProgressBar'
import type { Upload } from './useUpload'

const MAY_BE_SAVED = 'If it was almost finished, the video may still appear in your library.'

type UploadStatusProps = {
  upload: Upload
  onCancel: () => void
  onDismiss: () => void
}

/** A small box in the corner that tells how the upload goes. */
export function UploadStatus({ upload, onCancel, onDismiss }: UploadStatusProps) {
  return (
    <section
      aria-label="Upload status"
      className="fixed end-4 bottom-4 w-[min(22rem,calc(100%-2rem))] rounded-xl border border-control bg-sidebar p-4"
    >
      <div className="flex items-start justify-between gap-3">
        <div className="min-w-0">
          <p role="status" className="font-semibold">
            {describeStep(upload)}
          </p>
          <p dir="auto" className="truncate text-sm text-muted">
            {upload.title}
          </p>
        </div>
        {upload.step === 'sending' && <CornerButton label="Cancel upload" onClick={onCancel} />}
        {/* While saving there is no button: the video may already be stored. */}
        {(upload.step === 'done' || upload.step === 'failed' || upload.step === 'cancelled') && (
          <CornerButton label="Close" onClick={onDismiss} />
        )}
      </div>

      {upload.step === 'sending' && (
        <div className="mt-3 grid gap-1">
          <ProgressBar label="Upload progress" percent={upload.percent} />
          <p className="text-end text-sm text-muted">{upload.percent}%</p>
        </div>
      )}
      {upload.step === 'done' && upload.note && <p className="mt-2 text-sm">{upload.note}</p>}
      {upload.step === 'failed' && <p className="mt-2 text-sm">{upload.reason}</p>}
      {upload.step === 'cancelled' && <p className="mt-2 text-sm">{MAY_BE_SAVED}</p>}
    </section>
  )
}

function describeStep(upload: Upload): string {
  switch (upload.step) {
    case 'sending':
      return 'Uploading…'
    case 'saving':
      return 'Saving the video…'
    case 'done':
      return 'The video is in your library'
    case 'failed':
      return 'The upload failed'
    case 'cancelled':
      return 'Upload cancelled'
  }
}

function CornerButton({ label, onClick }: { label: string; onClick: () => void }) {
  return (
    <button
      type="button"
      aria-label={label}
      title={label}
      onClick={onClick}
      className="cursor-pointer rounded-md p-1 hover:bg-border"
    >
      <X className="size-5" aria-hidden="true" />
    </button>
  )
}
