package com.shomer.messages.util

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.util.JsonReader
import android.util.JsonToken
import android.util.JsonWriter
import androidx.preference.PreferenceManager
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter

/**
 * Saves / restores the app's settings (the default SharedPreferences) as a
 * small JSON file. Value types are kept exactly:
 *
 *   { "format": "nova-settings", "version": 1, "app": "<versionName>",
 *     "prefs": { "<key>": { "t": "b|i|l|f|s|ss", "v": <value> }, ... } }
 *
 * "ss" stores an array of strings. Unknown keys are skipped so newer files
 * stay readable, but malformed or wrongly typed known keys reject the apply.
 *
 * Per-install / transient keys are NOT saved (first-run flags, update-check
 * state, learned own numbers, retry queues, drafts and backgrounds tied to
 * conversation ids that change on restore, paths into app storage).
 */
object SettingsBackup {

    const val FORMAT = "nova-settings"
    /** 2 = Resize labels shifted (values unchanged); files of
     *  version 1 without a Resize value had the old default, real 1.0 */
    const val VERSION = 2
    /** Name of the copy stored inside a message-backup zip. */
    const val ZIP_ENTRY = "settings.json"

    class SaveFailed : java.io.IOException("Settings could not be saved")

    private fun isLocalPath(context: Context, value: Any?): Boolean {
        if (value !is String) return false
        val own = context.applicationContext.filesDir.absolutePath
        val data = context.applicationContext.applicationInfo.dataDir
        return value.startsWith(own) || (data != null && value.startsWith(data))
    }

    private fun sp(context: Context): SharedPreferences =
        PreferenceManager.getDefaultSharedPreferences(context.applicationContext)

