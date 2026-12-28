package com.crafttalk.chat.domain.interactors

import android.content.Context
import android.content.ContextWrapper
import android.os.Looper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.crafttalk.chat.data.api.socket.ScriptedAuthSocket
import com.crafttalk.chat.data.api.socket.SocketApi
import com.crafttalk.chat.data.helper.network.WebchatClientHash
import com.crafttalk.chat.data.local.db.database.ChatDatabase
import com.crafttalk.chat.data.local.db.entity.FileEntity
import com.crafttalk.chat.data.local.db.entity.MessageEntity
import com.crafttalk.chat.data.repository.AuthRepository
import com.crafttalk.chat.data.repository.ConditionRepository
import com.crafttalk.chat.data.repository.VisitorRepository
import com.crafttalk.chat.di.modules.chat.NetworkModule
import com.crafttalk.chat.domain.entity.auth.Visitor
import com.crafttalk.chat.domain.entity.message.MessageType
import com.crafttalk.chat.domain.entity.message.NetworkBodySearch
import com.crafttalk.chat.domain.repository.INotificationRepository
import com.crafttalk.chat.domain.repository.IPersonRepository
import com.crafttalk.chat.initialization.Chat
import com.crafttalk.chat.requireKnownIssueRun
import com.crafttalk.chat.utils.AuthType
import com.crafttalk.chat.utils.ChatParams
import com.google.gson.Gson
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.properties.ReadOnlyProperty
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VisitorSwitchTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @get:Rule
    val temporaryFolder = TemporaryFolder(context.cacheDir)

    @Test
    fun formLoginAfterLogoutStartsWithCleanStateAndRestoresNewVisitor() = withChat(AuthType.AUTH_WITH_FORM) {
        val visitorA = visitor("a")
        val visitorB = Visitor.map(arrayOf("New", "Visitor", "79000000002"), null)
        visitors.setVisitorFromClient(visitorA)
        auth.logIn(visitorA)
        assertLogin(visitorA, fromClient = false)
        assertEquals(visitorA.uuid, visitors.getVisitorFromDataStore()?.uuid)
        seedChatState(visitorA)

        logOut()
        assertHistoryAndReadPointCleared()
        val unreadAfterLogout = condition.getCountUnreadMessages()
        assertNull(visitors.getVisitorFromDataStore())
        var formRequested = false
        condition.openApp()
        auth.logIn(firstLogInWithForm = { formRequested = true })
        assertTrue("The next login must request the registration form", formRequested)
        assertNull(transport.takeLogin())

        auth.logIn(visitorB)
        assertLogin(visitorB, fromClient = false)
        condition.dropChat()
        auth.logIn(firstLogInWithForm = { error("Visitor B should be restored from DataStore") })
        assertLogin(visitorB, fromClient = false)
        assertHistoryAndReadPointCleared()
        assertUnreadCountsCleared(unreadAfterLogout)
    }

    @Test
    fun clientLoginAfterLogoutStartsWithCleanStateAndUsesNewClientVisitor() = withChat(AuthType.AUTH_WITHOUT_FORM) {
        val visitorA = visitor("a")
        val visitorB = visitor("b")
        visitors.saveVisitor(visitor("saved-form"))
        auth.logIn(visitorA)
        assertLogin(visitorA, fromClient = true)
        assertEquals(visitorA.uuid, visitors.getVisitorFromClient()?.uuid)
        seedChatState(visitorA)

        logOut()
        assertHistoryAndReadPointCleared()
        val unreadAfterLogout = condition.getCountUnreadMessages()
        assertNull(visitors.getVisitorFromClient())

        condition.openApp()
        auth.logIn(visitorB)
        assertLogin(visitorB, fromClient = true)
        assertEquals(visitorB.uuid, visitors.getVisitorFromClient()?.uuid)
        assertHistoryAndReadPointCleared()
        assertUnreadCountsCleared(unreadAfterLogout)
    }

    @Test
    fun searchRequestForUnsignedVisitorDoesNotCarryPreviousVisitorsHash() = withChat(AuthType.AUTH_WITHOUT_FORM) {
        val signedVisitor = visitor("a", hash = "signed-a")
        val unsignedVisitor = visitor("b")
        val searchAs = searchClient()

        auth.logIn(signedVisitor)
        assertSearchHeaders(signedVisitor.uuid, "signed-a", searchAs(signedVisitor))

        logOut()
        assertNull(ChatParams.visitorHeaders.hash)
        condition.openApp()
        auth.logIn(unsignedVisitor)

        assertSearchHeaders(unsignedVisitor.uuid, null, searchAs(unsignedVisitor))
        assertEquals(ChatParams.VisitorHeaders(unsignedVisitor.uuid, null), ChatParams.visitorHeaders)
    }

    @Test
    fun switchingActiveVisitorClearsOldHistoryAndChangesRequestHeaders() = switchActiveVisitor(false)

    @Test
    fun publicWakeUpSwitchesRequestsFromAnActiveVisitorToTheNewVisitor() {
        requireKnownIssueRun("Новый посетитель не авторизуется при смене UUID активной сессии")
        switchActiveVisitor(true)
    }

    private fun switchActiveVisitor(checkLogin: Boolean) = withChat(AuthType.AUTH_WITHOUT_FORM) {
        val a = visitor("a", hash = "signed-a")
        val b = visitor("b")
        val searchAs = searchClient()
        withFacade { awaitWakeUp ->
            preferences.edit { it[stringPreferencesKey("userUUID")] = a.uuid }
            Chat.wakeUp(a)
            awaitWakeUp()
            assertLogin(a, fromClient = true)
            assertTrue(transport.connected())
            assertSearchHeaders(a.uuid, "signed-a", searchAs(a))
            seedChatState(a)

            Chat.wakeUp(b)
            awaitWakeUp()
            assertSearchHeaders(b.uuid, null, searchAs(b))
            assertTrue("Previous visitor's messages must be cleared", database.messageDao().getAllMessages().isEmpty())
            if (checkLogin) {
                assertLogin(b, fromClient = true)
                assertTrue("Visitor B must have an active connection", transport.connected())
            }
        }
    }

    @Test
    fun dropAndWakeUpPreserveHistoryAndOnlyExplicitVisitorLoginReconnects() = withChat(AuthType.AUTH_WITHOUT_FORM) {
        val reader = visitor("reader")
        withFacade { awaitIdle ->
            preferences.edit { it[stringPreferencesKey("userUUID")] = reader.uuid }
            Chat.wakeUp(reader)
            awaitIdle()
            assertLogin(reader, true)
            seedChatState(reader)
            Chat.drop()
            assertFalse(transport.connected())
            Chat.wakeUp()
            awaitIdle()
            assertFalse(transport.connected())
            assertEquals(2, condition.getCountUnreadMessages())
            Chat.wakeUp(reader)
            awaitIdle()
            assertLogin(reader, true)
            assertEquals(2, transport.connectCalls)
            assertEquals(3, database.messageDao().getAllMessages().size)
            assertEquals(READ_TIME, condition.getCurrentReadMessageTime())
        }
    }

    @Test fun publicLogoutIsIdempotentAndRemovesCachedAttachments() = withChat(AuthType.AUTH_WITHOUT_FORM) {
        signInAndSeed()
        withFacade { awaitIdle ->
            repeat(2) {
                Chat.logOut(isolatedContext(context))
                awaitIdle()
                assertHistoryAndReadPointCleared()
                assertSessionCleared()
            }
        }
    }

    @Test fun ioLogoutCallbackSeesClearedSessionExactlyOnce() = withChat(AuthType.AUTH_WITHOUT_FORM) {
        signInAndSeed()
        withFacade { awaitIdle ->
            val results = mutableListOf<Int>()
            Chat.logOutWithIOActionAfter(isolatedContext(context)) {
                results.add(database.messageDao().getAllMessages().size)
            }
            awaitIdle()
            assertEquals(listOf(0), results)
            assertHistoryAndReadPointCleared()
        }
    }

    @Test fun uiLogoutCallbackRunsOnMainAfterLocalCleanup() = withChat(AuthType.AUTH_WITHOUT_FORM) {
        signInAndSeed()
        withFacade { awaitIdle ->
            val done = CountDownLatch(1)
            var onMain = false
            Chat.logOutWithUIActionAfter(isolatedContext(context)) {
                onMain = Looper.myLooper() == Looper.getMainLooper() && ChatParams.visitorHeaders.hash == null
                done.countDown()
            }
            awaitIdle()
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertTrue(onMain)
            assertHistoryAndReadPointCleared()
        }
    }

    @Test fun pushExceptionStillClearsIdentityReadMarksAndMessages() =
        withChat(AuthType.AUTH_WITHOUT_FORM, failUnsubscribe = true) {
            signInAndSeed()
            logOut()
            assertSessionCleared()
        }

    @Test fun pushExceptionMustNotLeavePrivateAttachmentsForTheNextVisitor() =
        withChat(AuthType.AUTH_WITHOUT_FORM, failUnsubscribe = true) {
            requireKnownIssueRun("Сбой отписки от push оставляет файлы посетителя после выхода")
            signInAndSeed()
            logOut()
            assertHistoryAndReadPointCleared()
        }

    private fun searchClient(): (Visitor) -> Request {
        val network = NetworkModule()
        val retrofit = network.provideRetrofitClientUpload(OkHttpClient())
        val productionClient = retrofit.callFactory() as OkHttpClient
        lateinit var sentRequest: Request
        val client = productionClient.newBuilder().apply {
            // Run the SDK's network interceptors before capturing the request offline.
            networkInterceptors().clear()
            productionClient.networkInterceptors.forEach { addInterceptor(it) }
            addInterceptor { chain ->
                sentRequest = chain.request()
                Response.Builder()
                    .request(sentRequest)
                    .protocol(Protocol.HTTP_1_1)
                    .code(204)
                    .message("No Content")
                    .body("".toResponseBody())
                    .build()
            }
        }.build()
        val messages = network.provideMessageApi(retrofit.newBuilder().client(client).build())
        return { visitor ->
            val search = NetworkBodySearch(visitor.uuid, "order")
            assertEquals(204, messages.searchMessages(body = search).execute().code())
            sentRequest
        }
    }

    // Bind the public singleton to this test's repositories and run its background UUID work
    // on the test event loop, including the nested clearDBDialogHistory coroutine.
    private fun TestChat.withFacade(scenario: suspend (suspend () -> Unit) -> Unit) = runBlocking {
        val job = Job()
        val bindings = mapOf(
            "conditionInteractor" to condition,
            "authInteractor" to auth,
            "appContext" to context.applicationContext,
            "scopeIO" to CoroutineScope(coroutineContext + job),
            "dataStore\$delegate" to ReadOnlyProperty<Context, DataStore<Preferences>> { _, _ -> preferences }
        )
        val originals = mutableMapOf<java.lang.reflect.Field, Any?>()
        try {
            for ((name, value) in bindings) {
                val field = Chat::class.java.getDeclaredField(name).apply { isAccessible = true }
                originals[field] = field.get(null)
                field.set(null, value)
            }
            scenario {
                withTimeout(5_000) {
                    while (job.children.any()) job.children.toList().joinAll()
                }
            }
        } finally {
            job.cancelAndJoin()
            for ((field, value) in originals) field.set(null, value)
        }
    }

    private fun withChat(mode: AuthType, failUnsubscribe: Boolean = false, scenario: TestChat.() -> Unit) = runBlocking {
        val previousMode = ChatParams.authMode
        val previousHeaders = ChatParams.visitorHeaders
        val previousScheme = ChatParams.urlChatScheme
        val previousHost = ChatParams.urlChatHost
        val previousNamespace = ChatParams.urlChatNameSpace
        val previousShowInitialMessage = ChatParams.showInitialMessage
        val database = Room.inMemoryDatabaseBuilder(context, ChatDatabase::class.java).build()
        val dataStoreJob = Job()
        val socketScope = CoroutineScope(Dispatchers.Unconfined)
        val transport = ScriptedAuthSocket(NAMESPACE) { deliver("authorized") }
        val socket = SocketApi(database.messageDao(), Gson(), context, socketScope, { transport }, { _, _ -> })
        try {
            ChatParams.authMode = mode
            ChatParams.visitorHeaders = ChatParams.VisitorHeaders("", null)
            ChatParams.urlChatScheme = "https"
            ChatParams.urlChatHost = "chat.example.test"
            ChatParams.urlChatNameSpace = NAMESPACE
            ChatParams.showInitialMessage = true
            val preferences = PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + dataStoreJob)) {
                File(temporaryFolder.root, "chat.preferences_pb")
            }
            val visitors = VisitorRepository(preferences)
            val visitorInteractor = VisitorInteractor(visitors)
            val conditionRepo = ConditionRepository(database.messageDao(), preferences, socket)
            val condition = ConditionInteractor(conditionRepo)
            val auth = AuthInteractor(
                AuthRepository(socket, database.fileDao(), database.messageDao()),
                visitorInteractor,
                condition,
                PersonInteractor(UnusedPersonRepository),
                NotificationInteractor(object : INotificationRepository by NoPushNotifications {
                    override fun unSubscribe(uuid: String) {
                        if (failUnsubscribe) throw IllegalStateException("Push client unavailable")
                    }
                }, visitorInteractor)
            )
            condition.createSessionChat()
            condition.openApp()
            TestChat(database, temporaryFolder.newFolder("attachments"), visitors, conditionRepo, condition, auth, transport, preferences)
                .scenario()
        } finally {
            socket.destroySocket()
            socket.executorService.shutdownNow()
            socketScope.cancel()
            dataStoreJob.cancelAndJoin()
            database.close()
            ChatParams.authMode = previousMode
            ChatParams.visitorHeaders = previousHeaders
            ChatParams.urlChatScheme = previousScheme
            ChatParams.urlChatHost = previousHost
            ChatParams.urlChatNameSpace = previousNamespace
            ChatParams.showInitialMessage = previousShowInitialMessage
        }
    }

    private class TestChat(
        val database: ChatDatabase,
        private val filesDir: File,
        val visitors: VisitorRepository,
        private val conditionRepo: ConditionRepository,
        val condition: ConditionInteractor,
        val auth: AuthInteractor,
        val transport: ScriptedAuthSocket,
        val preferences: DataStore<Preferences>
    ) {
        private val attachment = File(filesDir, "previous-visitor.txt")

        fun isolatedContext(base: Context) = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = this@TestChat.filesDir
        }

        fun signInAndSeed() {
            val reader = visitor("reader", hash = "signed")
            auth.logIn(reader)
            assertLogin(reader, true)
            seedChatState(reader)
        }

        fun assertSessionCleared() {
            assertNull(ChatParams.visitorHeaders.hash)
            assertNull(visitors.getVisitorFromClient())
            assertTrue(database.messageDao().getAllMessages().isEmpty())
            assertEquals(0, condition.getCountUnreadMessages())
            assertEquals(0L, condition.getCurrentReadMessageTime())
            assertFalse(condition.checkFlagAllHistoryLoaded())
        }

        fun seedChatState(visitor: Visitor) {
            val messages = (1..3).map { number ->
                MessageEntity(
                    uuid = visitor.uuid,
                    id = "${visitor.uuid}-message-$number",
                    isReply = true,
                    messageType = MessageType.MESSAGE.valueType,
                    timestamp = number * READ_TIME,
                    message = "Message $number for ${visitor.uuid}"
                )
            }
            database.messageDao().insertMessages(messages)
            attachment.writeText("Attachment for ${visitor.uuid}")
            database.fileDao().addFile(FileEntity(visitor.uuid, attachment.name))
            conditionRepo.saveFlagAllHistoryLoaded(true)
            condition.saveCurrentReadMessageTime(READ_TIME)
            condition.saveCountUnreadMessages(2)

            assertEquals(3, database.messageDao().getAllMessages().size)
            assertTrue(condition.checkFlagAllHistoryLoaded())
            assertEquals(READ_TIME, condition.getCurrentReadMessageTime())
            assertEquals(2, condition.getCountUnreadMessages())
        }

        fun logOut() {
            // The sample closes the chat and disconnects its socket before switching accounts.
            condition.closeApp()
            condition.dropChat()
            auth.logOut(filesDir)
        }

        fun assertLogin(visitor: Visitor, fromClient: Boolean) {
            val login = requireNotNull(transport.takeLogin()) { "No socket login for ${visitor.uuid}" }
            assertEquals(visitor.uuid, login.uuid)
            assertEquals(visitor.token, login.token)
            assertEquals(fromClient, login.fromClient)
            assertEquals(visitor.uuid, ChatParams.visitorUuid)
        }

        fun assertHistoryAndReadPointCleared() {
            assertTrue("The shared history must be empty", database.messageDao().getAllMessages().isEmpty())
            val cached = database.fileDao().getFilesNames()
            assertTrue("After logout: file exists=${attachment.exists()}, cached records=$cached",
                !attachment.exists() && cached.isEmpty())
            assertFalse(condition.checkFlagAllHistoryLoaded())
            assertEquals(0L, condition.getCurrentReadMessageTime())
        }

        fun assertUnreadCountsCleared(unreadAfterLogout: Int) {
            assertEquals(
                "Unread counts after logout and after login",
                0 to 0,
                unreadAfterLogout to condition.getCountUnreadMessages()
            )
        }
    }

    private object NoPushNotifications : INotificationRepository {
        override fun subscribe(uuid: String) = Unit
        override fun unSubscribe(uuid: String) = Unit
        override fun getToken(success: (String) -> Unit) = error("Unexpected push token request")
    }

    private object UnusedPersonRepository : IPersonRepository {
        override suspend fun updatePersonName(personId: String?, currentPersonName: String?) = error("Unexpected person update")
        override suspend fun getPersonPreview(personId: String, visitorToken: String) = error("Unexpected person request")
    }

    private companion object {
        const val NAMESPACE = "visitor-switch"
        const val READ_TIME = 100L

        fun visitor(id: String, hash: String? = null) = Visitor(
            uuid = "visitor-$id",
            token = "token-$id",
            firstName = "Visitor",
            lastName = id,
            email = null,
            phone = null,
            contract = null,
            birthday = null,
            hash = hash
        )

        fun assertSearchHeaders(uuid: String, hash: String?, request: Request) {
            assertEquals("/webchat/search", request.url.encodedPath)
            assertEquals(uuid, request.header("ct-webchat-client-id"))
            assertEquals("webchat-$NAMESPACE-uuid=$uuid", request.header("Cookie"))
            assertEquals(hash, request.header(WebchatClientHash.HEADER))
        }
    }
}
