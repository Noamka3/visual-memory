import { Dialog } from '@base-ui/react/dialog'
import { X } from 'lucide-react'
import type { ReactNode } from 'react'

type ModalProps = {
  title: string
  isOpen: boolean
  onOpenChange: (isOpen: boolean) => void
  children: ReactNode
}

/** A window above the page. Its content exists only while it is open, so it always starts afresh. */
export function Modal({ title, isOpen, onOpenChange, children }: ModalProps) {
  return (
    <Dialog.Root open={isOpen} onOpenChange={onOpenChange}>
      <Dialog.Portal>
        <Dialog.Backdrop className="fixed inset-0 z-20 bg-black/60" />
        <Dialog.Popup className="fixed inset-0 z-20 m-auto h-fit max-h-dvh w-[min(28rem,calc(100%-2rem))] overflow-y-auto rounded-xl border border-control bg-sidebar p-6 text-foreground outline-none">
          <Dialog.Title dir="auto" className="mb-6 pe-10 text-xl font-semibold wrap-anywhere">
            {title}
          </Dialog.Title>
          {children}
          {/* Last, so that the focus starts in the content and not on this button. */}
          <Dialog.Close
            aria-label="Close"
            className="absolute end-6 top-6 cursor-pointer rounded-md p-1 hover:bg-border"
          >
            <X className="size-5" aria-hidden="true" />
          </Dialog.Close>
        </Dialog.Popup>
      </Dialog.Portal>
    </Dialog.Root>
  )
}
