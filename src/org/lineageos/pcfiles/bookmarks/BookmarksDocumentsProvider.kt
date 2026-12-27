package org.lineageos.pcfiles.bookmarks

import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import com.android.internal.content.FileSystemProvider
import java.io.File
import java.io.FileNotFoundException
import org.lineageos.pcfiles.R
import org.lineageos.pcfiles.core.Bookmark
import org.lineageos.pcfiles.services

/**
 * The folders bookmarked in Files as roots of the system's file pickers, so an app's open or save dialog reaches
 * them (#486). Listed only while "Bookmarks in file dialogs" is on in the main menu. A document id is the file's
 * absolute path, and only paths inside a listed bookmark are served. Not open to apps: the system's picker
 * (MANAGE_DOCUMENTS) is the client, and the app that picked a file reads it through the grant.
 */
class BookmarksDocumentsProvider : FileSystemProvider() {

    override fun onCreate(): Boolean {
        onCreate(DOCUMENT_COLUMNS)
        return true
    }

    override fun queryRoots(projection: Array<String>?): Cursor {
        val cursor = MatrixCursor(projection ?: ROOT_COLUMNS)
        findListedBookmarks().forEach { mark ->
            cursor.newRow()
                .add(Root.COLUMN_ROOT_ID, mark.path)
                .add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE or Root.FLAG_SUPPORTS_IS_CHILD)
                .add(Root.COLUMN_ICON, R.drawable.ic_launcher_foreground)
                .add(Root.COLUMN_TITLE, mark.label)
                .add(Root.COLUMN_DOCUMENT_ID, mark.path)
                .add(Root.COLUMN_MIME_TYPES, "*/*")
        }
        return cursor
    }

    /** The real file for both calls: the writes go through the storage mount, which updates the media index. */
    override fun getFileForDocId(docId: String, visible: Boolean): File? {
        if (visible) return null
        val file = File(docId)
        if (!isInsideListedBookmark(file)) throw FileNotFoundException(docId)
        return file
    }

    override fun getDocIdForFile(file: File): String = file.absolutePath

    override fun buildNotificationUri(docId: String): Uri = DocumentsContract.buildChildDocumentsUri(AUTHORITY, docId)

    private fun findListedBookmarks(): List<Bookmark> {
        val settings = context?.services?.settings ?: return emptyList()
        if (!settings.bookmarksInPickers.value) return emptyList()
        return settings.bookmarks.value.items.filter { File(it.path).isDirectory }
    }

    private fun isInsideListedBookmark(file: File): Boolean {
        val path = file.canonicalPath
        return findListedBookmarks().any { mark ->
            val folder = File(mark.path).canonicalPath
            path == folder || path.startsWith("$folder/")
        }
    }

    companion object {
        const val AUTHORITY = "org.lineageos.pcfiles.bookmarks"

        private val ROOT_COLUMNS = arrayOf(
            Root.COLUMN_ROOT_ID, Root.COLUMN_FLAGS, Root.COLUMN_ICON, Root.COLUMN_TITLE,
            Root.COLUMN_DOCUMENT_ID, Root.COLUMN_MIME_TYPES,
        )
        private val DOCUMENT_COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_MIME_TYPE, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS, Document.COLUMN_SIZE,
        )
    }
}
