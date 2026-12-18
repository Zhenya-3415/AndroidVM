package ru.zhenya3415.androidvm

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

// Отдаёт архив логов приложениям из меню «Отправить» (аналог FileProvider, но без зависимостей)
class LogProvider : ContentProvider() {

    override fun onCreate() = true

    override fun getType(uri: Uri) = "application/gzip"

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
        ParcelFileDescriptor.open(fileFor(uri), ParcelFileDescriptor.MODE_READ_ONLY)

    // Получатели спрашивают имя и размер файла
    override fun query(
        uri: Uri,
        projection: Array<String>?,
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String?,
    ): Cursor {
        val file = fileFor(uri)
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns).apply {
            addRow(columns.map {
                when (it) {
                    OpenableColumns.DISPLAY_NAME -> file.name
                    OpenableColumns.SIZE -> file.length()
                    else -> null
                }
            })
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?): Int =
        throw UnsupportedOperationException()

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int =
        throw UnsupportedOperationException()

    // Только файлы из каталога логов: выйти за его пределы через ../ нельзя
    private fun fileFor(uri: Uri): File {
        val dir = dir(context!!).canonicalFile
        val file = File(dir, uri.lastPathSegment ?: throw FileNotFoundException()).canonicalFile
        if (file.parentFile != dir) throw SecurityException("Outside the logs directory")
        return file
    }

    companion object {
        fun dir(context: Context) = File(context.cacheDir, "shared")

        fun uriFor(context: Context, file: File): Uri =
            Uri.Builder()
                .scheme("content")
                .authority("${context.packageName}.logs")
                .appendPath(file.name)
                .build()
    }
}
