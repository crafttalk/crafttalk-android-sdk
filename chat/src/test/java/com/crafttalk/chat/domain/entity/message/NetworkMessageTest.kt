package com.crafttalk.chat.domain.entity.message

import com.crafttalk.chat.data.local.db.entity.ButtonEntity
import com.crafttalk.chat.data.local.db.entity.WidgetEntity
import com.crafttalk.chat.domain.entity.file.TypeFile
import com.crafttalk.chat.utils.ChatParams
import com.google.gson.GsonBuilder
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.Locale

class NetworkMessageTest {
    private val previousLocale = ChatParams.locale
    private val previousScheme = ChatParams.urlChatScheme
    private val previousHost = ChatParams.urlChatHost
    private val previousResolver = ChatParams.methodGetPayloadTypeWidget
    private val empty = NetworkMessage("id", messageType = 1, isReply = true, timestamp = 42)

    @Before fun setup() {
        ChatParams.locale = Locale.US
        ChatParams.urlChatScheme = "https"
        ChatParams.urlChatHost = "chat.example.test"
    }

    @After fun restore() {
        ChatParams.locale = previousLocale
        ChatParams.urlChatScheme = previousScheme
        ChatParams.urlChatHost = previousHost
        ChatParams.methodGetPayloadTypeWidget = previousResolver
    }

    @Test fun blankAndPartialAttachmentsDoNotProduceVisibleMessages() {
        val file = empty.copy(attachmentName = "a.pdf", attachmentType = "FILE", attachmentUrl = "/a")
        for (msg in listOf(empty, empty.copy(message = "  "), file.copy(attachmentName = ""),
            file.copy(attachmentUrl = null), file.copy(attachmentType = ""))) {
            assertFalse(msg.isContainsContent)
            assertNull(msg.attachmentTypeFile)
        }
        assertTrue(file.isFile)
        assertTrue(file.isContainsContent)
        assertEquals(TypeFile.FILE, file.attachmentTypeFile)
        assertEquals(TypeFile.FILE, file.copy(attachmentType = "application/pdf").attachmentTypeFile)
    }

    @Test fun mediaDetectionHandlesMimeCaseExtensionsAndUnnamedStickers() {
        val image = empty.copy(attachmentName = "photo.jpg", attachmentType = "IMAGE/JPEG", attachmentUrl = "/photo")
        assertTrue(image.isImage)
        assertFalse(image.isGif)
        assertEquals(TypeFile.IMAGE, image.attachmentTypeFile)
        val gif = image.copy(attachmentName = "animation.GiF", attachmentType = "image/gif")
        assertTrue(gif.isGif)
        assertTrue(gif.isMarkdownGif)
        assertTrue(image.copy(attachmentName = null).isMarkdownImage)
        val sticker = image.copy(attachmentName = null, attachmentType = "image/sticker")
        assertTrue(sticker.isSticker)
        assertTrue(sticker.isContainsContent)
        assertEquals(TypeFile.STICKER, sticker.attachmentTypeFile)
        assertFalse(sticker.isMarkdownImage)
    }

    @Test fun onlyServerFilePathsAreResolvedAgainstTheConfiguredOrigin() {
        val path = "/webchat/file/access/a.pdf?token=test"
        assertEquals("https://chat.example.test$path", empty.copy(attachmentUrl = path).correctAttachmentUrl)
        for (url in listOf(null, "/other/path", "https://cdn.example.test/webchat/file/b")) {
            assertEquals(url, empty.copy(attachmentUrl = url).correctAttachmentUrl)
        }
    }

    @Test fun storedMessageCodesRoundTripAndUnknownCodesFallBackToDefault() {
        // SCORE_REQUEST is handled as a live socket event rather than a stored message.
        for (type in MessageType.values().filterNot { it == MessageType.SCORE_REQUEST }) {
            assertEquals(type, MessageType.getMessageTypeByValueType(type.valueType))
        }
        assertEquals(MessageType.DEFAULT, MessageType.getMessageTypeByValueType(9999))
    }

    private data class Poll(val question: String, val choices: List<String>)

    @Test fun registeredWidgetKeepsTypedPayloadAcrossLocalMapping() {
        ChatParams.methodGetPayloadTypeWidget = { if (it == "poll") Poll::class.java else null }
        val widget = requireNotNull(widget("""{"id":"poll","description":"Доставка",
            "params":{"question":"Когда?","choices":["Сегодня","Завтра"]}}"""))
        assertEquals("Доставка", widget.description)
        assertEquals(Poll("Когда?", listOf("Сегодня", "Завтра")), widget.params)
        assertEquals(widget, NetworkWidget.map(WidgetEntity.map(widget)))
    }

    @Test fun unknownWidgetKeepsGenericFieldsAndInvalidPayloadsAreRejected() {
        ChatParams.methodGetPayloadTypeWidget = { null }
        val result = requireNotNull(widget("""{"id":"custom","params":{"enabled":true}}"""))
        assertEquals("", result.description)
        assertEquals(mapOf("enabled" to true), result.params)
        for (json in listOf("""{"id":"poll"}""", """{"params":{}}""", """{"id":"poll","params":42}""")) {
            assertNull(widget(json))
        }
    }

    private fun widget(json: String): NetworkWidget? = GsonBuilder()
        .registerTypeAdapter(NetworkWidget::class.java, NetworkWidgetDeserializer())
        .create().fromJson(json, NetworkWidget::class.java)

    @Test
    fun selectedButtonPreservesItsImageAndAlignmentAcrossStorage() {
        val gson = GsonBuilder().create()
        for ((wire, alignment) in listOf("Left" to NetworkButtonImageAlign.LEFT, "Center" to NetworkButtonImageAlign.CENTER)) {
            val button = gson.fromJson(
                """{"id":"pay","title":"Оплатить","action":"pay","type":"Action","color":"Primary",
                    "image":{"url":"/pay.png","align":"$wire"},"fullSize":true}""",
                NetworkButton::class.java
            )
            val stored = ButtonEntity.map(listOf(button), listOf("pay")).single()
            assertTrue(stored.selected)
            val restored = NetworkButton.map(stored)
            assertEquals(NetworkButtonImage("/pay.png", alignment), restored.image)
            assertEquals(button, restored)
        }
    }
}
