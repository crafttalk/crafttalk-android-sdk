package com.crafttalk.chat.data

import com.crafttalk.chat.data.api.rest.NotificationApi
import com.crafttalk.chat.data.repository.NotificationRepository
import com.crafttalk.chat.domain.entity.notification.NetworkCheckSubscription
import com.crafttalk.chat.domain.entity.notification.NetworkResultCheckSubscription
import com.crafttalk.chat.domain.entity.notification.NetworkSubscription
import com.crafttalk.chat.domain.entity.notification.NetworkUnsubscription
import com.crafttalk.chat.utils.ChatParams
import com.google.firebase.messaging.FirebaseMessaging
import java.io.IOException
import java.lang.reflect.Proxy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Call
import retrofit2.Callback
import retrofit2.Response

class PushTokenTest {
    private val previousToken = ChatParams.firebasePushToken
    private val previousHeaders = ChatParams.visitorHeaders
    private val previousNamespace = ChatParams.urlChatNameSpace
    private val requests = mutableListOf<String>()
    private var subscribed = false
    private val repository = NotificationRepository(object : NotificationApi {
        override fun checkSubscription(cookie: String, uuid: String, clientId: String, body: NetworkCheckSubscription):
            Call<NetworkResultCheckSubscription> {
            requests.add("check:${body.uuid}")
            return reply(NetworkResultCheckSubscription(subscribed))
        }

        override fun subscribe(cookie: String, uuid: String, clientId: String, body: NetworkSubscription): Call<Unit> {
            requests.add("subscribe:${body.uuid}:${body.subscription}")
            return reply(Unit)
        }

        override fun unsubscribe(cookie: String, uuid: String, clientId: String, body: NetworkUnsubscription): Call<Unit> =
            error("Unexpected unsubscribe")
    })

    @Before fun prepare() {
        ChatParams.firebasePushToken = null
        ChatParams.visitorHeaders = ChatParams.VisitorHeaders("reader", null)
        ChatParams.urlChatNameSpace = "help"
    }

    @After fun reset() {
        FirebaseMessaging.clear()
        ChatParams.firebasePushToken = previousToken
        ChatParams.visitorHeaders = previousHeaders
        ChatParams.urlChatNameSpace = previousNamespace
    }

    @Test fun tokenFailureDoesNotSendRequestsAndRetryUsesTheFreshToken() {
        FirebaseMessaging.install(null, IOException("offline"))
        repository.subscribe("reader")
        assertTrue(requests.isEmpty())
        FirebaseMessaging.install("new-token", null)
        repository.subscribe("reader")
        assertEquals(listOf("check:reader", "subscribe:reader:new-token"), requests)
    }

    @Test fun existingSubscriptionDoesNotSendAnotherToken() {
        FirebaseMessaging.install("token", null)
        subscribed = true
        repository.subscribe("reader")
        assertEquals(listOf("check:reader"), requests)
    }

    @Test fun clientProvidedTokenBypassesFirebase() {
        ChatParams.firebasePushToken = "provided"
        repository.subscribe("reader")
        assertEquals(listOf("check:reader", "subscribe:reader:provided"), requests)
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> reply(value: T): Call<T> = Proxy.newProxyInstance(
        Call::class.java.classLoader, arrayOf(Call::class.java)
    ) { call, method, args ->
        check(method.name == "enqueue")
        (args.single() as Callback<T>).onResponse(call as Call<T>, Response.success(value))
    } as Call<T>
}
