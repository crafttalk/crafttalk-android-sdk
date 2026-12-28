package com.crafttalk.chat.presentation

import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.platform.app.InstrumentationRegistry
import com.bumptech.glide.Glide
import com.crafttalk.chat.R
import com.crafttalk.chat.data.local.db.entity.ActionEntity
import com.crafttalk.chat.data.local.db.entity.MessageEntity
import com.crafttalk.chat.data.local.db.entity.WidgetEntity
import com.crafttalk.chat.domain.entity.file.TypeDownloadProgress
import com.crafttalk.chat.domain.entity.file.TypeFile
import com.crafttalk.chat.domain.entity.message.MessageType
import com.crafttalk.chat.presentation.adapters.AdapterListMessages
import com.crafttalk.chat.presentation.base.BaseViewHolder
import com.crafttalk.chat.presentation.helper.groupers.groupPageByDate
import com.crafttalk.chat.presentation.helper.mappers.messageModelMapper
import com.crafttalk.chat.presentation.model.MessageModel
import com.crafttalk.chat.utils.ChatParams
import com.crafttalk.chat.utils.ClickableLinkMode
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Calendar
import java.util.Locale
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class MessageBindingTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val oldLocale = ChatParams.locale
    private val oldPatterns = ChatParams.phonePatterns
    private val oldLinks = ChatParams.clickableLinkMode
    private val opened = mutableListOf<Triple<String, String, String>>()
    private val previews = mutableListOf<Triple<TypeFile, String, String>>()
    private val replies = mutableListOf<String>()
    private val widgets = mutableListOf<Pair<String, Any>>()
    private val message = MessageEntity("visitor", "first", true, MessageType.MESSAGE.valueType,
        timestamp = 42, message = "Заказ", operatorName = "Анна")
    private val file = message.copy(attachmentType = TypeFile.FILE, attachmentUrl = "/first",
        attachmentName = "first.pdf", attachmentSize = 1500L)

    @Before fun init() {
        ChatParams.locale = Locale.US
        ChatParams.phonePatterns = emptyArray()
        ChatParams.clickableLinkMode = ClickableLinkMode.ALL
        context.initializeChatTheme()
    }

    @After fun restore() {
        ChatParams.locale = oldLocale
        ChatParams.phonePatterns = oldPatterns
        ChatParams.clickableLinkMode = oldLinks
    }

    private fun map(row: MessageEntity) = messageModelMapper(row, context)

    private fun adapter() = AdapterListMessages(
        downloadOrOpenDocument = { id, name, url -> opened.add(Triple(id, name, url)) },
        openImage = { name, url, _ -> previews.add(Triple(TypeFile.IMAGE, name, url)) },
        openGif = { name, url, _ -> previews.add(Triple(TypeFile.GIF, name, url)) },
        downloadFile = { _, _, _ -> error("Unexpected download") },
        selectAction = { _, _ -> error("Unexpected action") },
        selectButton = { _, _, _ -> error("Unexpected button") },
        selectReplyMessage = { replies.add(it) },
        getWidgetView = { TextView(context) },
        findItemsViewOnWidget = { id, view, items -> items[id] = view },
        bindWidget = { id, _, items, payload ->
            assertEquals(setOf(id), items.keys)
            widgets.add(id to payload)
        },
        updateData = { _, _, _ -> error("Unexpected resize") }
    )

    @Suppress("UNCHECKED_CAST")
    private fun holder(item: MessageModel): BaseViewHolder<MessageModel> {
        val parent = RecyclerView(context).apply { layoutManager = LinearLayoutManager(context) }
        val holder = adapter().onCreateViewHolder(parent, item.getLayout())
        return holder as BaseViewHolder<MessageModel>
    }

    private fun View.label(id: Int) = findViewById<TextView>(id).text.toString()
    private fun View.visible(id: Int) = findViewById<View>(id).visibility == View.VISIBLE

    @Test fun recycledDocumentRowsResetSizeAndProgressAndOpenOnlyTheCurrentFile() {
        instrumentation.runOnMainSync {
            for (operator in listOf(true, false)) {
                for (caption in listOf(null, "Счёт")) {
                    opened.clear()
                    val row = file.copy(message = caption, isReply = operator,
                        attachmentDownloadProgressType = TypeDownloadProgress.DOWNLOADING)
                    val holder = holder(map(row))
                    val view = holder.itemView
                    holder.bindTo(map(row))
                    assertTrue(view.visible(R.id.progress_download))
                    assertEquals("first.pdf", view.label(R.id.file_name))
                    assertEquals("1.5 " + context.getString(R.string.com_crafttalk_chat_file_size_Kb), view.label(R.id.file_size))
                    if (caption != null) {
                        assertEquals(caption, view.label(if (operator) R.id.server_message else R.id.user_message))
                    }
                    val next = row.copy(id = "next", attachmentName = "second.pdf", attachmentUrl = "/next",
                        attachmentSize = null, attachmentDownloadProgressType = TypeDownloadProgress.DOWNLOADED)
                    holder.bindTo(map(next))
                    assertFalse(view.visible(R.id.progress_download))
                    assertEquals("", view.label(R.id.file_size))
                    assertEquals("second.pdf", view.label(R.id.file_name))
                    val target = if (caption == null) view else view.findViewById<View>(R.id.file_icon)
                    target.performClick()
                    assertEquals(listOf(Triple("next", "second.pdf", "/next")), opened)
                }
            }
        }
    }

    @Test fun quoteSwitchesFromTextToDocumentThenDisappearsOnReuse() {
        instrumentation.runOnMainSync {
            for (operator in listOf(true, false)) {
                replies.clear()
                val plain = message.copy(isReply = operator)
                val quoted = map(plain.copy(repliedMessageId = "text", repliedMessageText = "Письмо"))
                val holder = holder(quoted)
                val view = holder.itemView
                val container = view.findViewById<View>(R.id.replied_message_container)
                holder.bindTo(quoted)
                assertEquals("Письмо", view.label(R.id.replied_message))
                container.performClick()
                holder.bindTo(map(plain.copy(repliedMessageId = "file", repliedMessageAttachmentName = "quote.txt",
                    repliedMessageAttachmentType = TypeFile.FILE, repliedMessageAttachmentUrl = "/quote")))
                assertFalse(view.visible(R.id.replied_message))
                assertTrue(view.visible(R.id.replied_file_info))
                assertEquals("quote.txt", view.label(R.id.file_name))
                container.performClick()
                holder.bindTo(map(plain))
                assertFalse(view.visible(R.id.replied_message_container))
                container.performClick()
                assertEquals(listOf("text", "file"), replies)
            }
        }
    }

    @Test fun deliveryStatusDoesNotLeakFromConfirmedToPendingUserMessage() {
        instrumentation.runOnMainSync {
            val user = message.copy(isReply = false)
            val holder = holder(map(user))
            for (type in listOf(MessageType.RECEIVED_BY_MEDIATOR, MessageType.RECEIVED_BY_OPERATOR)) {
                holder.bindTo(map(user.copy(messageType = type.valueType)))
                assertTrue(holder.itemView.visible(R.id.status))
            }
            holder.bindTo(map(user))
            assertFalse(holder.itemView.visible(R.id.status))
        }
    }

    @Test fun operatorActionsDisappearWhenNextRowHasNoOptions() {
        instrumentation.runOnMainSync {
            val options = listOf(ActionEntity("one", "Да", false), ActionEntity("two", "Нет", false))
            for (plain in listOf(message, file)) {
                val holder = holder(map(plain))
                val actions = holder.itemView.findViewById<RecyclerView>(R.id.actions_list)
                holder.bindTo(map(plain.copy(actions = options)))
                assertEquals(View.VISIBLE, actions.visibility)
                assertEquals(2, actions.adapter?.itemCount)
                holder.bindTo(map(plain))
                assertEquals(View.GONE, actions.visibility)
            }
        }
    }

    @Test fun widgetReuseRebindsPayloadAndReplacesViewOnlyWhenTypeChanges() {
        instrumentation.runOnMainSync {
            fun widget(id: String, data: Int) = map(message.copy(widget = WidgetEntity(id, "Widget", data)))
            val first = widget("poll", 1)
            val holder = holder(first)
            val container = holder.itemView.findViewById<ViewGroup>(R.id.widget_container)
            holder.bindTo(first)
            val original = container.getChildAt(0)
            holder.bindTo(widget("poll", 2))
            assertSame(original, container.getChildAt(0))
            holder.bindTo(widget("card", 3))
            assertNotSame(original, container.getChildAt(0))
            assertEquals(1, container.childCount)
            assertEquals(listOf("poll" to 1, "poll" to 2, "card" to 3), widgets)
        }
    }

    @Test fun regroupingAfterHistoryLoadMovesDateMarkerToOldestMessageOfEachDay() {
        instrumentation.runOnMainSync {
            val day = Calendar.getInstance().apply { set(2020, Calendar.JANUARY, 2, 12, 0) }
            val recent = map(message.copy(timestamp = day.timeInMillis))
            val earlier = map(message.copy(id = "earlier", timestamp = day.timeInMillis - 1000))
            day.add(Calendar.DAY_OF_MONTH, -1)
            val yesterday = map(message.copy(id = "yesterday", timestamp = day.timeInMillis))
            val holder = holder(recent)
            groupPageByDate(listOf(recent))
            holder.bindTo(recent)
            assertTrue(holder.itemView.visible(R.id.date))
            assertTrue(holder.itemView.label(R.id.date).endsWith("2020"))
            groupPageByDate(listOf(recent, earlier, yesterday))
            holder.bindTo(recent)
            assertFalse(holder.itemView.visible(R.id.date))
            assertTrue(earlier.isFirstMessageInDay)
            assertTrue(yesterday.isFirstMessageInDay)
        }
    }

    @Test fun mediaOpensTheCorrectViewerOnlyAfterDimensionsAreKnown() {
        // Keep Glide requests local and pending until the click has been checked.
        ServerSocket(0, 32, InetAddress.getByName("127.0.0.1")).use { server ->
            instrumentation.runOnMainSync {
                for (operator in listOf(true, false)) {
                    for (type in listOf(TypeFile.IMAGE, TypeFile.GIF)) {
                        for (caption in listOf(null, "Фото")) {
                            val name = if (type == TypeFile.IMAGE) "photo.png" else "animation.gif"
                            val url = "http://127.0.0.1:${server.localPort}/$name"
                            val row = message.copy(isReply = operator, attachmentUrl = url,
                                attachmentName = name, attachmentType = type, message = caption)
                            val holder = holder(map(row))
                            val mediaId = when {
                                caption != null -> if (operator) R.id.server_media else R.id.user_media
                                type == TypeFile.GIF -> if (operator) R.id.server_gif else R.id.user_gif
                                else -> if (operator) R.id.server_image else R.id.user_image
                            }
                            val media = holder.itemView.findViewById<ImageView>(mediaId)
                            try {
                                previews.clear()
                                holder.bindTo(map(row))
                                media.performClick()
                                assertTrue(previews.isEmpty())
                                val portrait = type == TypeFile.IMAGE
                                holder.bindTo(map(row.copy(width = if (portrait) 50 else 100,
                                    height = if (portrait) 100 else 50)))
                                assertEquals(portrait, media.layoutParams.height > media.layoutParams.width)
                                media.performClick()
                                assertEquals(listOf(Triple(type, name, url)), previews)
                            } finally {
                                Glide.with(context).clear(media)
                            }
                        }
                    }
                }
            }
        }
    }

    @Test fun transferAndInfoRowsShowOperatorNameAndFormattedNotice() {
        instrumentation.runOnMainSync {
            val join = map(message.copy(messageType = MessageType.CONNECTED_OPERATOR.valueType))
            val transfer = holder(join)
            transfer.bindTo(join)
            assertEquals(context.getString(R.string.com_crafttalk_chat_message_join, "Анна"),
                transfer.itemView.label(R.id.server_message))
            val info = map(MessageEntity.mapInfoMessage("visitor", "<strong>Важно</strong>", 12, 13))
            val notice = holder(info)
            notice.bindTo(info)
            assertEquals("Важно", notice.itemView.label(R.id.info_message))
        }
    }
}
