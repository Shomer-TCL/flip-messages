package com.shomer.messages.sms

import android.app.PendingIntent
import android.content.Context
import android.net.Uri
import android.os.Bundle

/** Carrier boundary. Release always uses the exact existing platform path;
 * debug instrumentation may supply a held local carrier, never real network. */
internal interface IncomingMmsCarrier {
    fun hasLine(sim: Int): Boolean
    fun download(context: Context, sim: Int, location: String, uri: Uri, overrides: Bundle, done: PendingIntent)
    fun acknowledge(context: Context, sim: Int, uri: Uri)
}
