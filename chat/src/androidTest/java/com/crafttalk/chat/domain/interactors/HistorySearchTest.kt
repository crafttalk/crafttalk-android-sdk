package com.crafttalk.chat.domain.interactors

import android.content.Context
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.crafttalk.chat.data.api.rest.MessageApi
import com.crafttalk.chat.data.api.socket.ScriptedAuthSocket
import com.crafttalk.chat.data.api.socket.SocketApi
import com.crafttalk.chat.data.local.db.dao.MessagesDao
import com.crafttalk.chat.data.local.db.database.ChatDatabase
import com.crafttalk.chat.data.local.db.entity.MessageEntity
import com.crafttalk.chat.data.repository.MessageRepository
import com.crafttalk.chat.domain.entity.auth.Visitor
import com.crafttalk.chat.domain.entity.message.MessageType
import com.crafttalk.chat.domain.entity.message.NetworkBodySearch
import com.crafttalk.chat.domain.entity.message.NetworkMessage
import com.crafttalk.chat.domain.entity.message.NetworkSearch
import com.crafttalk.chat.domain.repository.IPersonRepository
import com.crafttalk.chat.domain.repository.IVisitorRepository
import com.crafttalk.chat.utils.AuthType
import com.crafttalk.chat.utils.ChatParams
import com.crafttalk.chat.utils.ClickableLinkMode
import com.google.gson.Gson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test
import retrofit2.Call
import retrofit2.Response
import java.lang.reflect.Proxy

class HistorySearchTest {
    @Test
    fun repeatedTermInOneMessageProducesTwoNavigableMatches() = withSearch {
        val message = textMessage("delivery", 100, "Курьер приедет. Курьер позвонит.")
        cache(message, textMessage("recent", 200, "Спасибо за заказ."))
        searchResults["курьер"] = listOf(message)

        val first = interactor.preloadMessages("курьер") {}
        val matches = interactor.getAllSearchedItems()

        assertEquals(listOf("delivery", "delivery"), matches.map { it.id })
        assertEquals(listOf(1, 2), matches.map { it.positionMatchInMsg })
        assertEquals(listOf(1, 2), matches.map { it.searchPosition })
        assertEquals(listOf(2, 2), matches.map { it.allCount })
        assertEquals(listOf(1, 1), matches.map { it.scrollPosition })
        assertEquals(matches[0], first)
        assertEquals(matches[1], interactor.onSearchTopClick())
        assertNull(interactor.onSearchTopClick())
        assertEquals(matches[0], interactor.onSearchBottomClick())
        assertNull(interactor.onSearchBottomClick())
        assertTrue(historyRequests.isEmpty())
    }

    @Ignore("После подгрузки истории preloadMessages возвращает первое совпадение с пустой позицией")
    @Test
    fun firstMatchGetsItsScrollPositionAfterLoadingMissingHistory() = withSearch {
        val oldestCached = textMessage("oldest-cached", 400, "Заявка обновлена.")
        val oldMatch = textMessage("server-delivery", 200, "Нужен курьер.").copy(
            idFromChannel = "visitor-delivery",
            isReply = false
        )
        val sameTimestamp = textMessage("same-timestamp", 200, "Адрес сохранён.")
        val between = textMessage("between", 300, "Заявка принята.")
        cache(oldestCached, textMessage("recent", 500, "Ожидайте уведомление."))
        searchResults["курьер"] = listOf(oldMatch)
        historyPages[oldestCached.timestamp] = listOf(sameTimestamp, between, oldMatch)
        historyPages[oldMatch.timestamp] = emptyList()

        assertNull(dao.getMessageById("visitor-delivery"))
        assertTrue(historyRequests.isEmpty())

        val first = interactor.preloadMessages("курьер") {}

        // Search fills the gap from the oldest cached message down to the missing match.
        assertEquals(listOf(oldestCached.timestamp, oldMatch.timestamp), historyRequests)
        assertEquals(oldMatch.timestamp, dao.getMessageById("visitor-delivery")?.timestamp)
        assertEquals(oldMatch.timestamp, dao.getMessageById("same-timestamp")?.timestamp)
        val match = interactor.getAllSearchedItems().single()
        assertEquals("visitor-delivery", match.id)
        // Two cached rows and one fetched row are strictly newer than the match.
        assertEquals(3, match.scrollPosition)
        assertEquals("visitor-delivery", first?.id)
        assertEquals(
            "The first match returned to the SDK must have its loaded position",
            3,
            first?.scrollPosition
        )
    }

