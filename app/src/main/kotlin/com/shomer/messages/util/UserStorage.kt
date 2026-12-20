package com.shomer.messages.util

import android.content.Context
import android.os.Build
import android.os.UserManager

/** API 23 has no Direct Boot; the platform starts the app after storage is available. */
internal object UserStorage {
    fun isUnlocked(context: Context): Boolean =
        Build.VERSION.SDK_INT < 24 || context.getSystemService(UserManager::class.java)?.isUserUnlocked == true
}
