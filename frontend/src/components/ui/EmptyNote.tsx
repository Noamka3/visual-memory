type EmptyNoteProps = {
  title: string
  text: string
}

/** Says that a part of a page has no data yet, and what will appear in it. */
export function EmptyNote({ title, text }: EmptyNoteProps) {
  return (
    <>
      <p className="font-medium">{title}</p>
      <p className="mt-1 text-sm text-muted">{text}</p>
    </>
  )
}
