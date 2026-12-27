package com.shomer.messages.ui

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The phone's Messages key. Android keeps the key to itself and starts this screen, whichever app is in front, so the
 * app in front is asked first: Phone or Contacts standing on a number opens the message to it (over its own screen,
 * so Back returns there). When neither answers, the key opens the conversation list.
 *
 * Never drawn, and in a task of its own (see the manifest): Messages' own task must not come forward over the
 * screen that is being asked.
 */
class MessageKeyActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null && !frontAppOpensIt()) {
            startActivity(Intent(this, MainActivity::class.java).setAction(Intent.ACTION_MAIN)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        finish()
    }

    /** Asked with a deadline: past it nobody may answer any more, so the key never opens two things. */
    private fun frontAppOpensIt(): Boolean {
        val answered = CountDownLatch(1)
        var opened = false
        val worker = HandlerThread("message-key").apply { start() }
        return try {
            val ask = Intent(ACTION_MESSAGE_KEY)
                .addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY or Intent.FLAG_RECEIVER_FOREGROUND)
                .putExtra(EXTRA_DEADLINE, SystemClock.uptimeMillis() + ANSWER_MS)
            sendOrderedBroadcast(ask, null, object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    opened = resultCode == RESULT_OK
                    answered.countDown()
                }
            }, Handler(worker.looper), RESULT_CANCELED, null, null)
            // The extra time covers an answer given just before the deadline.
            answered.await(ANSWER_MS + 500, TimeUnit.MILLISECONDS) && opened
        } catch (_: Exception) {
            false
        } finally {
            worker.quitSafely()
        }
    }

    private companion object {
        // Phone and Contacts have the same names in their MessageKey.kt.
        const val ACTION_MESSAGE_KEY = "com.shomer.messages.action.MESSAGE_KEY"
        const val EXTRA_DEADLINE = "deadline"
        const val ANSWER_MS = 1000L
    }
}
