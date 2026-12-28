package com.crafttalk.chat.data

import com.crafttalk.chat.data.local.db.entity.MessageEntity
import com.crafttalk.chat.domain.entity.file.TypeFile
import com.crafttalk.chat.domain.entity.message.MessageType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class MessageIdentityTest {
    private val message = MessageEntity(
        uuid = "reader", id = "local", isReply = true, messageType = MessageType.MESSAGE.valueType,
        timestamp = 10_000, message = "Счёт", parentMsgId = "order", operatorName = "Анна",
        attachmentUrl = "/invoice", attachmentType = TypeFile.FILE, attachmentName = "invoice.pdf"
    )

    @Test
    fun serverCopyIsDeduplicatedWithinOneSecondInEitherDirection() {
        for (delta in listOf(-1000L, 0L, 1000L)) {
            val server = message.copy(id = "server", timestamp = message.timestamp + delta)
            assertEquals(1, hashSetOf(message, server).size)
        }
        for (delta in listOf(-1001L, 1001L)) {
            assertNotEquals(message, message.copy(timestamp = message.timestamp + delta))
        }
    }

    @Test
    fun differentSenderContentOrAttachmentKeepsBothMessages() {
        val distinct = listOf(
            message.copy(uuid = "other"), message.copy(isReply = false),
            message.copy(parentMsgId = null), message.copy(message = null),
            message.copy(attachmentUrl = "/another"), message.copy(attachmentType = TypeFile.IMAGE),
            message.copy(attachmentName = "other.pdf"), message.copy(operatorName = "Мария")
        )
        distinct.forEach { assertNotEquals(message, it) }
    }
}
