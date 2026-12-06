package com.thelightphone.sample

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ConversationUiStateTest {
    @Test
    fun failedReplySurvivesRefreshAndCanBeEditedAndSent() {
        val existing = Message("existing", "Hello", false, "Ada", 1L)
        val draft = "  My reply\n"
        val thread = ConversationUiState(messages = listOf(existing), status = null)
        val pending = thread.openComposer().startSend(draft)
        val failed = pending.finishSend(Result.failure(BlueBubblesException("Try again later")))

        assertFalse(failed.composing)
        assertEquals(listOf(existing), failed.messages)
        assertEquals(ReplySendState.Failed(draft), failed.reply)

        val refreshed = failed.copy(status = "Refresh unavailable").copy(status = null)
        val editor = refreshed.openComposer()
        assertTrue(editor.composing)
        assertEquals(draft, editor.replyDraft)

        val sent = Message("sent", "Edited reply", true, "Me", 2L)
        val recovered = editor.startSend(sent.body).finishSend(Result.success(sent))
        assertEquals(ReplySendState.Ready, recovered.reply)
        assertEquals(listOf(existing, sent), recovered.messages)
        assertEquals("", recovered.openComposer().replyDraft)
    }

    @Test
    fun pendingReplyRejectsAnotherSendAndCannotReopenComposer() {
        val pending = ConversationUiState().openComposer().startSend("First")

        assertSame(pending, pending.openComposer())
        assertSame(pending, pending.startSend("Second"))
    }
}
