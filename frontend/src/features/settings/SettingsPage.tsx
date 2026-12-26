import { Panel } from '../../components/ui/Panel'
import { ThemeChoice } from './ThemeChoice'

/** The user's preferences. */
export function SettingsPage() {
  return (
    <>
      <h1 className="mb-8 text-3xl font-bold">Settings</h1>

      <div className="grid max-w-3xl gap-6">
        <Panel title="Appearance">
          <ThemeChoice />
        </Panel>
        <Panel title="Language">
          <p className="font-medium">English</p>
          <p className="mt-1 text-sm text-muted">Hebrew is coming later.</p>
        </Panel>
      </div>
    </>
  )
}
