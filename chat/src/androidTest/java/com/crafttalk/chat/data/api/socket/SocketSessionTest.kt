package com.crafttalk.chat.data.api.socket

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.crafttalk.chat.data.local.db.database.ChatDatabase
import com.crafttalk.chat.data.local.db.entity.MessageEntity
import com.crafttalk.chat.domain.entity.auth.Visitor
import com.crafttalk.chat.domain.entity.message.MessageType
import com.crafttalk.chat.initialization.ChatMessageListener
import com.crafttalk.chat.presentation.ChatEventListener
import com.crafttalk.chat.presentation.ChatInternetConnectionListener
import com.crafttalk.chat.utils.*
import com.google.gson.Gson
import io.socket.client.Socket
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class SocketSessionTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val db = Room.inMemoryDatabaseBuilder(context, ChatDatabase::class.java).build()
    private val dao = db.messageDao()
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val emitted = mutableListOf<Pair<String, List<Any?>>>()
    private var failLogin = false
    private val socket = ScriptedAuthSocket("support", { name, args -> emitted.add(name to args) }) {
        if (failLogin) throw java.io.IOException("offline")
    }
    private lateinit var refresh: Runnable
    private var invalidAddress = false
    private val api = SocketApi(dao, Gson(), context, scope, {
        if (invalidAddress) throw java.net.URISyntaxException("invalid host", "bad address")
        socket
    }, { _, task -> refresh = task })
    private val visitor = Visitor("reader", "token", "A", "B", null, "12345", null, null)
    private val events = mutableListOf<String>()
    private val oldMode = ChatParams.authMode
    private val oldShow = ChatParams.showInitialMessage
    private val oldOpen = ChatParams.sendInitialMessageOnOpen
    private val oldStart = ChatParams.sendInitialMessageOnStartDialog
    private val oldScheme = ChatParams.urlChatScheme
    private val oldHost = ChatParams.urlChatHost
    private val oldNamespace = ChatParams.urlChatNameSpace
    private val oldPatterns = ChatParams.phonePatterns
    private val oldLinks = ChatParams.clickableLinkMode

    @Before fun init() {
        ChatParams.authMode = AuthType.AUTH_WITHOUT_FORM
        ChatParams.phonePatterns = emptyArray()
        ChatParams.clickableLinkMode = ClickableLinkMode.ALL
        ChatParams.showInitialMessage = true
        ChatParams.sendInitialMessageOnStartDialog = false
        ChatParams.sendInitialMessageOnOpen = false
        api.setInternetConnectionListener(object : ChatInternetConnectionListener {
            override fun connect() { events.add("connected") }
            override fun reconnect() { events.add("reconnected") }
            override fun lossConnection() { events.add("lost") }
            override fun failConnect() { events.add("failed") }
        })
        api.initSocket()
    }

    @After fun close() {
        api.destroySocket()
        scope.cancel()
        api.executorService.shutdownNow()
        db.close()
        ChatParams.authMode = oldMode
        ChatParams.showInitialMessage = oldShow
        ChatParams.sendInitialMessageOnOpen = oldOpen
        ChatParams.sendInitialMessageOnStartDialog = oldStart
        ChatParams.urlChatScheme = oldScheme
        ChatParams.urlChatHost = oldHost
        ChatParams.urlChatNameSpace = oldNamespace
        ChatParams.phonePatterns = oldPatterns
        ChatParams.clickableLinkMode = oldLinks
    }

    private fun login() {
        api.setVisitor(visitor, successAuthUi = { events.add("success") }, failAuthUi = { events.add("rejected") },
            successAuthUx = { events.add("subscribe") }, failAuthUx = { events.add("unsubscribe") },
            sync = { api.mergeNewMessages() }, updateCurrentReadMessageTime = {},
            updateCountUnreadMessages = { _, _ -> }, getPersonPreview = { "avatar-$it" },
            updatePersonName = { _, _ -> }, chatEventListener = object : ChatEventListener {
                override fun operatorStartWriteMessage() = Unit
                override fun operatorStopWriteMessage() = Unit
                override fun finishDialog(dialogId: String?) = Unit
                override fun updateDialogScore() = Unit
                override fun setUserTypingInterval(int: Int) { events.add("interval=$int") }
                override fun setUserTyping(boolean: Boolean) { events.add("typing=$boolean") }
                override fun setChatStateClosed(boolean: Boolean, string: String) { events.add("closed=$boolean:$string") }
                override fun showUploadHistoryBtn() = Unit
                override fun synchronized() { events.add("synced") }
            })
    }

    @Test fun invalidServerAddressReportsFailureAndAllowsInitializationAfterCorrection() {
        api.destroySocket()
        invalidAddress = true
        login()
        api.initSocket()
        assertEquals(listOf("rejected", "unsubscribe"), events)
        assertTrue(socket.sentEvents.isEmpty())
        invalidAddress = false
        api.initSocket()
        login()
        socket.deliver("authorized")
        assertEquals(listOf("success", "subscribe", "synced"), events.takeLast(3))
    }

    @Test fun rejectedSessionCanAuthenticateAgainWithoutRecreatingTheSocket() {
        login()
        socket.deliver("hide")
        login()
        socket.deliver("authorized")
        assertEquals(listOf("me", "me"), socket.sentEvents)
        assertEquals(listOf("connected", "rejected", "unsubscribe", "success", "subscribe", "synced"), events)
    }

    @Test fun failedLoginEmissionReportsRejectionAndNextAttemptCanSynchronize() {
        failLogin = true
        login()
        assertEquals(listOf("rejected", "unsubscribe"), events.filterNot { it == "connected" })
        failLogin = false
        login()
        socket.deliver("authorized")
        assertEquals(listOf("me", "me"), socket.sentEvents)
        assertEquals(listOf("success", "subscribe", "synced"), events.takeLast(3))
    }

    @Test fun authorizationChallengeSendsVisitorAndPhoneLengthOnlyWhenRequired() {
        login()
        assertEquals(ScriptedAuthSocket.Login("reader", "token", true), socket.takeLogin())
        socket.deliver("authorization-required", false)
        assertTrue(emitted.isEmpty())
        socket.deliver("authorization-required", true)
        val (event, args) = emitted.single()
        assertEquals("authorize", event)
        assertEquals("reader", (args.first() as JSONObject).getString("uuid"))
        assertEquals(5, args[1])
        socket.deliver("hide")
        assertEquals(listOf("connected", "rejected", "unsubscribe"), events)
    }

    @Test fun disconnectInvalidatesAuthorizationAndReconnectRequiresFreshLogin() {
        login()
        socket.deliver("authorized")
        assertEquals(listOf("connected", "success", "subscribe", "synced"), events)
        api.dropChat()
        socket.deliver(Socket.EVENT_CONNECT_ERROR)
        socket.deliver("reconnect")
        socket.connect()
        assertEquals(listOf("lost", "failed", "reconnected", "connected"), events.takeLast(4))
        assertEquals(listOf("me", "me"), socket.sentEvents)
        assertEquals(1, events.count { it == "synced" })
        socket.deliver("authorized")
        assertEquals(2, events.count { it == "synced" })
    }

    @Test fun authorizedScreenReentryGreetsOnlyOnceAndRemovesObsoleteGreeting() {
        ChatParams.showInitialMessage = false
        ChatParams.sendInitialMessageOnOpen = true
        api.chatStatus = ChatStatus.ON_CHAT_SCREEN_FOREGROUND_APP
        dao.insertMessage(MessageEntity(visitor.uuid, "old", true, MessageType.INITIAL_MESSAGE.valueType, timestamp = 1))
        login()
        socket.deliver("authorized")
        login()
        assertNull(dao.getMessageById("old"))
        assertEquals(1, socket.connectCalls)
        assertEquals(listOf("me", "visitor-message"), socket.sentEvents)
        assertEquals("/start", emitted.single().second.first())
        assertEquals(2, events.count { it == "synced" })
    }

    @Test fun foregroundCounterIgnoresCommandsAndResetsWhenTheChatIsOpened() {
        val counts = mutableListOf<Int>()
        api.setMessageListener(object : ChatMessageListener {
            override fun getNewMessages(countMessages: Int) { counts.add(countMessages) }
        })
        login()
        socket.deliver("authorized")
        api.chatStatus = ChatStatus.NOT_ON_CHAT_SCREEN_FOREGROUND_APP
        fun receive(id: String, type: MessageType, text: String) {
            socket.deliver("message", JSONObject().put("id", id).put("message_type", type.valueType)
                .put("message", text).put("operator_id", "operator").put("operator_name", "Анна")
                .put("timestamp", 10L).put("isReply", true))
        }
        receive("start", MessageType.MESSAGE, "/start")
        receive("join", MessageType.CONNECTED_OPERATOR, "")
        receive("first", MessageType.MESSAGE, "Здравствуйте")
        api.chatStatus = ChatStatus.ON_CHAT_SCREEN_FOREGROUND_APP
        api.resetNewMessagesCounter()
        receive("open", MessageType.MESSAGE, "Вижу заявку")
        api.chatStatus = ChatStatus.NOT_ON_CHAT_SCREEN_FOREGROUND_APP
        receive("next", MessageType.MESSAGE, "Готово")
        assertEquals(listOf(1, 2, 1), counts)
        assertNull(dao.getMessageById("start"))
        assertEquals("avatar-operator", dao.getMessageById("join")?.operatorPreview)
        assertEquals("Вижу заявку", dao.getMessageById("open")?.message)
    }

    @Test fun settingsApplyTypingIntervalAndBlockedChannelMessage() {
        login()
        events.clear()
        settings("""{"sendUserIsTyping":true,"userTypingInterval":1800,"block":false}""")
        assertEquals(listOf("interval=1800"), events)
        settings("""{"sendUserIsTyping":false,"block":true,"blockMessage":"Перерыв"}""")
        assertEquals(listOf("interval=1800", "typing=false", "closed=true:Перерыв"), events)
        settings("not-json")
        assertEquals(3, events.size)
    }

    private fun settings(json: String) {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5000
            ChatParams.urlChatScheme = "http"
            ChatParams.urlChatHost = "127.0.0.1:${server.localPort}"
            ChatParams.urlChatNameSpace = "help"
            val request = FutureTask {
                server.accept().use { client ->
                    client.soTimeout = 5000
                    val input = client.getInputStream().bufferedReader()
                    val firstLine = input.readLine()
                    while (!input.readLine().isNullOrEmpty()) Unit
                    val bytes = json.toByteArray()
                    client.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(bytes)
                    }
                    firstLine
                }
            }
            thread(isDaemon = true) { request.run() }
            refresh.run()
            assertEquals("GET /configuration/help HTTP/1.1", request.get(6, TimeUnit.SECONDS))
        }
    }
}
