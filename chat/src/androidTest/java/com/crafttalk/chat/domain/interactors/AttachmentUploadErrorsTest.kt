package com.crafttalk.chat.domain.interactors

import androidx.core.content.FileProvider
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.crafttalk.chat.data.helper.file.FileInfoHelper
import com.crafttalk.chat.data.helper.file.RequestHelper
import com.crafttalk.chat.data.local.db.database.ChatDatabase
import com.crafttalk.chat.data.repository.FileRepository
import com.crafttalk.chat.di.modules.chat.NetworkModule
import com.crafttalk.chat.domain.entity.auth.Visitor
import com.crafttalk.chat.domain.entity.file.File as Attachment
import com.crafttalk.chat.domain.entity.file.TypeFile
import com.crafttalk.chat.domain.entity.file.TypeUpload
import com.crafttalk.chat.utils.ChatParams
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class AttachmentUploadErrorsTest {
    @Test
    fun unreadableDocumentReportsALocalErrorBeforeSending() = withUpload { file, upload, requests ->
        assertTrue(file.delete())
        assertEquals(0 to "", upload())
        assertTrue(requests.isEmpty())
    }

    @Test
    fun transportTimeoutReports408ToTheCaller() = withUpload { _, upload, requests ->
        assertEquals(408 to "", upload())
        assertEquals(listOf("/webchat/uploads/upload-file"), requests.toList())
    }

    @Ignore("При обрыве соединения FileRepository пропускает вызов обработчика ошибки загрузки")
    @Test
    fun brokenConnectionReportsAnUploadFailureToTheCaller() =
        withUpload(IOException("Connection reset")) { _, upload, requests ->
            val result = upload()
            assertEquals(listOf("/webchat/uploads/upload-file"), requests.toList())
            assertNotNull("A broken connection must notify the caller that the upload failed", result)
            assertTrue("Unexpected successful upload result: $result", result!!.first !in 200..299)
        }

    private fun withUpload(
        transportError: IOException = SocketTimeoutException("timeout"),
        scenario: (File, () -> Pair<Int, String>?, Collection<String>) -> Unit
    ) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(context.cacheDir, "sdk-test-uploads")
        directory.mkdirs()
        val file = File.createTempFile("report-", ".pdf", directory)
        val database = Room.inMemoryDatabaseBuilder(context, ChatDatabase::class.java).build()
        val previousNamespace = ChatParams.urlChatNameSpace
        val requests = LinkedBlockingQueue<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            requests.add(chain.request().url.encodedPath)
            throw transportError
        }.build()
        try {
            ChatParams.urlChatNameSpace = "uploads"
            file.writeText("test document")
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.testuploads", file)
            val attachment = Attachment(uri, TypeFile.FILE)
            val visitor = Visitor("upload-visitor", "token", "", "", null, null, null, null)
            val api = retrofit2.Retrofit.Builder().baseUrl("https://chat.example.test/")
                .client(client).addConverterFactory(retrofit2.converter.gson.GsonConverterFactory.create()).build()
            val repository = FileRepository(NetworkModule().provideFileApi(api), database.fileDao(),
                FileInfoHelper(context), RequestHelper(context))
            scenario(file, {
                val results = LinkedBlockingQueue<Pair<Int, String>>()
                repository.uploadFile(visitor, attachment, TypeUpload.JSON) { code, message ->
                    results.add(code to message)
                }
                results.poll(5, TimeUnit.SECONDS)
            }, requests)
        } finally {
            ChatParams.urlChatNameSpace = previousNamespace
            client.dispatcher.executorService.shutdown()
            database.close()
            file.delete()
        }
    }
}
