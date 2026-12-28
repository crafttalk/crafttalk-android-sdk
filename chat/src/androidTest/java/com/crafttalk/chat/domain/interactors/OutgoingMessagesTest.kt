package com.crafttalk.chat.domain.interactors

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.crafttalk.chat.R
import com.crafttalk.chat.data.api.rest.MessageApi
import com.crafttalk.chat.data.api.socket.ScriptedAuthSocket
import com.crafttalk.chat.data.api.socket.SocketApi
import com.crafttalk.chat.data.local.db.dao.MessagesDao
import com.crafttalk.chat.data.local.db.database.ChatDatabase
import com.crafttalk.chat.data.local.db.entity.ActionEntity
import com.crafttalk.chat.data.local.db.entity.ButtonEntity
import com.crafttalk.chat.data.local.db.entity.KeyboardEntity
import com.crafttalk.chat.data.local.db.entity.MessageEntity
import com.crafttalk.chat.data.repository.FeedbackRepository
import com.crafttalk.chat.data.repository.MessageRepository
import com.crafttalk.chat.domain.entity.auth.Visitor
import com.crafttalk.chat.domain.entity.message.MessageType
import com.crafttalk.chat.domain.entity.message.NetworkButtonColor
import com.crafttalk.chat.domain.entity.message.NetworkButtonOperation
import com.crafttalk.chat.presentation.ChatEventListener
import com.crafttalk.chat.test.R as TestR
import com.crafttalk.chat.utils.ChatAttr
import com.crafttalk.chat.utils.ChatParams
import com.google.gson.Gson
import java.lang.reflect.Proxy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OutgoingMessagesTest {
    @Test
    fun sendsOneMessageWithTheOriginalTextAndNoQuote() = withChat {
        val text = "Заказ №4821 готов к выдаче. Спасибо!"

        interactor.sendMessage(text, repliedMessageId = null)

        assertNull(takeSentMessage(text))
    }

    @Test
    fun quotesStoredMessageAndSendsWithoutQuoteAfterItIsDeleted() = withChat {
        val original = incomingMessage("quoted-message-4821", "Курьер приедет после 18:30.")
        val other = incomingMessage("unrelated-message-7395", "Пункт выдачи открыт до 20:00.")
        dao.insertMessages(listOf(original, other))
        val reply = "Подходит, буду дома после 18:30."

        interactor.sendMessage(reply, repliedMessageId = original.id)

        val quote = takeSentMessage(reply) as JSONObject
        assertEquals(original.id, quote.getString("id"))
        assertEquals(original.message, quote.getString("message"))

        dao.deleteAllMessages()
        dao.insertMessage(other)
        val followUp = "Если что, позвоните перед приездом."

        interactor.sendMessage(followUp, repliedMessageId = original.id)

        assertNull(takeSentMessage(followUp))
    }

    @Test
    fun sendsTheActionIdAndStoresOnlyTheSelectedButtonId() = withChat {
        val selected = button(id = "courier-button", actionId = "choose-courier")
        val sameAction = button(id = "alternate-courier-button", actionId = selected.action)
        val previous = button(id = "pickup-button", actionId = "choose-pickup", selected = true)
        val keyboard = KeyboardEntity(listOf(listOf(previous, sameAction), listOf(selected)))
        val message = incomingMessage("delivery-options-message", "Как доставить заказ?")
        dao.insertMessage(message.copy(keyboard = keyboard))

        interactor.selectButtonInMessage(message.id, selected.action, selected.buttonId)

        assertEquals(listOf(selected.action), takeOnlyEmission("visitor-action"))
        val expected = KeyboardEntity(
            listOf(listOf(previous.copy(selected = false), sameAction), listOf(selected.copy(selected = true)))
        )
        assertEquals(expected, dao.getMessageById(message.id)?.keyboard)
    }

    @Test
    fun requestedOperatorScoreIsSentForTheDialogFromTheCallback() {
        val prompts = mutableListOf<String?>()
        withChat(feedbackListener(prompts)) {
            deliverDialogEvent(MessageType.SCORE_REQUEST, "rated-dialog")
            deliverDialogEvent(MessageType.SCORE_REQUEST, "newer-dialog")
            assertEquals(listOf("rated-dialog", "newer-dialog"), prompts)

            feedback.giveFeedbackOnOperator(4, null, prompts.first())

            assertEquals(
                listOf("", MessageType.UPDATE_DIALOG_SCORE.valueType, null, 4, null, null, null, null, "rated-dialog", "finish_dialog"),
                takeOnlyEmission("visitor-message")
            )
        }
    }

    @Test
    fun finishingADialogRequestsFeedbackUnlessScoringIsSkipped() {
        val prompts = mutableListOf<String?>()
        withChat(feedbackListener(prompts)) {
            deliverDialogEvent(MessageType.FINISH_DIALOG, "skipped-dialog", skipScore = true)
            assertEquals(emptyList<String?>(), prompts)
            deliverDialogEvent(MessageType.FINISH_DIALOG, "finished-dialog", skipScore = false)
            assertEquals(listOf("finished-dialog"), prompts)
        }
    }

    @Test
    fun typingAndReadingEmitServiceEventsWithoutCreatingChatMessages() = withChat {
        interactor.sendServiceMessageUserIsTypingText("Черновик")
        assertEquals(listOf("Черновик", MessageType.USER_MESSAGE_SENT.valueType, null, 0, null, null),
            takeOnlyEmission("visitor-message"))
        interactor.sendServiceMessageUserStopTypingText()
        assertEquals(listOf("", MessageType.USER_STOPPED_TYPING.valueType, null, 0, null, null),
            takeOnlyEmission("visitor-message"))
        interactor.readMessage("received")
        assertEquals(listOf("", MessageType.READING_CONFIRMATION.valueType, "received", 0, null, null, null, null),
            takeOnlyEmission("visitor-message"))
        assertEquals(0, dao.getAllMessages().size)
    }

    @Test
    fun choosingAnActionChangesOnlyTheTargetAndWidgetClicksLeaveHistoryUntouched() = withChat {
        val options = listOf(ActionEntity("pickup", "Самовывоз", true), ActionEntity("delivery", "Доставка", false))
        val row = incomingMessage("order", "Выберите").copy(actions = options)
        dao.insertMessages(listOf(row, row.copy(id = "other")))
        interactor.selectActionInMessage("order", "delivery")
        assertEquals(listOf("delivery"), takeOnlyEmission("visitor-action"))
        interactor.selectButtonInWidget("open")
        assertEquals(listOf("open"), takeOnlyEmission("visitor-action"))
        assertEquals("delivery", dao.getMessageById("order")?.actions?.single { it.isSelected }?.actionId)
        assertEquals(options, dao.getMessageById("other")?.actions)
    }

    @Test
    fun unreadRangeExcludesReadBoundaryAndInfoMessagesAndIncludesUpperBoundary() = withChat {
        val first = incomingMessage("first", "Первое")
        val info = first.copy(id = "info", timestamp = 101, messageType = MessageType.INFO_MESSAGE.valueType)
        val second = first.copy(id = "second", timestamp = 102)
        val third = first.copy(id = "third", timestamp = 103)
        dao.insertMessages(listOf(first, info, second, third))
        assertEquals(2, interactor.getCountUnreadMessages(100, null))
        assertEquals(1, interactor.getCountUnreadMessages(100, 102))
        assertEquals(0, interactor.getCountUnreadMessages(103, null))
        interactor.removeAllInfoMessages()
        assertEquals(listOf("third", "second", "first"), dao.getAllMessages().map { it.id })
        interactor.updateSizeMessage("second", 240, 320)
        assertEquals(240, dao.getMessageById("second")?.height)
        assertEquals(320, dao.getMessageById("second")?.width)
        assertNull(dao.getMessageById("first")?.width)
    }

    @Test
    fun liveServiceEventsDispatchTypingMergeAndScoreOnlyWhenRequested() {
        val events = mutableListOf<String>()
        val listener = object : ChatEventListener by unusedDependency<ChatEventListener>() {
            override fun operatorStartWriteMessage() { events.add("start") }
            override fun operatorStopWriteMessage() { events.add("stop") }
            override fun showUploadHistoryBtn() { events.add("merge") }
            override fun updateDialogScore() { events.add("score") }
        }
        withChat(listener) {
            deliverDialogEvent(MessageType.OPERATOR_IS_TYPING, "start")
            deliverDialogEvent(MessageType.OPERATOR_STOPPED_TYPING, "stop")
            deliverDialogEvent(MessageType.USER_WAS_MERGED, "merge")
            deliverDialogEvent(MessageType.UPDATE_DIALOG_SCORE, "hidden", skipScore = true)
            assertEquals(listOf("start", "stop", "merge"), events)
            deliverDialogEvent(MessageType.UPDATE_DIALOG_SCORE, "visible", skipScore = false)
            assertEquals(listOf("start", "stop", "merge", "score"), events)
            assertEquals(0, dao.getAllMessages().size)
        }
    }

    @Test
    fun closingFeedbackWithoutRatingPreservesReasonAndDialogId() = withChat {
        feedback.giveFeedbackOnOperator(null, "CLOSED_BY_CLIENT", "closed")
        assertEquals(listOf("", MessageType.UPDATE_DIALOG_SCORE.valueType, null, null,
            "CLOSED_BY_CLIENT", null, null, null, "closed", "finish_dialog"), takeOnlyEmission("visitor-message"))
    }

    private fun feedbackListener(prompts: MutableList<String?>) =
        object : ChatEventListener by unusedDependency<ChatEventListener>() {
            override fun finishDialog(dialogId: String?) { prompts.add(dialogId) }
        }

    @Test fun disabledRepliesOmitTheQuotedPayloadEvenForAnExistingRow() = withChat(replies = false) {
        val original = incomingMessage("quote", "Private text")
        dao.insertMessage(original)
        interactor.sendMessage("Ответ", original.id)
        assertEquals(listOf("Ответ", MessageType.MESSAGE.valueType, null, 0, null, null, null),
            takeOnlyEmission("visitor-message"))
    }

    @Test fun reconnectDoesNotReplayAnAlreadyEmittedScore() = withChat {
        feedback.giveFeedbackOnOperator(5, null, "original")
        reconnect()
        assertEquals("original", takeOnlyEmission("visitor-message")[8])
    }

    @Test fun repeatedReconnectDoesNotResendTextOrLoseTheNextQuote() = withChat {
        val source = incomingMessage("a", "Первое")
        dao.insertMessage(source)
        interactor.sendMessage("До", null)
        repeat(2) { reconnect() }
        assertNull(takeSentMessage("До"))
        interactor.sendMessage("После", source.id)
        assertEquals("a", (takeSentMessage("После") as JSONObject).getString("id"))
    }

    @Test fun reconnectDoesNotRepeatOrResetAnActionSelection() = withChat {
        val choice = button("button", "action")
        dao.insertMessage(incomingMessage("m", "Заказ").copy(keyboard = KeyboardEntity(listOf(listOf(choice)))))
        interactor.selectButtonInMessage("m", choice.action, choice.buttonId)
        reconnect()
        assertEquals(listOf("action"), takeOnlyEmission("visitor-action"))
        assertEquals(choice.copy(selected = true), dao.getMessageById("m")?.keyboard?.buttons?.flatten()?.single())
    }

    @Test fun failedActionDoesNotChangeStoredSelectionAndExplicitRetryWorks() = withChat(rejectFirst = true) {
        val options = listOf(ActionEntity("pickup", "Самовывоз", true), ActionEntity("delivery", "Доставка", false))
        dao.insertMessage(incomingMessage("order", "Как доставить?").copy(actions = options))
        expectTransportFailure { interactor.selectActionInMessage("order", "delivery") }
        assertEquals(options, dao.getMessageById("order")?.actions)
        reconnect()
        interactor.selectActionInMessage("order", "delivery")
        assertEquals(listOf("delivery"), takeOnlyEmission("visitor-action"))
        assertEquals("delivery", dao.getMessageById("order")?.actions?.single { it.isSelected }?.actionId)
    }

    @Test fun failedRatingCanBeRetriedForTheOriginalDialogAfterReconnect() = withChat(rejectFirst = true) {
        expectTransportFailure { feedback.giveFeedbackOnOperator(3, null, "original") }
        reconnect()
        feedback.giveFeedbackOnOperator(3, null, "original")
        val payload = takeOnlyEmission("visitor-message")
        assertEquals(3, payload[3])
        assertEquals("original", payload[8])
    }

    @Test fun failedMessageRetryStillQuotesTheOriginalRow() = withChat(rejectFirst = true) {
        dao.insertMessage(incomingMessage("original", "Вопрос"))
        expectTransportFailure { interactor.sendMessage("Ответ", "original") }
        reconnect()
        interactor.sendMessage("Ответ", "original")
        assertEquals("original", (takeSentMessage("Ответ") as JSONObject).getString("id"))
    }

    private suspend fun expectTransportFailure(send: suspend () -> Unit) {
        try {
            send()
        } catch (error: java.io.IOException) {
            assertEquals("Test connection lost before send", error.message)
            return
        }
        throw AssertionError("Expected a rejected first send")
    }

    private fun withChat(
        listener: ChatEventListener? = null,
        replies: Boolean = true,
        rejectFirst: Boolean = false,
        scenario: suspend TestChat.() -> Unit
    ) = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        // ChatAttr has no public reset API, so preserve the instance for other tests.
        val chatAttrInstance = ChatAttr::class.java.getDeclaredField("INSTANCE").apply { isAccessible = true }
        val previousAttributes = chatAttrInstance.get(null)
        val previousShowInitialMessage = ChatParams.showInitialMessage
        val previousPhonePatterns = ChatParams.phonePatterns
        val database = Room.inMemoryDatabaseBuilder(context, ChatDatabase::class.java).build()
        val dao = database.messageDao()
        val socketScope = CoroutineScope(Dispatchers.Unconfined)
        val outgoing = mutableListOf<Emission>()
        var offline = rejectFirst
        val socket = ScriptedAuthSocket(
            namespace = "outgoing-messages",
            onOutgoingEvent = { event, args ->
                if (offline) {
                    offline = false
                    throw java.io.IOException("Test connection lost before send")
                }
                outgoing.add(Emission(event, args))
            },
            onLogin = { deliver("authorized") }
        )
        val socketApi = SocketApi(
            messageDao = dao,
            gson = Gson(),
            context = context,
            viewModelScope = socketScope,
            createSocket = { socket },
            scheduleSettingsRefresh = { _, _ -> }
        )

        try {
            ChatParams.showInitialMessage = true
            ChatParams.phonePatterns = context.resources.getTextArray(R.array.com_crafttalk_chat_phone_patterns)
            val attributes = if (replies) {
                context.obtainStyledAttributes(TestR.style.OutgoingMessagesTestTheme, R.styleable.ChatView)
            } else context.obtainStyledAttributes(R.styleable.ChatView)
            try {
                ChatAttr.getInstance(attributes, context)
            } finally {
                attributes.recycle()
            }

            socketApi.initSocket()
            socketApi.setVisitor(
                visitor = Visitor(VISITOR_ID, "token", "Test", "Visitor", null, null, null, null),
                successAuthUi = {},
                failAuthUi = { error("Unexpected authentication failure") },
                successAuthUx = {},
                failAuthUx = {},
                sync = {},
                updateCurrentReadMessageTime = {},
                updateCountUnreadMessages = { _, _ -> },
                getPersonPreview = { null },
                updatePersonName = { _, _ -> },
                chatEventListener = listener
            )

            val interactor = MessageInteractor(
                MessageRepository(context, dao, socketApi, unusedDependency<MessageApi>()),
                unusedDependency(),
                VisitorInteractor(unusedDependency()),
                PersonInteractor(unusedDependency())
            )
            TestChat(interactor, dao, outgoing, socket, FeedbackInteractor(FeedbackRepository(socketApi))).scenario()
        } finally {
            socketApi.destroySocket()
            socketApi.executorService.shutdownNow()
            socketScope.cancel()
            ChatParams.showInitialMessage = previousShowInitialMessage
            ChatParams.phonePatterns = previousPhonePatterns
            chatAttrInstance.set(null, previousAttributes)
            database.close()
        }
    }

    private data class Emission(val event: String, val args: List<Any?>)

    private class TestChat(
        val interactor: MessageInteractor,
        val dao: MessagesDao,
        private val outgoing: MutableList<Emission>,
        private val socket: ScriptedAuthSocket,
        val feedback: FeedbackInteractor
    ) {
        fun reconnect() {
            socket.disconnect()
            socket.connect()
        }

        fun deliverDialogEvent(type: MessageType, dialogId: String, skipScore: Boolean? = null) {
            val payload = JSONObject()
                .put("id", "event-$dialogId")
                .put("message_type", type.valueType)
                .put("dialog_id", dialogId)
                .put("isReply", true)
                .put("timestamp", 100L)
            if (skipScore != null) payload.put("meta", JSONObject().put("skip_score", skipScore.toString()))
            socket.deliver("message", payload)
        }

        fun takeSentMessage(text: String): Any? {
            val args = takeOnlyEmission("visitor-message")
            val quote = args.getOrNull(6)
            assertEquals(listOf(text, MessageType.MESSAGE.valueType, null, 0, null, null, quote, null), args)
            return quote
        }

        fun takeOnlyEmission(event: String): List<Any?> {
            assertEquals(listOf(event), outgoing.map { it.event })
            return outgoing.removeAt(0).args
        }
    }

    private companion object {
        const val VISITOR_ID = "outgoing-visitor"

        fun incomingMessage(id: String, text: String) = MessageEntity(
            uuid = VISITOR_ID,
            id = id,
            isReply = true,
            messageType = MessageType.MESSAGE.valueType,
            timestamp = 100L,
            message = text
        )

        fun button(id: String, actionId: String, selected: Boolean = false) = ButtonEntity(
            buttonId = id,
            title = id,
            action = actionId,
            typeOperation = NetworkButtonOperation.ACTION,
            color = NetworkButtonColor.PRIMARY,
            hasFullSize = false,
            selected = selected
        )

        inline fun <reified T : Any> unusedDependency(): T = Proxy.newProxyInstance(
            T::class.java.classLoader,
            arrayOf(T::class.java)
        ) { _, method, _ -> throw AssertionError("Unexpected call to ${method.name}") } as T
    }
}
