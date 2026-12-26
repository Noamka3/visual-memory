import { useState } from 'react'
import { ChoiceButtons } from './ChoiceButtons'
import { PreviewedScreen } from './PreviewedScreen'
import { SCREENS, STATES, type ScreenName, type StateName } from './previewChoices'

/** Shows how each screen looks in each state. For developers: all of the data is made up. */
export default function PreviewPage() {
  const [screenName, setScreenName] = useState<ScreenName>('Dashboard')
  const [stateName, setStateName] = useState<StateName>('With data')

  return (
    <>
      <div className="mb-8 grid gap-4 rounded-xl border-2 border-dashed border-accent p-4">
        <p className="font-semibold">Preview with sample data. Nothing here is real.</p>
        <ChoiceButtons
          label="Screen"
          choices={SCREENS}
          chosen={screenName}
          onChoose={setScreenName}
        />
        <ChoiceButtons label="State" choices={STATES} chosen={stateName} onChoose={setStateName} />
      </div>
      <PreviewedScreen
        key={`${screenName} ${stateName}`}
        screenName={screenName}
        stateName={stateName}
      />
    </>
  )
}
