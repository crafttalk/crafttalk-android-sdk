package com.crafttalk.chat.domain.interactors

import com.crafttalk.chat.domain.entity.auth.Visitor
import com.crafttalk.chat.domain.repository.IAuthRepository
import com.crafttalk.chat.domain.repository.IConditionRepository
import com.crafttalk.chat.domain.repository.IVisitorRepository
import com.crafttalk.chat.presentation.ChatEventListener
import com.crafttalk.chat.utils.AuthType
import com.crafttalk.chat.utils.ChatParams
import com.crafttalk.chat.utils.ChatStatus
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
        ).logIn()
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

    private class CallbackAuthRepository : IAuthRepository by unusedRepository<IAuthRepository>() {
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
            onReadMarks = updateCurrentReadMessageTime
            onUnreadMessages = updateCountUnreadMessages
        }
    }

    private class InMemoryConditionRepository : IConditionRepository by unusedRepository<IConditionRepository>() {
        var unreadCount = 0
        var readTime = 0L

        override fun getStatusChat() = ChatStatus.NOT_ON_CHAT_SCREEN_FOREGROUND_APP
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
