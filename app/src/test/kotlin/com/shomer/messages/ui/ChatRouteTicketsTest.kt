package com.shomer.messages.ui

import org.junit.Assert.*
import org.junit.Test

class ChatRouteTicketsTest {
    @Test fun latestExactDestinationOwnsOneUseTicket() {
        var now = 100L
        val tickets = ChatRouteTickets({ now })
        val (old, oldRequest) = tickets.issue(ChatRoute(11, targetMessage = 30))
        val route = ChatRoute(22, atBox = true, secureSource = true, shareToken = "opaque")
        val (next, newRequest) = tickets.issue(route)
        assertFalse(tickets.current(oldRequest.serial))
        assertNull(tickets.take(old))
        assertNull(tickets.take("untrusted extras"))
        assertEquals(newRequest, tickets.take(next))
        assertNull(tickets.take(next))
        assertEquals(route, newRequest.route)
        val (expired, _) = tickets.issue(ChatRoute(11))
        now += 30_001
        assertNull(tickets.take(expired))
    }

    @Test fun boundedRegistryAndCancellationDoNotReopenOldRoute() {
        val tickets = ChatRouteTickets({ 0L }, 2)
        val (first, _) = tickets.issue(ChatRoute(1))
        val (second, _) = tickets.issue(ChatRoute(2))
        val (last, request) = tickets.issue(ChatRoute(3))
        tickets.cancel(last)
        assertNull(tickets.take(first))
        assertNull(tickets.take(second))
        assertNull(tickets.take(last))
        assertTrue(tickets.current(request.serial))
        val (pending, beforeHome) = tickets.issue(ChatRoute(4))
        tickets.invalidate()
        assertFalse(tickets.current(beforeHome.serial))
        assertNull(tickets.take(pending))
    }

    @Test fun messageKeyAndSummaryHomeUseTheSameCheckpointGuard() {
        fun source(path: String) = listOf(java.io.File(path), java.io.File("app/$path")).first { it.isFile }.readText()
        val root = "src/main/kotlin/com/shomer/messages/"
        val routes = source(root + "ui/ChatNavigation.kt")
        val home = routes.substringAfter("fun home(from: Activity)").substringBefore("fun launchFromMain")
        assertTrue(home.indexOf("prepareForNavigation()") < home.indexOf("startActivity("))
        assertTrue(home.indexOf("prepareTaskForChatNavigation") < home.indexOf("startActivity("))
        assertTrue(home.contains("tickets.invalidate()"))
        assertTrue(source(root + "ui/MessageKeyActivity.kt").contains("ChatNavigation.home(this)"))
        val notification = source(root + "notify/Notify.kt")
        assertTrue(notification.contains("NotificationOpenActivity.homeIntent(context)"))
        assertTrue(notification.contains("ChatNavigation.home(this)"))
        val compose = source(root + "ui/ComposeActivity.kt")
        val guard = compose.substringAfter("private fun prepareForChatNavigation()").substringBefore("private fun holdsOwnContent()")
        assertTrue(guard.contains("saveRegularDraft(showNow = true, durable = true)"))
        assertFalse(guard.contains("draftDone = true"))
    }

    @Test fun sameChatUsesTheActualThreadTaskInsteadOfAffinityMatching() {
        val path = "src/main/kotlin/com/shomer/messages/ui/ChatNavigation.kt"
        val source = listOf(java.io.File(path), java.io.File("app/$path")).first { it.isFile }.readText()
        val same = source.substringAfter("same != null ->").substringBefore("inspect ||")
        assertTrue(same.contains("same.startActivity(threadIntent(same, request)"))
        assertTrue(same.contains("Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP"))
        assertFalse(same.contains("Intent.FLAG_ACTIVITY_NEW_TASK"))
    }
}
