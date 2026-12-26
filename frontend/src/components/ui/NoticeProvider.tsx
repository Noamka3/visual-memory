import { Toast } from '@base-ui/react/toast'
import { X } from 'lucide-react'
import type { ReactNode } from 'react'

/** Shows short messages at the bottom of every page. useNotice adds one. */
export function NoticeProvider({ children }: { children: ReactNode }) {
  return (
    <Toast.Provider>
      {children}
      <Toast.Portal>
        <Toast.Viewport className="fixed inset-x-0 bottom-4 z-30 mx-auto grid w-[min(24rem,calc(100%-2rem))] gap-3">
          <Notices />
        </Toast.Viewport>
      </Toast.Portal>
    </Toast.Provider>
  )
}

function Notices() {
  const { toasts } = Toast.useToastManager()

  return toasts.map((toast) => (
    <Toast.Root
      key={toast.id}
      toast={toast}
      className="rounded-xl border border-control bg-sidebar p-4 text-foreground"
    >
      <Toast.Content className="flex items-start justify-between gap-3">
        <div dir="auto" className="min-w-0 wrap-anywhere">
          <Toast.Title className="font-semibold" />
          <Toast.Description className="mt-1 text-sm text-muted" />
        </div>
        <Toast.Close
          aria-label="Close message"
          className="cursor-pointer rounded-md p-1 hover:bg-border"
        >
          <X className="size-5" aria-hidden="true" />
        </Toast.Close>
      </Toast.Content>
    </Toast.Root>
  ))
}
