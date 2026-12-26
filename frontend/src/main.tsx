import { QueryClientProvider } from '@tanstack/react-query'
import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import { BrowserRouter } from 'react-router'
import { App } from './app/App'
import { queryClient } from './app/queryClient'
import { ThemeProvider } from './components/theme/ThemeProvider'
import { NoticeProvider } from './components/ui/NoticeProvider'
import './styles/tokens.css'

const rootElement = document.getElementById('root')
if (rootElement === null) {
  throw new Error('index.html has no element with the id "root"')
}

createRoot(rootElement).render(
  <StrictMode>
    <QueryClientProvider client={queryClient}>
      <ThemeProvider>
        <NoticeProvider>
          <BrowserRouter>
            <App />
          </BrowserRouter>
        </NoticeProvider>
      </ThemeProvider>
    </QueryClientProvider>
  </StrictMode>,
)
