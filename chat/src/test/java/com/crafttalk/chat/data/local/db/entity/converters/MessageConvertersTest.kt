package com.crafttalk.chat.data.local.db.entity.converters

import com.crafttalk.chat.data.local.db.entity.ActionEntity
import com.crafttalk.chat.data.local.db.entity.KeyboardEntity
import com.crafttalk.chat.domain.entity.file.TypeDownloadProgress
import com.crafttalk.chat.domain.entity.file.TypeFile
import com.crafttalk.chat.domain.entity.message.*
import com.crafttalk.chat.domain.entity.tags.*
import org.junit.Assert.*
import org.junit.Test

class MessageConvertersTest {
    private val spans = SpanStructureListConverter()

    @Test fun formattingSurvivesStorageWithSubtypeOrderOffsetsAndAttributes() {
        val tags = listOf(
            StrongTag(0, 7), ItalicTag(1, 3), StrikeTag(4, 5), BTag(6, 7), EmTag(8, 9),
            UrlTag(10, 14, "https://example.test/?a=1&b=2"),
            ImageTag(15, 15, "/image.jpg", 640, 480), PhoneTag(16, 25, "+79000000000"),
            OrderedListTag(26, 40, 1), HostListTag(28, 38, 2), ItemListTag(30, 34, 2)
        )
        assertEquals(tags, spans.toSpanStructureList(spans.fromSpanStructureList(tags)))
    }

    @Test fun incompleteAndUnknownTagsDoNotDiscardAdjacentValidTags() {
        val stored = """[
            {"name":"strong","pointStart":0,"pointEnd":2},
            {"name":"a","pointStart":3,"pointEnd":4},
            {"name":"future","pointStart":3,"pointEnd":4},
            {"name":"i","pointStart":5},
            {"name":"phone","phone":"123","pointStart":6,"pointEnd":9}
        ]"""
        assertEquals(listOf(StrongTag(0, 2), PhoneTag(6, 9, "123")), spans.toSpanStructureList(stored))
    }

    @Test fun absentFormattingNormalizesToEmptyList() {
        assertEquals("[]", spans.fromSpanStructureList(null))
        assertEquals("[]", spans.fromSpanStructureList(emptyList()))
        assertTrue(spans.toSpanStructureList(null).isEmpty())
        assertTrue(spans.toSpanStructureList("[]").isEmpty())
    }

    @Test fun actionSelectionIsStoredByIdEvenForIdenticalLabels() {
        val network = listOf(NetworkAction("a", "Да"), NetworkAction("b", "Да"))
        val actions = ActionEntity.map(network, listOf("b"))
        val converter = ActionConverter()
        val restored = converter.toActions(converter.fromActions(actions))!!
        assertEquals(listOf(false, true), restored.map { it.isSelected })
        assertEquals(network, restored.map { NetworkAction.map(it) })
        assertNull(converter.toActions(converter.fromActions(null)))
        assertEquals(emptyList<ActionEntity>(), converter.toActions(converter.fromActions(emptyList())))
    }

    @Test fun keyboardRetainsRowsSelectionAndLinkMetadata() {
        val button = NetworkButton("a", "Да", "yes", NetworkButtonOperation.ACTION,
            NetworkButtonColor.PRIMARY, imageEmoji = "✓", hasFullSize = false)
        val link = button.copy(buttonId = "link", action = "https://example.test",
            typeOperation = NetworkButtonOperation.URL, hasFullSize = true)
        val network = NetworkKeyboard(listOf(listOf(button, button.copy(buttonId = "b")), listOf(link)))
        val converter = KeyboardConverter()
        val stored = converter.fromActions(KeyboardEntity.map(network, listOf("b")))
        val restored = converter.toActions(stored)!!
        assertEquals(listOf(false, true, false), restored.buttons.flatten().map { it.selected })
        assertEquals(network, NetworkKeyboard.map(restored))
        assertNull(converter.toActions(converter.fromActions(null)))
    }

    @Test fun fileAndDownloadStatesPreserveNullAndKnownValues() {
        with(TypeFileConverter()) {
            assertNull(toTypeFile(fromTypeFile(null)))
            TypeFile.values().forEach { assertEquals(it, toTypeFile(fromTypeFile(it))) }
        }
        with(TypeDownloadProgressConverter()) {
            assertNull(toTypeFile(fromTypeFile(null)))
            TypeDownloadProgress.values().forEach { assertEquals(it, toTypeFile(fromTypeFile(it))) }
        }
    }

    @Test fun deliveryCodesRemainCompatibleWithStoredMessages() {
        val converter = MessageTypeConverter()
        assertEquals(11, converter.fromMessageType(MessageType.RECEIVED_BY_MEDIATOR))
        assertEquals(MessageType.RECEIVED_BY_OPERATOR, converter.toMessageType(12))
        assertEquals(MessageType.INFO_MESSAGE, converter.toMessageType(-2))
        assertEquals(MessageType.DEFAULT, converter.toMessageType(999))
    }
}
