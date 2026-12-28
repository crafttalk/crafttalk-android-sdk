package com.crafttalk.chat.data

import android.content.ContentProvider
import android.content.ContentValues
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import com.crafttalk.chat.data.helper.file.RequestHelper
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.FileNotFoundException

class VirtualDocumentProvider : ContentProvider() {
    override fun onCreate() = true
    override fun getType(uri: Uri) = "application/x-cloud-document"
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun getStreamTypes(uri: Uri, mimeTypeFilter: String) = arrayOf("text/plain", "application/pdf")

    override fun openTypedAssetFile(uri: Uri, mimeTypeFilter: String, opts: Bundle?): AssetFileDescriptor {
        if (mimeTypeFilter != "application/pdf" || uri.lastPathSegment != "available") {
            throw FileNotFoundException("No export for $mimeTypeFilter")
        }
        val (read, write) = ParcelFileDescriptor.createPipe()
        ParcelFileDescriptor.AutoCloseOutputStream(write).use { it.write("exported document".toByteArray()) }
        return AssetFileDescriptor(read, 0, AssetFileDescriptor.UNKNOWN_LENGTH)
    }
}

class VirtualDocumentTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val helper = RequestHelper(context)
    private fun uri(id: String) = Uri.parse("content://${context.packageName}.virtualdocs/$id")

    @Test fun triesSecondExportFormatWhenDirectReadAndFirstExportFail() {
        val body = helper.generateMultipartRequestBody(uri("available"), "document.pdf")
        assertEquals("application/pdf", body.contentType().toString())
        assertEquals("exported document", Buffer().apply { body.writeTo(this) }.readUtf8())
    }

    @Test(expected = FileNotFoundException::class)
    fun unavailableExportsReportReadFailure() {
        helper.generateMultipartRequestBody(uri("offline"), "document.pdf")
    }
}
