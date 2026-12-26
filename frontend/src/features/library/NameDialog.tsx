import { useState, type FormEvent } from 'react'
import { libraryErrorMessage } from '../../components/folder/libraryErrorMessage'
import { useLibraryChange } from '../../components/folder/useLibraryChange'
import { Button } from '../../components/ui/Button'
import { Modal } from '../../components/ui/Modal'

type NameDialogProps = {
  title: string
  submitText: string
  currentName: string
  isOpen: boolean
  onOpenChange: (isOpen: boolean) => void
  /** Saves the name on the server. */
  onSave: (name: string) => Promise<void>
}

/** Asks for a name: of a new folder, or a new name for a folder or a video. */
export function NameDialog({
  title,
  submitText,
  currentName,
  isOpen,
  onOpenChange,
  onSave,
}: NameDialogProps) {
  return (
    <Modal title={title} isOpen={isOpen} onOpenChange={onOpenChange}>
      <NameForm
        submitText={submitText}
        currentName={currentName}
        onSave={onSave}
        onDone={() => onOpenChange(false)}
      />
    </Modal>
  )
}

type NameFormProps = {
  submitText: string
  currentName: string
  onSave: (name: string) => Promise<void>
  onDone: () => void
}

/** After a failure the form stays open, with the text that the user wrote. */
function NameForm({ submitText, currentName, onSave, onDone }: NameFormProps) {
  const [name, setName] = useState(currentName)
  const { mutate, error, isPending } = useLibraryChange(onSave)

  function submit(event: FormEvent) {
    event.preventDefault()
    mutate(name, { onSuccess: onDone })
  }

  return (
    <form onSubmit={submit} className="grid gap-5">
      <label className="grid gap-2 font-medium">
        Name
        <input
          dir="auto"
          value={name}
          onChange={(event) => setName(event.target.value)}
          className="rounded-lg border border-control bg-background px-3 py-2.5 font-normal"
        />
      </label>
      {error && (
        <p role="alert" className="font-medium">
          {libraryErrorMessage(error)}
        </p>
      )}
      <Button type="submit" disabled={isPending} className="justify-self-end">
        {submitText}
      </Button>
    </form>
  )
}
