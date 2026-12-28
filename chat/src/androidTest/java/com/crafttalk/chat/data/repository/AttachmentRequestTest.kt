package com.crafttalk.chat.data.repository

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import androidx.core.content.FileProvider
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.crafttalk.chat.data.api.rest.FileApi
import com.crafttalk.chat.data.helper.file.FileInfoHelper
import com.crafttalk.chat.data.helper.file.RequestHelper
import com.crafttalk.chat.data.local.db.database.ChatDatabase
import com.crafttalk.chat.domain.entity.auth.Visitor
import com.crafttalk.chat.domain.entity.file.File as Attachment
import com.crafttalk.chat.domain.entity.file.TypeFile
import com.crafttalk.chat.domain.entity.file.TypeUpload
import com.crafttalk.chat.domain.interactors.FileInteractor
import com.crafttalk.chat.domain.interactors.VisitorInteractor
import com.crafttalk.chat.domain.repository.IMessageRepository
import com.crafttalk.chat.domain.repository.IVisitorRepository
import com.crafttalk.chat.utils.AuthType
import com.crafttalk.chat.utils.ChatParams
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class AttachmentRequestTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val db = Room.inMemoryDatabaseBuilder(context, ChatDatabase::class.java).build()
    private val previousNamespace = ChatParams.urlChatNameSpace
    private val visitor = Visitor("reader", "token", "", "", null, null, null, null)
    private val helper = RequestHelper(context)
    private val directory = File(context.cacheDir, "sdk-test-uploads").apply { mkdirs() }
    private val file = File.createTempFile("upload-", ".PDF", directory)
    private val uri = FileProvider.getUriForFile(context, "${context.packageName}.testuploads", file)
    private val requests = LinkedBlockingQueue<Request>()
    private var code = 200
    private var body = """"accepted""""
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        requests.add(request)
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code)
            .message(if (code == 200) "OK" else "Private server details")
            .body(body.toResponseBody()).build()
    }.build()
    private val api = Retrofit.Builder().baseUrl("https://chat.example.test/").client(client)
        .addConverterFactory(GsonConverterFactory.create()).build().create(FileApi::class.java)
    private val files = FileRepository(api, db.fileDao(), FileInfoHelper(context), helper)

    @Before fun prepare() {
        ChatParams.urlChatNameSpace = "help"
        file.writeBytes(byteArrayOf(0, 1, 2, -1, 127))
    }

    @After fun close() {
        ChatParams.urlChatNameSpace = previousNamespace
        file.delete()
        db.close()
        client.dispatcher.executorService.shutdown()
    }

    private fun upload(type: TypeUpload, kind: TypeFile = TypeFile.FILE): Pair<Int, String> {
        val responses = LinkedBlockingQueue<Pair<Int, String>>()
        files.uploadFile(visitor, Attachment(uri, kind), type) { status, message -> responses.add(status to message) }
        return requireNotNull(responses.poll(5, TimeUnit.SECONDS)) { "No upload result" }
    }

    @Test fun jsonUploadPreservesDocumentBytesNameAndVisitor() {
        assertEquals(200 to "OK", upload(TypeUpload.JSON))
        val request = requests.single()
        assertEquals("/webchat/help/upload-file", request.url.encodedPath)
        val data = JSONObject(Buffer().apply { request.body!!.writeTo(this) }.readUtf8())
        assertEquals(visitor.uuid, data.getString("uuid"))
        assertEquals(file.name, data.getString("fileName"))
        assertArrayEquals(file.readBytes(), Base64.decode(data.getString("fileB64"), Base64.DEFAULT))
        assertEquals(listOf(file.name), db.fileDao().getFilesNames())
    }

    @Test fun cameraUploadUsesTheSignedInVisitorAndSkipsMissingSessions() {
        val mode = ChatParams.authMode
        val bitmap = Bitmap.createBitmap(12, 8, Bitmap.Config.ARGB_8888)
        var signedIn: Visitor? = null
        val visitors = object : IVisitorRepository by unused<IVisitorRepository>() {
            override fun getVisitorFromDataStore() = signedIn
        }
        val interactor = FileInteractor(files, unused<IMessageRepository>(), VisitorInteractor(visitors))
        val results = LinkedBlockingQueue<Int>()
        try {
            ChatParams.authMode = AuthType.AUTH_WITH_FORM
            interactor.uploadImage(bitmap) { code, _ -> results.add(code) }
            assertTrue(requests.isEmpty())
            signedIn = visitor
            interactor.uploadImage(bitmap) { code, _ -> results.add(code) }
            assertEquals(200, results.poll(5, TimeUnit.SECONDS))
            val data = JSONObject(Buffer().apply { requests.single().body!!.writeTo(this) }.readUtf8())
            assertEquals(visitor.uuid, data.getString("uuid"))
            val bytes = Base64.decode(data.getString("fileB64"), Base64.DEFAULT)
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            assertEquals(12 to 8, decoded.width to decoded.height)
            decoded.recycle()
        } finally {
            bitmap.recycle()
            ChatParams.authMode = mode
        }
    }

    private inline fun <reified T : Any> unused(): T = Proxy.newProxyInstance(
        T::class.java.classLoader, arrayOf(T::class.java)
    ) { _, method, _ -> throw AssertionError("Unexpected call to ${method.name}") } as T

    @Test fun multipartPhotoIncludesVisitorAndDecodableImage() {
        val bitmap = Bitmap.createBitmap(13, 7, Bitmap.Config.ARGB_8888)
        val results = LinkedBlockingQueue<Int>()
        try {
            files.uploadMediaFile(visitor, bitmap, TypeUpload.MULTIPART) { status, _ -> results.add(status) }
            assertEquals(200, results.poll(5, TimeUnit.SECONDS))
            val parts = (requests.single().body as MultipartBody).parts
            val photo = parts.single { it.headers?.get("Content-Disposition")?.contains("filename=") == true }
            val bytes = Buffer().apply { photo.body.writeTo(this) }.readByteArray()
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            assertEquals(13 to 7, decoded.width to decoded.height)
            decoded.recycle()
            assertTrue(parts.any { part -> Buffer().apply { part.body.writeTo(this) }.readUtf8() == visitor.uuid })
        } finally {
            bitmap.recycle()
        }
    }

    @Test fun multipartUsesOriginalFileBytesAndCaseInsensitiveMimeType() {
        assertEquals(200 to "OK", upload(TypeUpload.MULTIPART))
        val parts = (requests.single().body as MultipartBody).parts
        val part = parts.single { it.headers?.get("Content-Disposition")?.contains("filename=") == true }
        assertTrue(part.headers!!["Content-Disposition"]!!.contains(file.name))
        assertEquals("application/pdf", part.body.contentType().toString())
        assertArrayEquals(file.readBytes(), Buffer().apply { part.body.writeTo(this) }.readByteArray())
    }

    @Test fun invalidImageFailsBeforeItIsStoredOrSent() {
        assertEquals(0 to "", upload(TypeUpload.JSON, TypeFile.IMAGE))
        assertTrue(requests.isEmpty())
        assertTrue(db.fileDao().getFilesNames().isEmpty())
    }

    @Test fun cameraAndGalleryEncodingKeepOriginalDimensions() {
        val source = Bitmap.createBitmap(12, 7, Bitmap.Config.ARGB_8888)
        val photo = File.createTempFile("camera-", ".jpg", context.cacheDir)
        try {
            file.outputStream().use { source.compress(Bitmap.CompressFormat.PNG, 100, it) }
            val encoded = helper.generateJsonRequestBody(uri, TypeFile.IMAGE)
            val gallery = Base64.decode(encoded, Base64.DEFAULT)
            val camera = Buffer().apply { helper.generateMultipartRequestBody(source, photo.name).writeTo(this) }
            for (bytes in listOf(gallery, camera.readByteArray())) {
                val bitmap = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
                assertEquals(12, bitmap.width)
                assertEquals(7, bitmap.height)
                bitmap.recycle()
            }
        } finally {
            source.recycle()
            photo.delete()
        }
    }

    @Test fun unknownExtensionFallsBackToBinaryAndOfficeFormatsStayDistinct() {
        val expected = mapOf("a.JPEG" to "image/jpeg", "a.png" to "image/png",
            "x.doc" to "application/msword",
            "x.docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "no-extension" to "application/octet-stream")
        expected.forEach { (name, type) -> assertEquals(type, helper.getMimeType(name).toString()) }
    }
}
