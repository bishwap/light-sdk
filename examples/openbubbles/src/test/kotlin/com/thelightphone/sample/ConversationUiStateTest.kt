package com.thelightphone.sample

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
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

    @Test
    fun olderPagesMergeInOrderAndAdvanceByRawPageSizeEvenWithDuplicates() {
        val latest = messages(100..149)
        val older = messages(52..99) + listOf(latest.first(), latest.first())
        val initial = ConversationUiState().applyLatestPage(latest)
        val loading = initial.startOlderLoad()

        assertEquals(50, initial.nextOlderOffset)
        assertSame(loading, loading.startOlderLoad())
        val result = loading.finishOlderLoad(Result.success(older))

        assertEquals(messages(52..149), result.messages)
        assertEquals(100, result.nextOlderOffset)
        assertEquals(latest.first().guid, result.historyAnchorGuid)
        assertFalse(result.loadingOlder)
    }

    @Test
    fun olderPageFailureKeepsMessagesAndOffsetForRetryThenShortPageEndsHistory() {
        val latest = messages(50..99)
        val initial = ConversationUiState().applyLatestPage(latest)
        val failure = initial.startOlderLoad().finishOlderLoad(Result.failure(BlueBubblesException("Offline")))

        assertEquals(latest, failure.messages)
        assertEquals(initial.nextOlderOffset, failure.nextOlderOffset)
        assertTrue(failure.olderLoadFailed)
        assertFalse(failure.loadingOlder)

        val retry = failure.startOlderLoad()
        assertFalse(retry.olderLoadFailed)
        val result = retry.finishOlderLoad(Result.success(messages(48..49)))

        assertEquals(messages(48..99), result.messages)
        assertFalse(result.olderLoadFailed)
        assertNull(result.nextOlderOffset)
        assertSame(result, result.startOlderLoad())
    }

    @Test
    fun shortInitialPageHasNoOlderActionAndEmptyOlderPageEndsHistory() {
        val short = ConversationUiState().applyLatestPage(messages(48..49))
        assertNull(short.nextOlderOffset)
        assertSame(short, short.startOlderLoad())

        val latest = messages(50..99)
        val result = ConversationUiState().applyLatestPage(latest)
            .startOlderLoad().finishOlderLoad(Result.success(emptyList()))

        assertEquals(latest, result.messages)
        assertNull(result.nextOlderOffset)
        assertSame(result, result.startOlderLoad())
    }

    @Test
    fun latestRefreshDoesNotDiscardLoadedHistoryOrReopenEndOfHistory() {
        val latest = messages(50..99)
        val loaded = ConversationUiState().applyLatestPage(latest)
            .startOlderLoad().finishOlderLoad(Result.success(messages(48..49)))
        val refreshed = loaded.applyLatestPage(messages(51..100))

        assertEquals(messages(48..100), refreshed.messages)
        assertEquals(latest.first().guid, refreshed.historyAnchorGuid)
        assertNull(refreshed.nextOlderOffset)
    }

    @Test
    fun disjointLatestRefreshRestartsPagingAcrossTheGap() {
        val exhausted = ConversationUiState().applyLatestPage(messages(50..99))
            .startOlderLoad().finishOlderLoad(Result.success(messages(48..49)))
        assertNull(exhausted.nextOlderOffset)

        val refreshed = exhausted.applyLatestPage(messages(110..159))
        assertEquals(messages(110..159), refreshed.messages)
        assertNull(refreshed.historyAnchorGuid)
        assertEquals(50, refreshed.nextOlderOffset)

        val recovered = refreshed.startOlderLoad().finishOlderLoad(Result.success(messages(60..109)))
        assertEquals(messages(60..159), recovered.messages)
    }

    private fun messages(range: IntRange): List<Message> =
        range.map { Message("message-$it", "Message $it", false, "Ada", it.toLong()) }
}
