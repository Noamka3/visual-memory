import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { render } from '@testing-library/react'
import type { ReactNode } from 'react'
import { MemoryRouter } from 'react-router'
import { ThemeProvider } from '../components/theme/ThemeProvider'
import { NoticeProvider } from '../components/ui/NoticeProvider'

/** Renders a part of the application at an address, with what main.tsx puts around it. */
export function renderWithProviders(content: ReactNode, address: string) {
  // A failure is shown at once. The rules for trying again have their own test.
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })

  render(
    <QueryClientProvider client={queryClient}>
      <ThemeProvider>
        <NoticeProvider>
          <MemoryRouter initialEntries={[address]}>{content}</MemoryRouter>
        </NoticeProvider>
      </ThemeProvider>
    </QueryClientProvider>,
  )
}
