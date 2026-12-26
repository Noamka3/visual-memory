type EmptyMessageProps = {
  title: string
  text: string
}

/** Says why there are no videos to show. */
export function EmptyMessage({ title, text }: EmptyMessageProps) {
  return (
    <>
      <h2 className="text-xl font-semibold">{title}</h2>
      <p className="mt-2 text-muted">{text}</p>
    </>
  )
}
