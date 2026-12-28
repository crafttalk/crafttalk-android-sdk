package com.crafttalk.chat.data.local.db

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.platform.app.InstrumentationRegistry
import com.crafttalk.chat.data.local.db.database.ChatDatabase
import com.crafttalk.chat.data.local.db.entity.MessageMetaEntity
import com.crafttalk.chat.data.local.db.migrations.*
import com.crafttalk.chat.di.modules.init.DBModule
import java.io.File
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatDatabaseMigrationTest {
    @Test fun earlyMigrationsKeepMessageAndAddEmptyReplyAndMediaFields() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL("""CREATE TABLE messages (
                        uuid TEXT NOT NULL, id TEXT NOT NULL PRIMARY KEY, is_reply INTEGER NOT NULL,
                        message_type INTEGER NOT NULL, parent_msg_id TEXT, timestamp INTEGER NOT NULL,
                        message TEXT, spanStructureList TEXT NOT NULL, actions TEXT, attachment_url TEXT,
                        attachment_type TEXT, attachment_name TEXT, attachment_size INTEGER,
                        operator_id TEXT, operator_preview TEXT, operator_name TEXT, height INTEGER, width INTEGER)""")
                    db.execSQL("""INSERT INTO messages
                        (uuid, id, is_reply, message_type, timestamp, message, spanStructureList, attachment_name)
                        VALUES ('visitor','original',1,1,123,'Hello','[]','report.pdf')""")
                }
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
                    error("Unexpected automatic upgrade")
            }).build()
        val helper = FrameworkSQLiteOpenHelperFactory().create(config)
        try {
            val db = helper.writableDatabase
            listOf(Migration_1_2, Migration_2_3, Migration_3_4, Migration_4_5, Migration_5_6, Migration_6_7)
                .forEach { it.migrate(db) }
            db.query("""SELECT id, message, span_structure_list, attachment_name, replied_message_span_structure_list,
                replied_message_id, dialog_id, attachment_download_progress_type, keyboard, widget, arrival_time
                FROM messages""").use { row ->
                assertEquals(1, row.count)
                assertTrue(row.moveToFirst())
                assertEquals(listOf("original", "Hello", "[]", "report.pdf", "[]"), (0..4).map { row.getString(it) })
                for (column in 5 until row.columnCount) assertTrue(row.getColumnName(column), row.isNull(column))
            }
        } finally {
            helper.close()
        }
    }

    @Test fun versionsSevenAndNineResetOnlyHistoryWhileEightRecreatesTheDatabase() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val schema = instrumentation.context.assets.open("chat-v10.sql").bufferedReader().use { it.readText() }
        for (version in listOf(7, 8, 9)) {
            val context = MigrationTestContext(instrumentation.targetContext)
            try {
                context.openOrCreateDatabase("chat.db", Context.MODE_PRIVATE, null).use { legacy ->
                    // Exercise the registered upgrade paths on compatible tables without the v10 identity record.
                    schema.substringBefore("CREATE TABLE IF NOT EXISTS room_master_table")
                        .split(';').filter { it.isNotBlank() }.forEach { legacy.execSQL(it) }
                    legacy.execSQL("""INSERT INTO messages (uuid,id,is_reply,message_type,timestamp,
                        span_structure_list,replied_message_span_structure_list) VALUES ('v','old',1,1,1,'[]','[]')""")
                    legacy.execSQL("INSERT INTO persons VALUES ('operator','preview')")
                    legacy.execSQL("INSERT INTO files (uuid,file_name) VALUES ('v','document')")
                    legacy.version = version
                }
                val db = DBModule().provideChatDatabase(context)
                try {
                    assertEquals(11, db.openHelper.writableDatabase.version)
                    assertTrue(db.messageDao().getAllMessages().isEmpty())
                    assertEquals(if (version == 8) null else "preview", db.personDao().getPersonPreview("operator"))
                    assertEquals(if (version == 8) emptyList() else listOf("document"), db.fileDao().getFilesNames())
                } finally {
                    db.close()
                }
            } finally {
                SQLiteDatabase.deleteDatabase(context.getDatabasePath("chat.db"))
            }
        }
    }

    @Test fun upgradingFromVersion10KeepsHistoryAndAllowsNewMetadata() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = MigrationTestContext(instrumentation.targetContext)
        val name = "chat.db"
        fun withRoom(readOrWrite: (ChatDatabase) -> Unit) {
            val db = DBModule().provideChatDatabase(context)
            try {
                readOrWrite(db)
            } finally {
                db.close()
            }
        }

        try {
            context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { legacy ->
                val schema = instrumentation.context.assets.open("chat-v10.sql")
                    .bufferedReader().use { it.readText() }
                schema.split(';').filter { it.isNotBlank() }.forEach { legacy.execSQL(it) }
                legacy.execSQL("""
                    INSERT INTO messages (uuid, id, is_reply, message_type, timestamp, message,
                        span_structure_list, replied_message_span_structure_list, replied_message_id,
                        attachment_name, dialog_id) VALUES
                        ('visitor', 'question', 0, 1, 100, 'Question', '[]', '[]', NULL, NULL, 'dialog'),
                        ('visitor', 'answer', 1, 1, 200, 'Answer', '[]', '[]', 'question', 'help.pdf', 'dialog')
                """.trimIndent())
                legacy.execSQL("INSERT INTO persons (person_id, person_preview) VALUES ('agent', 'avatar.png')")
                legacy.execSQL("INSERT INTO files (uuid, file_name) VALUES ('visitor', 'help.pdf')")
                legacy.version = 10
            }

            withRoom { db ->
                val dao = db.messageDao()
                val history = dao.getAllMessages()
                assertEquals(11, db.openHelper.writableDatabase.version)
                assertEquals(listOf("answer", "question"), history.map { it.id })
                assertEquals(listOf("Answer", "Question"), history.map { it.message })
                assertEquals(listOf(200L, 100L), history.map { it.timestamp })
                val (answer, question) = history
                assertTrue(answer.isReply)
                assertFalse(question.isReply)
                assertEquals(question.id, answer.repliedMessageId)
                assertEquals("help.pdf", answer.attachmentName)
                assertEquals("dialog", answer.dialogId)
                assertEquals("visitor", question.uuid)
                assertNull(answer.meta)
                assertNull(question.meta)
                assertEquals("avatar.png", db.personDao().getPersonPreview("agent"))
                assertEquals(listOf("help.pdf"), db.fileDao().getFilesNames())

                dao.insertMessage(answer.copy(id = "new-answer", meta = MessageMetaEntity(skipScore = "true")))
            }
            withRoom { db ->
                assertEquals("true", db.messageDao().getMessageById("new-answer")?.meta?.skipScore)
            }
        } finally {
            SQLiteDatabase.deleteDatabase(context.getDatabasePath(name))
        }
    }
}

private class MigrationTestContext(base: Context) : ContextWrapper(base) {
    private val prefix = "migration-${UUID.randomUUID()}-"

    override fun getApplicationContext(): Context = this
    override fun getDatabasePath(name: String): File = baseContext.getDatabasePath(prefix + name)

    // Older Android versions open SQLite files through the context instead of getDatabasePath.
    override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
        openOrCreateDatabase(name, mode, factory, null)

    override fun openOrCreateDatabase(
        name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?
    ): SQLiteDatabase = baseContext.openOrCreateDatabase(prefix + name, mode, factory, errorHandler)
}
