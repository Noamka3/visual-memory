/** The "VM" mark. Decorative: the name of the application is written next to it. */
export function Logo() {
  return (
    <svg viewBox="0 0 48 28" className="h-6 w-10 shrink-0 text-accent" aria-hidden="true">
      <path
        d="M3 3 L13 25 L24 3 V25 M24 3 L34 17 L44 3 V25"
        fill="none"
        stroke="currentColor"
        strokeWidth="5"
        strokeLinejoin="round"
        strokeLinecap="round"
      />
    </svg>
  )
}
