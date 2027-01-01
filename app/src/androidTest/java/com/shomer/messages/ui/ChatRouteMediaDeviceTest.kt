package com.shomer.messages.ui

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.SystemClock
import android.provider.Telephony
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.room.withTransaction
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.viewpager2.widget.ViewPager2
import com.shomer.messages.R
import com.shomer.messages.data.*
import com.shomer.messages.notify.NotificationOpenActivity
import com.shomer.messages.util.Prefs
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Real Activities, Room, private image, physical D-pad/Back/OK
 * on the disposable AOSP emulator. No carrier operations. */
class ChatRouteMediaDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test fun pdfAndDocumentStagingKeepsExactBytesAndSharesResolve() = runBlocking {
        val ctx = context
        val parts = File(ctx.filesDir, "parts").apply { mkdirs() }
        val src = File(parts, "sample.pdf").apply { writeBytes("%PDF-1.4\n%%EOF".toByteArray()) }
        val text = File(parts, "notes.txt").apply { writeBytes(byteArrayOf(65, 0, 66)) }
        val huge = File(parts, "huge.pdf").apply {
            java.io.RandomAccessFile(this, "rw").use { it.setLength(49L * 1024 * 1024) }
        }
        val staged = mutableListOf<Triple<String, String, String>>()
        try {
            for ((source, mime) in listOf(src to "application/pdf", text to "application/octet-stream")) {
                val uri = androidx.core.content.FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", source)
                val result = ComposeAttachments.stage(ctx, uri, staged)
                assertNull(result.failure)
                val item = checkNotNull(result.item)
                staged.add(item)
                assertEquals(mime, item.second)
                assertEquals(source.name, item.third)
                assertArrayEquals(java.nio.file.Files.readAllBytes(source.toPath()),
                    java.nio.file.Files.readAllBytes(File(item.first).toPath()))
                assertNotNull("own private provider blocked on external share", ComposeAttachments.stage(ctx, uri, emptyList(), true).failure)
            }
            assertNotNull("raw external file URI rejected", ComposeAttachments.stage(ctx,
                android.net.Uri.fromFile(src), emptyList(), true).failure)
            val bigUri = androidx.core.content.FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", huge)
            val rejected = ComposeAttachments.stage(ctx, bigUri, staged)
            assertEquals(ComposeAttachments.Failure.LIMIT, rejected.failure)
            assertNull(rejected.item)
            val tooMany = ComposeAttachments.stage(ctx, bigUri, List(10) { staged.first() })
            assertEquals(ComposeAttachments.Failure.LIMIT, tooMany.failure)
            for (action in listOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE)) {
                val share = Intent(action).setType("application/pdf").addCategory(Intent.CATEGORY_DEFAULT).setPackage(ctx.packageName)
                assertTrue(ctx.packageManager.queryIntentActivities(share, 0).any {
                    it.activityInfo.name.endsWith(".ExternalComposeActivity")
                })
            }
        } finally {
            staged.forEach { File(it.first).delete() }
            src.delete(); text.delete(); huge.delete()
        }
    }

    private fun <T> ui(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return checkNotNull(result).getOrThrow()
    }

    private fun <T : Any> await(label: String, block: () -> T?): T {
        val until = SystemClock.uptimeMillis() + 35_000
        while (SystemClock.uptimeMillis() < until) {
            ui(block)?.let { return it }
            SystemClock.sleep(100)
        }
        error("Timed out: $label; ${diagnosticState()}")
    }

    private fun resumed(): Activity? =
        ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
            .firstOrNull { !it.isFinishing && !it.isDestroyed && it.hasWindowFocus() }

    private fun threads(): List<ThreadActivity> =
        Stage.values().filterNot { it == Stage.DESTROYED }.flatMap {
            ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(it)
        }.filterIsInstance<ThreadActivity>().distinct().filterNot { it.isFinishing || it.isDestroyed }

    private fun main(): MainActivity = await("inbox visible") {
        (resumed() as? MainActivity)?.takeIf { it.findViewById<View>(R.id.convoList)?.isShown == true }
    }

    private fun thread(id: Long): ThreadActivity = await("exact chat visible") {
        (resumed() as? ThreadActivity)?.takeIf { it.navigationConversation() == id &&
            it.findViewById<View>(R.id.msgList)?.isShown == true }
    }

    private fun open(from: Activity, route: ChatRoute) = ui { assertTrue(ChatNavigation.open(from, route)) }

    private fun start(component: Class<out Activity>, extras: Intent.() -> Unit = {}) = ui {
        context.startActivity(Intent(context, component).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).apply(extras))
    }

    private fun key(code: Int) {
        // API 30 Instrumentation.sendKeyDownUpSync creates two independent
        // zero-timestamp KeyEvents. sendKeySync fills their downTime separately;
        // that is not a physical press and exact release ownership rejects it.
        val down = SystemClock.uptimeMillis()
        instrumentation.sendKeySync(KeyEvent(down, down, KeyEvent.ACTION_DOWN, code, 0))
        SystemClock.sleep(20)
        val up = SystemClock.uptimeMillis()
        instrumentation.sendKeySync(KeyEvent(down, up, KeyEvent.ACTION_UP, code, 0))
        println("Physical ${KeyEvent.keyCodeToString(code)} downTime=$down upTime=$up (paired)")
    }

    /** Disposable synthetic AOSP fixture only. Capture the actual activity,
     * active/modal accessibility window, selected page and decoder readiness. */
    private fun diagnosticState(): String {
        val activities = runCatching {
            ui {
                listOf(Stage.RESUMED, Stage.STARTED, Stage.PAUSED).flatMap { stage ->
                    ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(stage).map { activity ->
                        val details = StringBuilder("$stage:${activity.javaClass.simpleName},windowFocus=${activity.hasWindowFocus()}," +
                            "touch=${activity.window.decorView.isInTouchMode},focusId=${activity.currentFocus?.id}")
                        if (activity is ThreadActivity) {
                            val list = activity.findViewById<RecyclerView>(R.id.msgList)
                            val adapter = list?.adapter
                            val selected = list?.let { rv -> rv.focusedChild?.let { rv.getChildViewHolder(it).itemId } }
                            details.append(",thread=${activity.navigationConversation()},selected=$selected,rows=" +
                                (if (adapter == null) emptyList() else (0 until adapter.itemCount).map(adapter::getItemId)))
                        } else if (activity is MediaViewerActivity) {
                            val pager = activity.findViewById<ViewPager2>(R.id.pager)
                            val recycler = pager?.getChildAt(0) as? RecyclerView
                            val holder = pager?.let { recycler?.findViewHolderForAdapterPosition(it.currentItem) }
                            val image = holder?.itemView?.findViewById<ZoomImageView>(R.id.pageImage)
                            val label = holder?.itemView?.findViewById<TextView>(R.id.pageLabel)
                            val status = activity.findViewById<TextView>(R.id.mediaStatus)
                            details.append(",name=${activity.findViewById<TextView>(R.id.mediaName)?.text}," +
                                "counter=${activity.findViewById<TextView>(R.id.mediaCounter)?.text}," +
                                "page=${pager?.currentItem},selectedPart=${holder?.itemId}," +
                                "status=${status?.text}/${status?.visibility},label=${label?.text}/${label?.visibility}," +
                                "imageShown=${image?.isShown},drawable=${image?.drawable?.javaClass?.simpleName}," +
                                "zoomed=${image?.isZoomedIn}")
                        }
                        details.toString()
                    }
                }
            }
        }.getOrElse { listOf("activity diagnostics failed: ${it.javaClass.simpleName}") }
        val activeWindow = runCatching {
            val root = instrumentation.uiAutomation.rootInActiveWindow
            if (root == null) "none" else {
                val lines = ArrayList<String>()
                fun walk(node: android.view.accessibility.AccessibilityNodeInfo) {
                    if (lines.size >= 80) return
                    if (node.packageName?.toString() != context.packageName) {
                        lines.add("outside-app: ${node.packageName}")
                        return
                    }
                    lines.add("${node.className}:${node.viewIdResourceName}:" +
                        "text=${node.text?.take(80)},focused=${node.isFocused}")
                    for (index in 0 until node.childCount) {
                        if (lines.size >= 80) break
                        node.getChild(index)?.let(::walk)
                    }
                }
                walk(root)
                lines.joinToString(separator = " | ")
            }
        }.getOrElse { "active-window diagnostics failed: ${it.javaClass.simpleName}" }
        return "activities=$activities; activeWindow=$activeWindow"
    }

    private fun imageFile(label: String): File {
        val file = File.createTempFile("synthetic-route-", ".png", File(context.filesDir, "parts").apply { mkdirs() })
        val image = Bitmap.createBitmap(384, 512, Bitmap.Config.ARGB_8888)
        try {
            image.eraseColor(if (label == "A") Color.rgb(30, 100, 160) else Color.rgb(120, 80, 30))
            file.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { image.recycle() }
        return file
    }

    private fun activeImage(viewer: MediaViewerActivity): ZoomImageView? {
        val pager = viewer.findViewById<ViewPager2>(R.id.pager) ?: return null
        val recycler = pager.getChildAt(0) as? RecyclerView ?: return null
        return recycler.findViewHolderForAdapterPosition(pager.currentItem)?.itemView
            ?.findViewById<ZoomImageView>(R.id.pageImage)
    }

    private data class RowFocusState(
        val resumed: Boolean, val shown: Boolean, val inTouchMode: Boolean,
        val ids: List<Long>, val bound: List<String>, val focusedId: Long?,
        val focusViewId: Int?, val header: Boolean, val targetFocused: Boolean,
        val composerShown: Boolean, val composerEnabled: Boolean, val composerFocused: Boolean,
    )

    private fun rowFocusState(thread: ThreadActivity, id: Long): RowFocusState = ui {
        val list = thread.findViewById<RecyclerView>(R.id.msgList)
        val adapter = list?.adapter
        val ids = if (adapter == null) emptyList() else
            (0 until adapter.itemCount).map(adapter::getItemId)
        val bound = if (list == null) emptyList() else (0 until list.childCount).map {
            val child = list.getChildAt(it)
            val holder = list.getChildViewHolder(child)
            "${holder.itemId}@${holder.bindingAdapterPosition}:shown=${child.isShown}," +
                "focusable=${child.isFocusable},touchFocusable=${child.isFocusableInTouchMode}," +
                "focused=${child.hasFocus()}"
        }
        val focusedId = list?.let { rv -> rv.focusedChild?.let { rv.getChildViewHolder(it).itemId } }
        val focusView = thread.currentFocus
        val target = list?.findViewHolderForItemId(id)?.itemView
        val composer = thread.findViewById<EditText>(R.id.composeInput)
        RowFocusState(resumed() === thread, list?.isShown == true,
            thread.window.decorView.isInTouchMode, ids, bound, focusedId,
            focusView?.id, focusView?.id == R.id.btnBack || focusView?.id == R.id.btnOverflow,
            focusedId == id && target?.isShown == true && target.hasFocus(),
            composer?.isShown == true, composer?.isEnabled == true, composer?.hasFocus() == true)
    }

    private fun focusExactRow(thread: ThreadActivity, id: Long) {
        // The row deliberately is not focusable in touch mode. Do not bypass
        // the real compose->scroll boundary with requestFocus() or a click.
        // First prove exact adapter membership, then use physical D-pad only.
        val bindDeadline = SystemClock.uptimeMillis() + 35_000
        var state = rowFocusState(thread, id)
        while (!(state.resumed && state.shown && id in state.ids) &&
            SystemClock.uptimeMillis() < bindDeadline) {
            SystemClock.sleep(100)
            state = rowFocusState(thread, id)
        }
        assertTrue("Exact synthetic row absent or window unavailable: target=$id state=$state",
            state.resumed && state.shown && id in state.ids)

        val actions = mutableListOf<String>()
        val focusDeadline = SystemClock.uptimeMillis() + 35_000
        var presses = 0
        while (SystemClock.uptimeMillis() < focusDeadline && presses < 30) {
            state = rowFocusState(thread, id)
            if (state.targetFocused && state.resumed && state.shown && !state.inTouchMode) return
            if (!state.resumed || !state.shown || id !in state.ids) {
                SystemClock.sleep(100)
                continue
            }
            val targetPos = state.ids.indexOf(id)
            val focusedPos = state.focusedId?.let(state.ids::indexOf) ?: -1
            val direction = when {
                state.header -> KeyEvent.KEYCODE_DPAD_DOWN
                focusedPos < 0 || targetPos <= focusedPos -> KeyEvent.KEYCODE_DPAD_UP
                else -> KeyEvent.KEYCODE_DPAD_DOWN
            }
            actions.add("press ${KeyEvent.keyCodeToString(direction)}: $state")
            key(direction)
            presses++
            SystemClock.sleep(300)
        }
        state = rowFocusState(thread, id)
        assertTrue("Physical D-pad did not focus exact synthetic row $id after $presses keys: " +
            "last=$state actions=$actions",
            state.targetFocused && state.resumed && state.shown && !state.inTouchMode)
    }

    private fun composerOwnsFocus(state: RowFocusState) = state.resumed && state.shown &&
        !state.inTouchMode && state.composerShown && state.composerEnabled && state.composerFocused

    private fun focusComposerFromNewestRow(thread: ThreadActivity, newestId: Long) {
        focusExactRow(thread, newestId)
        val actions = mutableListOf<String>()
        val until = SystemClock.uptimeMillis() + 35_000
        var state = rowFocusState(thread, newestId)
        val before = state
        while (!composerOwnsFocus(state) && actions.size < 20 && SystemClock.uptimeMillis() < until) {
            assertTrue("Lost exact newest row/window before reaching composer: before=$before last=$state actions=$actions",
                state.resumed && state.shown && newestId in state.ids &&
                    (state.focusedId == newestId || state.composerFocused))
            actions.add("press DPAD_DOWN: $state")
            key(KeyEvent.KEYCODE_DPAD_DOWN)
            SystemClock.sleep(300)
            state = rowFocusState(thread, newestId)
        }
        assertTrue("Physical Down did not reach the exact composer: before=$before last=$state actions=$actions",
            composerOwnsFocus(state))
    }

    private fun verifyComposerRemainsFocused(thread: ThreadActivity, target: Long, before: RowFocusState) {
        val until = SystemClock.uptimeMillis() + 35_000
        var state = rowFocusState(thread, target)
        val first = state
        while (!composerOwnsFocus(state) && SystemClock.uptimeMillis() < until) {
            SystemClock.sleep(100)
            state = rowFocusState(thread, target)
        }
        assertTrue("Same-route notification failed to restore actual composer ownership: " +
            "before=$before initial=$first last=$state", composerOwnsFocus(state))
    }

    private fun viewerNamed(name: String): MediaViewerActivity = await("exact image decoded") {
        val viewer = resumed() as? MediaViewerActivity ?: return@await null
        val image = activeImage(viewer)
        viewer.takeIf { viewer.findViewById<TextView>(R.id.mediaName)?.text?.toString()
            ?.startsWith(name) == true && image != null && image.isShown && image.drawable != null }
    }

    @Test fun singleChatRouteAndMediaSurviveConcurrentLocalState(): Unit = runBlocking {
        assertTrue("Synthetic Android11 emulator only", Build.VERSION.SDK_INT == 30 &&
            (Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish" ||
                Build.FINGERPRINT.contains("generic") || Build.MODEL.contains("sdk_gphone", true)))
        assertTrue(context.packageName.endsWith(".debug"))
        assertEquals(context.packageName, Telephony.Sms.getDefaultSmsPackage(context))
        val prefs = Prefs.get(context)
        val notesWasEnabled = prefs.notesEnabled
        prefs.permissionsAsked = true
        prefs.batteryPromptShown = true
        prefs.softkeySetupDone = true
        prefs.importDone = true
        val repo = Repo.get(context)
        check(DatabaseRecovery.ready(context))
        val db = repo.db
        val files = mutableListOf<File>()
        val messages = mutableListOf<Long>()
        val chats = mutableListOf<Long>()
        val now = System.currentTimeMillis()
        val aFile = imageFile("A").also(files::add)
        val bFile = imageFile("B").also(files::add)
        val extra = imageFile("B").also(files::add)
        try {
            for (number in listOf("2025550191", "2025550192")) {
                assertNull(db.conversations().byKey(number))
                chats += db.conversations().insert(ConversationEntity(convoKey = number, addresses = number,
                    customName = "Synthetic route " + number.takeLast(1), snippet = "Synthetic local image",
                    snippetDate = now))
            }
            suspend fun addPicture(chat: Long, file: File, name: String, date: Long): Long = db.withTransaction {
                val id = db.messages().insert(MessageEntity(convoId = chat, address = "synthetic",
                    body = "Synthetic local image", date = date, isMine = false,
                    status = MsgStatus.RECEIVED, isMms = true))
                messages += id
                db.parts().insert(PartEntity(messageId = id, mimeType = "image/png",
                    filePath = file.absolutePath, fileName = name, size = file.length(), width = 384, height = 512))
                id
            }
            val a = chats[0]
            val b = chats[1]
            val aMessage = addPicture(a, aFile, "synthetic-a.png", now)
            val bMessage = addPicture(b, bFile, "synthetic-b.png", now)
            // A real pending-display row only. No provider identity, no carrier
            // call; the separate transfer instrumentation owns network stubs.
            val pendingMessage = db.messages().insert(MessageEntity(convoId = a, address = "synthetic",
                body = MmsStub.pendingBody(), date = now + 1, isMine = false,
                status = MsgStatus.RECEIVED, isMms = true, mmsTransferState = MmsTransferState.DOWNLOADING))
            messages += pendingMessage
            start(MainActivity::class.java)
            open(main(), ChatRoute(a, atBox = true))
            val original = thread(a)
            // Establish actual non-touch composer focus with the physical
            // navigation boundary, rather than assuming the launch intent
            // or a direct requestFocus made the editor own the keypad.
            focusComposerFromNewestRow(original, pendingMessage)
            val beforeNotification = rowFocusState(original, pendingMessage)
            assertTrue("Real composer ownership before same-chat notification: $beforeNotification",
                composerOwnsFocus(beforeNotification))
            start(NotificationOpenActivity::class.java) { putExtra("convo_id", a) }
            SystemClock.sleep(700) // let the transient notification activity deliver its route
            await("same chat resumes actual existing activity") {
                (resumed() as? ThreadActivity)?.takeIf { it === original && threads().size == 1 }
            }
            verifyComposerRemainsFocused(original, pendingMessage, beforeNotification)

            // Assert the actual rendered held-transfer row, not merely the
            // seeded database flag, before opening a different local media row.
            await("exact pending transfer visibly says Downloading") {
                val list = original.findViewById<RecyclerView>(R.id.msgList) ?: return@await null
                val adapter = list.adapter ?: return@await null
                val pos = (0 until adapter.itemCount).firstOrNull {
                    adapter.getItemId(it) == pendingMessage
                } ?: return@await null
                val pending = list.findViewHolderForItemId(pendingMessage)?.itemView
                if (pending == null) {
                    list.scrollToPosition(pos)
                    return@await null
                }
                pending.findViewById<TextView>(R.id.body)?.takeIf {
                    it.isShown && it.text.toString() == original.getString(R.string.mms_downloading)
                }
            }
            focusExactRow(original, aMessage)
            key(KeyEvent.KEYCODE_DPAD_CENTER)
            val viewer = viewerNamed("synthetic-a.png")
            key(KeyEvent.KEYCODE_DPAD_CENTER)
            await("zoom active") { activeImage(viewer)?.takeIf { it.isZoomedIn } }
            addPicture(a, extra, "synthetic-unrelated.png", now + 2)
            await("concurrent gallery update, same zoomed source") {
                val current = activeImage(viewer)
                viewer.takeIf { resumed() === viewer &&
                    it.findViewById<TextView>(R.id.mediaName)?.text?.toString()?.startsWith("synthetic-a.png") == true &&
                    current?.isZoomedIn == true &&
                    it.findViewById<TextView>(R.id.mediaCounter)?.text?.toString()
                        ?.startsWith(it.getString(R.string.media_counter, 2, 2)) == true }
            }
            key(KeyEvent.KEYCODE_BACK) // reset zoom
            await("first physical Back resets zoom without leaving exact viewer") {
                activeImage(viewer)?.takeIf { resumed() === viewer && !it.isZoomedIn }
            }
            key(KeyEvent.KEYCODE_BACK) // leave media
            assertSame(original, thread(a))

            start(NotificationOpenActivity::class.java) { putExtra("convo_id", b) }
            val other = thread(b)
            await("one chat after different notification") { other.takeIf { threads().size == 1 } }
            key(KeyEvent.KEYCODE_BACK)
            main()
            assertTrue(ui { threads().isEmpty() })

            // Existing explicit password-unlocked filtered route must retain
            // secure local media; a later wall immediately retires it.
            db.conversations().setFiltered(b, true, false)
            open(main(), ChatRoute(b, secureSource = true, filteredGrant = FilteredThreadAccess.issue(b)))
            val filtered = thread(b)
            focusExactRow(filtered, bMessage)
            key(KeyEvent.KEYCODE_DPAD_CENTER)
            val secured = viewerNamed("synthetic-b.png")
            assertTrue(ui { secured.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0 })
            db.conversations().setFiltered(b, true, true)
            await("walled media closes") { resumed()?.takeUnless { it is MediaViewerActivity } }
            db.conversations().setFiltered(b, false, false)

            open(main(), ChatRoute(a, atBox = true))
            val draftThread = thread(a)
            ui {
                val input = draftThread.findViewById<EditText>(R.id.composeInput)
                input.requestFocus()
                input.setText("Synthetic checkpoint")
            }
            start(MessageKeyActivity::class.java)
            main()
            assertTrue(ui { threads().isEmpty() })
            open(main(), ChatRoute(a, atBox = true))
            val restored = thread(a)
            await("exact draft saved across Messages key") {
                restored.findViewById<EditText>(R.id.composeInput)?.takeIf { it.text.toString() == "Synthetic checkpoint" }
            }
            key(KeyEvent.KEYCODE_BACK)
            val inbox = main()

            // Real user-entry send through the local Notes route only. The
            // physical Green key must freshly admit an exact durable note,
            // never a carrier row, and show it on the same live Thread.
            assertTrue(prefs.sp.edit().putBoolean("notes_chat", true).commit())
            val priorNotes = db.conversations().byKey(NotesChat.KEY)
            if (priorNotes != null) {
                assertTrue(db.messages().latest(priorNotes.id, 1).isEmpty())
                assertFalse(prefs.storedDraft(priorNotes.id).hasContent)
            }
            val notes = NotesChat.ensure(context, db)
            if (priorNotes == null) chats += notes.id
            assertTrue(NotesChat.isNotes(notes))
            open(inbox, ChatRoute(notes.id, atBox = true))
            val noteThread = thread(notes.id)
            val noteText = "Synthetic exact accepted local note"
            await("local Notes composer owns focus") {
                val input = noteThread.findViewById<EditText>(R.id.composeInput)
                input?.takeIf { it.isShown && it.isEnabled && it.requestFocus() && it.hasFocus() }
            }
            ui { noteThread.findViewById<EditText>(R.id.composeInput).setText(noteText) }
            key(KeyEvent.KEYCODE_CALL)
            val accepted = withTimeout(35_000) {
                var row: MessageEntity?
                do {
                    row = db.messages().latest(notes.id, 10).singleOrNull { it.body == noteText }
                    if (row == null) delay(100)
                } while (row == null)
                checkNotNull(row)
            }
            messages += accepted.id
            assertEquals(MsgStatus.NOTE, accepted.status)
            assertTrue(accepted.isMine)
            assertFalse(accepted.isMms)
            assertNull(accepted.telephonyId)
            assertTrue(db.dispatches().forMessage(accepted.id).isEmpty())
            await("accepted note rendered in the same live Thread without reentry") {
                if (resumed() !== noteThread) return@await null
                val list = noteThread.findViewById<RecyclerView>(R.id.msgList) ?: return@await null
                val holder = list.findViewHolderForItemId(accepted.id) ?: return@await null
                val input = noteThread.findViewById<EditText>(R.id.composeInput)
                holder.itemView.findViewById<TextView>(R.id.body)?.takeIf {
                    it.isShown && it.text.toString() == noteText && input.text.isNullOrEmpty() &&
                        input.hasFocus() && input.isEnabled
                }
            }
            assertEquals(1, db.messages().latest(notes.id, 10).count { it.body == noteText })
            key(KeyEvent.KEYCODE_BACK)
            main()
        } finally {
            ui { Stage.values().filterNot { it == Stage.DESTROYED }.flatMap {
                ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(it)
            }.distinct().forEach { if (it.packageName == context.packageName && !it.isFinishing) it.finish() } }
            db.withTransaction {
                messages.forEach { db.parts().deleteByMessage(it); db.elements().deleteByMessage(it); db.messages().hardDelete(it) }
                chats.forEach { db.conversations().delete(it); prefs.invalidateDraft(it) }
            }
            files.forEach { it.delete() }
            prefs.sp.edit().putBoolean("notes_chat", notesWasEnabled).commit()
        }
    }
}
