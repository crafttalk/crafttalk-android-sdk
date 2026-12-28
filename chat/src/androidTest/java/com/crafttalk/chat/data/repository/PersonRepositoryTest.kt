package com.crafttalk.chat.data.repository

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.crafttalk.chat.data.api.rest.PersonApi
import com.crafttalk.chat.data.local.db.database.ChatDatabase
import com.crafttalk.chat.data.local.db.entity.MessageEntity
import com.crafttalk.chat.domain.entity.message.MessageType
import com.crafttalk.chat.domain.entity.person.NetworkResultPersonPreview
import com.crafttalk.chat.utils.ChatParams
import com.crafttalk.chat.utils.OperatorNameMode
import com.crafttalk.chat.utils.OperatorPreviewMode
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

class PersonRepositoryTest {
    private val previousName = ChatParams.operatorNameMode
    private val previousPreview = ChatParams.operatorPreviewMode
    private val previousNamespace = ChatParams.urlChatNameSpace
    private val db = Room.inMemoryDatabaseBuilder(
        InstrumentationRegistry.getInstrumentation().targetContext, ChatDatabase::class.java
    ).build()
    private val dao = db.messageDao()
    private val requests = CopyOnWriteArrayList<String>()
    private var picture: String? = "first.png"
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        requests.add(request.url.encodedPath)
        val current = picture ?: throw IOException("offline")
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body("""{"picture":"$current"}""".toResponseBody()).build()
    }.build()
    private val api = Retrofit.Builder().baseUrl("https://chat.example.test/").client(client)
        .addConverterFactory(GsonConverterFactory.create()).build().create(PersonApi::class.java)
    private val people = PersonRepository(db.personDao(), dao, api)

    @Before fun seedHistory() {
        ChatParams.urlChatNameSpace = "help"
        ChatParams.operatorPreviewMode = OperatorPreviewMode.CACHE
        val row = MessageEntity("reader", "one", true, MessageType.MESSAGE.valueType,
            timestamp = 42, operatorId = "alice", operatorName = "Old")
        dao.insertMessages(listOf(row, row.copy(id = "two"), row.copy(id = "three", operatorId = "bob")))
    }

    @After fun close() {
        ChatParams.operatorNameMode = previousName
        ChatParams.operatorPreviewMode = previousPreview
        ChatParams.urlChatNameSpace = previousNamespace
        db.close()
        client.dispatcher.executorService.shutdown()
    }

    @Test fun cachedPreviewIsFetchedOnceAndAppliesOnlyToTheSameOperator() = runBlocking {
        assertEquals("first.png", people.getPersonPreview("alice", "token"))
        picture = "second.png"
        assertEquals("first.png", people.getPersonPreview("alice", "token"))
        assertEquals(listOf("/webchat/help/get-operator/alice"), requests)
        assertEquals("first.png", dao.getMessageById("one")?.operatorPreview)
        assertEquals("first.png", dao.getMessageById("two")?.operatorPreview)
        assertNull(dao.getMessageById("three")?.operatorPreview)
    }

    @Test fun forcedRefreshBypassesCacheAndEmptyIdsNeverTriggerRequests() = runBlocking {
        assertNull(people.getPersonPreview("", "token"))
        people.getPersonPreview("alice", "token")
        ChatParams.operatorPreviewMode = OperatorPreviewMode.ALWAYS_REQUEST
        picture = "new.png"
        assertEquals("new.png", people.getPersonPreview("alice", "token"))
        assertEquals("new.png", dao.getMessageById("one")?.operatorPreview)
        assertEquals(2, requests.size)
    }

    @Test fun failedPreviewIsNotCachedAndCanBeRetried() = runBlocking {
        picture = null
        assertNull(people.getPersonPreview("alice", "token"))
        assertNull(db.personDao().getPersonPreview("alice"))
        picture = "retry.png"
        assertEquals("retry.png", people.getPersonPreview("alice", "token"))
        assertEquals(2, requests.size)
    }

    @Test fun actualModeRenamesOnlyMatchingHistoryAndIgnoresIncompleteUpdates() = runBlocking {
        ChatParams.operatorNameMode = OperatorNameMode.IMMUTABLE
        people.updatePersonName("alice", "Ignored")
        assertEquals("Old", dao.getMessageById("one")?.operatorName)
        ChatParams.operatorNameMode = OperatorNameMode.ACTUAL
        people.updatePersonName("alice", "New")
        people.updatePersonName("alice", null)
        people.updatePersonName(null, "Ignored")
        people.updatePersonName("", "Ignored")
        assertEquals("New", dao.getMessageById("one")?.operatorName)
        assertEquals("New", dao.getMessageById("two")?.operatorName)
        assertEquals("Old", dao.getMessageById("three")?.operatorName)
    }
}
