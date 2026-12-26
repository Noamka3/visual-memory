import type { VideoStatus } from '../../api/videos'

const STATUS_TEXTS: Record<VideoStatus, string> = {
  UPLOADED: 'Waiting for processing',
  PROCESSING: 'Processing',
  INDEXED: 'Ready',
  FAILED: 'Processing failed',
}

type StatusBadgeProps = {
  status: VideoStatus
}

/** How far the processing of a video got, in words. */
export function StatusBadge({ status }: StatusBadgeProps) {
  return (
    <span className="inline-block rounded-full border border-control px-3 py-1 text-xs">
      {STATUS_TEXTS[status]}
    </span>
  )
}
