package com.hentaipark.hentai_park

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.CancellationSignal
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.util.Xml
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal data class FolderBook(
    val tree: Uri,
    val id: String,
    val name: String,
    val modified: Long,
    val count: Int,
    val metadata: String?,
    val missing: Boolean = false,
)

internal data class FolderInfo(
    val title: String,
    val author: String = "",
    val tags: String = "",
    val expected: Int? = null,
    val web: Uri? = null,
)

private const val metadataLimit = 1024 * 1024

// Keep the original link in memory only. Documents and links never enter the portable library.
internal fun readFolderInfo(resolver: ContentResolver, book: FolderBook): FolderInfo {
    val fallback = FolderInfo(book.name)
    val document = book.metadata ?: return fallback
    if (book.missing) return fallback
    return try {
        val uri = DocumentsContract.buildDocumentUriUsingTree(book.tree, document)
        val input = resolver.openInputStream(uri) ?: return fallback
        input.use {
            val bytes = ByteArray(metadataLimit + 1)
            var size = 0
            while (size < bytes.size) {
                val read = input.read(bytes, size, bytes.size - size)
                if (read <= 0) break
                size += read
            }
            if (size > metadataLimit) return fallback
            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
            parser.setInput(bytes.inputStream(0, size), null)
            val fields = mutableMapOf<String, String>()
            val allowed = setOf("Series", "AlternateSeries", "Title", "Writer", "Penciller", "Genre", "Web", "PageCount")
            while (parser.nextToken() != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType == XmlPullParser.DOCDECL) return fallback
                if (parser.eventType != XmlPullParser.START_TAG) continue
                if (parser.depth == 1 && parser.name != "ComicInfo") return fallback
                if (parser.depth == 2 && parser.name in allowed) {
                    val name = parser.name
                    val text = parser.nextText().trim()
                    if (text.isNotBlank()) fields[name] = text.take(4096)
                }
            }
            val web = fields["Web"]?.let(Uri::parse)?.takeIf {
                it.scheme == "https" && !it.host.isNullOrBlank() && it.userInfo == null
            }
            FolderInfo(
                listOfNotNull(fields["Series"] ?: fields["Title"], fields["AlternateSeries"])
                    .distinct().joinToString(" · ").ifEmpty { book.name },
                listOfNotNull(fields["Writer"], fields["Penciller"]).distinct().joinToString(" · "),
                fields["Genre"].orEmpty(),
                fields["PageCount"]?.toIntOrNull()?.takeIf { it > 0 },
                web,
            )
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        fallback
    }
}

private data class Entry(val id: String, val name: String, val modified: Long)
private val imageExtensions = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "avif", "heic", "heif")
private val digits = Regex("[0-9]+")
private val pageOrder = compareBy<Entry> {
    digits.find(it.name)?.value?.toLongOrNull() ?: Long.MAX_VALUE
}.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }.thenBy { it.id }

private suspend fun ContentResolver.children(tree: Uri, directory: String, folders: Boolean): List<Entry> =
    suspendCancellableCoroutine { continuation ->
        val signal = CancellationSignal()
        continuation.invokeOnCancellation { signal.cancel() }
        try {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, directory)
            val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
                Document.COLUMN_MIME_TYPE, Document.COLUMN_LAST_MODIFIED)
            val entries = mutableListOf<Entry>()
            val cursor = query(children, columns, null, null, null, signal) ?: throw IOException()
            cursor.use {
                if (cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING) ||
                    cursor.extras.containsKey(DocumentsContract.EXTRA_ERROR)) throw IOException()
                while (cursor.moveToNext()) {
                    signal.throwIfCanceled()
                    if ((cursor.getString(2) == Document.MIME_TYPE_DIR) != folders) continue
                    val name = cursor.getString(1) ?: continue
                    if (folders || name.equals("ComicInfo.xml", true) ||
                        name.substringAfterLast('.', "").lowercase() in imageExtensions) {
                        entries.add(Entry(cursor.getString(0), name, cursor.getLong(3)))
                    }
                }
            }
            continuation.resume(entries)
        } catch (error: Exception) {
            continuation.resumeWithException(error)
        }
    }

