package com.crafttalk.chat.domain.interactors

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.crafttalk.chat.R
import com.crafttalk.chat.data.api.rest.MessageApi
import com.crafttalk.chat.data.api.socket.ScriptedAuthSocket
import com.crafttalk.chat.data.api.socket.SocketApi
import com.crafttalk.chat.data.local.db.dao.MessagesDao
import com.crafttalk.chat.data.local.db.database.ChatDatabase
import com.crafttalk.chat.data.local.db.entity.ButtonEntity
import com.crafttalk.chat.data.local.db.entity.KeyboardEntity
import com.crafttalk.chat.data.local.db.entity.MessageEntity
import com.crafttalk.chat.data.repository.FeedbackRepository
import com.crafttalk.chat.presentation.ChatEventListener
import com.crafttalk.chat.data.repository.MessageRepository
import com.crafttalk.chat.domain.entity.auth.Visitor
import com.crafttalk.chat.domain.entity.message.MessageType
import com.crafttalk.chat.domain.entity.message.NetworkButtonColor
import com.crafttalk.chat.domain.entity.message.NetworkButtonOperation
import com.crafttalk.chat.utils.ChatAttr
import com.crafttalk.chat.utils.ChatParams
import com.google.gson.Gson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.lang.reflect.Proxy
import com.crafttalk.chat.test.R as TestR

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

    private fun feedbackListener(prompts: MutableList<String?>) =
        object : ChatEventListener by unusedDependency<ChatEventListener>() {
            override fun finishDialog(dialogId: String?) { prompts.add(dialogId) }
        }

    private fun withChat(listener: ChatEventListener? = null, scenario: suspend TestChat.() -> Unit) = runBlocking {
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
        val socket = ScriptedAuthSocket(
            namespace = "outgoing-messages",
            onOutgoingEvent = { event, args -> outgoing.add(Emission(event, args)) },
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
            val attributes = context.obtainStyledAttributes(TestR.style.OutgoingMessagesTestTheme, R.styleable.ChatView)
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
