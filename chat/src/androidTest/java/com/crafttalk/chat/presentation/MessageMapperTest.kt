package com.crafttalk.chat.presentation

import android.text.style.BackgroundColorSpan
import androidx.test.platform.app.InstrumentationRegistry
import com.crafttalk.chat.R
import com.crafttalk.chat.data.local.db.entity.*
import com.crafttalk.chat.domain.entity.file.TypeDownloadProgress
import com.crafttalk.chat.domain.entity.file.TypeFile
import com.crafttalk.chat.domain.entity.message.*
import com.crafttalk.chat.domain.interactors.SearchItem
import com.crafttalk.chat.presentation.helper.mappers.*
import com.crafttalk.chat.presentation.model.*
import com.crafttalk.chat.utils.ChatAttr
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class MessageMapperTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val message = MessageEntity(
        uuid = "visitor", id = "m", isReply = true,
        messageType = MessageType.MESSAGE.valueType, timestamp = 42
    )
    private val attachment = message.copy(attachmentUrl = "/photo", attachmentName = "photo.jpg",
        attachmentType = TypeFile.IMAGE, height = 100, width = 200, attachmentSize = 512)

    @Before fun initTheme() = context.initializeChatTheme()

    private fun map(entity: MessageEntity) = messageModelMapper(entity, context)

    @Test fun outgoingTextRetainsQuotedDocumentAndHidesOperatorDetails() {
        val item = map(message.copy(isReply = false, message = "Ответ", operatorPreview = "avatar",
            repliedMessageId = "original", repliedMessageText = "Счёт",
            repliedMessageAttachmentUrl = "/bill", repliedMessageAttachmentName = "bill.pdf",
            repliedMessageAttachmentType = TypeFile.FILE)) as TextMessageItem
        assertEquals(Role.USER, item.role)
        assertEquals("Вы", item.authorName)
        assertNull(item.authorPreview)
        assertEquals("Ответ", item.message.toString())
        val quote = requireNotNull(item.repliedMessage)
        assertEquals("original", quote.id)
        assertEquals("Счёт", quote.textMessage.toString())
        assertEquals("bill.pdf", quote.file?.name.toString())
        assertEquals("/bill", quote.file?.url)
    }

    @Test fun specialMessagesTakePrecedenceOverOrdinaryText() {
        val text = message.copy(message = "Статус")
        val transfer = map(text.copy(messageType = MessageType.CONNECTED_OPERATOR.valueType,
            operatorName = "Анна", operatorPreview = "avatar")) as TransferMessageItem
        assertEquals("Анна", transfer.authorName)
        assertEquals("avatar", transfer.authorPreview)
        val info = map(text.copy(messageType = MessageType.INFO_MESSAGE.valueType)) as InfoMessageItem
        assertEquals("Статус", info.message.toString())
        val widget = map(text.copy(widget = WidgetEntity("poll", "Опрос", mapOf("id" to 3)))) as WidgetMessageItem
        assertEquals("poll", widget.widgetId)
        assertEquals(mapOf("id" to 3), widget.payload)
        assertEquals("Бот", widget.authorName)
        assertEquals(DefaultMessageItem("m", 42), map(message))
    }

    @Test fun mediaUsesDimensionsToDistinguishReadyAndFailedPreviews() {
        val image = (map(attachment) as ImageMessageItem).image
        assertFalse(image.failLoading)
        assertEquals(200, image.width)
        assertEquals(512L, image.size)
        val gif = map(attachment.copy(attachmentType = TypeFile.GIF, width = 0)) as GifMessageItem
        assertTrue(gif.gif.failLoading)
        val sticker = map(attachment.copy(attachmentType = TypeFile.STICKER, height = null)) as StickerMessageItem
        assertTrue(sticker.sticker.failLoading)
        assertEquals(TypeFile.STICKER, sticker.sticker.type)
    }

    @Test fun documentAndCaptionKeepDownloadStateWithoutRequiringImageDimensions() {
        val document = attachment.copy(attachmentType = TypeFile.FILE, width = null, height = null)
        val plain = map(document) as FileMessageItem
        assertEquals(TypeDownloadProgress.NOT_DOWNLOADED, plain.document.typeDownloadProgress)
        val captioned = map(document.copy(message = "Скачать",
            attachmentDownloadProgressType = TypeDownloadProgress.DOWNLOADED)) as UnionMessageItem
        assertEquals("Скачать", captioned.message.toString())
        assertEquals(TypeDownloadProgress.DOWNLOADED, captioned.file.typeDownloadProgress)
        assertFalse(captioned.file.failLoading)
        assertTrue((map(attachment.copy(message = "Фото", width = 0)) as UnionMessageItem).file.failLoading)
    }

    @Test fun actionsKeepSelectionAndUseBackgroundForTheirPosition() {
        val actions = listOf("a", "b", "c").map { ActionEntity(it, it, it == "b") }
        val text = map(message.copy(message = "Выбор", actions = actions)) as TextMessageItem
        assertTrue(text.hasSelectedAction)
        val mapped = requireNotNull(text.actions)
        assertEquals("b", mapped.single { it.isSelected }.id)
        assertEquals(listOf(
            R.drawable.com_crafttalk_chat_background_top_item_action,
            R.drawable.com_crafttalk_chat_background_item_action,
            R.drawable.com_crafttalk_chat_background_bottom_item_action
        ), mapped.map { it.backgroundRes })
        assertEquals(R.drawable.com_crafttalk_chat_background_single_item_action,
            actionModelMapper(actions.take(1))!!.single().backgroundRes)
        assertNull(actionModelMapper(emptyList()))
    }

    @Test fun keyboardUsesSelectedStyleAndSpacesOnlyInternalEdges() {
        val yes = ButtonEntity("yes", "Да", "accept", NetworkButtonOperation.ACTION,
            NetworkButtonColor.PRIMARY, hasFullSize = false, selected = true)
        val no = yes.copy(buttonId = "no", color = NetworkButtonColor.NEGATIVE, selected = false)
        val more = no.copy(buttonId = "more", color = NetworkButtonColor.SECONDARY)
        val keyboard = KeyboardEntity(listOf(listOf(yes, no), listOf(more)))
        val text = map(message.copy(message = "Выбор", keyboard = keyboard)) as TextMessageItem
        assertTrue(text.hasSelectedButton)
        val (first, last) = requireNotNull(text.buttons)
        val (left, right) = first.buttons
        val theme = ChatAttr.getInstance()
        assertEquals(theme.colorPrimaryTextOperatorSelectedButton, left.textColor)
        assertEquals(theme.backgroundNegativeResOperatorButton, right.backgroundRes)
        assertEquals(theme.colorSecondaryTextOperatorButton, last.buttons.single().textColor)
        assertEquals(0, left.marginStart)
        assertEquals(0, right.marginEnd)
        assertEquals((theme.horizontalSpacingOperatorButton / 2).toInt(), left.marginEnd)
        assertEquals(left.marginEnd, right.marginStart)
        assertEquals(left.width, right.width)
        assertEquals(0, left.marginTop)
        assertEquals(left.marginBottom, last.buttons.single().marginTop)
        assertEquals(0, last.buttons.single().marginBottom)
        assertNull(buttonModelMapper(emptyList()))
    }

    @Test fun searchHighlightsOnlyMatchingMessagesAndDistinguishesCurrentOccurrence() {
        val item = map(message.copy(message = "Кот и кот")) as TextMessageItem
        val current = SearchItem("m", 42, 2, 2, 2, 0, true)
        fun highlights() = item.message.getSpans(0, item.message.length, BackgroundColorSpan::class.java)
        messageSearchMapper(item, "кот", current, listOf(current.copy(id = "other")))
        assertTrue(highlights().isEmpty())
        messageSearchMapper(item, "кот", current, listOf(current))
        val spans = highlights().sortedBy { item.message.getSpanStart(it) }
        assertEquals(listOf(0, 6), spans.map { item.message.getSpanStart(it) })
        assertEquals(listOf(3, 9), spans.map { item.message.getSpanEnd(it) })
        assertEquals(ChatAttr.getInstance().colorSelectSearchText, spans.first().backgroundColor)
        assertEquals(ChatAttr.getInstance().colorCurrentSelectSearchText, spans.last().backgroundColor)
    }
}
