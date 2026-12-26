import { Link } from 'react-router'
import { Logo } from './Logo'
import { ThemeToggle } from './ThemeToggle'

/** The first thing a visitor sees: what the application is for, and the way in. */
export function WelcomePage() {
  return (
    <div className="flex min-h-dvh flex-col p-4 sm:p-8">
      <header className="flex flex-wrap items-center justify-between gap-4">
        <div className="flex items-center gap-3">
          <Logo />
          <span className="text-lg font-semibold">Visual Memory</span>
        </div>
        <div className="w-48">
          <ThemeToggle isCollapsed={false} />
        </div>
      </header>

      <main className="mx-auto flex max-w-3xl flex-1 flex-col items-center justify-center py-12 text-center">
        <h1 className="text-4xl font-bold text-balance sm:text-6xl">
          Find any moment in your study videos
        </h1>
        <p className="mt-6 text-lg text-balance text-muted">
          Upload your lectures and keep them in one place. Searching inside them is coming later.
        </p>
        <Link
          to="/dashboard"
          className="mt-10 rounded-lg bg-primary px-8 py-3 text-lg font-semibold text-on-primary"
        >
          Get started
        </Link>
      </main>
    </div>
  )
}
