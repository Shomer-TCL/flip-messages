package com.shomer.messages.util

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.shomer.messages.ui.DsmsToast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** One process-wide data task that keeps running while its Settings dialog is detached. */
internal object BackgroundTasks {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())
    private val state = BackgroundTaskState<Context>({ callback -> main.post { callback() } }, ::feedback)
    val current get() = state.active
    val running get() = current != null

    fun start(context: Context, title: Int, okRes: Int, failRes: Int, cancellable: Boolean = false) =
        state.start(context.applicationContext, title, okRes, failRes, cancellable)

    fun attach(run: BackgroundTaskState<Context>.Run, update: (BackgroundTaskState.Progress) -> Unit,
               done: (BackgroundTaskState.Result, Boolean) -> Unit, replaced: () -> Unit) =
        state.attach(run, update, done, replaced)

    fun detach(run: BackgroundTaskState<Context>.Run, listener: BackgroundTaskState.Attachment) =
        state.detach(run, listener)

    fun feedback(context: Context, result: BackgroundTaskState.Result) {
        val message = result.message
        if (message != null) DsmsToast.makeText(context, message, Toast.LENGTH_LONG).show()
        else if (result.feedbackRes != 0)
            DsmsToast.makeText(context, result.feedbackRes, Toast.LENGTH_LONG).show()
    }
}
