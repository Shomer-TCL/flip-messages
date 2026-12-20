package com.shomer.messages.util

import android.app.Activity
import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings

internal object AlarmTiming {
    fun isExactAvailable(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true
        return context.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() == true
    }

    fun openSettings(activity: Activity): Boolean {
        if (Build.VERSION.SDK_INT < 31) return false
        return runCatching {
            activity.startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                Uri.fromParts("package", activity.packageName, null)))
        }.isSuccess
    }
}
