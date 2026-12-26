import { screen, within } from '@testing-library/react'
import { beforeEach, expect, test, vi } from 'vitest'
import { fetchFolders } from '../../api/folders'
import { fetchVideoPage, type VideoSummary } from '../../api/videos'
import { renderWithProviders } from '../../test/renderWithProviders'
import { DashboardPage } from './DashboardPage'

vi.mock('../../api/videos', { spy: true })
vi.mock('../../api/folders', { spy: true })

const fetchVideoPageMock = vi.mocked(fetchVideoPage)

function lecture(number: number): VideoSummary {
  return {
    videoId: `7b0f3c1e-0000-4000-8000-00000000000${number}`,
    title: `Lecture ${number}`,
    status: 'UPLOADED',
    sizeBytes: 1024,
    createdAt: '2026-12-22T12:00:00Z',
    folderId: null,
  }
}

function section(name: string) {
  return within(screen.getByRole('region', { name }))
}

beforeEach(() => {
  fetchVideoPageMock.mockReset()
  vi.mocked(fetchFolders).mockResolvedValue([])
})

test('welcomes a new user and explains every part that is still empty', async () => {
  fetchVideoPageMock.mockResolvedValue({ items: [], totalItems: 0, totalPages: 0 })

  renderWithProviders(<DashboardPage uploadButton={null} />, '/dashboard')

  expect(await screen.findByText('No videos yet')).toBeTruthy()
  expect(screen.getByRole('heading', { level: 1 }).textContent).toBe('Welcome to Visual Memory')
  expect(section('Continue learning').getByText('Nothing to continue yet')).toBeTruthy()
  expect(section('Weekly study goal').getByText('No goal yet')).toBeTruthy()
  expect(section('My courses').getByText('No courses yet')).toBeTruthy()
  expect(section('Your numbers').getByText('0')).toBeTruthy()
  expect(screen.queryByRole('link', { name: 'View all videos' })).toBeNull()
})

test('welcomes a user with videos back and shows only the newest three', async () => {
  const videos = [lecture(5), lecture(4), lecture(3), lecture(2), lecture(1)]
  fetchVideoPageMock.mockResolvedValue({ items: videos, totalItems: 5, totalPages: 1 })

  renderWithProviders(<DashboardPage uploadButton={null} />, '/dashboard')

  expect(await screen.findByRole('heading', { name: 'Welcome back' })).toBeTruthy()
  const recentVideos = section('Recent videos')
  expect(recentVideos.getByRole('heading', { name: 'Lecture 5' })).toBeTruthy()
  expect(recentVideos.getByRole('heading', { name: 'Lecture 3' })).toBeTruthy()
  expect(recentVideos.queryByRole('heading', { name: 'Lecture 2' })).toBeNull()
  expect(section('Your numbers').getByText('5')).toBeTruthy()
  const allVideosLink = recentVideos.getByRole('link', { name: 'View all videos' })
  expect(allVideosLink.getAttribute('href')).toBe('/library')
})

test('a connection failure is not shown as an empty library', async () => {
  fetchVideoPageMock.mockRejectedValue(new TypeError('Failed to fetch'))

  renderWithProviders(<DashboardPage uploadButton={null} />, '/dashboard')

  expect(await screen.findByRole('alert')).toBeTruthy()
  expect(screen.queryByText('No videos yet')).toBeNull()
  expect(screen.queryByText('No courses yet')).toBeNull()
})
