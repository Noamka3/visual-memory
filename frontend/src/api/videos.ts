import { getJson } from './getJson'
import { sendChange } from './sendChange'

export type VideoStatus = 'UPLOADED' | 'PROCESSING' | 'INDEXED' | 'FAILED'

export type VideoSummary = {
  videoId: string
  title: string
  status: VideoStatus
  sizeBytes: number
  createdAt: string
  /** Null for a video in no folder. */
  folderId: string | null
}

export type VideoDetails = VideoSummary & {
  playbackUrl: string
}

export type VideoPage = {
  items: VideoSummary[]
  totalItems: number
  totalPages: number
}

export const VIDEOS_URL = '/api/v1/videos'

const PAGE_SIZE = 20
/** The API refuses to skip more videos than this (ARCHITECTURE 11.6). */
const MAX_SKIPPED_VIDEOS = 10_000

/** The highest page number that can be requested. Pages are counted from 1. */
export const MAX_PAGE_NUMBER = MAX_SKIPPED_VIDEOS / PAGE_SIZE + 1

/** Asks for the videos that are in no folder. */
export const NO_FOLDER = 'none'

/** Which videos to list. An empty filter lists the videos of the whole library. */
export type VideoFilter = {
  /** The id of a folder, or NO_FOLDER. */
  folder?: string
  /** A part of the title. */
  title?: string
}

/** One page of videos, newest first. Pages are counted from 1 here, and from 0 in the API. */
export function fetchVideoPage(
  pageNumber: number,
  filter: VideoFilter,
  signal: AbortSignal,
): Promise<VideoPage> {
  const parameters = new URLSearchParams({ page: `${pageNumber - 1}`, size: `${PAGE_SIZE}` })
  if (filter.folder !== undefined) {
    parameters.set('folder', filter.folder)
  }
  if (filter.title !== undefined) {
    parameters.set('title', filter.title)
  }
  return getJson<VideoPage>(`${VIDEOS_URL}?${parameters}`, signal)
}

/** Moves a video to a folder, or out of its folder when folderId is null. */
export function moveVideo(videoId: string, folderId: string | null): Promise<void> {
  return sendChange('PUT', `${VIDEOS_URL}/${encodeURIComponent(videoId)}/folder`, { folderId })
}

export function renameVideo(videoId: string, title: string): Promise<void> {
  return sendChange('PUT', `${VIDEOS_URL}/${encodeURIComponent(videoId)}/title`, { title })
}

/** Deletes a video and its file for good. */
export function deleteVideo(videoId: string): Promise<void> {
  return sendChange('DELETE', `${VIDEOS_URL}/${encodeURIComponent(videoId)}`)
}

export function fetchVideo(videoId: string, signal: AbortSignal): Promise<VideoDetails> {
  return getJson<VideoDetails>(`${VIDEOS_URL}/${encodeURIComponent(videoId)}`, signal)
}

/** Where the file of a video is served. The list does not include this address, the details do. */
export function videoContentUrl(videoId: string): string {
  return `${VIDEOS_URL}/${encodeURIComponent(videoId)}/content`
}

export function lastReachablePage(totalPages: number): number {
  return Math.min(totalPages, MAX_PAGE_NUMBER)
}