/** Private index only. A refresh never replaces an existing row or its reading position. */
internal class FolderBooks private constructor(context: Context) : SQLiteOpenHelper(
    context, File(context.noBackupFilesDir, "folder-books.db").path, null, 1,
) {
    private val resolver = context.contentResolver
    companion object {
        @Volatile private var instance: FolderBooks? = null
        fun get(context: Context): FolderBooks = instance ?: synchronized(this) {
            instance ?: FolderBooks(context.applicationContext).also { instance = it }
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE roots (tree TEXT PRIMARY KEY, used INTEGER NOT NULL)")
        db.execSQL("""CREATE TABLE books (
            tree TEXT NOT NULL, document TEXT NOT NULL, name TEXT NOT NULL, modified INTEGER NOT NULL,
            pages INTEGER NOT NULL, metadata TEXT, missing INTEGER NOT NULL DEFAULT 0,
            position INTEGER NOT NULL DEFAULT 0, mode INTEGER,
            PRIMARY KEY (tree, document))""")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun trees(): List<Uri> =
        readableDatabase.rawQuery("SELECT tree FROM roots ORDER BY used DESC", null).use {
            buildList { while (it.moveToNext()) add(Uri.parse(it.getString(0))) }
        }

    fun add(tree: Uri) {
        require(DocumentsContract.isTreeUri(tree) && tree.scheme == ContentResolver.SCHEME_CONTENT)
        resolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        writableDatabase.execSQL("INSERT OR REPLACE INTO roots VALUES (?,?)",
            arrayOf<Any>(tree.toString(), System.currentTimeMillis()))
    }

    fun remove(tree: Uri) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val args = arrayOf(tree.toString())
            db.delete("books", "tree=?", args)
            db.delete("roots", "tree=?", args)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        try {
            resolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
            // The user may already have revoked the grant.
        }
    }

    fun books(tree: Uri, limit: Int = Int.MAX_VALUE): List<FolderBook> =
        readableDatabase.rawQuery("""SELECT document,name,modified,pages,metadata,missing
            FROM books WHERE tree=? ORDER BY missing,name COLLATE NOCASE,document LIMIT ?""",
            arrayOf(tree.toString(), limit.toString())).use { rows ->
            buildList {
                while (rows.moveToNext()) add(FolderBook(tree, rows.getString(0), rows.getString(1),
                    rows.getLong(2), rows.getInt(3), rows.getString(4), rows.getInt(5) != 0))
            }
        }

    suspend fun scan(tree: Uri, progress: suspend (Int, Int) -> Unit) {
        val folders = resolver.children(tree, DocumentsContract.getTreeDocumentId(tree), true)
        val previous = books(tree).associateBy { it.id }.toMutableMap()
        val changed = mutableListOf<FolderBook>()
        progress(0, folders.size)
        for ((index, folder) in folders.withIndex()) {
            currentCoroutineContext().ensureActive()
            val entries = resolver.children(tree, folder.id, false)
            val info = entries.firstOrNull { it.name.equals("ComicInfo.xml", true) }
            val count = entries.size - if (info == null) 0 else 1
            val old = previous.remove(folder.id)
            if (count > 0 || old != null) {
                val modified = maxOf(folder.modified, entries.maxOfOrNull { it.modified } ?: 0L)
                val book = FolderBook(tree, folder.id, folder.name, modified, count, info?.id, count == 0)
                if (book != old) changed.add(book)
            }
            if ((index + 1) % 32 == 0) progress(index + 1, folders.size)
        }
        changed.addAll(previous.values.filterNot { it.missing }.map { it.copy(missing = true) })
        val job = currentCoroutineContext()
        job.ensureActive()
        if (changed.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (book in changed) {
                job.ensureActive()
                val values = arrayOf<Any?>(book.name, book.modified, book.count, book.metadata,
                    if (book.missing) 1 else 0, tree.toString(), book.id)
                db.execSQL("""INSERT OR IGNORE INTO books (name,modified,pages,metadata,missing,tree,document)
                    VALUES (?,?,?,?,?,?,?)""", values)
                db.execSQL("""UPDATE books SET name=?,modified=?,pages=?,metadata=?,missing=?
                    WHERE tree=? AND document=?""", values)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    suspend fun open(book: FolderBook): FolderChapter {
        val pages = resolver.children(book.tree, book.id, false)
            .filterNot { it.name.equals("ComicInfo.xml", true) }.sortedWith(pageOrder)
            .map { DocumentsContract.buildDocumentUriUsingTree(book.tree, it.id) }
        if (pages.isEmpty()) throw IOException()
        return readableDatabase.rawQuery("SELECT position,mode FROM books WHERE tree=? AND document=?",
            arrayOf(book.tree.toString(), book.id)).use {
            if (!it.moveToFirst()) throw IOException()
            FolderChapter(writableDatabase, resolver, book, pages, it.getInt(0), if (it.isNull(1)) null else it.getInt(1))
        }
    }
}

internal class FolderChapter(
    private val db: SQLiteDatabase,
    private val resolver: ContentResolver,
    val book: FolderBook,
    private val pages: List<Uri>,
    val position: Int,
    val mode: Int?,
) {
    val size get() = pages.size

    fun savePosition(page: Int) {
        db.execSQL("UPDATE books SET position=? WHERE tree=? AND document=?",
            arrayOf<Any>(page, book.tree.toString(), book.id))
    }

    fun saveMode(mode: Int?) {
        db.execSQL("UPDATE books SET mode=? WHERE tree=? AND document=?",
            arrayOf<Any?>(mode, book.tree.toString(), book.id))
    }

    fun decode(index: Int): Bitmap {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val uri = pages[index]
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        if (options.outWidth <= 0 || options.outHeight <= 0) throw IOException()
        options.inJustDecodeBounds = false
        options.inSampleSize = 1
        while (options.outWidth.toLong() * options.outHeight / options.inSampleSize / options.inSampleSize > 8_000_000L)
            options.inSampleSize *= 2
        return resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
            ?: throw IOException()
    }
}
