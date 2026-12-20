package com.shomer.messages.ui

/** Increase is the trailing arrow in the row, so its physical side depends on layout. */
internal fun scheduleStepperIncreases(physicalRight: Boolean, rtl: Boolean): Boolean =
    physicalRight != rtl
