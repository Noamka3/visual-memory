import { fireEvent, screen } from '@testing-library/react'
import { expect, test, vi } from 'vitest'
import { UploadProvider } from '../features/upload/UploadProvider'
import { renderWithProviders } from '../test/renderWithProviders'
import PreviewPage from './PreviewPage'
import { SCREENS, STATES } from './previewChoices'

test('every screen can be shown in every state, without asking the server', () => {
  const fetchStub = vi.fn()
  vi.stubGlobal('fetch', fetchStub)
  renderWithProviders(
    <UploadProvider>
      <PreviewPage />
    </UploadProvider>,
    '/preview',
  )

  for (const screenName of SCREENS) {
    fireEvent.click(screen.getByRole('button', { name: screenName }))
    for (const stateName of STATES) {
      fireEvent.click(screen.getByRole('button', { name: stateName }))
      expect(screen.getByText('Preview with sample data. Nothing here is real.')).toBeTruthy()
    }
  }

  expect(fetchStub).not.toHaveBeenCalled()
  vi.unstubAllGlobals()
})
