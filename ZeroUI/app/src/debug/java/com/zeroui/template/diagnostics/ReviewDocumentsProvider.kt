package com.zeroui.template.diagnostics

import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import com.zeroui.template.ZeroApp
import java.io.File

/** Only installed in the debug variant. System DocumentsUI writes to the task workspace. */
class ReviewDocumentsProvider : DocumentsProvider() {
    private val dir: File get() = File((context!!.applicationContext as ZeroApp).container.wechat.workspace.base,"saf-review-documents").apply { mkdirs() }
    override fun onCreate() = true
    private fun resolve(id:String):File {
        if(id=="fixture") return dir
        require(id.startsWith("fixture/"))
        val name=id.removePrefix("fixture/"); require(name.isNotEmpty() && name !in listOf(".","..") && '/' !in name && '\\' !in name)
        return File(dir,name)
    }
    private fun add(cursor:MatrixCursor,id:String) {
        val f=resolve(id)
        val data=mapOf<String,Any?>(Document.COLUMN_DOCUMENT_ID to id,Document.COLUMN_DISPLAY_NAME to if(id=="fixture") "WeDeep SAF fixture" else f.name,
            Document.COLUMN_MIME_TYPE to if(f.isDirectory) Document.MIME_TYPE_DIR else when(f.extension) { "txt" -> "text/plain"; "json" -> "application/json"; "xml" -> "application/xml"; "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"; else -> "application/octet-stream" },
            Document.COLUMN_FLAGS to if(f.isDirectory) Document.FLAG_DIR_SUPPORTS_CREATE else Document.FLAG_SUPPORTS_WRITE or Document.FLAG_SUPPORTS_DELETE,
            Document.COLUMN_SIZE to f.length(),Document.COLUMN_LAST_MODIFIED to f.lastModified())
        cursor.addRow(cursor.columnNames.map { data[it] }.toTypedArray())
    }
    override fun queryRoots(projection:Array<out String>?):Cursor {
        val c=MatrixCursor(projection ?: arrayOf(Root.COLUMN_ROOT_ID,Root.COLUMN_DOCUMENT_ID,Root.COLUMN_TITLE,Root.COLUMN_FLAGS,Root.COLUMN_MIME_TYPES,Root.COLUMN_AVAILABLE_BYTES,Root.COLUMN_ICON))
        val data=mapOf<String,Any?>(Root.COLUMN_ROOT_ID to "fixture",Root.COLUMN_DOCUMENT_ID to "fixture",Root.COLUMN_TITLE to "WeDeep SAF fixture",Root.COLUMN_FLAGS to (Root.FLAG_SUPPORTS_CREATE or Root.FLAG_LOCAL_ONLY),Root.COLUMN_MIME_TYPES to "*/*",Root.COLUMN_AVAILABLE_BYTES to dir.usableSpace,Root.COLUMN_ICON to android.R.drawable.ic_menu_save)
        c.addRow(c.columnNames.map { data[it] }.toTypedArray()); return c
    }
    private fun cursor(projection:Array<out String>?)=MatrixCursor(projection ?: arrayOf(Document.COLUMN_DOCUMENT_ID,Document.COLUMN_DISPLAY_NAME,Document.COLUMN_MIME_TYPE,Document.COLUMN_FLAGS,Document.COLUMN_SIZE,Document.COLUMN_LAST_MODIFIED))
    override fun queryDocument(documentId:String,projection:Array<out String>?):Cursor = cursor(projection).apply { add(this,documentId) }
    override fun queryChildDocuments(parentDocumentId:String,projection:Array<out String>?,sortOrder:String?):Cursor = cursor(projection).apply { require(parentDocumentId=="fixture"); dir.listFiles().orEmpty().sortedBy { it.name }.forEach { add(this,"fixture/${it.name}") } }
    override fun openDocument(documentId:String,mode:String,signal:CancellationSignal?):ParcelFileDescriptor = ParcelFileDescriptor.open(resolve(documentId),ParcelFileDescriptor.parseMode(mode))
    override fun createDocument(parentDocumentId:String,mimeType:String,displayName:String):String {
        require(parentDocumentId=="fixture")
        val id="fixture/$displayName"; val f=resolve(id); check(f.createNewFile()) { "Document exists" }; return id
    }
    override fun deleteDocument(documentId:String) { require(documentId!="fixture"); check(resolve(documentId).delete()) }
    override fun isChildDocument(parentDocumentId:String,documentId:String)=parentDocumentId=="fixture" && documentId.startsWith("fixture/")
}
