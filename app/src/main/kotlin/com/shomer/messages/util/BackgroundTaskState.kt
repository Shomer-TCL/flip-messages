package com.shomer.messages.util

/** Ownership and delivery for one active task. [post] must enqueue onto the UI thread. */
internal class BackgroundTaskState<C>(
    private val post: (() -> Unit) -> Unit,
    private val unattended: (C, Result) -> Unit,
) {
    data class Progress(val percent: Int = -1, val detail: String? = null)
    data class Result(val ok: Boolean, val message: String?, val settingsApplied: Boolean,
                      val cancelled: Boolean, val feedbackRes: Int)

    internal class Attachment(
        val update: (Progress) -> Unit,
        val done: (Result, Boolean) -> Unit,
        val replaced: () -> Unit,
    )

    inner class Run internal constructor(
        internal val context: C,
        val titleRes: Int,
        internal val okRes: Int,
        internal val failRes: Int,
        cancellable: Boolean,
    ) {
        @Volatile var cancellable = cancellable
            private set
        @Volatile var cancelRequested = false
            private set
        internal var progress = Progress()
        internal var attachment: Attachment? = null

        fun cancel(): Boolean = synchronized(this@BackgroundTaskState) {
            if (active !== this || !cancellable) return@synchronized false
            if (!cancelRequested) {
                cancelRequested = true
                attachment?.let { enqueueProgress(this, it) }
            }
            true
        }

        fun disallowCancel(): Unit = synchronized(this@BackgroundTaskState) {
            if (active !== this || !cancellable) return@synchronized
            cancellable = false
            attachment?.let { enqueueProgress(this, it) }
        }

        fun report(percent: Int, detail: String?) = synchronized(this@BackgroundTaskState) {
            if (active !== this) return@synchronized
            progress = Progress(percent, detail ?: progress.detail)
            attachment?.let { enqueueProgress(this, it) }
        }

        fun finish(ok: Boolean, message: String? = null, settingsApplied: Boolean = false,
                   cancelled: Boolean = false) = synchronized(this@BackgroundTaskState) {
            if (active !== this) return@synchronized
            val result = Result(ok, message, settingsApplied, cancelled, if (ok) okRes else failRes)
            active = null
            post {
                val (listener, superseded) = synchronized(this@BackgroundTaskState) {
                    (attachment to (latest !== this)).also { attachment = null }
                }
                if (listener != null) listener.done(result, superseded)
                else unattended(context, result)
            }
        }
    }

    @Volatile var active: Run? = null
        private set
    private var latest: Run? = null

    @Synchronized
    fun start(context: C, titleRes: Int, okRes: Int, failRes: Int, cancellable: Boolean): Run? {
        if (active != null) return null
        return Run(context, titleRes, okRes, failRes, cancellable).also {
            latest = it
            active = it
        }
    }

    @Synchronized
    fun attach(run: Run, update: (Progress) -> Unit, done: (Result, Boolean) -> Unit,
               replaced: () -> Unit): Attachment? {
        if (active !== run) return null
        // A delayed onDismiss from this old window must not detach the new one.
        run.attachment?.let { old -> post(old.replaced) }
        return Attachment(update, done, replaced).also {
            run.attachment = it
            enqueueProgress(run, it)
        }
    }

    @Synchronized
    fun detach(run: Run, listener: Attachment) {
        if (run.attachment === listener) run.attachment = null
    }

    private fun enqueueProgress(run: Run, listener: Attachment) {
        post {
            val progress = synchronized(this) {
                run.progress.takeIf { active === run && run.attachment === listener }
            }
            if (progress != null) listener.update(progress)
        }
    }
}
