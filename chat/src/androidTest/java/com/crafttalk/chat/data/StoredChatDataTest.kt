package com.crafttalk.chat.data

import com.crafttalk.chat.data.helper.converters.text.MarkdownFileConverter
import com.crafttalk.chat.data.local.db.entity.WidgetEntity
import com.crafttalk.chat.data.local.db.entity.converters.WidgetContainer
import com.crafttalk.chat.domain.entity.auth.Visitor
import com.crafttalk.chat.utils.ChatParams
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class StoredChatDataTest {
    private val scheme = ChatParams.urlChatScheme
    private val host = ChatParams.urlChatHost
    private val resolver = ChatParams.methodGetPayloadTypeWidget

    @After
    fun restoreParameters() {
        ChatParams.urlChatScheme = scheme
        ChatParams.urlChatHost = host
        ChatParams.methodGetPayloadTypeWidget = resolver
    }

    @Test
    fun customVisitorFieldsSurviveRestorationAndCanBeRemovedIndividually() {
        val visitor = Visitor.map(arrayOf("Иван", "Иванов", "123"), hashMapOf("tier" to 3, "active" to true))
        val restored = requireNotNull(Visitor.getVisitorFromJson(visitor.getJsonObject().toString()))
        assertEquals(visitor.uuid, restored.uuid)
        assertEquals(visitor.token, restored.token)
        assertEquals(3, restored.getJsonObject().get("tier"))
        restored.removeAddedField("tier")
        val json = restored.getJsonObject()
        assertFalse(json.has("tier"))
        assertEquals(true, json.get("active"))
        assertEquals("Иван", json.getString("first_name"))
    }

    @Test
    fun incompleteGuestCredentialsUseDefaultsAndAbsentJsonHasNoVisitor() {
        assertNull(Visitor.getVisitorFromJson(null))
        val guest = Visitor.map(arrayOf("Иван"), null)
        assertEquals("user", guest.firstName)
        assertEquals("userovich", guest.lastName)
        assertEquals("0", guest.phone)
        assertEquals(guest.uuid + "default", guest.token)
    }

    private data class Order(val number: Int)

    @Test
    fun widgetPayloadUsesRegisteredTypeAndFallsBackToMapForUnknownWidgets() {
        ChatParams.methodGetPayloadTypeWidget = { if (it == "order") Order::class.java else null }
        val converter = WidgetContainer()
        val widget = WidgetEntity("order", "Заказ", Order(42))
        assertEquals(widget, converter.toWidget(converter.fromWidget(widget)))
        val unknown = requireNotNull(converter.toWidget("""{"widgetId":"other","payload":{"name":"A"}}"""))
        assertEquals("", unknown.description)
        assertEquals(mapOf("name" to "A"), unknown.payload)
        assertNull(converter.toWidget("""{"widgetId":"order","payload":[]}"""))
        assertNull(converter.toWidget("""{"widgetId":"order"}"""))
        assertNull(converter.toWidget("""{"payload":{}}"""))
        assertNull(converter.toWidget(converter.fromWidget(null)))
    }

    @Test
    fun attachmentLinksKeepTheirOrderNamesAndExtensionsWithQueryParameters() {
        ChatParams.urlChatScheme = "https"
        ChatParams.urlChatHost = "chat.example"
        val files = MarkdownFileConverter(
            """<a href="/files/a.pdf?key=1">Счёт</a> и <a href="/files/b.png">Фото</a>"""
        )
        files.convert()
        assertEquals(2, files.count)
        assertEquals(listOf("Счёт", "Фото"), files.arrayOfNames)
        assertEquals(listOf("pdf", "png"), files.arrayOfMimeType)
        assertEquals(listOf("/files/a.pdf?key=1", "/files/b.png"), files.arrayOfURILinks)
        assertEquals(files.arrayOfURILinks.map { "https://chat.example$it" }, files.arrayOfURLLinks)
    }
}
