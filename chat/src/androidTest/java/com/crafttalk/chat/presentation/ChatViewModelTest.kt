package com.crafttalk.chat.presentation

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import androidx.lifecycle.viewModelScope
import androidx.paging.DataSource
import androidx.test.platform.app.InstrumentationRegistry
import com.crafttalk.chat.R
import com.crafttalk.chat.data.local.db.entity.MessageEntity
import com.crafttalk.chat.domain.entity.auth.Visitor
import com.crafttalk.chat.domain.entity.file.File as Attachment
import com.crafttalk.chat.domain.entity.file.TypeDownloadProgress
import com.crafttalk.chat.domain.entity.file.TypeFile
import com.crafttalk.chat.domain.entity.file.TypeUpload
import com.crafttalk.chat.domain.entity.internet.InternetConnectionState
import com.crafttalk.chat.domain.entity.message.MessageType
import com.crafttalk.chat.domain.entity.message.NetworkMessage
import com.crafttalk.chat.domain.entity.message.NetworkSearch
import com.crafttalk.chat.domain.interactors.*
import com.crafttalk.chat.domain.repository.*
import com.crafttalk.chat.domain.transfer.TransferFileInfo
import com.crafttalk.chat.presentation.model.DefaultMessageItem
import com.crafttalk.chat.utils.*
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class ChatViewModelTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val launched = mutableListOf<Intent>()
    private val context = object : ContextWrapper(instrumentation.targetContext) {
        override fun startActivity(intent: Intent, options: Bundle?) { launched.add(intent) }
    }
    private val previousMode = ChatParams.authMode
    private val previousPatterns = ChatParams.phonePatterns
    private val previousLinks = ChatParams.clickableLinkMode
    private val previousHeaders = ChatParams.visitorHeaders
    private val previousFields = ChatParams.addedFieldsForRegistrationVisitor
    private var registered: Visitor? = null
    private val auth = Login()
    private val uploads = Transfers()
    private val state = ChatState()
    private val messages = Messages()
    private lateinit var model: ChatViewModel

    @Before fun createModel() {
        ChatParams.authMode = AuthType.AUTH_WITHOUT_FORM
        ChatParams.phonePatterns = emptyArray()
        ChatParams.clickableLinkMode = ClickableLinkMode.ALL
        val visitors = VisitorInteractor(object : IVisitorRepository by unused<IVisitorRepository>() {
            override fun getVisitorFromDataStore() = registered
            override fun saveVisitor(visitor: Visitor) { registered = visitor }
            override fun getVisitorFromClient() = Visitor("reader", "token", "A", "B", null, null, null, null)
        })
        val people = PersonInteractor(unused())
        val condition = ConditionInteractor(state)
        model = ChatViewModel(
            AuthInteractor(auth, visitors, condition, people, NotificationInteractor(unused(), visitors)),
            MessageInteractor(messages, state, visitors, people),
            SearchInteractor(visitors, people, messages),
            FileInteractor(uploads, messages, visitors),
            condition,
            FeedbackInteractor(object : IFeedbackRepository {
                override fun giveFeedbackOnOperator(countStars: Int?, finishReason: String?, dialogID: String?) {
                    messages.events.add("score:$countStars:$finishReason:$dialogID")
                }
            }),
            ConfigurationInteractor(object : IConfigurationRepository {
                override fun getConfiguration() = null
            }),
            context
        )
    }

    @After fun tearDown() {
        if (::model.isInitialized) runBlocking { model.viewModelScope.coroutineContext.job.cancelAndJoin() }
        ChatParams.visitorHeaders = previousHeaders
        ChatParams.addedFieldsForRegistrationVisitor = previousFields
        ChatParams.authMode = previousMode
        ChatParams.phonePatterns = previousPatterns
        ChatParams.clickableLinkMode = previousLinks
    }

    // Wait for the model's IO jobs and for posted LiveData updates on the main thread.
    private fun settle() {
        runBlocking {
            withTimeout(5000) {
                val scope = model.viewModelScope.coroutineContext.job
                while (scope.children.any()) scope.children.toList().joinAll()
            }
        }
        instrumentation.waitForIdleSync()
    }

    @Test fun readingAdvancesOnlyOnceAndPersistsTheUpdatedUnreadCount() {
        assertEquals(ChatStatus.ON_CHAT_SCREEN_FOREGROUND_APP, state.status)
        assertEquals(3, model.initialLoadKey)
        assertEquals(100L, model.currentReadMessageTime)
        model.readMessage(null)
        model.readMessage(DefaultMessageItem("old", 99))
        model.readMessage(DefaultMessageItem("new", 120))
        model.readMessage(DefaultMessageItem("new", 120))
        model.readMessage(DefaultMessageItem("older", 110))
        settle()
        assertEquals(listOf("new"), messages.read)
        assertEquals(listOf(120L), messages.countRequests)
        assertEquals(2, model.countUnreadMessages.value)
        model.onStop()
        assertEquals(120L, state.savedTimestamp)
        assertEquals(2, state.savedCount)
    }

    @Test fun stoppingBeforeUnreadCountLoadsDoesNotOverwriteStoredCount() {
        model.onStop()
        assertEquals(100L, state.savedTimestamp)
        assertNull(state.savedCount)
    }

    @Test fun connectionEventsReachBothUiAndClientInOrder() {
        val events = mutableListOf<String>()
        model.clientInternetConnectionListener = object : ChatInternetConnectionListener {
            override fun connect() { events.add("connected") }
            override fun failConnect() { events.add("failed") }
            override fun lossConnection() { events.add("lost") }
            override fun reconnect() { events.add("reconnected") }
        }
        fun checkState(expected: InternetConnectionState) {
            settle()
            assertEquals(expected, model.internetConnectionState.value)
        }
        state.listener.failConnect()
        checkState(InternetConnectionState.NO_INTERNET)
        state.listener.connect()
        checkState(InternetConnectionState.HAS_INTERNET)
        state.listener.lossConnection()
        checkState(InternetConnectionState.NO_INTERNET)
        state.listener.reconnect()
        checkState(InternetConnectionState.RECONNECT)
        assertEquals(listOf("failed", "connected", "lost", "reconnected"), events)
    }

    @Test fun mergePromptGivesWayToProgressAndBothDisappearOnCompletion() {
        fun checkVisibility(button: Boolean, progress: Boolean) {
            settle()
            assertEquals(button, model.mergeHistoryBtnVisible.value)
            assertEquals(progress, model.mergeHistoryProgressVisible.value)
        }
        model.mergeHistoryListener.showDialog()
        checkVisibility(true, false)
        model.mergeHistoryListener.startMerge()
        checkVisibility(false, true)
        model.mergeHistoryListener.endMerge()
        checkVisibility(false, false)
    }

    @Test fun searchCancelsStaleQueryNavigatesBothWaysAndClearsSelection() {
        val started = mutableListOf<String>()
        model.onSearchClick("obsolete") { started.add("obsolete") }
        model.onSearchClick("  кот  ") { started.add("кот") }
        settle()
        assertEquals(listOf("кот"), started)
        assertEquals(listOf("кот"), messages.queries)
        fun checkMatch(position: Int, scroll: Int) {
            val item = requireNotNull(model.searchScrollToPosition.value)
            assertEquals(position, item.searchPosition)
            assertEquals(scroll, item.scrollPosition)
            assertEquals(true, model.showSearchNavigate.value)
            assertEquals(position == 1, model.enabledSearchTop.value)
            assertEquals(position == 2, model.enabledSearchBottom.value)
            assertEquals(context.getString(R.string.com_crafttalk_chat_coincidence, position, 2),
                model.searchCoincidenceText.value)
        }
        checkMatch(1, 3)
        model.onSearchBottomClick()
        settle()
        checkMatch(1, 3)
        model.onSearchTopClick()
        settle()
        checkMatch(2, 8)
        model.onSearchTopClick()
        settle()
        checkMatch(2, 8)
        model.onSearchBottomClick()
        settle()
        checkMatch(1, 3)
        model.onSearchClick("") { started.add("empty") }
        settle()
        assertEquals(listOf("кот"), started)
        assertEquals("", model.searchCoincidenceText.value)
        assertNull(model.searchScrollToPosition.value)
        assertEquals(false, model.showSearchNavigate.value)
        assertEquals(false, model.enabledSearchTop.value)
        assertEquals(false, model.enabledSearchBottom.value)
    }

    @Test fun missingSearchResultShowsLocalizedHintWithoutNavigation() {
        model.onSearchClick("нет") {}
        settle()
        assertEquals(context.getString(R.string.com_crafttalk_chat_coincidence_not_found),
            model.searchCoincidenceText.value)
        assertNull(model.searchScrollToPosition.value)
        assertEquals(false, model.showSearchNavigate.value)
    }

    @Test fun replySelectionResolvesPositionAndSendingPreservesParentId() {
        model.selectReplyMessage("original")
        settle()
        assertEquals(7, model.replyMessagePosition.value)
        model.sendMessage("Ответ", "original")
        model.selectReplyMessage("missing")
        settle()
        assertNull(model.replyMessagePosition.value)
        assertEquals(listOf("Ответ" to "original"), messages.sent)
    }

    @Test fun cachedDocumentOpensWithoutStartingADownload() {
        context.initializeChatTheme()
        val cached = File.createTempFile("vm_", ".pdf", context.filesDir)
        try {
            model.downloadOrOpenDocument("vm", cached.name.removePrefix("vm_"), "/document")
            settle()
            assertEquals(cached to true, model.openDocument.value)
            assertTrue(messages.progress.isEmpty())
        } finally {
            cached.delete()
        }
    }

    @Test fun failedDownloadResetsProgressAndReportsFailureWithoutAFile() {
        model.downloadOrOpenDocument("failed-download", "bill.pdf", "/bill")
        settle()
        assertEquals(listOf(TypeDownloadProgress.DOWNLOADING, TypeDownloadProgress.NOT_DOWNLOADED),
            messages.progress)
        assertEquals(null to false, model.openDocument.value)
    }

    @Test fun imageAndGifOpenWithTheirOwnTypeNameAndUrl() {
        model.openImage("first.png", "/first") { _, _, _ -> fail("Unexpected download") }
        model.openGif("second.gif", "/second") { _, _, _ -> fail("Unexpected download") }
        assertEquals(listOf("first.png", "second.gif"), launched.map { it.getStringExtra("imageName") })
        assertEquals(listOf("/first", "/second"), launched.map { it.getStringExtra("url") })
        assertEquals(listOf(TypeFile.IMAGE.name, TypeFile.GIF.name), launched.map { it.getStringExtra("typeFile") })
        assertTrue(launched.all { it.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0 })
    }

    @Test fun firstRegistrationShowsFormAndRetryReusesVisitorAfterFailure() {
        context.initializeChatTheme()
        ChatParams.authMode = AuthType.AUTH_WITH_FORM
        ChatParams.addedFieldsForRegistrationVisitor = hashMapOf("department" to "support")
        model.onStartChatView(null)
        settle()
        assertEquals(DisplayableUIObject.FORM_AUTH, model.displayableUIObject.value)
        assertTrue(auth.visitors.isEmpty())
        model.registration("Анна", "Орлова", "79991234567")
        settle()
        val visitor = auth.visitors.single()
        assertEquals("Анна", visitor.firstName)
        assertEquals("Орлова", visitor.lastName)
        assertEquals("79991234567", visitor.phone)
        assertEquals("support", visitor.getJsonObject().getString("department"))
        assertEquals(visitor.uuid, ChatParams.visitorUuid)
        assertEquals(DisplayableUIObject.WARNING, model.displayableUIObject.value)
        auth.allowLogin = true
        model.reload()
        settle()
        assertEquals(listOf(visitor.uuid, visitor.uuid), auth.visitors.map { it.uuid })
        assertNotNull(model.uploadMessagesForUser.value)
        auth.events.synchronized()
        settle()
        assertEquals(DisplayableUIObject.CHAT, model.displayableUIObject.value)
    }

    @Test fun operatorEventsChangeTypingStatusFeedbackAndClosedChatNotice() {
        context.initializeChatTheme()
        auth.allowLogin = true
        model.onStartChatView(null)
        settle()
        val listener = auth.events
        listener.operatorStartWriteMessage()
        settle()
        assertEquals(DisplayableUIObject.OPERATOR_START_WRITE_MESSAGE, model.displayableUIObject.value)
        listener.operatorStopWriteMessage()
        listener.setUserTypingInterval(2500)
        listener.setUserTyping(false)
        listener.showUploadHistoryBtn()
        settle()
        assertEquals(DisplayableUIObject.OPERATOR_STOP_WRITE_MESSAGE, model.displayableUIObject.value)
        assertEquals(2500, model.userTypingInterval)
        assertFalse(model.userTyping)
        assertEquals(true, model.mergeHistoryBtnVisible.value)
        listener.finishDialog("dialog-1")
        settle()
        assertEquals("dialog-1", model.dialogID1)
        assertEquals(true, model.feedbackContainerVisible.value)
        listener.updateDialogScore()
        settle()
        assertEquals(DisplayableUIObject.CLOSE_FEEDBACK_CONTAINER, model.displayableUIObject.value)
        listener.setChatStateClosed(true, "Перерыв")
        settle()
        assertTrue(model.chatIsClosed)
        assertEquals("Перерыв", model.chatClosedMessage)
        assertEquals(DisplayableUIObject.CHATCLOSED, model.displayableUIObject.value)
    }

    @Test fun cancellingSearchReplacesSearchPagingWithNormalHistory() {
        model.onSearchClick("кот") {}
        settle()
        val selected = requireNotNull(model.searchScrollToPosition.value)
        val results = model.uploadSearchMessages("кот", selected)
        model.onSearchCancel()
        settle()
        assertNull(model.searchText)
        assertNull(model.searchScrollToPosition.value)
        assertEquals(false, model.showSearchNavigate.value)
        assertEquals("", model.searchCoincidenceText.value)
        assertNotSame(results, requireNotNull(model.uploadMessagesForUser.value))
        assertEquals(2, messages.pageRequests)
    }

    @Test fun mixedUploadBatchReportsEachResultOnMainAndContinuesAfterRejection() {
        val events = mutableListOf<String>()
        val threads = mutableListOf<Looper?>()
        model.uploadFileListener = object : UploadFileListener {
            override fun successUpload() {
                events.add("ok")
                threads.add(Looper.myLooper())
            }
            override fun failUpload(message: String, type: TypeFailUpload) {
                events.add(type.name)
                threads.add(Looper.myLooper())
            }
        }
        fun file(name: String) = Attachment(Uri.parse("content://test/$name"), TypeFile.FILE)
        model.sendFiles(listOf(file("large"), file("accepted")))
        settle()
        model.sendFile(file("last"))
        settle()
        assertEquals(listOf("large", "accepted", "last"), uploads.names)
        assertEquals(listOf("LARGE", "ok", "ok"), events)
        assertTrue(threads.all { it === Looper.getMainLooper() })
    }

    @Test fun missingHistoryCompletesExplicitRefreshWithoutNetworkRequest() {
        var completions = 0
        model.uploadOldMessages({ completions++ }, executeAnyway = true)
        settle()
        assertEquals(1, completions)
        assertFalse(model.isAllHistoryLoaded)
    }

    @Test fun actionsAndMediaUpdatesUseTheSelectedMessageAndButtonIds() {
        model.selectAction("m1", "pay")
        model.selectButton("m2", "accept", "b1")
        model.selectButtonInWidget("confirm")
        model.updateData("photo", 120, 80)
        settle()
        assertEquals(listOf("action:m1:pay", "button:m2:accept:b1", "size:photo:120:80", "widget:confirm"),
            messages.events.sorted())
    }

    @Test fun typingStopAndScorelessClosureAreDistinctFromARating() {
        model.sendServiceMessageUserIsTypingText("черновик")
        settle()
        model.sendServiceMessageUserStopTypingText()
        settle()
        model.giveFeedbackOnOperator(4, null, "dialog")
        settle()
        model.giveFeedbackOnOperator(null, "CLOSED_BY_CLIENT", null)
        settle()
        assertEquals(listOf("typing:черновик", "stop", "score:4:null:dialog", "score:null:CLOSED_BY_CLIENT:null"),
            messages.events)
    }

    @Test fun historyStopsAtTheLastPageUnlessRefreshIsForced() {
        state.hasHistory = true
        var completed = 0
        fun load(force: Boolean = false) {
            model.uploadOldMessages({ completed++ }, executeAnyway = force)
            settle()
        }
        load()
        assertFalse(model.isAllHistoryLoaded)
        messages.lastPage = true
        load()
        assertTrue(model.isAllHistoryLoaded)
        load()
        assertEquals(2, completed)
        load(true)
        assertEquals(3, completed)
        assertEquals(listOf(50L, 40L, 30L), messages.historyEnds)
    }

    @Test fun reconnectSyncFetchesOnlyNewerRowsAndRestoresFirstUnreadPosition() {
        context.initializeChatTheme()
        state.hasHistory = true
        auth.allowLogin = true
        model.onStartChatView(null)
        settle()
        runBlocking { auth.synchronize() }
        settle()
        assertEquals(listOf("sync:201:0", "names", "merge"), messages.events)
        assertEquals(2, model.initialLoadKey)
        assertEquals(160L, model.currentReadMessageTime)
        assertEquals(listOf("new"), messages.read)
        assertEquals(DisplayableUIObject.SYNCHRONIZATION, model.displayableUIObject.value)
    }

    private class Login : IAuthRepository by unused<IAuthRepository>() {
        val visitors = mutableListOf<Visitor>()
        lateinit var synchronize: suspend () -> Unit
        var allowLogin = false
        lateinit var events: ChatEventListener
        override fun logIn(
            visitor: Visitor, successAuthUi: () -> Unit, failAuthUi: () -> Unit,
            successAuthUx: suspend () -> Unit, failAuthUx: suspend () -> Unit, sync: suspend () -> Unit,
            updateCurrentReadMessageTime: (List<Pair<String, Long>>) -> Unit,
            updateCountUnreadMessages: (Int, Boolean) -> Unit, getPersonPreview: suspend (String) -> String?,
            updatePersonName: suspend (String?, String?) -> Unit, chatEventListener: ChatEventListener?
        ) {
            synchronize = sync
            visitors.add(visitor)
            events = requireNotNull(chatEventListener)
            if (allowLogin) successAuthUi() else failAuthUi()
        }
    }

    private class Transfers : IFileRepository by unused<IFileRepository>() {
        val names = CopyOnWriteArrayList<String>()
        override fun uploadFile(visitor: Visitor, file: Attachment, type: TypeUpload, handleUploadFile: (Int, String) -> Unit) {
            val name = requireNotNull(file.uri.lastPathSegment)
            names.add(name)
            handleUploadFile(if (name == "large") 413 else 200, "")
        }
        override suspend fun downloadDocument(
            documentUrl: String, documentFile: File, alternativeFile: File,
            downloadedSuccess: suspend () -> Unit, downloadedFail: () -> Unit
        ) = downloadedFail()
    }

    private class ChatState : IConditionRepository by unused<IConditionRepository>() {
        lateinit var listener: ChatInternetConnectionListener
        var status: ChatStatus? = null
        var savedCount: Int? = null
        var savedTimestamp: Long? = null
        override fun setInternetConnectionListener(listener: ChatInternetConnectionListener) { this.listener = listener }
        override fun setStatusChat(newStatus: ChatStatus) { status = newStatus }
        override fun getStatusChat() = requireNotNull(status)
        var hasHistory = false
        private var loaded = false
        override suspend fun getStatusExistenceMessages() = hasHistory
        override fun getFlagAllHistoryLoaded() = loaded
        override fun saveFlagAllHistoryLoaded(isAllHistoryLoaded: Boolean) { loaded = isAllHistoryLoaded }
        override fun getCurrentReadMessageTime() = 100L
        override fun getCountUnreadMessages() = 4
        override fun saveCurrentReadMessageTime(currentReadMessageTime: Long) { savedTimestamp = currentReadMessageTime }
        override fun saveCountUnreadMessages(countUnreadMessages: Int) { savedCount = countUnreadMessages }
    }

    private class Messages : IMessageRepository by unused<IMessageRepository>() {
        val events = CopyOnWriteArrayList<String>()
        val historyEnds = mutableListOf<Long>()
        var lastPage = false
        override suspend fun getTimeFirstMessage() = 50L - historyEnds.size * 10
        override suspend fun getTimeLastMessage() = 200L
        override suspend fun uploadMessages(
            uuid: String, startTime: Long?, endTime: Long,
            updateReadPoint: (List<Pair<String, Long>>) -> Boolean,
            syncMessagesAcrossDevices: (Int) -> Unit, allMessageLoaded: () -> Unit,
            notAllMessageLoaded: () -> Unit, getPersonPreview: suspend (String) -> String?,
            getFileInfo: suspend (Context, NetworkMessage) -> TransferFileInfo?,
            updateSearchMessagePosition: suspend (List<MessageEntity>) -> Unit
        ): List<MessageEntity> {
            if (startTime == null) {
                historyEnds.add(endTime)
                if (lastPage) allMessageLoaded() else notAllMessageLoaded()
            } else {
                events.add("sync:$startTime:$endTime")
                updateReadPoint(listOf("new" to 160L, "old" to 80L))
                syncMessagesAcrossDevices(3)
            }
            return emptyList()
        }
        override suspend fun updatePersonNames(messages: List<MessageEntity>,
            updatePersonName: suspend (String?, String?) -> Unit) { events.add("names") }
        override suspend fun mergeNewMessages() { events.add("merge") }
        override suspend fun selectAction(messageId: String, actionId: String) { events.add("action:$messageId:$actionId") }
        override suspend fun selectButton(messageId: String, actionId: String, buttonId: String) {
            events.add("button:$messageId:$actionId:$buttonId")
        }
        override fun selectButtonInWidget(actionId: String) { events.add("widget:$actionId") }
        override fun updateSizeMessage(id: String, height: Int, width: Int) { events.add("size:$id:$height:$width") }
        override suspend fun sendServiceMessageUserIsTypingText(message: String) { events.add("typing:$message") }
        override suspend fun sendServiceMessageUserStopTypingText() { events.add("stop") }
        var pageRequests = 0
        override fun getAllMessages() = emptyList<MessageEntity>()
        override fun getMessages(): DataSource.Factory<Int, MessageEntity> {
            pageRequests++
            return object : DataSource.Factory<Int, MessageEntity>() {
                override fun create(): DataSource<Int, MessageEntity> = error("No active paging observer")
            }
        }
        val progress = CopyOnWriteArrayList<TypeDownloadProgress>()
        override fun updateTypeDownloadProgressOfMessageWithAttachment(id: String, typeDownloadProgress: TypeDownloadProgress) {
            progress.add(typeDownloadProgress)
        }
        val read = CopyOnWriteArrayList<String>()
        val countRequests = CopyOnWriteArrayList<Long>()
        val queries = CopyOnWriteArrayList<String>()
        val sent = CopyOnWriteArrayList<Pair<String, String?>>()
        override fun setUpdateSearchMessagePosition(
            updateSearchMessagePosition: suspend (insertedMessages: List<MessageEntity>) -> Unit
        ) = Unit
        override suspend fun readMessage(messageId: String) { read.add(messageId) }
        override fun getCountUnreadMessages(currentReadMessageTime: Long, ignoredMessageTypes: List<Int>): Int {
            countRequests.add(currentReadMessageTime)
            return 2
        }
        override fun getTimestampMessageById(messageId: String) = if (messageId == "original") 50L else null
        override fun getCountMessagesInclusiveTimestamp(timestampMessage: Long) = if (timestampMessage == 50L) 7 else null
        override suspend fun sendMessages(message: String, repliedMessageId: String?) { sent.add(message to repliedMessageId) }
        override suspend fun searchTimestampsMessages(uuid: String, searchText: String): NetworkSearch {
            queries.add(searchText)
            fun match(id: String, time: Long) = NetworkMessage(id = id, timestamp = time,
                isReply = true, messageType = MessageType.MESSAGE.valueType, message = "Кот")
            return NetworkSearch(listOf(match("recent", 90), match("older", 40)))
        }
        override suspend fun getPositionByTimestamp(id: String, timestamp: Long) = if (id == "recent") 3 else 8
    }

    private companion object {
        inline fun <reified T : Any> unused(): T = Proxy.newProxyInstance(
            T::class.java.classLoader, arrayOf(T::class.java)
        ) { _, method, _ -> error("Unexpected call to $method") } as T
    }
}
