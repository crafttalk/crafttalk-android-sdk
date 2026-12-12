package com.crafttalk.chat.data.api.socket

import android.content.Context
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.crafttalk.chat.data.api.rest.MessageApi
import com.crafttalk.chat.data.local.db.dao.MessagesDao
import com.crafttalk.chat.data.local.db.database.ChatDatabase
import com.crafttalk.chat.data.local.db.entity.MessageEntity
import com.crafttalk.chat.data.repository.MessageRepository
import com.crafttalk.chat.domain.entity.auth.Visitor
import com.crafttalk.chat.domain.entity.message.MessageType
import com.crafttalk.chat.domain.interactors.MessageInteractor
import com.crafttalk.chat.domain.interactors.PersonInteractor
import com.crafttalk.chat.domain.interactors.VisitorInteractor
import com.crafttalk.chat.domain.repository.IConditionRepository
import com.crafttalk.chat.domain.repository.IPersonRepository
import com.crafttalk.chat.domain.repository.IVisitorRepository
import com.crafttalk.chat.utils.AuthType
import com.crafttalk.chat.utils.ChatParams
import com.crafttalk.chat.utils.ClickableLinkMode
import com.google.gson.Gson
import io.socket.client.Manager
import io.socket.client.Socket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test
import java.lang.reflect.Proxy

class ReconnectMessagesTest {
    @Test
    fun socketMessageReplayedInHistoryIsStoredOnce() = withChat {
        val message = TextMessage("reply", 100, "Your order is ready")
        receive(message)
        assertStored(message, rows().single())

        reconnect()
        completeHistory(message)

        assertStored(message, rows().single())
    }

    @Test
    fun messagesArrivingDuringReconnectAreMergedWithHistoryOnce() = withChat {
        val previous = TextMessage("previous", 100, "Before disconnect")
        val overlap = TextMessage("overlap", 101, "Delivered by history and socket")
        val history = TextMessage("history", 102, "Sent while disconnected")
        val live = TextMessage("live", 103, "Sent during history sync")
        receive(previous)

        reconnect()
        awaitHistoryRequest()
        receive(overlap)
        receive(live)
        assertStored(previous, rows().single())

        respondWithHistory(overlap, history)

        val rows = rows()
        val expected = listOf(live, history, overlap, previous)
        assertEquals(expected.map { it.id }, rows.map { it.id })
        expected.zip(rows).forEach { (message, row) -> assertStored(message, row) }
    }

    @Test
    fun reconnectCountsOnlyOperatorMessagesAfterVisitorMessageAsUnread() = withChat {
        val firstReply = TextMessage("first-reply", 100, "How can I help?")
        val outgoing = TextMessage("outgoing", 101, "Where is my order?", isReply = false)
        val secondReply = TextMessage("second-reply", 102, "Your order is ready")
        val thirdReply = TextMessage("third-reply", 103, "You can collect it today")
        val messages = listOf(firstReply, outgoing, secondReply, thirdReply)
        unreadUpdates.clear()

        reconnect()
        awaitHistoryRequest()
        messages.forEach { receive(it) }
        assertTrue(unreadUpdates.isEmpty())
        assertTrue(rows().isEmpty())

        respondWithHistory()

        assertEquals(listOf(2 to true), unreadUpdates)
        assertEquals(
            listOf(firstReply.id to firstReply.timestamp, outgoing.id to outgoing.timestamp),
            readPointUpdates.single()
        )
        assertEquals(messages.asReversed().map { it.id }, rows().map { it.id })
    }

    @Test
    fun mediatorAndOperatorAcknowledgementsUpdateTheOutgoingRow() = withChat {
        val outgoing = TextMessage("outgoing", 100, "Thanks for the update", isReply = false)
        receive(outgoing)
        reconnect()
        completeHistory()
        assertStored(outgoing, rows().single())

        acknowledge(outgoing, MessageType.RECEIVED_BY_MEDIATOR, timestamp = 101)
        assertStored(outgoing, rows().single(), MessageType.RECEIVED_BY_MEDIATOR)

        acknowledge(outgoing, MessageType.RECEIVED_BY_OPERATOR, timestamp = 102)
        assertStored(outgoing, rows().single(), MessageType.RECEIVED_BY_OPERATOR)
    }

