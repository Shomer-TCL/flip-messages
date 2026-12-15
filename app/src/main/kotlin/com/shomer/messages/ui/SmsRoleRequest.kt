package com.shomer.messages.ui

/** Try the ROM's legacy chooser when the modern activity is absent or rejected. */
internal fun launchSmsRoleRequest(modern: () -> Boolean, legacy: () -> Unit): Boolean {
    val modernLaunched = try { modern() } catch (_: RuntimeException) { false }
    if (modernLaunched) return true
    return try {
        legacy()
        true
    } catch (_: RuntimeException) {
        false
    }
}
