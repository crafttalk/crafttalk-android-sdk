package com.crafttalk.chat.domain.interactors

import com.crafttalk.chat.domain.entity.auth.Visitor
import com.crafttalk.chat.domain.repository.IAuthRepository
import com.crafttalk.chat.domain.repository.IConditionRepository
import com.crafttalk.chat.domain.repository.IVisitorRepository
import com.crafttalk.chat.presentation.ChatEventListener
import com.crafttalk.chat.utils.AuthType
import com.crafttalk.chat.utils.ChatParams
import com.crafttalk.chat.utils.ChatStatus
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Proxy

class AuthInteractorTest {
    private val previousAuthMode = ChatParams.authMode
    private val previousVisitorHeaders = ChatParams.visitorHeaders
    private val authRepository = CallbackAuthRepository()
    private val conditionRepository = InMemoryConditionRepository()

    private var syncCount = 0
    private val forwardedMarks = mutableListOf<Pair<String, Long>>()

    @Before
    fun logInOutsideChat() {
        ChatParams.authMode = AuthType.AUTH_WITH_FORM
        val visitor = Visitor("reader", "token", "", "", null, null, null, null)
        val visitorRepository = object : IVisitorRepository by unusedRepository<IVisitorRepository>() {
            override fun getVisitorFromDataStore() = visitor
        }
        val visitorInteractor = VisitorInteractor(visitorRepository)
        AuthInteractor(
            authRepository = authRepository,
            visitorInteractor = visitorInteractor,
            conditionInteractor = ConditionInteractor(conditionRepository),
            personInteractor = PersonInteractor(unusedRepository()),
            notificationInteractor = NotificationInteractor(unusedRepository(), visitorInteractor)
        ).logIn(
            sync = { syncCount++ },
            updateCurrentReadMessageTime = { forwardedMarks.addAll(it) }
        )
    }

    @After
    fun restoreChatParams() {
        ChatParams.authMode = previousAuthMode
        ChatParams.visitorHeaders = previousVisitorHeaders
    }

    @Test
    fun operatorMessagesIncreaseSavedUnreadCountOutsideChat() {
        conditionRepository.unreadCount = 3

        repeat(2) { authRepository.onUnreadMessages(1, false) }

        assertEquals(5, conditionRepository.unreadCount)
    }

    @Test
    fun syncWithOwnMessageReplacesSavedUnreadCountOutsideChat() {
        conditionRepository.unreadCount = 3

        // The socket batch has one reply before the visitor's message and two replies after it.
        authRepository.onReadMarks(listOf("earlier-reply" to 110L, "own-message" to 120L))
        authRepository.onUnreadMessages(2, true)

        assertEquals(2, conditionRepository.unreadCount)
        assertEquals(120L, conditionRepository.readTime)
    }

    @Test
    fun readMarksFromAnotherDeviceOnlyAdvanceSavedReadTimeOutsideChat() {
        conditionRepository.readTime = 200L

        authRepository.onReadMarks(listOf("older-message" to 150L))
        assertEquals(200L, conditionRepository.readTime)

        authRepository.onReadMarks(listOf("newer-message" to 250L))
        assertEquals(250L, conditionRepository.readTime)
    }

    @Test fun backgroundCallbacksDoNotChangeSavedCountsOrReadPosition() {
        conditionRepository.unreadCount = 8
        conditionRepository.readTime = 100
        for (status in listOf(ChatStatus.NOT_ON_CHAT_SCREEN_BACKGROUND_APP, ChatStatus.ON_CHAT_SCREEN_BACKGROUND_APP)) {
            conditionRepository.status = status
            authRepository.onUnreadMessages(4, false)
            authRepository.onUnreadMessages(0, true)
            authRepository.onReadMarks(listOf("latest" to 200L))
            assertEquals(8, conditionRepository.unreadCount)
            assertEquals(100L, conditionRepository.readTime)
        }
    }

    @Test fun appLifecycleKeepsScreenIdentityAndClampsScrollPosition() {
        val condition = ConditionInteractor(conditionRepository)
        condition.goToChatScreen()
        repeat(2) { condition.closeApp() }
        assertEquals(ChatStatus.ON_CHAT_SCREEN_BACKGROUND_APP, condition.getStatusChat())
        condition.openApp()
        assertEquals(ChatStatus.ON_CHAT_SCREEN_FOREGROUND_APP, condition.getStatusChat())
        condition.leaveChatScreen()
        condition.closeApp()
        assertEquals(ChatStatus.NOT_ON_CHAT_SCREEN_BACKGROUND_APP, condition.getStatusChat())
        repeat(2) { condition.openApp() }
        assertEquals(ChatStatus.NOT_ON_CHAT_SCREEN_FOREGROUND_APP, condition.getStatusChat())
        for ((count, position) in listOf(-1 to 0, 0 to 0, 1 to 0, 7 to 6)) {
            conditionRepository.unreadCount = count
            assertEquals(position, condition.getInitialLoadKey())
        }
    }

    @Test
    fun onlyOpenForegroundChatReceivesSyncAndReadCallbacks() = runBlocking {
        authRepository.onSync()
        authRepository.onReadMarks(listOf("outside" to 10L))
        conditionRepository.status = ChatStatus.ON_CHAT_SCREEN_FOREGROUND_APP
        authRepository.onSync()
        authRepository.onReadMarks(listOf("inside" to 20L))
        assertEquals(1, syncCount)
        assertEquals(listOf("inside" to 20L), forwardedMarks)
        assertEquals(10L, conditionRepository.readTime)
    }

    private class CallbackAuthRepository : IAuthRepository by unusedRepository<IAuthRepository>() {
        lateinit var onSync: suspend () -> Unit
            private set
        lateinit var onReadMarks: (List<Pair<String, Long>>) -> Unit
            private set
        lateinit var onUnreadMessages: (newUnreadCount: Int, hasUserMessage: Boolean) -> Unit
            private set

        override fun logIn(
            visitor: Visitor,
            successAuthUi: () -> Unit,
            failAuthUi: () -> Unit,
            successAuthUx: suspend () -> Unit,
            failAuthUx: suspend () -> Unit,
            sync: suspend () -> Unit,
            updateCurrentReadMessageTime: (List<Pair<String, Long>>) -> Unit,
            updateCountUnreadMessages: (Int, Boolean) -> Unit,
            getPersonPreview: suspend (String) -> String?,
            updatePersonName: suspend (String?, String?) -> Unit,
            chatEventListener: ChatEventListener?
        ) {
            onSync = sync
            onReadMarks = updateCurrentReadMessageTime
            onUnreadMessages = updateCountUnreadMessages
        }
    }

    private class InMemoryConditionRepository : IConditionRepository by unusedRepository<IConditionRepository>() {
        var unreadCount = 0
        var readTime = 0L

        var status = ChatStatus.NOT_ON_CHAT_SCREEN_FOREGROUND_APP
        override fun getStatusChat() = status
        override fun setStatusChat(newStatus: ChatStatus) { status = newStatus }
        override fun getCountUnreadMessages() = unreadCount
        override fun getCurrentReadMessageTime() = readTime

        override fun saveCountUnreadMessages(countUnreadMessages: Int) {
            unreadCount = countUnreadMessages
        }

        override fun saveCurrentReadMessageTime(currentReadMessageTime: Long) {
            readTime = currentReadMessageTime
        }
    }

    private companion object {
        inline fun <reified T : Any> unusedRepository(): T = Proxy.newProxyInstance(
            T::class.java.classLoader,
            arrayOf(T::class.java)
        ) { _, method, _ -> throw AssertionError("Unexpected repository call: ${method.name}") } as T
    }
}
