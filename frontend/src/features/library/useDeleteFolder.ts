import { useState } from 'react'
import { useNavigate } from 'react-router'
import { ApiError } from '../../api/ApiError'
import { deleteEmptyFolder, deleteFolderWithContents, type Folder } from '../../api/folders'
import { libraryErrorMessage } from '../../components/folder/libraryErrorMessage'
import { libraryAddress, useOpenFolderId } from '../../components/folder/libraryAddress'
import { useLibraryChange } from '../../components/folder/useLibraryChange'
import { useNotice } from '../../components/ui/useNotice'

export type FolderContents = {
  videoCount: number
  folderCount: number
}

/**
 * Deletes a folder. An empty one is deleted at once. If the server says that it has contents, these
 * wait in contentsToConfirm until the user decides.
 */
export function useDeleteFolder(folder: Folder) {
  const [contentsToConfirm, setContentsToConfirm] = useState<FolderContents | null>(null)
  const openFolderId = useOpenFolderId()
  const navigate = useNavigate()
  const showNotice = useNotice()
  const { mutate: deleteIfEmpty } = useLibraryChange(deleteEmptyFolder)
  const { mutate: deleteAll } = useLibraryChange(deleteFolderWithContents)

  function finish() {
    setContentsToConfirm(null)
    showNotice(`${folder.name} was deleted`)
    if (openFolderId === folder.folderId) {
      navigate(libraryAddress({ folderId: folder.parentId }))
    }
  }

  function explainFailure(error: Error) {
    setContentsToConfirm(null)
    showNotice('The folder was not deleted', libraryErrorMessage(error))
  }

  function start() {
    deleteIfEmpty(folder.folderId, {
      onSuccess: finish,
      onError: (error) => {
        const contents = readContents(error)
        if (contents === null) {
          explainFailure(error)
        } else {
          setContentsToConfirm(contents)
        }
      },
    })
  }

  return {
    contentsToConfirm,
    start,
    confirm: () => deleteAll(folder.folderId, { onSuccess: finish, onError: explainFailure }),
    cancel: () => setContentsToConfirm(null),
  }
}

/** The counts that come with FOLDER_NOT_EMPTY. Null for any other error. */
function readContents(error: Error): FolderContents | null {
  if (!(error instanceof ApiError) || error.code !== 'FOLDER_NOT_EMPTY') {
    return null
  }
  return {
    videoCount: Number(error.problem.videoCount),
    folderCount: Number(error.problem.folderCount),
  }
}
