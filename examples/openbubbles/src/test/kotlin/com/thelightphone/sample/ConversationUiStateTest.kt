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
    fun failedDraftIsRestoredOnlyForItsChatAndClearedAfterSuccess() {
        val drafts = FailedReplyDrafts()
        val failedSend = Result.failure<Message>(BlueBubblesException("Try again later"))
        val firstPending = drafts.restore("first").openComposer().startSend("First draft")
        val secondPending = drafts.restore("second").openComposer().startSend("Second draft")
        drafts.finishSend("first", firstPending, failedSend)
        drafts.finishSend("second", secondPending, failedSend)

        val reopened = drafts.restore("first")
        assertEquals(ReplySendState.Failed("First draft"), reopened.reply)
        assertEquals("First draft", reopened.openComposer().replyDraft)
        assertEquals(ReplySendState.Ready, drafts.restore("other").reply)

        val retry = reopened.openComposer().startSend("Edited draft")
        val sent = Message("sent", "Edited draft", true, "Me", 2L)
        drafts.finishSend("first", retry, Result.success(sent))

        assertEquals(ReplySendState.Ready, drafts.restore("first").reply)
        assertEquals(ReplySendState.Failed("Second draft"), drafts.restore("second").reply)
    }

    @Test
    fun changingServersClearsFailedDraftsEvenForMatchingChatGuids() {
        val drafts = FailedReplyDrafts()
        val firstServer = "https://first.example"
        val chatGuid = "shared-guid"
        val pending = drafts.restore(chatGuid).openComposer().startSend("First draft")
        drafts.finishSend(chatGuid, pending, Result.failure(BlueBubblesException("Try again later")))

        drafts.clearIfServerChanged(firstServer, firstServer)
        assertEquals("First draft", drafts.restore(chatGuid).replyDraft)

        drafts.clearIfServerChanged(firstServer, "https://second.example")
        assertEquals(ReplySendState.Ready, drafts.restore(chatGuid).reply)
    }

    @Test
    fun pendingReplyRejectsAnotherSendAndCannotReopenComposer() {
        val pending = ConversationUiState().openComposer().startSend("First")

        assertSame(pending, pending.openComposer())
        assertSame(pending, pending.startSend("Second"))
    }
}