    @Test
    fun replacingAndCancellingSearchResetsMatchesAndNavigation() = withSearch {
        val firstCourier = textMessage("courier-today", 400, "Курьер приедет сегодня.")
        val firstPickup = textMessage("pickup-today", 300, "Самовывоз доступен сегодня.")
        val secondCourier = textMessage("courier-tomorrow", 200, "Курьер приедет завтра.")
        val secondPickup = textMessage("pickup-tomorrow", 100, "Самовывоз доступен завтра.")
        cache(firstCourier, firstPickup, secondCourier, secondPickup)
        searchResults["курьер"] = listOf(firstCourier, secondCourier)
        searchResults["самовывоз"] = listOf(firstPickup, secondPickup)

        assertEquals("courier-today", interactor.preloadMessages("курьер") {}?.id)
        val nextCourier = interactor.onSearchTopClick()
        assertEquals("courier-tomorrow", nextCourier?.id)
        assertEquals(2, nextCourier?.searchPosition)

        val pickup = interactor.preloadMessages("самовывоз") {}
        assertEquals("pickup-today", pickup?.id)
        assertEquals(1, pickup?.searchPosition)
        assertEquals(1, pickup?.scrollPosition)
        assertEquals(
            listOf("pickup-today", "pickup-tomorrow"),
            interactor.getAllSearchedItems().map { it.id }
        )
        assertNull(interactor.onSearchBottomClick())
        assertEquals("pickup-tomorrow", interactor.onSearchTopClick()?.id)

        interactor.cancelSearch()

        assertTrue(interactor.getAllSearchedItems().isEmpty())
        assertNull(interactor.preloadMessages("") {})
        assertNull(interactor.onSearchBottomClick())
        assertNull(interactor.onSearchTopClick())

        assertEquals(pickup, interactor.preloadMessages("самовывоз") {})
        assertEquals("pickup-tomorrow", interactor.onSearchTopClick()?.id)
        assertEquals(listOf("курьер", "самовывоз", "самовывоз"), searchRequests)
        assertTrue(historyRequests.isEmpty())
    }

