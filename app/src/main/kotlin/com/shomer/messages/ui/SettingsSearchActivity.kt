package com.shomer.messages.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.*
import androidx.preference.PreferenceManager
import com.shomer.messages.R
import com.shomer.messages.dpad.Dpad
import com.shomer.messages.ui.settings.SettingsActivity

/** A keypad-first setting index, independent of private message search. */
class SettingsSearchActivity : BaseActivity() {
    data class Entry(val xml: Int, val screenTitle: Int, val key: String, val title: String, val detail: String)
    private val entries = ArrayList<Entry>()
    private var openedSetting = false
    private var submittedQuery: String? = null
    private var searchField: EditText? = null
    private var resultsList: ListView? = null

    // one row per Up/Down press on the results; at the top, Up goes back to the field
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        val list = resultsList
        if (list != null && Dpad.stepList(list, event)) return true
        return super.dispatchKeyEvent(event)
    }
    override fun onRestart() {
        super.onRestart()
        if (openedSetting) recreate()
    }
    override fun onSaveInstanceState(out: Bundle) {
        out.putString("submitted_query", submittedQuery)
        out.putString("draft_query", searchField?.text?.toString())
        val list = resultsList
        if (list?.hasFocus() == true && list.selectedItemPosition >= 0) {
            out.putString("selected_setting", (list.selectedItem as? Entry)?.key)
        }
        super.onSaveInstanceState(out)
    }
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val b = com.shomer.messages.databinding.ActivitySearchBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.searchInput.hint = "Find a setting"
        searchField = b.searchInput
        b.btnBack.visibility = View.GONE
        b.btnSearchGo.visibility = View.GONE
        val list = ListView(this).apply { divider = null; Dpad.clearSelector(this) }
        resultsList = list
        val parent = b.resultList.parent as android.view.ViewGroup
        parent.addView(list, android.view.ViewGroup.LayoutParams(-1, -1))
        b.resultList.visibility = View.GONE
        val sp = PreferenceManager.getDefaultSharedPreferences(this)
        val ns = "http://schemas.android.com/apk/res/android"
        val screens = listOf(
            R.xml.preferences to R.string.st_settings,
            R.xml.preferences_advanced to R.string.st_advanced,
            R.xml.preferences_advanced_display to R.string.st_more_display,
            R.xml.preferences_messages to R.string.st_messages,
            R.xml.preferences_delivery to R.string.st_reports,
            R.xml.preferences_message_color to R.string.st_message_colors,
            R.xml.preferences_mms_advanced to R.string.st_carrier,
            R.xml.preferences_softkeys to R.string.st_keys,
            R.xml.preferences_notifications to R.string.st_notifications,
            R.xml.preferences_appearance to R.string.st_appearance,
            R.xml.preferences_blocked to R.string.st_blocked,
            R.xml.preferences_storage to R.string.st_storage,
            R.xml.preferences_backup to R.string.st_backup,
        )
        for ((id, screenTitle) in screens) resources.getXml(id).use { parser ->
            while (parser.next() != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                if (parser.eventType != org.xmlpull.v1.XmlPullParser.START_TAG) continue
                val key = parser.getAttributeValue(ns, "key") ?: continue
                fun text(attr: String): String {
                    val res = parser.getAttributeResourceValue(ns, attr, 0)
                    return if (res != 0) runCatching { getString(res) }.getOrDefault("") else parser.getAttributeValue(ns, attr).orEmpty()
                }
                val title = text("title")
                if (title.isBlank() || key.startsWith("open_") || key == "about_footer") continue
                val stored = when (key) {
                    "theme" -> com.shomer.messages.util.Prefs.get(this).theme
                    "accent_picker" -> sp.getString("accent", "shomer").orEmpty()
                    else -> sp.all[key]?.toString() ?: text("defaultValue")
                }
                val labels = parser.getAttributeResourceValue(ns, "entries", 0)
                val values = parser.getAttributeResourceValue(ns, "entryValues", 0)
                val value = if (key == "theme") {
                    val i = resources.getStringArray(R.array.theme_values).indexOf(stored)
                    resources.getStringArray(R.array.theme_entries).getOrNull(i) ?: stored
                } else if (labels != 0 && values != 0) {
                    val i = resources.getStringArray(values).indexOf(stored)
                    resources.getStringArray(labels).getOrNull(i) ?: stored
                } else when (stored) { "true" -> "On"; "false" -> "Off"; else -> stored }
                entries.add(Entry(id, screenTitle, key, title, listOf(value, text("summary").replace("%s", value)).filter { it.isNotBlank() }.distinct().joinToString(" — ")))
            }
        }
        var shown = emptyList<Entry>()
        fun search(
            q: String = b.searchInput.text.toString().trim(),
            restoreKey: String? = null,
            focusResults: Boolean = true,
        ) {
            submittedQuery = q
            shown = entries.filter { q.isBlank() || (it.title + " " + it.detail).contains(q, true) }.distinctBy { it.key }
            list.adapter = object : ArrayAdapter<Entry>(this, android.R.layout.simple_list_item_2, android.R.id.text1, shown) {
                override fun getView(pos: Int, old: View?, parent: android.view.ViewGroup): View {
                    val v = super.getView(pos, old, parent)
                    v.findViewById<TextView>(android.R.id.text1).apply { text = shown[pos].title; textSize = 16f }
                    v.findViewById<TextView>(android.R.id.text2).apply { text = shown[pos].detail; textSize = 13f; maxLines = 3 }
                    Dpad.paintRow(v)
                    return v
                }
            }
            // The shared layout already supplies a localized message for no results.
            b.emptyLabel.visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE
            list.visibility = if (shown.isEmpty()) View.GONE else View.VISIBLE
            if (shown.isEmpty() && focusResults) b.searchInput.requestFocus()
            if (shown.isNotEmpty() && focusResults) {
                val position = shown.indexOfFirst { it.key == restoreKey }.coerceAtLeast(0)
                list.requestFocus()
                list.setSelection(position)
            }
        }
        list.setOnItemClickListener { _, _, pos, _ ->
            val e = shown[pos]
            openedSetting = true
            startActivity(Intent(this, SettingsActivity::class.java)
                .putExtra(SettingsActivity.SettingsFragment.ARG_XML, e.xml)
                .putExtra(SettingsActivity.SettingsFragment.ARG_TITLE, e.screenTitle)
                .putExtra("focus_preference", e.key))
        }
        b.searchInput.setOnEditorActionListener { _, _, _ -> search(); true }
        softkeys = Softkeys(this, b.softkeyBar).also { it.set("Back", "Select", "Search",
            onLeft = { finish() }, onCenter = { if (list.hasFocus() && list.selectedItemPosition >= 0) list.performItemClick(list.selectedView, list.selectedItemPosition, 0) else search() }, onRight = { search() }) }
        ThemeUtils.applyFocusHighlight(b.searchInput)
        state?.getString("draft_query")?.let { b.searchInput.setText(it) }
        val restoredKey = state?.getString("selected_setting")
        val restoredQuery = state?.getString("submitted_query")
        if (restoredQuery != null) search(restoredQuery, restoredKey, focusResults = restoredKey != null)
        if (restoredKey == null || shown.isEmpty()) b.searchInput.requestFocus()
    }
}
