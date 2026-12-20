package com.shomer.messages.ui

import android.app.Activity
import android.graphics.BitmapFactory
import android.net.Uri
import android.widget.Toast
import com.shomer.messages.R
import com.shomer.messages.util.Prefs
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal suspend fun Activity.importBackgroundPicture(uri: Uri, target: Long): Boolean {
    val name = if (target == ChatBackground.DARK_THEME) "bg_dark" else "bg_$target"
    val dest = File(File(filesDir, "backgrounds"), name)
    val installed = try {
        withContext(Dispatchers.IO) {
            val operation = currentCoroutineContext()
            stageBackgroundPicture(dest, { contentResolver.openInputStream(uri) }, operation::ensureActive) {
                val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(it.path, info)
                info.outWidth > 0 && info.outHeight > 0
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }
    if (installed) {
        val prefs = Prefs.get(this)
        if (target == ChatBackground.DARK_THEME) prefs.darkChatBg = dest.absolutePath
        else prefs.setChatBg(target, dest.absolutePath)
    } else if (!isFinishing && !isDestroyed) {
        DsmsToast.makeText(this, R.string.background_picture_not_saved, Toast.LENGTH_LONG).show()
    }
    return installed
}
