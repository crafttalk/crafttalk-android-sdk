package com.crafttalk.chat.data

import com.crafttalk.chat.data.helper.network.CustomCookieJar
import com.crafttalk.chat.data.local.db.entity.settings.*
import com.crafttalk.chat.domain.entity.configuration.NetworkResultConfiguration
import com.crafttalk.chat.domain.interactors.ConfigurationInteractor
import com.crafttalk.chat.domain.repository.IConfigurationRepository
import com.crafttalk.chat.utils.ChatParams
import com.google.gson.GsonBuilder
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class ServerConfigurationTest {
    private val gson = GsonBuilder()
        .registerTypeAdapter(InitialMessageText::class.java, InitialMessageTextDeserializer())
        .create()

    private fun parse(json: String) = gson.fromJson(json, SettingFromServerJSON::class.java)

    @Test fun legacyGreetingDoesNotLoseBlockingOrTypingSettings() {
        val settings = parse("""{
            "block":true, "blockMessage":"Перерыв", "sendUserIsTyping":true,
            "userTypingInterval":1500, "initialMessageText":"Привет", "futureField":42,
            "userFormFields":["phone","email"], "webchat_version":{"build_date":"2026-01-02"}
        }""")
        assertEquals(true, settings.block)
        assertEquals("Перерыв", settings.blockMessage)
        assertEquals(true, settings.sendUserIsTyping)
        assertEquals(1500, settings.userTypingInterval)
        assertEquals(InitialMessageText("Привет"), settings.initialMessageText)
        assertEquals(listOf("phone", "email"), settings.userFormFields)
        assertEquals("2026-01-02", settings.webchatVersion?.build_date)
    }

    @Test fun missingOrUnsupportedGreetingHasNoTextOrActions() {
        for (json in listOf("{}", """{"initialMessageText":false}""", """{"initialMessageText":[]}""")) {
            val settings = parse(json)
            assertEquals(InitialMessageText(), settings.initialMessageText)
            assertTrue(settings.userFormFields.isEmpty())
            assertNull(settings.userTypingInterval)
            assertNull(settings.block)
        }
    }

    @Test fun missingConfigurationRetainsLastAnnouncementAndVisibility() {
        val glue = ChatParams.glueMessage
        val show = ChatParams.showInitialMessage
        val open = ChatParams.sendInitialMessageOnOpen
        val start = ChatParams.sendInitialMessageOnStartDialog
        try {
            var response: NetworkResultConfiguration? = NetworkResultConfiguration("Добро пожаловать", false)
            val interactor = ConfigurationInteractor(object : IConfigurationRepository {
                override fun getConfiguration() = response
            })
            interactor.getConfiguration()
            assertEquals("Добро пожаловать", ChatParams.glueMessage)
            assertEquals(false, ChatParams.showInitialMessage)
            response = null
            interactor.getConfiguration()
            assertEquals("Добро пожаловать", ChatParams.glueMessage)
            assertEquals(false, ChatParams.showInitialMessage)
            response = NetworkResultConfiguration("Обновлено", true)
            interactor.getConfiguration()
            assertEquals("Обновлено", ChatParams.glueMessage)
            assertEquals(true, ChatParams.showInitialMessage)
        } finally {
            ChatParams.glueMessage = glue
            ChatParams.showInitialMessage = show
            ChatParams.sendInitialMessageOnOpen = open
            ChatParams.sendInitialMessageOnStartDialog = start
        }
    }
}

class ChatCookieTest {
    @Test fun onlyMatchingUnexpiredCookiesAreSentToTheChannel() {
        val jar = CustomCookieJar()
        val url = "https://chat.example.test/webchat/orders".toHttpUrl()
        val cookies = listOf("session=a; Secure; Path=/webchat", "language=ru; Path=/",
            "expired=old; Max-Age=0; Path=/", "session=a; Secure; Path=/webchat")
        jar.saveFromResponse(url, cookies.map { requireNotNull(Cookie.parse(url, it)) })
        assertEquals(listOf("language", "session"), jar.loadForRequest(url).map { it.name }.sorted())
        for (other in listOf("http://chat.example.test/webchat", "https://chat.example.test/webchat-other")) {
            assertEquals("language", jar.loadForRequest(other.toHttpUrl()).single().name)
        }
        assertTrue(jar.loadForRequest("https://other.example.test/webchat".toHttpUrl()).isEmpty())
    }
}
