package com.crafttalk.chat.domain.interactors

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.crafttalk.chat.data.api.rest.NotificationApi
import com.crafttalk.chat.data.api.socket.ScriptedAuthSocket
import com.crafttalk.chat.data.api.socket.SocketApi
import com.crafttalk.chat.data.local.db.database.ChatDatabase
import com.crafttalk.chat.data.repository.AuthRepository
import com.crafttalk.chat.data.repository.ConditionRepository
import com.crafttalk.chat.data.repository.NotificationRepository
import com.crafttalk.chat.data.repository.VisitorRepository
import com.crafttalk.chat.domain.entity.auth.Visitor
import com.crafttalk.chat.domain.repository.IPersonRepository
import com.crafttalk.chat.utils.AuthType
import com.crafttalk.chat.utils.ChatParams
import com.google.gson.Gson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.io.File

class SessionAndPushTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @get:Rule
    val temporaryFolder = TemporaryFolder(context.cacheDir)

    @Test
    fun repeatedCreateSessionUsesOneSocketUntilDestroyed() = withChat {
        assertTrue(sockets.isEmpty())
        condition.createSessionChat()
        assertEquals(1, sockets.size)

        repeat(2) { condition.createSessionChat() }
        assertEquals("Repeated createSession in the same session", 1, sockets.size)

        condition.destroySessionChat()
        assertEquals("Destroying the session does not create a socket", 1, sockets.size)
        condition.createSessionChat()
        assertEquals("The next session creates a new socket", 2, sockets.size)
    }

    @Test
    fun repeatedWakeUpSkipsNetworkLoginAndWakeUpAfterDropLogsInAgain() = withChat {
        val visitor = visitor("returning")
        condition.createSessionChat()
        val socket = sockets.single()

        wakeUp(visitor)
        assertTrue(socket.connected())
        assertEquals(1, socket.connectCalls)
        assertEquals(clientLogin(visitor), socket.takeLogin())
        socket.deliver("authorized")
        assertEquals(listOf("me"), socket.sentEvents)

        wakeUp(visitor)
        assertTrue(socket.connected())
        assertEquals(1, socket.connectCalls)
        assertEquals("An authorized socket must not send another login", listOf("me"), socket.sentEvents)

        drop()
        assertFalse(socket.connected())
        assertEquals(1, socket.disconnectCalls)
        assertEquals("Dropping the connection must not send a login", listOf("me"), socket.sentEvents)

        wakeUp(visitor)
        assertEquals("Reconnecting reuses the session socket", listOf(socket), sockets)
        assertTrue(socket.connected())
        assertEquals(2, socket.connectCalls)
        assertEquals(clientLogin(visitor), socket.takeLogin())
        assertEquals("Reconnecting sends exactly one login", listOf("me", "me"), socket.sentEvents)
    }

    @Test
    fun authSuccessSubscribesAndAuthRejectionUnsubscribesTheCurrentVisitor() = withChat {
        val accepted = visitor("accepted")
        val rejected = visitor("rejected")
        condition.createSessionChat()
        val socket = sockets.single()

        push.hasSubscription = false
        wakeUp(accepted)
        assertEquals(clientLogin(accepted), socket.takeLogin())
        assertTrue("No push requests before auth success", push.requests.isEmpty())

        socket.deliver("authorized")
        val afterSuccess = listOf(
            PushRequest("check-user-subscription", accepted.uuid),
            PushRequest("set-user-subscription", accepted.uuid, PUSH_TOKEN)
        )
        assertEquals(afterSuccess, push.requests)

        drop()
        push.hasSubscription = true
        wakeUp(rejected)
        assertEquals(clientLogin(rejected), socket.takeLogin())
        assertEquals("No new push requests before auth rejection", afterSuccess, push.requests)

        socket.deliver("hide")
        assertEquals(
            afterSuccess + listOf(
                PushRequest("check-user-subscription", rejected.uuid),
                PushRequest("delete-user-subscription", rejected.uuid)
            ),
            push.requests
        )
    }

    @Test
    fun matchingPushStateRequiresOnlySubscriptionChecks() = withChat {
        val visitor = visitor("returning")
        condition.createSessionChat()
        val socket = sockets.single()
        val check = PushRequest("check-user-subscription", visitor.uuid)

        push.hasSubscription = true
        wakeUp(visitor)
        socket.deliver("authorized")
        assertEquals(listOf(check), push.requests)

        drop()
        push.hasSubscription = false
        wakeUp(visitor)
        socket.deliver("hide")
        assertEquals(listOf(check, check), push.requests)
    }

    @Test
    fun failedSubscriptionCheckDoesNotChangePushStateAndCanBeRetried() = withChat {
        ChatParams.visitorHeaders = ChatParams.VisitorHeaders("reader", null)
        val repository = NotificationRepository(push.api)
        push.failOperation = "check-user-subscription"
        repository.subscribe("reader")
        repository.unSubscribe("reader")
        val check = PushRequest("check-user-subscription", "reader")
        assertEquals(listOf(check, check), push.requests)
        push.failOperation = null
        push.hasSubscription = false
        repository.subscribe("reader")
        assertEquals(listOf(check, PushRequest("set-user-subscription", "reader", PUSH_TOKEN)), push.requests.takeLast(2))
    }

    @Test
    fun failedPushWritesDoNotTriggerUnboundedRetriesOrLeakAnOldToken() = withChat {
        ChatParams.visitorHeaders = ChatParams.VisitorHeaders("reader", null)
        val repository = NotificationRepository(push.api)
        push.hasSubscription = false
        push.failOperation = "set-user-subscription"
        repository.subscribe("reader")
        ChatParams.firebasePushToken = "rotated"
        repository.subscribe("reader")
        push.hasSubscription = true
        push.failOperation = "delete-user-subscription"
        repository.unSubscribe("reader")
        assertEquals(6, push.requests.size)
        assertEquals(listOf(PUSH_TOKEN, "rotated"), push.requests.mapNotNull { it.token })
        assertEquals(PushRequest("delete-user-subscription", "reader"), push.requests.last())
    }

    private fun withChat(scenario: TestChat.() -> Unit) = runBlocking {
        val previousMode = ChatParams.authMode
        val previousHeaders = ChatParams.visitorHeaders
        val previousNamespace = ChatParams.urlChatNameSpace
        val previousShowInitialMessage = ChatParams.showInitialMessage
        val previousPushToken = ChatParams.firebasePushToken
        val database = Room.inMemoryDatabaseBuilder(context, ChatDatabase::class.java).build()
        val dataStoreJob = Job()
        val socketScope = CoroutineScope(Dispatchers.Unconfined)
        val sockets = mutableListOf<ScriptedAuthSocket>()
        val socketApi = SocketApi(
            messageDao = database.messageDao(),
            gson = Gson(),
            context = context,
            viewModelScope = socketScope,
            createSocket = { ScriptedAuthSocket(NAMESPACE).also { sockets.add(it) } },
            scheduleSettingsRefresh = { _, _ -> }
        )
        try {
            ChatParams.authMode = AuthType.AUTH_WITHOUT_FORM
            ChatParams.visitorHeaders = ChatParams.VisitorHeaders("", null)
            ChatParams.urlChatNameSpace = NAMESPACE
            ChatParams.showInitialMessage = true
            ChatParams.firebasePushToken = PUSH_TOKEN

            val preferences = PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + dataStoreJob)) {
                File(temporaryFolder.root, "chat.preferences_pb")
            }
            val visitors = VisitorInteractor(VisitorRepository(preferences))
            val condition = ConditionInteractor(ConditionRepository(database.messageDao(), preferences, socketApi))
            val push = ScriptedPushNetwork()
            val auth = AuthInteractor(
                AuthRepository(socketApi, database.fileDao(), database.messageDao()),
                visitors,
                condition,
                PersonInteractor(UnusedPersonRepository),
                NotificationInteractor(NotificationRepository(push.api), visitors)
            )
            TestChat(condition, auth, sockets, push).scenario()
        } finally {
            socketApi.destroySocket()
            socketApi.executorService.shutdownNow()
            socketScope.cancel()
            dataStoreJob.cancelAndJoin()
            database.close()
            ChatParams.authMode = previousMode
            ChatParams.visitorHeaders = previousHeaders
            ChatParams.urlChatNameSpace = previousNamespace
            ChatParams.showInitialMessage = previousShowInitialMessage
            ChatParams.firebasePushToken = previousPushToken
        }
    }

    private class TestChat(
        val condition: ConditionInteractor,
        private val auth: AuthInteractor,
        val sockets: List<ScriptedAuthSocket>,
        val push: ScriptedPushNetwork
    ) {
        // Exercise the socket lifecycle that Chat delegates to these interactors.
        fun wakeUp(visitor: Visitor) {
            condition.openApp()
            auth.logIn(visitor)
        }

        fun drop() {
            condition.closeApp()
            condition.dropChat()
        }
    }

    private data class PushRequest(val operation: String, val uuid: String, val token: String? = null)

    private class ScriptedPushNetwork : Call.Factory {
        private val client = OkHttpClient()
        private val sentRequests = mutableListOf<Request>()
        var hasSubscription = true
        var failOperation: String? = null

        // Deliver canned HTTP responses on the calling thread, without executing an OkHttp call.
        val api: NotificationApi = Retrofit.Builder()
            .baseUrl("https://chat.example.test/")
            .callFactory(this)
            .callbackExecutor { it.run() }
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(NotificationApi::class.java)

        val requests: List<PushRequest>
            get() = sentRequests.map { request ->
                val body = Buffer()
                requireNotNull(request.body).writeTo(body)
                val json = JSONObject(body.readUtf8())
                val uuid = json.getString("uuid")
                val operation = request.url.pathSegments.last()
                assertEquals("POST", request.method)
                assertEquals("/webchat/$NAMESPACE/$operation", request.url.encodedPath)
                assertEquals(uuid, request.header("ct-webchat-client-id"))
                assertEquals("webchat-$NAMESPACE-uuid=$uuid", request.header("Cookie"))
                PushRequest(operation, uuid, if (json.has("subscription")) json.getString("subscription") else null)
            }

        override fun newCall(request: Request): Call = object : Call by client.newCall(request) {
            override fun enqueue(responseCallback: Callback) {
                sentRequests.add(request)
                if (request.url.pathSegments.last() == failOperation) {
                    responseCallback.onFailure(this, java.io.IOException("offline"))
                    return
                }
                val isCheck = request.url.pathSegments.last() == "check-user-subscription"
                val body = if (isCheck) """{"result":$hasSubscription}""" else ""
                val response = Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(if (isCheck) 200 else 204)
                    .message(if (isCheck) "OK" else "No Content")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
                responseCallback.onResponse(this, response)
            }

            override fun execute(): Response = error("Unexpected synchronous HTTP call")
        }
    }

    private object UnusedPersonRepository : IPersonRepository {
        override suspend fun updatePersonName(personId: String?, currentPersonName: String?) =
            error("Unexpected person update")

        override suspend fun getPersonPreview(personId: String, visitorToken: String) =
            error("Unexpected person request")
    }

    private companion object {
        const val NAMESPACE = "session-and-push"
        const val PUSH_TOKEN = "test-push-token"

        fun visitor(id: String) = Visitor(
            uuid = "visitor-$id",
            token = "token-$id",
            firstName = "Test",
            lastName = id,
            email = null,
            phone = null,
            contract = null,
            birthday = null
        )

        fun clientLogin(visitor: Visitor) = ScriptedAuthSocket.Login(visitor.uuid, visitor.token, fromClient = true)
    }
}