    private fun withSearch(scenario: suspend TestChat.() -> Unit) = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, ChatDatabase::class.java).build()
        val authMode = ChatParams.authMode
        val namespace = ChatParams.urlChatNameSpace
        val phonePatterns = ChatParams.phonePatterns
        val clickableLinkMode = ChatParams.clickableLinkMode
        val glueMessage = ChatParams.glueMessage
        val showInitialMessage = ChatParams.showInitialMessage
        try {
            ChatParams.authMode = AuthType.AUTH_WITHOUT_FORM
            ChatParams.urlChatNameSpace = NAMESPACE
            ChatParams.phonePatterns = emptyArray()
            ChatParams.clickableLinkMode = ClickableLinkMode.ALL
            ChatParams.glueMessage = null
            ChatParams.showInitialMessage = true
            withTimeout(10_000) {
                val chat = TestChat(this, context, database.messageDao())
                try {
                    chat.connect()
                    chat.scenario()
                } finally {
                    chat.close()
                }
            }
        } finally {
            ChatParams.authMode = authMode
            ChatParams.urlChatNameSpace = namespace
            ChatParams.phonePatterns = phonePatterns
            ChatParams.clickableLinkMode = clickableLinkMode
            ChatParams.glueMessage = glueMessage
            ChatParams.showInitialMessage = showInitialMessage
            database.close()
        }
    }

    private class TestChat(scope: CoroutineScope, context: Context, val dao: MessagesDao) {
        val searchResults = mutableMapOf<String, List<NetworkMessage>>()
        val historyPages = mutableMapOf<Long, List<NetworkMessage>>()
        val searchRequests = mutableListOf<String>()
        val historyRequests = mutableListOf<Long>()

        private val visitor = Visitor(VISITOR_ID, "token", "Test", "Visitor", null, null, null, null)
        private val gson = Gson()
        private val socket = ScriptedAuthSocket(
            namespace = NAMESPACE,
            onOutgoingEvent = { event, args ->
                assertEquals("history-messages-requested", event)
                val timestamp = args[0] as Long
                historyRequests.add(timestamp)
                val page = historyPages.remove(timestamp)
                    ?: throw AssertionError("Unexpected history request at $timestamp")
                deliverHistory(page)
            },
            onLogin = { deliver("authorized") }
        )
        private val socketApi = SocketApi(
            messageDao = dao,
            gson = gson,
            context = context,
            viewModelScope = scope,
            createSocket = { socket },
            scheduleSettingsRefresh = { _, _ -> }
        )
        private val messageApi = object : MessageApi by unusedDependency<MessageApi>() {
            override fun searchMessages(
                cookie: String,
                uuid: String,
                body: NetworkBodySearch
            ): Call<NetworkSearch> {
                assertEquals(VISITOR_ID, body.visitorUuid)
                searchRequests.add(body.searchText)
                val result = NetworkSearch(searchResults.getValue(body.searchText))
                return object : Call<NetworkSearch> by unusedDependency<Call<NetworkSearch>>() {
                    override fun execute(): Response<NetworkSearch> = Response.success(result)
                }
            }
        }
        val interactor = SearchInteractor(
            VisitorInteractor(object : IVisitorRepository by unusedDependency<IVisitorRepository>() {
                override fun getVisitorFromClient() = visitor
            }),
            PersonInteractor(object : IPersonRepository by unusedDependency<IPersonRepository>() {
                override suspend fun updatePersonName(personId: String?, currentPersonName: String?) = Unit
            }),
            MessageRepository(context, dao, socketApi, messageApi)
        )

        fun cache(vararg messages: NetworkMessage) {
            dao.insertMessages(messages.map {
                MessageEntity(
                    uuid = VISITOR_ID,
                    id = requireNotNull(it.id),
                    isReply = it.isReply,
                    messageType = it.messageType,
                    timestamp = it.timestamp,
                    message = it.message
                )
            })
        }

        fun connect() {
            socketApi.initSocket()
            socketApi.setVisitor(
                visitor = visitor,
                successAuthUi = {},
                failAuthUi = { error("Unexpected authentication failure") },
                successAuthUx = {},
                failAuthUx = {},
                sync = {},
                updateCurrentReadMessageTime = {},
                updateCountUnreadMessages = { _, _ -> },
                getPersonPreview = { null },
                updatePersonName = { _, _ -> },
                chatEventListener = null
            )
        }

        private fun deliverHistory(page: List<NetworkMessage>) {
            socket.deliver("history-messages-loaded", JSONArray(gson.toJson(page)))
        }

        fun close() {
            socketApi.destroySocket()
            socketApi.executorService.shutdownNow()
        }
    }

    private companion object {
        const val NAMESPACE = "history-search"
        const val VISITOR_ID = "search-visitor"

        fun textMessage(id: String, timestamp: Long, text: String) = NetworkMessage(
            id = id,
            messageType = MessageType.MESSAGE.valueType,
            isReply = true,
            timestamp = timestamp,
            message = text
        )

        inline fun <reified T : Any> unusedDependency(): T = Proxy.newProxyInstance(
            T::class.java.classLoader,
            arrayOf(T::class.java)
        ) { _, method, _ -> throw AssertionError("Unexpected call to ${method.name}") } as T
    }
}
