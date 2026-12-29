package com.shomer.messages.data

import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.platform.app.InstrumentationRegistry
import com.shomer.messages.sms.IncomingQueue
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

/** Actual Room/SQLite persistence, using only fictional synthetic data. */
class IncomingQueueDeviceTest {
    @Test fun admittedBurstSurvivesReopenAndPreservesExactReceiptIdentity() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "incoming-test-${UUID.randomUUID()}.db"
        fun open() = Room.databaseBuilder(app, AppDb::class.java, name).build()
        var db = open()
        try {
            val original = ArrayList<Long>()
            repeat(300) { i ->
                val digest = ProviderMessageIdentity.incomingSmsDigest(5, "3gpp",
                    arrayOf(byteArrayOf((i shr 8).toByte(), i.toByte())))!!
                val id = IncomingQueue.admitEvent(db, IncomingEvent(
                    eventKey = IncomingQueue.eventKey(digest), kind = IncomingQueue.SMS,
                    address = "2025550101", body = "synthetic-$i", subId = 5, digest = digest))
                assertTrue(id > 0)
                original += id
                assertEquals(-1L, IncomingQueue.admitEvent(db, IncomingEvent(
                    eventKey = IncomingQueue.eventKey(digest), kind = IncomingQueue.SMS,
                    address = "2025550101", body = "synthetic-$i", subId = 5, digest = digest)))
            }
            // Unknown line is deliberately not deduplicated by body/timestamp.
            assertNull(ProviderMessageIdentity.incomingSmsDigest(-1, "3gpp", arrayOf(byteArrayOf(1))))
            repeat(2) {
                assertTrue(IncomingQueue.admitEvent(db, IncomingEvent(
                    eventKey = IncomingQueue.eventKey(null), kind = IncomingQueue.SMS,
                    address = "2025550102", body = "same", subId = -1)) > 0)
            }
            val first = original.first()
            assertEquals(1, db.incomingEvents().beginProvider(first))
            db.incomingEvents().rememberProvider(first, 123L)
            db.close()
            db = open()
            assertNotNull(db.incomingEvents().byId(first))
            assertTrue(db.incomingEvents().byId(first)!!.providerStarted)
            assertEquals(123L, db.incomingEvents().byId(first)!!.providerId)
            assertEquals(0, db.incomingEvents().beginProvider(first))
            assertEquals(302, db.incomingEvents().count())
            var count = 0
            while (true) {
                val batch = db.incomingEvents().due(IncomingQueue.SMS, 100, 24)
                if (batch.isEmpty()) break
                assertTrue(batch.size <= 24)
                for (row in batch) { db.incomingEvents().remove(row.id); count++ }
            }
            assertEquals(302, count)
            assertEquals(0, db.incomingEvents().count())
        } finally { db.close(); app.deleteDatabase(name) }
    }

    @Test fun exactLegacyMmsLocatorMovesPrivatelyAndDispatchHistoryIsRetained() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "migration-test-${UUID.randomUUID()}.db"
        val oldBody = MmsStub.encode("https://synthetic.invalid/token", "tx", 5)
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(app).name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(14) {
                    override fun onConfigure(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                        db.setForeignKeyConstraintsEnabled(true)
                    }
                    override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                        // Exact v14 columns used by migration and original
                        // outgoing_dispatch table contract, not a fake DAO.
                        db.execSQL("CREATE TABLE messages(id INTEGER PRIMARY KEY NOT NULL, body TEXT NOT NULL, isMine INTEGER NOT NULL, isMms INTEGER NOT NULL, inboundPduDigest TEXT, elementsExtracted INTEGER NOT NULL, filterPass INTEGER NOT NULL, filterCode TEXT NOT NULL)")
                        db.execSQL("CREATE TABLE elements(id INTEGER PRIMARY KEY NOT NULL,messageId INTEGER NOT NULL,value TEXT NOT NULL)")
                        db.execSQL("CREATE TABLE outgoing_dispatch(messageId INTEGER NOT NULL,target TEXT NOT NULL,token TEXT NOT NULL,isMms INTEGER NOT NULL,sent TEXT NOT NULL,delivered TEXT NOT NULL,providerId INTEGER,providerDate INTEGER,stagedFile TEXT,handoffState INTEGER NOT NULL DEFAULT 0,providerFingerprint TEXT,PRIMARY KEY(messageId,target),FOREIGN KEY(messageId) REFERENCES messages(id) ON DELETE CASCADE)")
                        db.execSQL("INSERT INTO messages VALUES(1,?,0,1,NULL,1,1,'old')", arrayOf(oldBody))
                        db.execSQL("INSERT INTO messages VALUES(2,'ordinary retained',1,0,'digest',1,0,'')")
                        db.execSQL("INSERT INTO elements VALUES(1,1,'https://synthetic.invalid/token')")
                        db.execSQL("INSERT INTO elements VALUES(2,2,'ordinary')")
                        db.execSQL("INSERT INTO outgoing_dispatch VALUES(2,'test','token-a',0,'s','.',123,42,'staged',1,'fingerprint-a')")
                    }
                    override fun onUpgrade(db: androidx.sqlite.db.SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = error("unexpected")
                }).build())
        try {
            val db = helper.writableDatabase
            db.beginTransaction()
            try {
                AppDb.MIGRATION_14_15.migrate(db)
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            db.query("SELECT body,filterPass,filterCode,mmsTransferState FROM messages WHERE id=1").use {
                assertTrue(it.moveToFirst()); assertEquals(MmsStub.pendingBody(), it.getString(0))
                assertEquals(0,it.getInt(1)); assertEquals("",it.getString(2)); assertEquals(0,it.getInt(3))
            }
            db.query("SELECT originalBody FROM legacy_mms_stub WHERE messageId=1").use {
                assertTrue(it.moveToFirst()); assertEquals(oldBody,it.getString(0))
            }
            db.query("SELECT body FROM messages WHERE id=2").use {
                assertTrue(it.moveToFirst()); assertEquals("ordinary retained",it.getString(0))
            }
            db.query("SELECT messageId FROM elements").use {
                assertTrue(it.moveToFirst()); assertEquals(2L,it.getLong(0)); assertFalse(it.moveToNext())
            }
            db.query("SELECT token,providerId,providerDate,stagedFile,handoffState,providerFingerprint FROM outgoing_dispatch").use {
                assertTrue(it.moveToFirst()); assertEquals("token-a",it.getString(0))
                assertEquals(123L,it.getLong(1)); assertEquals(42L,it.getLong(2))
                assertEquals("staged",it.getString(3)); assertEquals(1,it.getInt(4)); assertEquals("fingerprint-a",it.getString(5))
            }
            db.execSQL("INSERT INTO outgoing_dispatch VALUES(2,'test','token-b',0,'.','.',124,43,NULL,0,'fingerprint-b')")
            db.query("SELECT COUNT(*) FROM outgoing_dispatch").use { assertTrue(it.moveToFirst()); assertEquals(2,it.getInt(0)) }
            db.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
            db.execSQL("DELETE FROM messages WHERE id=2")
            db.query("SELECT COUNT(*) FROM outgoing_dispatch").use { assertTrue(it.moveToFirst()); assertEquals(0,it.getInt(0)) }
        } finally { helper.close(); app.deleteDatabase(name) }
    }

    @Test fun provisionalProgressIsNotExposedThroughCodeOnlyProjection() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(app, AppDb::class.java).build()
        try {
            val convo = db.conversations().insert(ConversationEntity(convoKey="test",addresses="test",
                filtered=true,walled=true))
            val row = db.messages().insert(MessageEntity(convoId=convo,address="test",body=MmsStub.pendingBody(),
                date=1,isMine=false,status=MsgStatus.RECEIVED,isMms=true,read=false,
                telephonyId=42,telephonyIsMms=true,providerFingerprint="exact"))
            assertEquals(0,db.messages().setMmsTransferState(42,"wrong",MmsStub.pendingBody(),MmsTransferState.DOWNLOADING))
            assertEquals(1,db.messages().setMmsTransferState(42,"exact",MmsStub.pendingBody(),MmsTransferState.DOWNLOADING))
            assertEquals(MmsTransferState.DOWNLOADING,db.messages().byId(row)!!.mmsTransferState)
            assertNull(db.messages().visibleById(convo,row))
            assertTrue(db.messages().latest(convo,20).isEmpty())
        } finally { db.close() }
    }
}
