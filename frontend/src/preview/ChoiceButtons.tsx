type ChoiceButtonsProps<Choice extends string> = {
  label: string
  choices: readonly Choice[]
  chosen: Choice
  onChoose: (choice: Choice) => void
}

/** A row of buttons of which one is chosen. */
export function ChoiceButtons<Choice extends string>({
  label,
  choices,
  chosen,
  onChoose,
}: ChoiceButtonsProps<Choice>) {
  return (
    <div role="group" aria-label={label} className="flex flex-wrap items-center gap-2">
      <span className="w-16 text-muted">{label}</span>
      {choices.map((choice) => (
        <button
          key={choice}
          type="button"
          aria-pressed={choice === chosen}
          onClick={() => onChoose(choice)}
          className="cursor-pointer rounded-lg border border-control px-3 py-1.5 aria-pressed:bg-primary aria-pressed:text-on-primary"
        >
          {choice}
        </button>
      ))}
    </div>
  )
}
