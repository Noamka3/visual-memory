import { cleanup } from '@testing-library/react'
import { afterEach } from 'vitest'

// Removes what a test rendered, so that the next test starts with an empty page.
afterEach(cleanup)
