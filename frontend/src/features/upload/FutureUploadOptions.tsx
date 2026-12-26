/** The option of the design that waits for the backend: titles written by AI. */
export function FutureUploadOptions() {
  return (
    <fieldset disabled title="Coming soon" className="opacity-60">
      <label className="flex items-center gap-3">
        <input type="checkbox" className="size-4 cursor-not-allowed" />
        Auto-title using AI (coming soon)
      </label>
    </fieldset>
  )
}
