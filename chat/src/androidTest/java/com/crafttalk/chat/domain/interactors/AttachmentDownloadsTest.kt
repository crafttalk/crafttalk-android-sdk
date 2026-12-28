package com.crafttalk.chat.domain.interactors

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.crafttalk.chat.data.api.socket.SocketApi
import com.crafttalk.chat.data.helper.file.FileInfoHelper
import com.crafttalk.chat.data.helper.file.RequestHelper
import com.crafttalk.chat.data.local.db.dao.MessagesDao
import com.crafttalk.chat.data.local.db.database.ChatDatabase
import com.crafttalk.chat.data.local.db.entity.MessageEntity
import com.crafttalk.chat.data.repository.FileRepository
import com.crafttalk.chat.data.repository.MessageRepository
import com.crafttalk.chat.domain.entity.file.TypeDownloadProgress
import com.crafttalk.chat.domain.entity.file.TypeDownloadProgress.DOWNLOADED
import com.crafttalk.chat.domain.entity.file.TypeDownloadProgress.DOWNLOADING
import com.crafttalk.chat.domain.entity.file.TypeDownloadProgress.NOT_DOWNLOADED
import com.crafttalk.chat.domain.entity.file.TypeFile
import com.crafttalk.chat.domain.entity.message.MessageType
import com.crafttalk.chat.utils.ChatParams
import com.google.gson.Gson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.Closeable
import java.io.File
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class AttachmentDownloadsTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @get:Rule
    val temporaryFolder = TemporaryFolder(context.cacheDir)

    @Test
    fun opensBothSupportedLocalFilenamesWithoutSendingARequest() = withAttachments {
        val standard = addAttachment("invoice-42", "invoice.final.pdf", DOWNLOADED)
        val alternative = addAttachment("estimate-73", "estimate.v2.docx", DOWNLOADED)
        val standardFile = File(directory, "invoice-42_invoice.final.pdf")
        val alternativeFile = File(directory, "estimate-73.docx")
        val standardBytes = byteArrayOf(1, 0, 3)
        val alternativeBytes = byteArrayOf(4, 5, 0, 7)
        standardFile.writeBytes(standardBytes)
        alternativeFile.writeBytes(alternativeBytes)

        val opened = mutableListOf<File>()
        download(standard, openDocument = { opened.add(it) })
        download(alternative, openDocument = { opened.add(it) })

        assertEquals(listOf(standardFile, alternativeFile), opened)
        assertArrayEquals(standardBytes, opened[0].readBytes())
        assertArrayEquals(alternativeBytes, opened[1].readBytes())
        assertTrue("Cached files must not send an HTTP request", server.requests.isEmpty())
        assertEquals(DOWNLOADED, progress(standard))
        assertEquals(DOWNLOADED, progress(alternative))
    }

    @Test
    fun failedDownloadResetsOnlyTheRequestedMessageAndSignalsFailureWithoutOpening() = withAttachments {
        val attachment = addAttachment("report-54", "report.pdf")
        val other = addAttachment("other-83", "notes.docx", DOWNLOADED)
        server.enqueue(HttpReply("500 Internal Server Error"))
        var failures = 0

        assertTrue(directory.listFiles().orEmpty().isEmpty())
        assertEquals(NOT_DOWNLOADED, progress(attachment))
        download(
            attachment,
            openDocument = { throw AssertionError("Unexpected open after a download failure: ${it.name}") },
            downloadFailed = {
                failures++
                assertEquals(NOT_DOWNLOADED, progress(attachment))
                assertEquals(DOWNLOADED, progress(other))
            }
        )

        assertEquals(
            listOf(
                HttpRequest(
                    "GET /report-54 HTTP/1.1",
                    mapOf(attachment.id to DOWNLOADING, other.id to DOWNLOADED)
                )
            ),
            server.requests
        )
        assertEquals(1, failures)
        assertEquals(NOT_DOWNLOADED, progress(attachment))
        assertEquals(DOWNLOADED, progress(other))
        assertTrue("A failed download must leave no cached file", directory.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun retriesTheSameAttachmentAfterAnInterruptedBodyAndOpensTheDownloadedBytes() {
        assertRetryOpensFile("contract.pdf", "contract-65_contract.pdf")
        // A filename longer than Android's filename limit forces the fallback on a fresh download.
        assertRetryOpensFile("x".repeat(256) + ".pdf", "contract-65.pdf")
    }

    private fun assertRetryOpensFile(documentName: String, expectedName: String) = withAttachments {
        val attachment = addAttachment("contract-65", documentName)
        val expectedFile = File(directory, expectedName)
        val partialBytes = byteArrayOf(11, 12, 13)
        val expectedBytes = byteArrayOf(21, 0, 22, -1, 23)
        // The first connection closes after sending a prefix of its declared body.
        server.enqueue(HttpReply("200 OK", partialBytes, contentLength = partialBytes.size + 10))
        server.enqueue(HttpReply("200 OK", expectedBytes))
        var failures = 0
        val opened = mutableListOf<File>()

        download(
            attachment,
            openDocument = { throw AssertionError("Unexpected open of an incomplete file: ${it.name}") },
            downloadFailed = {
                failures++
                assertEquals(NOT_DOWNLOADED, progress(attachment))
            }
        )
        val requestWhileDownloading = HttpRequest(
            "GET /contract-65 HTTP/1.1",
            mapOf(attachment.id to DOWNLOADING)
        )
        assertEquals(listOf(requestWhileDownloading), server.requests)
        assertEquals(1, failures)
        assertTrue("The partial file could be mistaken for a cache hit", directory.listFiles().orEmpty().isEmpty())

        download(attachment, openDocument = { file ->
            assertEquals(DOWNLOADED, progress(attachment))
            assertEquals(expectedFile, file)
            assertArrayEquals(expectedBytes, file.readBytes())
            opened.add(file)
        })

        assertEquals(listOf(requestWhileDownloading, requestWhileDownloading), server.requests)
        assertEquals(listOf(expectedFile), opened)
        assertEquals(DOWNLOADED, progress(attachment))
    }

    @Test
    fun malformedUrlRemovesTheEmptyFileAndResetsProgress() = withAttachments {
        val row = addAttachment("broken", "report.pdf").copy(attachmentUrl = "broken-url")
        var failures = 0
        download(row, { error("Opened invalid URL") }, { failures++ })
        assertEquals(1, failures)
        assertEquals(NOT_DOWNLOADED, progress(row))
        assertTrue(directory.listFiles().orEmpty().isEmpty())
        assertTrue(server.requests.isEmpty())
    }

    @Test
    fun inaccessibleDestinationFailsBeforeMakingARequest() = withAttachments {
        val row = addAttachment("missing", "report.pdf")
        assertTrue(directory.delete())
        var failures = 0
        download(row, { error("Opened missing file") }, { failures++ })
        assertEquals(1, failures)
        assertEquals(NOT_DOWNLOADED, progress(row))
        assertTrue(server.requests.isEmpty())
    }

    @Test
    fun signedDownloadRejectsRedirectWithoutSavingItsBody() = withAttachments {
        ChatParams.visitorHeaders = ChatParams.VisitorHeaders(VISITOR_ID, "test-hash")
        ChatParams.urlChatScheme = "http"
        ChatParams.urlChatHost = server.baseUrl.removePrefix("http://")
        val row = addAttachment("redirect", "report.pdf").copy(
            attachmentUrl = "${server.baseUrl}/webchat/file/id/attachments/visitor/report.pdf"
        )
        server.enqueue(HttpReply("302 Found", location = "/other"))
        server.enqueue(HttpReply("200 OK", "wrong".toByteArray()))
        var failures = 0
        download(row, { error("Followed signed redirect") }, { failures++ })
        assertEquals(1, failures)
        assertEquals(1, server.requests.size)
        assertEquals(NOT_DOWNLOADED, progress(row))
        assertTrue(directory.listFiles().orEmpty().isEmpty())
    }

    private fun withAttachments(scenario: suspend TestAttachments.() -> Unit) = runBlocking {
        val oldScheme = ChatParams.urlChatScheme
        val oldHost = ChatParams.urlChatHost
        val previousHeaders = ChatParams.visitorHeaders
        val previousNamespace = ChatParams.urlChatNameSpace
        val database = Room.inMemoryDatabaseBuilder(context, ChatDatabase::class.java).build()
        val socketScope = CoroutineScope(Dispatchers.Unconfined)
        val dao = database.messageDao()
        val socket = SocketApi(
            messageDao = dao,
            gson = Gson(),
            context = context,
            viewModelScope = socketScope,
            createSocket = { error("Unexpected chat socket creation") },
            scheduleSettingsRefresh = { _, _ -> error("Unexpected settings refresh") }
        )
        try {
            ChatParams.visitorHeaders = ChatParams.VisitorHeaders(VISITOR_ID, null)
            ChatParams.urlChatNameSpace = "attachments"
            val files = FileRepository(
                unusedDependency(),
                database.fileDao(),
                FileInfoHelper(context),
                RequestHelper(context)
            )
            val messages = MessageRepository(context, dao, socket, unusedDependency())
            val interactor = FileInteractor(files, messages, VisitorInteractor(unusedDependency()))
            AttachmentServer {
                // Snapshot persisted state before the client can consume the response.
                dao.getAllMessages().associate { it.id to it.attachmentDownloadProgressType }
            }.use { server ->
                TestAttachments(interactor, dao, temporaryFolder.newFolder(), server).scenario()
            }
        } finally {
            socket.executorService.shutdownNow()
            socketScope.cancel()
            database.close()
            ChatParams.urlChatScheme = oldScheme
            ChatParams.urlChatHost = oldHost
            ChatParams.visitorHeaders = previousHeaders
            ChatParams.urlChatNameSpace = previousNamespace
        }
    }

    private class TestAttachments(
        private val interactor: FileInteractor,
        private val dao: MessagesDao,
        val directory: File,
        val server: AttachmentServer
    ) {
        fun addAttachment(id: String, name: String, progress: TypeDownloadProgress = NOT_DOWNLOADED) =
            MessageEntity(
                uuid = VISITOR_ID,
                id = id,
                isReply = true,
                messageType = MessageType.MESSAGE.valueType,
                timestamp = 100L,
                attachmentUrl = "${server.baseUrl}/$id",
                attachmentName = name,
                attachmentType = TypeFile.FILE,
                attachmentDownloadProgressType = progress
            ).also(dao::insertMessage)

        fun progress(attachment: MessageEntity) =
            dao.getMessageById(attachment.id)?.attachmentDownloadProgressType

        suspend fun download(
            attachment: MessageEntity,
            openDocument: suspend (File) -> Unit,
            downloadFailed: () -> Unit = { throw AssertionError("Unexpected download failure for ${attachment.id}") }
        ) = interactor.downloadDocument(
            id = attachment.id,
            documentName = requireNotNull(attachment.attachmentName),
            documentUrl = requireNotNull(attachment.attachmentUrl),
            directory = directory,
            openDocument = openDocument,
            downloadFailed = downloadFailed
        )
    }

    private data class HttpRequest(val line: String, val progress: Map<String, TypeDownloadProgress?>)

    private data class HttpReply(
        val status: String,
        val body: ByteArray = byteArrayOf(),
        val contentLength: Int = body.size,
        val location: String? = null
    )

    private class AttachmentServer(
        private val readProgress: () -> Map<String, TypeDownloadProgress?>
    ) : Closeable {
        private val listener = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val baseUrl = "http://127.0.0.1:${listener.localPort}"
        private val replies = ConcurrentLinkedQueue<HttpReply>()
        private val received = ConcurrentLinkedQueue<HttpRequest>()
        val requests get() = received.toList()
        private val executor = Executors.newSingleThreadExecutor()
        private val serving = executor.submit {
            try {
                while (!listener.isClosed) {
                    listener.accept().use { socket ->
                        socket.soTimeout = 5_000
                        val input = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
                        val requestLine = input.readLine() ?: return@use
                        while (!input.readLine().isNullOrEmpty()) {
                            // Read through the end of the request headers.
                        }
                        received.add(HttpRequest(requestLine, readProgress()))
                        val reply = replies.poll() ?: HttpReply("500 Unexpected Request")
                        val output = socket.getOutputStream()
                        val headers = "HTTP/1.1 ${reply.status}\r\n" +
                            (reply.location?.let { "Location: $it\r\n" } ?: "") +
                            "Content-Length: ${reply.contentLength}\r\nConnection: close\r\n\r\n"
                        output.write(headers.toByteArray(Charsets.US_ASCII))
                        output.write(reply.body)
                        output.flush()
                    }
                }
            } catch (exception: SocketException) {
                if (!listener.isClosed) throw exception
            } finally {
                listener.close()
            }
        }

        fun enqueue(reply: HttpReply) {
            replies.add(reply)
        }

        override fun close() {
            listener.close()
            try {
                serving.get(6, TimeUnit.SECONDS)
            } finally {
                executor.shutdownNow()
            }
        }
    }

    private companion object {
        const val VISITOR_ID = "attachment-visitor"

        inline fun <reified T : Any> unusedDependency(): T = Proxy.newProxyInstance(
            T::class.java.classLoader,
            arrayOf(T::class.java)
        ) { _, method, _ -> throw AssertionError("Unexpected call to ${method.name}") } as T
    }
}
