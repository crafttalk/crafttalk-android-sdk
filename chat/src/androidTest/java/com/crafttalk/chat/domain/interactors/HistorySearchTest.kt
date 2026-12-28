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
import com.crafttalk.chat.domain.entity.message.NetworkAction
import com.crafttalk.chat.domain.entity.message.NetworkBodySearch
import com.crafttalk.chat.domain.entity.message.NetworkMessage
import com.crafttalk.chat.domain.entity.message.NetworkSearch
import com.crafttalk.chat.domain.entity.tags.StrongTag
import com.crafttalk.chat.domain.repository.IPersonRepository
import com.crafttalk.chat.domain.repository.IVisitorRepository
import com.crafttalk.chat.domain.transfer.TransferFileInfo
import com.crafttalk.chat.requireKnownIssueRun
import com.crafttalk.chat.utils.AuthType
import com.crafttalk.chat.utils.ChatParams
import com.crafttalk.chat.utils.ClickableLinkMode
import com.google.gson.Gson
import java.lang.reflect.Proxy
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.yield
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Call
import retrofit2.Response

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

    @Test
    fun missingHistoryRestoresOutgoingChannelIdAndCountsOnlyStrictlyNewerRows() = loadMissingMatch(false)

    @Test
    fun firstMatchGetsItsScrollPositionAfterLoadingMissingHistory() {
        requireKnownIssueRun("Первый результат возвращается без позиции после подгрузки истории")
        loadMissingMatch(true)
    }

    private fun loadMissingMatch(checkReturnedPosition: Boolean) = withSearch {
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
        if (checkReturnedPosition) assertEquals(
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

    @Test
    fun navigatingToTheLastCachedMatchLoadsTheNextPageWithoutMovingTheSelection() = withSearch {
        val recent = textMessage("first", 500, "Заказ принят")
        val middle = textMessage("second", 400, "Заказ в работе")
        val oldest = textMessage("third", 200, "Заказ создан")
        cache(recent, middle)
        searchResults["заказ"] = listOf(recent, middle, oldest)
        historyPages[400] = listOf(textMessage("between", 300, "Изменение"), oldest)
        historyPages[200] = emptyList()

        assertEquals(0, interactor.preloadMessages("заказ") {}?.scrollPosition)
        assertTrue(historyRequests.isEmpty())
        assertEquals("second", interactor.onSearchTopClick()?.id)
        assertEquals(listOf(400L, 200L), historyRequests)
        val third = interactor.onSearchTopClick()
        assertEquals("third", third?.id)
        assertEquals(3, third?.scrollPosition)
        assertNull(interactor.onSearchTopClick())
        assertEquals("second", interactor.onSearchBottomClick()?.id)
        assertEquals(listOf("заказ"), searchRequests)
    }

    @Test
    fun historyRestoresQuotesActionsAndStrongestDeliveryStatusAndFiltersCommands() = withSearch {
        val recent = textMessage("current", 600, "Заказ")
        val question = textMessage("question", 200, "<strong>Заказ</strong>").copy(
            actions = listOf(NetworkAction("a", "Да"), NetworkAction("b", "Нет")))
        val reply = textMessage("server", 300, "Да").copy(
            isReply = false, idFromChannel = "local", replyToMessage = question)
        val selection = reply.copy(id = "selection", idFromChannel = "selection", selectedAction = "b", message = null)
        val receipt = reply.copy(id = "receipt", message = null, parentMessageId = "local",
            messageType = MessageType.RECEIVED_BY_OPERATOR.valueType)
        val late = receipt.copy(id = "late", messageType = MessageType.RECEIVED_BY_MEDIATOR.valueType)
        val join = textMessage("join", 250, "").copy(messageType = MessageType.CONNECTED_OPERATOR.valueType,
            operatorName = "Анна")
        val command = reply.copy(id = "command", idFromChannel = "command", message = "/start")
        cache(recent)
        searchResults["заказ"] = listOf(recent, question)
        historyPages[600] = listOf(question, question, join, reply, receipt, late, selection, command)
        historyPages[200] = emptyList()

        assertEquals("current", interactor.preloadMessages("заказ") {}?.id)
        assertEquals(listOf("current", "local", "join", "question"), dao.getAllMessages().map { it.id })
        val stored = requireNotNull(dao.getMessageById("local"))
        assertEquals(MessageType.RECEIVED_BY_OPERATOR.valueType, stored.messageType)
        assertEquals("question", stored.repliedMessageId)
        assertEquals("Заказ", stored.repliedMessageText)
        assertEquals(listOf(StrongTag(0, 4)), stored.repliedTextSpanStructureList)
        assertEquals("Анна", dao.getMessageById("join")?.operatorName)
        assertEquals("b", dao.getMessageById("question")?.actions?.single { it.isSelected }?.actionId)
        assertEquals(3, interactor.onSearchTopClick()?.scrollPosition)
    }

    @Test
    fun pendingInsertsShiftOnlyOlderResultsAndCommittedPositionsAreRecomputed() = withSearch {
        val first = textMessage("first", 300, "Заявка")
        val last = textMessage("last", 100, "Заявка")
        cache(first, last)
        searchResults["заявка"] = listOf(first, last)
        interactor.preloadMessages("заявка") {}
        val pending = requireNotNull(dao.getMessageById("first")).copy(id = "new", timestamp = 200)
        interactor.updateMessagePosition(listOf(pending))
        assertEquals(listOf(0, 2), interactor.getAllSearchedItems().map { it.scrollPosition })
        dao.insertMessage(pending)
        interactor.updateMessagePosition(null)
        assertEquals(listOf(0, 2), interactor.getAllSearchedItems().map { it.scrollPosition })
        assertEquals(2, interactor.onSearchTopClick()?.scrollPosition)
        assertEquals("last", interactor.preloadMessages("заявка") {}?.id)
        assertEquals(listOf("заявка"), searchRequests)
    }

    @Test
    fun multiPageHistoryStopsAtBoundaryAndReplacesOnlyThePreviousAnnouncement() = withSearch {
        cache(textMessage("previous", 50, "Старое").copy(messageType = MessageType.INFO_MESSAGE.valueType))
        ChatParams.glueMessage = "Новое объявление"
        historyPages[500] = listOf(textMessage("recent", 400, "Недавнее"), textMessage("middle", 300, "Середина"))
        historyPages[300] = listOf(textMessage("boundary", 200, "Начало"), textMessage("older", 100, "Вне диапазона"))
        loadHistory(500, 200)
        assertEquals(listOf(500L, 300L), historyRequests)
        val rows = dao.getAllMessages()
        assertEquals(listOf("recent", "middle", "boundary"), rows.drop(1).map { it.id })
        assertEquals(MessageType.INFO_MESSAGE.valueType, rows.first().messageType)
        assertEquals("Новое объявление", rows.first().message)
        assertEquals(401L, rows.first().timestamp)
    }

    @Test
    fun repeatedHistoryRepairsOnlyMissingDimensionsAndDoesNotDuplicatePhotos() = withSearch {
        fun photo(id: String) = textMessage(id, 100, "").copy(
            attachmentName = null, attachmentType = "IMAGE", attachmentUrl = "/photos/$id.png")
        val page = listOf(photo("missing"), photo("known"), photo("invalid"))
        historyPages[500] = page
        loadHistory(500)
        dao.updateSizeMessage("known", 10, 20)
        historyPages[500] = page
        loadHistory(500) { if (it.id == "invalid") TransferFileInfo(height = 0, width = 25)
            else TransferFileInfo(height = 30, width = 40) }
        assertEquals(3, dao.getAllMessages().size)
        val restored = requireNotNull(dao.getMessageById("missing"))
        assertEquals("missing.png", restored.attachmentName)
        assertEquals(30, restored.height)
        assertEquals(40, restored.width)
        assertEquals(10, dao.getMessageById("known")?.height)
        assertEquals(20, dao.getMessageById("known")?.width)
        assertNull(dao.getMessageById("invalid")?.width)
    }

    @Test
    fun markdownAttachmentsPreserveOrderAndOrdinaryHyperlinksRemainText() = withSearch {
        val link = """<a href="https://example.test/help">Помощь</a>"""
        val files = """<a href="/files/a.PDF">Счёт</a> <a href="/files/b.zip">Архив</a>"""
        historyPages[500] = listOf(textMessage("files", 100, files), textMessage("help", 200, link))
        val rows = loadHistory(500)
        val attachments = rows.filter { it.attachmentUrl != null }
        assertEquals(listOf("Счёт", "Архив"), attachments.map { it.attachmentName })
        assertEquals(listOf("/files/a.PDF", "/files/b.zip"), attachments.map { it.attachmentUrl })
        assertEquals(2, attachments.map { it.id }.distinct().size)
        assertEquals("Помощь", dao.getMessageById("help")?.message)
        assertEquals(3, dao.getAllMessages().size)
    }

    @Test
    fun disabledGreetingIsFilteredAndEnabledGreetingReplacesEarlierOne() = withSearch {
        val greeting = textMessage("new", 200, "Привет").copy(messageType = MessageType.INITIAL_MESSAGE.valueType)
        ChatParams.showInitialMessage = false
        historyPages[500] = listOf(greeting, textMessage("normal", 300, "Вопрос"))
        assertEquals(listOf("normal"), loadHistory(500).map { it.id })
        cache(greeting.copy(id = "previous"))
        ChatParams.showInitialMessage = true
        historyPages[500] = listOf(greeting)
        loadHistory(500)
        assertEquals(listOf("normal", "new"), dao.getAllMessages().map { it.id })
    }

    @Test
    fun fileOnlySearchResultsDoNotCreatePhantomTextMatches() = withSearch {
        val file = textMessage("invoice", 300, "").copy(
            attachmentName = "счёт.pdf", attachmentUrl = "/invoice", attachmentType = "FILE"
        )
        val text = textMessage("answer", 200, "Ваш счёт готов")
        cache(text)
        searchResults["pdf"] = listOf(file)
        assertNull(interactor.preloadMessages("pdf") {})
        assertTrue(interactor.getAllSearchedItems().isEmpty())
        interactor.updateMessagePosition(null)
        searchResults["счёт"] = listOf(text, file)
        val match = requireNotNull(interactor.preloadMessages("счёт") {})
        assertEquals("answer", match.id)
        assertEquals(1, match.allCount)
        assertEquals(0, match.scrollPosition)
        assertNull(interactor.onSearchBottomClick())
        assertNull(interactor.onSearchTopClick())
    }

    @Test
    fun historyMatchesReceiptsByChannelIdEvenWhenTheReceiptArrivesFirst() = withSearch {
        val sent = textMessage("remote-a", 100, "Первое").copy(isReply = false, idFromChannel = "a")
        val pending = sent.copy(id = "remote-b", idFromChannel = "b", timestamp = 200, message = "Второе")
        val receipt = sent.copy(id = "receipt", message = null, parentMessageId = "a",
            messageType = MessageType.RECEIVED_BY_MEDIATOR.valueType)
        historyPages[500] = listOf(receipt, pending, receipt, sent)
        loadHistory(500)
        assertEquals(2, dao.getAllMessages().size)
        assertEquals(MessageType.RECEIVED_BY_MEDIATOR.valueType, dao.getMessageById("a")?.messageType)
        assertEquals(MessageType.MESSAGE.valueType, dao.getMessageById("b")?.messageType)
    }

    @Test
    fun clearingHistoryRemovesPositionsAndAllowsFreshDataWithTheSameId() = withSearch {
        cache(textMessage("first", 100, "Старое"), textMessage("last", 200, "Последнее"))
        assertEquals(100L, repository.getTimestampMessageById("first"))
        assertEquals(1, repository.getCountMessagesInclusiveTimestamp(100))
        assertEquals(2, repository.getCountMessagesInclusiveTimestamp(200))
        repository.removeAllMessages()
        assertNull(repository.getTimestampMessageById("first"))
        assertEquals(0, repository.getCountMessagesInclusiveTimestamp(100))
        historyPages[500] = listOf(textMessage("first", 300, "Новое"))
        loadHistory(500)
        assertEquals("Новое", dao.getAllMessages().single().message)
        assertEquals(300L, repository.getTimestampMessageById("first"))
    }

    @Test fun genuineEmptyPageMarksHistoryCompleteAndReleasesListener() = withSearch {
        historyPages[400] = emptyList()
        assertTrue(loadHistory(400).isEmpty())
        assertEquals(listOf(true), completed)
        assertEquals(0, listeners())
    }

    @Test fun timeoutMustNotBeReportedAsTheEndOfHistory() = withSearch {
        requireKnownIssueRun("Таймаут ошибочно помечает историю загруженной")
        timeoutAt(400)
        loadHistory(400)
        assertTrue("Timeout reported as a complete history: $completed", true !in completed)
    }

    @Test fun afterTimeoutLateResponseIsIgnoredAndRetryLoadsOnlyFreshRows() = withSearch {
        cache(textMessage("cached", 400, "На устройстве"))
        timeoutAt(400)
        assertTrue(loadHistory(400).isEmpty())
        assertEquals(0, listeners())
        deliverLate(textMessage("late", 200, "Устаревший ответ"))
        historyPages[400] = listOf(textMessage("fresh", 300, "Свежий ответ"))
        loadHistory(400)
        assertEquals(listOf(400L, 400L), historyRequests)
        assertEquals(listOf("cached", "fresh"), dao.getAllMessages().map { it.id })
        assertEquals(0, listeners())
    }

    @Test fun retryMustNotConsumeLateRowsOutsideItsRequestedTimeRange() = withSearch {
        requireKnownIssueRun("Новый запрос истории принимает опоздавший ответ предыдущего запроса")
        timeoutAt(500)
        loadHistory(500)
        intercept = {
            deliverHistory(listOf(textMessage("stale", 450, "Опоздавший ответ")))
            deliverLate(textMessage("wanted", 150, "Нужная страница"))
        }
        loadHistory(200)
        assertEquals(listOf("wanted"), dao.getAllMessages().map { it.id })
    }

    @Test fun disconnectedSecondPageCanBeRetriedWithoutLosingOrDuplicatingTheFirst() = withSearch {
        val recent = textMessage("recent", 300, "Третье")
        val middle = textMessage("middle", 200, "Второе")
        val oldest = textMessage("oldest", 100, "Первое")
        historyPages[400] = listOf(recent, middle)
        timeoutAt(200, disconnect = true)
        loadHistory(400, 100)
        assertEquals(listOf("recent", "middle"), dao.getAllMessages().map { it.id })
        assertEquals(listOf(false), completed)
        reconnect()
        historyPages[400] = listOf(recent, middle)
        historyPages[200] = listOf(oldest)
        loadHistory(400, 100)
        assertEquals(listOf(400L, 200L, 400L, 200L), historyRequests)
        assertEquals(listOf("recent", "middle", "oldest"), dao.getAllMessages().map { it.id })
    }

    @Test fun malformedHistoryMustNotEscapeTheSocketHandler() = withSearch {
        requireKnownIssueRun("Повреждённая история вызывает необработанное исключение в сокете")
        ChatParams.uploadPoolMessagesTimeout = 250
        intercept = { deliverMalformedHistory() }
        loadHistory(400)
        assertTrue("Unhandled history errors: $errors", errors.isEmpty())
        assertTrue(dao.getAllMessages().isEmpty())
    }

    @Test fun concurrentHistoryRequestsMustNotConsumeEachOthersResponses() = withSearch {
        requireKnownIssueRun("Один ответ истории попадает в два параллельных запроса")
        val started = Channel<Long>(Channel.UNLIMITED)
        intercept = { started.trySend(historyRequests.last()) }
        coroutineScope {
            val first = async { loadHistory(500) }
            assertEquals(500L, started.receive())
            val second = async { loadHistory(200) }
            assertEquals(200L, started.receive())
            deliverHistory(listOf(textMessage("older", 100, "Ранний ответ")))
            yield()
            deliverLate(textMessage("newer", 400, "Поздний ответ"))
            assertEquals(listOf("newer"), first.await().map { it.id })
            assertEquals(listOf("older"), second.await().map { it.id })
        }
    }

    @Test fun metadataFailureDoesNotPartiallyWriteHistoryAndRetryRecovers() = withSearch {
        val page = listOf(textMessage("a", 100, "А"), textMessage("b", 200, "Б"))
        historyPages[400] = page
        loadHistory(400) { if (it.id == "b") throw java.io.IOException("metadata offline") else null }
        assertTrue(dao.getAllMessages().isEmpty())
        historyPages[400] = page
        loadHistory(400)
        assertEquals(listOf("b", "a"), dao.getAllMessages().map { it.id })
    }

    private fun withSearch(scenario: suspend TestChat.() -> Unit) = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, ChatDatabase::class.java).build()
        val timeout = ChatParams.uploadPoolMessagesTimeout
        val locale = ChatParams.locale
        val authMode = ChatParams.authMode
        val namespace = ChatParams.urlChatNameSpace
        val phonePatterns = ChatParams.phonePatterns
        val clickableLinkMode = ChatParams.clickableLinkMode
        val glueMessage = ChatParams.glueMessage
        val showInitialMessage = ChatParams.showInitialMessage
        try {
            ChatParams.locale = Locale.US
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
                    assertTrue("Unhandled socket errors: ${chat.errors}", chat.errors.isEmpty())
                } finally {
                    chat.close()
                }
            }
        } finally {
            ChatParams.uploadPoolMessagesTimeout = timeout
            ChatParams.locale = locale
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
        val completed = mutableListOf<Boolean>()
        val errors = mutableListOf<Throwable>()
        // The socket may keep waiting after a repository timeout. Cancel those waiters at teardown.
        private val socketJob = SupervisorJob(scope.coroutineContext[Job])
        var intercept: (() -> Unit)? = null

        fun timeoutAt(time: Long, disconnect: Boolean = false) {
            ChatParams.uploadPoolMessagesTimeout = 500
            intercept = {
                assertEquals(time, historyRequests.last())
                if (disconnect) socket.disconnect()
                intercept = null
            }
        }

        fun deliverMalformedHistory() { socket.deliver("history-messages-loaded", "[{broken") }
        fun reconnect() { socket.connect() }
        fun listeners() = socket.listeners("history-messages-loaded").size
        fun deliverLate(message: NetworkMessage) {
            socket.listeners("history-messages-loaded").forEach { it.call(JSONArray(gson.toJson(listOf(message)))) }
        }

        private val visitor = Visitor(VISITOR_ID, "token", "Test", "Visitor", null, null, null, null)
        private val gson = Gson()
        private val socket: ScriptedAuthSocket = ScriptedAuthSocket(
            namespace = NAMESPACE,
            onOutgoingEvent = request@{ event, args ->
                assertEquals("history-messages-requested", event)
                val timestamp = args[0] as Long
                historyRequests.add(timestamp)
                if (!historyPages.containsKey(timestamp)) {
                    intercept?.let { it(); return@request }
                }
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
            viewModelScope = CoroutineScope(scope.coroutineContext + socketJob +
                CoroutineExceptionHandler { _, error -> errors.add(error) }),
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
        val repository = MessageRepository(context, dao, socketApi, messageApi)
        val interactor = SearchInteractor(
            VisitorInteractor(object : IVisitorRepository by unusedDependency<IVisitorRepository>() {
                override fun getVisitorFromClient() = visitor
            }),
            PersonInteractor(object : IPersonRepository by unusedDependency<IPersonRepository>() {
                override suspend fun updatePersonName(personId: String?, currentPersonName: String?) = Unit
            }),
            repository
        )

        suspend fun loadHistory(
            end: Long,
            start: Long? = null,
            metadata: (NetworkMessage) -> TransferFileInfo? = { null }
        ) = repository.uploadMessages(
            uuid = VISITOR_ID, startTime = start, endTime = end, updateReadPoint = { false },
            syncMessagesAcrossDevices = {}, allMessageLoaded = { completed.add(true) }, notAllMessageLoaded = { completed.add(false) },
            getPersonPreview = { null }, getFileInfo = { _, message -> metadata(message) },
            updateSearchMessagePosition = {}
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

        fun deliverHistory(page: List<NetworkMessage>) {
            socket.deliver("history-messages-loaded", JSONArray(gson.toJson(page)))
        }

        fun close() {
            socketJob.cancel()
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
