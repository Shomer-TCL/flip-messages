package com.shomer.messages.ui

/** Local limits before transcoding or applying the operator's MMS payload cap. */
internal object AttachmentStagingBudget {
    private const val MAX_SOURCE_BYTES = 48L * 1024 * 1024
    private const val MAX_DRAFT_BYTES = 64L * 1024 * 1024
    private const val RESERVED_FREE_BYTES = 8L * 1024 * 1024

    fun available(stagedBytes: Long, usableBytes: Long): Long =
        minOf(MAX_SOURCE_BYTES, MAX_DRAFT_BYTES - stagedBytes.coerceAtLeast(0L),
            usableBytes.coerceAtLeast(0L) - RESERVED_FREE_BYTES).coerceAtLeast(0L)

    /** Even a camera that ignored the launch hint cannot install an oversized draft file. */
    fun acceptsOutput(bytes: Long, stagedBytes: Long, usableBytes: Long): Boolean =
        bytes in 1..available(stagedBytes, usableBytes)
}
