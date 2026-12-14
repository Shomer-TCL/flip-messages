package com.shomer.messages.ui

import org.junit.Assert.*
import org.junit.Test

class ComposePrivateEditorsTest {
    @Test fun onlyOriginalOwnsSameCheckpointUntilItReleases() {
        val editors = ComposePrivateEditors()
        val old = Any()
        val replacement = Any()
        assertTrue(editors.claim("a", old))
        assertTrue(editors.claim("a", old))
        assertFalse(editors.claim("a", replacement))
        editors.release("a", replacement)
        assertTrue(editors.owns("a", old))
        editors.release("a", old)
        assertTrue(editors.claim("a", replacement))
        editors.release("a", old)
        assertTrue(editors.owns("a", replacement))
    }

    @Test fun failedRebindPreservesBothOwnersAndSuccessorCanBeClaimedAfterRelease() {
        val editors = ComposePrivateEditors()
        val current = Any()
        val other = Any()
        assertTrue(editors.claim("original", current))
        assertTrue(editors.claim("successor", other))
        assertFalse(editors.claim("successor", current))
        assertTrue(editors.owns("original", current))
        assertTrue(editors.owns("successor", other))
        editors.release("successor", other)
        assertTrue(editors.claim("successor", current))
        editors.release("original", current)
        assertTrue(editors.owns("successor", current))
        assertFalse(editors.owns("original", current))
    }
}