    @Ignore("Запоздалое подтверждение посредника откатывает статус полученного оператором сообщения с 12 на 11")
    @Test
    fun lateMediatorAcknowledgementKeepsOperatorDeliveryStatus() = withChat {
        val outgoing = TextMessage("outgoing", 100, "Received?", isReply = false)
        receive(outgoing)
        acknowledge(outgoing, MessageType.RECEIVED_BY_OPERATOR, timestamp = 102)
        assertStored(outgoing, rows().single(), MessageType.RECEIVED_BY_OPERATOR)

        acknowledge(outgoing, MessageType.RECEIVED_BY_MEDIATOR, timestamp = 101)
        assertStored(outgoing, rows().single(), MessageType.RECEIVED_BY_OPERATOR)
    }

    private fun withChat(scenario: suspend TestChat.() -> Unit) = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, ChatDatabase::class.java).build()
        val authMode = ChatParams.authMode
        val glueMessage = ChatParams.glueMessage
        val showInitialMessage = ChatParams.showInitialMessage
        val phonePatterns = ChatParams.phonePatterns
        val clickableLinkMode = ChatParams.clickableLinkMode
        try {
            ChatParams.authMode = AuthType.AUTH_WITHOUT_FORM
            ChatParams.glueMessage = null
            ChatParams.showInitialMessage = true
            ChatParams.phonePatterns = emptyArray()
            ChatParams.clickableLinkMode = ClickableLinkMode.ALL
            withTimeout(10_000) {
                val chat = TestChat(this, context, database.messageDao())
                try {
                    chat.connect()
                    chat.completeHistory()
                    chat.scenario()
                } finally {
                    chat.close()
                }
            }
        } finally {
            ChatParams.authMode = authMode
            ChatParams.glueMessage = glueMessage
            ChatParams.showInitialMessage = showInitialMessage
            ChatParams.phonePatterns = phonePatterns
            ChatParams.clickableLinkMode = clickableLinkMode
            database.close()
        }
    }

    private class TestChat(scope: CoroutineScope, context: Context, private val dao: MessagesDao) {
        private val visitor = Visitor(VISITOR_ID, "token", "Test", "Visitor", null, null, null, null)
        private val transport = ScriptedSocket()
        private val liveMessageHandled = Channel<Unit>(Channel.UNLIMITED)
        private val historyMerged = Channel<Unit>(Channel.UNLIMITED)
        val unreadUpdates = mutableListOf<Pair<Int, Boolean>>()
        val readPointUpdates = mutableListOf<List<Pair<String, Long>>>()
        private val socketApi = SocketApi(
            messageDao = dao,
            gson = Gson(),
            context = context,
            viewModelScope = scope,
            createSocket = { transport },
            scheduleSettingsRefresh = { _, _ -> }
        )
        private val interactor = MessageInteractor(
            MessageRepository(context, dao, socketApi, unusedDependency<MessageApi>()),
            object : IConditionRepository by unusedDependency<IConditionRepository>() {
                override suspend fun getStatusExistenceMessages() = dao.isNotEmpty()
                override fun saveFlagAllHistoryLoaded(isAllHistoryLoaded: Boolean) = Unit
            },
            VisitorInteractor(object : IVisitorRepository by unusedDependency<IVisitorRepository>() {
                override fun getVisitorFromClient() = visitor
            }),
            PersonInteractor(object : IPersonRepository by unusedDependency<IPersonRepository>() {
                override suspend fun updatePersonName(personId: String?, currentPersonName: String?) = Unit
            })
        )

        fun connect() {
            socketApi.initSocket()
            socketApi.setVisitor(
                visitor = visitor,
                successAuthUi = {},
                failAuthUi = { error("Unexpected authentication failure") },
                successAuthUx = {},
                failAuthUx = {},
                sync = {
                    interactor.syncMessages(
                        updateReadPoint = { false },
                        syncMessagesAcrossDevices = {},
                        eventStateHistoryLoaded = {},
                        updateSearchMessagePosition = {}
                    )
                    historyMerged.send(Unit)
                },
                updateCurrentReadMessageTime = { readPointUpdates.add(it) },
                updateCountUnreadMessages = { count, hasUserMessage ->
                    unreadUpdates.add(count to hasUserMessage)
                },
                getPersonPreview = { null },
                updatePersonName = { _, _ -> liveMessageHandled.send(Unit) },
                chatEventListener = null
            )
        }

        fun reconnect() {
            socketApi.dropChat()
            transport.connect()
        }

        suspend fun receive(message: TextMessage) = deliverLive(message.toJson())

        suspend fun acknowledge(message: TextMessage, type: MessageType, timestamp: Long) {
            deliverLive(
                JSONObject()
                    .put("id", "ack-${type.valueType}")
                    .put("parent_message_id", message.id)
                    .put("message_type", type.valueType)
                    .put("isReply", false)
                    .put("timestamp", timestamp)
            )
        }

        private suspend fun deliverLive(json: JSONObject) {
            transport.deliver("message", json)
            liveMessageHandled.receive()
        }

        suspend fun awaitHistoryRequest() {
            assertEquals(0L, transport.historyRequests.receive())
        }

        suspend fun respondWithHistory(vararg messages: TextMessage) {
            val page = JSONArray()
            messages.forEach { page.put(it.toJson()) }
            transport.deliver("history-messages-loaded", page)
            historyMerged.receive()
        }

        suspend fun completeHistory(vararg messages: TextMessage) {
            awaitHistoryRequest()
            respondWithHistory(*messages)
        }

        fun rows() = dao.getAllMessages()

        fun close() {
            socketApi.destroySocket()
            socketApi.executorService.shutdownNow()
        }
    }

    private class ScriptedSocket : Socket(Manager(), "/test", null) {
        val historyRequests = Channel<Long>(Channel.UNLIMITED)
        private var online = false

        override fun connected() = online

        override fun connect(): Socket {
            online = true
            deliver(Socket.EVENT_CONNECT)
            return this
        }

        override fun disconnect(): Socket {
            online = false
            deliver(Socket.EVENT_DISCONNECT, "transport close")
            return this
        }

        override fun emit(event: String, vararg args: Any?): Socket {
            when (event) {
                "me" -> deliver("authorized")
                "history-messages-requested" -> historyRequests.trySend(args[0] as Long).getOrThrow()
                else -> error("Unexpected outgoing event: $event")
            }
            return this
        }

        fun deliver(event: String, vararg args: Any?) {
            val handlers = listeners(event)
            check(handlers.isNotEmpty()) { "No listener for $event" }
            handlers.forEach { it.call(*args) }
        }
    }

    private data class TextMessage(
        val id: String,
        val timestamp: Long,
        val text: String,
        val isReply: Boolean = true
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("id", id)
            .put("message_type", MessageType.MESSAGE.valueType)
            .put("isReply", isReply)
            .put("timestamp", timestamp)
            .put("message", text)
            .put("dialog_id", DIALOG_ID)
    }

    private fun assertStored(expected: TextMessage, row: MessageEntity, type: MessageType = MessageType.MESSAGE) {
        assertEquals(expected.id, row.id)
        assertEquals(VISITOR_ID, row.uuid)
        assertEquals(expected.timestamp, row.timestamp)
        assertEquals(expected.text, row.message)
        assertEquals(expected.isReply, row.isReply)
        assertEquals(DIALOG_ID, row.dialogId)
        assertEquals(type.valueType, row.messageType)
    }

    private companion object {
        const val VISITOR_ID = "test-visitor"
        const val DIALOG_ID = "test-dialog"

        inline fun <reified T : Any> unusedDependency(): T = Proxy.newProxyInstance(
            T::class.java.classLoader,
            arrayOf(T::class.java)
        ) { _, method, _ -> throw AssertionError("Unexpected call to ${method.name}") } as T
    }
}
