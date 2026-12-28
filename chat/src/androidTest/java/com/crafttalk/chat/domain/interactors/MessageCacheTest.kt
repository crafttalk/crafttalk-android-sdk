package com.crafttalk.chat.domain.interactors

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import com.crafttalk.chat.data.local.db.entity.MessageEntity
import com.crafttalk.chat.domain.entity.message.MessageType
import com.crafttalk.chat.domain.repository.IMessageRepository
import org.junit.Assert.assertEquals
import org.junit.Test
import java.lang.reflect.Proxy

class MessageCacheTest {
    private val first = MessageEntity("visitor", "one", false, MessageType.MESSAGE.valueType, timestamp = 100)
    private val deletions = mutableListOf<String>()
    private val context = object : ContextWrapper(InstrumentationRegistry.getInstrumentation().targetContext) {
        override fun deleteDatabase(name: String): Boolean = deletions.add(name)
    }

    private fun checkCache(read: () -> List<MessageEntity>) {
        val repository = object : IMessageRepository by unused<IMessageRepository>() {
            override fun getAllMessages() = read()
        }
        MessageInteractor(repository, unused(), VisitorInteractor(unused()), PersonInteractor(unused()))
            .clearDbIfMessagesDuplicated(context)
    }

    @Test
    fun identicalContentWithDifferentIdsKeepsTheDatabase() {
        checkCache { listOf(first, first.copy(id = "two")) }
        assertEquals(emptyList<String>(), deletions)
    }

    @Test
    fun duplicateIdsRequestOnlyChatDatabaseDeletion() {
        checkCache { listOf(first, first.copy(message = "updated")) }
        assertEquals(listOf("chat.db"), deletions)
    }

    @Test
    fun unreadableCacheTriggersRecovery() {
        checkCache { throw android.database.sqlite.SQLiteException("unreadable cache") }
        assertEquals(listOf("chat.db"), deletions)
    }

    private inline fun <reified T : Any> unused(): T = Proxy.newProxyInstance(
        T::class.java.classLoader, arrayOf(T::class.java)
    ) { _, method, _ -> throw AssertionError("Unexpected call to ${method.name}") } as T
}