    /** Writes the settings JSON to [out]. Does NOT close [out]. */
    fun write(context: Context, out: OutputStream) {
        val w = JsonWriter(OutputStreamWriter(NonClosing(out), Charsets.UTF_8))
        w.setIndent(" ")
        w.beginObject()
        w.name("format").value(FORMAT)
        w.name("version").value(VERSION.toLong())
        val app = try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
        } catch (_: Exception) { "" }
        w.name("app").value(app)
        w.name("saved").value(System.currentTimeMillis())
        w.name("prefs").beginObject()
        for ((key, value) in sp(context).all.toSortedMap()) {
            if (value == null || isLocalPath(context, value) || !SettingsArchivePolicy.validates(key, value)) continue
            when (value) {
                is Boolean -> { w.name(key).beginObject(); w.name("t").value("b"); w.name("v").value(value); w.endObject() }
                is Int -> { w.name(key).beginObject(); w.name("t").value("i"); w.name("v").value(value.toLong()); w.endObject() }
                is Long -> { w.name(key).beginObject(); w.name("t").value("l"); w.name("v").value(value); w.endObject() }
                is Float -> { w.name(key).beginObject(); w.name("t").value("f"); w.name("v").value(value.toDouble()); w.endObject() }
                is String -> { w.name(key).beginObject(); w.name("t").value("s"); w.name("v").value(value); w.endObject() }
                is Set<*> -> {
                    w.name(key).beginObject(); w.name("t").value("ss"); w.name("v").beginArray()
                    for (item in value) if (item is String) w.value(item)
                    w.endArray(); w.endObject()
                }
                else -> {}
            }
        }
        w.endObject()
        w.endObject()
        w.flush()
    }

    /** Parsed settings, ready to apply. */
    class Parsed(val values: Map<String, Any>, val version: Int = VERSION)

    /** Reads a settings JSON. Returns null when it is not a settings file.
     *  Does NOT close [input]. */
    fun read(input: InputStream): Parsed? {
        val r = JsonReader(InputStreamReader(NonClosingIn(input), Charsets.UTF_8))
        val values = LinkedHashMap<String, Any>()
        var format = ""
        var version = 1
        var foundPrefs = false
        r.beginObject()
        while (r.hasNext()) {
            when (r.nextName()) {
                "format" -> format = r.nextString()
                "version" -> version = r.nextInt()
                "prefs" -> {
                    if (foundPrefs) throw SettingsArchivePolicy.Invalid()
                    foundPrefs = true
                    r.beginObject()
                    var keys = 0
                    while (r.hasNext()) {
                        val key = r.nextName()
                        if (++keys > SettingsArchivePolicy.MAX_KEYS) throw SettingsArchivePolicy.Invalid()
                        val expected = SettingsArchivePolicy.type(key)
                        if (expected == null) { r.skipValue(); continue }
                        if (key in values || r.peek() != JsonToken.BEGIN_OBJECT) throw SettingsArchivePolicy.Invalid()
                        r.beginObject()
                        var declared: String? = null
                        var value: Any? = null
                        var hasValue = false
                        while (r.hasNext()) {
                            when (r.nextName()) {
                                "t" -> {
                                    if (declared != null || r.peek() != JsonToken.STRING) throw SettingsArchivePolicy.Invalid()
                                    declared = r.nextString()
                                }
                                "v" -> {
                                    if (hasValue) throw SettingsArchivePolicy.Invalid()
                                    hasValue = true
                                    value = readTypedValue(r, expected)
                                }
                                else -> r.skipValue()
                            }
                        }
                        r.endObject()
                        if (declared != expected || value == null || !SettingsArchivePolicy.validates(key, value)) {
                            throw SettingsArchivePolicy.Invalid()
                        }
                        values[key] = value
                    }
                    r.endObject()
                }
                else -> r.skipValue()
            }
        }
        r.endObject()
        if (format != FORMAT) return null
        if (!foundPrefs || version < 1) throw SettingsArchivePolicy.Invalid()
        // Preserve the appearance of archives made before the resize migration.
        if (version < 2 && !values.containsKey("app_zoom")) values["app_zoom"] = "1.0"
        (values["app_zoom"] as? String)?.let { values["app_zoom"] = ZoomSteps.snapZoom(it) }
        return Parsed(values, version)
    }

    private fun readTypedValue(r: JsonReader, type: String): Any {
        return when (type) {
            "b" -> if (r.peek() == JsonToken.BOOLEAN) r.nextBoolean() else throw SettingsArchivePolicy.Invalid()
            "s" -> if (r.peek() == JsonToken.STRING) r.nextString() else throw SettingsArchivePolicy.Invalid()
            "ss" -> {
                if (r.peek() != JsonToken.BEGIN_ARRAY) throw SettingsArchivePolicy.Invalid()
                val values = LinkedHashSet<String>()
                r.beginArray()
                var entries = 0
                while (r.hasNext()) {
                    if (++entries > SettingsArchivePolicy.MAX_SET || r.peek() != JsonToken.STRING) {
                        throw SettingsArchivePolicy.Invalid()
                    }
                    values.add(r.nextString())
                }
                r.endArray()
                values
            }
            else -> throw SettingsArchivePolicy.Invalid()
        }
    }

    private fun put(editor: SharedPreferences.Editor, key: String, value: Any?) {
        when (value) {
            null -> editor.remove(key)
            is Boolean -> editor.putBoolean(key, value)
            is Int -> editor.putInt(key, value)
            is Long -> editor.putLong(key, value)
            is Float -> editor.putFloat(key, value)
            is String -> editor.putString(key, value)
            is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
        }
    }

    /** Validate everything before editing. If Android's disk commit fails, restore the local view. */
    data class ApplyResult(val applied: Int, val protected: Int)

    fun apply(context: Context, parsed: Parsed, deferAppearanceRefresh: Boolean = false): ApplyResult {
        val prefs = sp(context)
        val old = prefs.all
        val changes = LinkedHashMap<String, Any>()
        var protected = 0
        val passwordSet = ChatFilterLock.get(context).isSet
        for ((key, value) in parsed.values) {
            if (SettingsArchivePolicy.type(key) == null) continue
            if (SettingsArchivePolicy.behindChatFilterPassword(key, passwordSet)) {
                if (old[key] != value) protected++
                continue
            }
            if (SettingsArchivePolicy.mustChooseOnDevice(key)) {
                protected++
                continue
            }
            if (!SettingsArchivePolicy.validates(key, value) || isLocalPath(context, value)) {
                throw SettingsArchivePolicy.Invalid()
            }
            changes[key] = if (key == "blocked_numbers") {
                (old[key] as? Set<*>).orEmpty().filterIsInstance<String>().toSet() +
                    (value as Set<*>).filterIsInstance<String>()
            } else value
        }
        if (changes.isEmpty()) return ApplyResult(0, protected)
        val editor = prefs.edit()
        changes.forEach { (key, value) -> put(editor, key, value) }
        if (!editor.commit()) {
            // SharedPreferences updates its in-memory map before disk confirmation.
            // Do not undo a separate settings edit if it raced with the failed write.
            runCatching {
                val after = prefs.all
                val rollback = prefs.edit()
                changes.forEach { (key, attempted) -> if (after[key] == attempted) put(rollback, key, old[key]) }
                rollback.commit()
            }
            throw SaveFailed()
        }
        runCatching { com.shomer.messages.notify.NotificationHelper.refreshAllChannels(context) }
        runCatching { MmsUserAgent.applyToConfig(context) }
        if (changes.keys.any { it.startsWith("chat_filter") || it.endsWith("list") }) {
            runCatching { com.shomer.messages.data.Repo.get(context).applyChatFilterSoon() }
        }
        // A settings-file restore has its own foreground result dialog. Let
        // that caller finish the notice before a theme refresh recreates it.
        // Full-message restores keep their existing immediate refresh path.
        if (!deferAppearanceRefresh) refreshAppearance(context)
        return ApplyResult(changes.size, protected)
    }

    /** Apply the current persisted appearance on the main thread. Read the
     * current values at delivery, not a stale restore snapshot. */
    fun refreshAppearance(context: Context, rebuildFront: Boolean = false) {
        val app = context.applicationContext
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            val theme = runCatching { Prefs.get(app).theme }.getOrDefault("system")
            com.shomer.messages.ui.ThemeUtils.bumpThemeGeneration()
            runCatching { com.shomer.messages.ui.ThemeUtils.applyNightModeValue(theme) }
            if (rebuildFront) {
                (com.shomer.messages.ui.ThemeUtils.frontActivity?.get() as? com.shomer.messages.ui.BaseActivity)
                    ?.rebuildIfThemeChanged()
            }
        }
    }

    /** Reads settings from a picked file: a settings .json, or a message
     *  backup .zip that carries a settings.json inside. */
    fun readFromUri(context: Context, uri: Uri): Parsed? {
        val resolver = context.contentResolver
        return resolver.openInputStream(uri)?.buffered()?.use { raw ->
            raw.mark(2)
            val isZip = raw.read() == 'P'.code && raw.read() == 'K'.code
            raw.reset()
            val budget = com.shomer.messages.data.RestoreBudget()
            val settingsLimit = 512L * 1024
            val buffer = ByteArray(8192)
            if (!isZip) {
                val input = budget.entry(raw, settingsLimit)
                val parsed = read(input)
                while (input.read(buffer) != -1) { }
                return@use parsed
            }
            java.util.zip.ZipInputStream(raw).use archive@{ zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    val target = entry.name == ZIP_ENTRY
                    val input = budget.entry(zip, if (target) settingsLimit else 32L * 1024 * 1024)
                    val parsed = if (target) read(input) else null
                    while (input.read(buffer) != -1) { }
                    if (target) return@archive parsed
                    zip.closeEntry()
                    entry = zip.nextEntry
                }
                null
            }
        }
    }

    fun fileName(): String = "nova-settings-" + java.text.SimpleDateFormat(
        "yyyyMMdd-HHmm", java.util.Locale.US
    ).format(java.util.Date()) + ".json"

    private class NonClosing(private val inner: OutputStream) : OutputStream() {
        override fun write(b: Int) = inner.write(b)
        override fun write(b: ByteArray, off: Int, len: Int) = inner.write(b, off, len)
        override fun flush() = inner.flush()
        override fun close() { inner.flush() }
    }

    private class NonClosingIn(private val inner: InputStream) : InputStream() {
        override fun read(): Int = inner.read()
        override fun read(b: ByteArray, off: Int, len: Int): Int = inner.read(b, off, len)
        override fun close() {}
    }
}
