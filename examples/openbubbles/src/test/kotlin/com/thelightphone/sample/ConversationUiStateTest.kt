package com.thelightphone.sample

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ConversationUiStateTest {
    @Test
    fun refreshFailureKeepsLoadedHistoryAndSuccessClearsTheWarning() {
        val history = messages(1..51)
        val thread = ConversationUiState().applyLatestPage(history.drop(1))
            .startOlderLoad().finishOlderLoad(Result.success(history.take(1)))

        val failed = thread.failRefresh("Server unavailable")
        assertEquals(history, failed.messages)
        assertEquals(thread.historyAnchorGuid, failed.historyAnchorGuid)
        assertEquals(thread.nextOlderPage, failed.nextOlderPage)
        assertEquals(REFRESH_FAILED_MESSAGE, failed.refreshError)
        assertNull(failed.status)

        val recovered = failed.applyLatestPage(messages(3..52))
        assertEquals(messages(1..52), recovered.messages)
        assertNull(recovered.refreshError)
    }

    @Test
    fun initialThreadFailureShowsItsErrorWithoutARefreshWarning() {
        val failed = ConversationUiState().failRefresh("Server unavailable")
        assertEquals("Server unavailable", failed.status)
        assertNull(failed.refreshError)
        assertNull(failed.applyLatestPage(messages(1..1)).status)
    }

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
        val drafts = ReplyDrafts()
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
        val drafts = ReplyDrafts()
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
    fun unsentDraftSurvivesClosingAndReturningToItsThread() {
        val drafts = ReplyDrafts()
        val open = drafts.restore("first").openComposer()
        val text = "  A reply\non two lines "
        val closed = drafts.closeComposer("first", open, text)

        assertFalse(closed.composing)
        assertEquals(ReplySendState.Draft(text), closed.reply)
        assertEquals(text, drafts.restore("first").openComposer().replyDraft)
        assertEquals("", drafts.restore("second").openComposer().replyDraft)
    }

    @Test
    fun sendingAnUnsentDraftKeepsItOnFailureAndClearsItOnSuccess() = runTest {
        val drafts = ReplyDrafts()
        val open = drafts.restore("first").openComposer()
        val saved = drafts.closeComposer("first", open, "Unsent reply")
        val failure = Result.failure<Message>(BlueBubblesException("Try again later"))
        val (pending, failedRequest) = checkNotNull(
            drafts.startSend(backgroundScope, "first", saved.openComposer(), "Edited reply") { failure },
        )
        assertSame(pending, drafts.closeComposer("first", pending, "Edited reply"))
        failedRequest.await()
        val retry = drafts.restore("first").openComposer()
        assertEquals("Edited reply", retry.replyDraft)

        val sent = Message("sent", "Edited reply", true, "Me", 2L)
        val (_, retryRequest) = checkNotNull(
            drafts.startSend(backgroundScope, "first", retry, retry.replyDraft) { Result.success(sent) },
        )
        retryRequest.await()
        assertEquals("", drafts.restore("first").openComposer().replyDraft)
    }

    @Test
    fun leavingThreadDoesNotCancelSendOrOfferAlreadySubmittedTextAsADraft() = runTest {
        val drafts = ReplyDrafts()
        val open = drafts.restore("first").openComposer()
        val saved = drafts.closeComposer("first", open, "Old draft")
        val submitted = "  Edited reply\n"
        val serverAccepted = CompletableDeferred<Unit>()
        val serverResponse = CompletableDeferred<Result<Message>>()
        val (pending, request) = checkNotNull(
            drafts.startSend(backgroundScope, "first", saved.openComposer(), submitted) {
                assertEquals(submitted.trim(), it)
                serverAccepted.complete(Unit)
                serverResponse.await()
            },
        )
        val screen = launch(start = CoroutineStart.UNDISPATCHED) { request.await() }
        request.start()
        serverAccepted.await()
        screen.cancelAndJoin()

        assertEquals(ReplySendState.Sending(submitted), pending.reply)
        val reopened = drafts.restore("first")
        assertSame(request, drafts.pendingSend("first"))
        assertEquals(ReplySendState.Sending(submitted), reopened.reply)
        assertSame(reopened, reopened.openComposer())
        assertEquals(ReplySendState.Ready, drafts.restore("second").reply)

        val sent = Message("sent", submitted.trim(), true, "Me", 2L)
        serverResponse.complete(Result.success(sent))
        assertEquals(sent, request.await().getOrThrow())
        assertEquals(ReplySendState.Ready, drafts.restore("first").reply)
        assertNull(drafts.pendingSend("first"))
    }

    @Test
    fun removingDraftTextOrChangingServersClearsUnsentDrafts() {
        val drafts = ReplyDrafts()
        val open = ConversationUiState().openComposer()
        val saved = drafts.closeComposer("first", open, "Unsent reply")
        drafts.closeComposer("first", saved.openComposer(), "")
        assertEquals(ReplySendState.Ready, drafts.restore("first").reply)

        drafts.closeComposer("first", open, "Different unsent reply")
        drafts.clearIfServerChanged("https://first.example", "https://second.example")
        assertEquals(ReplySendState.Ready, drafts.restore("first").reply)
    }

    @Test
    fun olderPagesMergeInOrderAndAdvanceTheCursorEvenWithDuplicates() {
        val latest = messages(100..149)
        val older = messages(52..99) + listOf(latest.first(), latest.first())
        val initial = ConversationUiState().applyLatestPage(latest)
        val loading = initial.startOlderLoad()

        assertEquals(OlderPageCursor(101), initial.nextOlderPage)
        assertSame(loading, loading.startOlderLoad())
        val result = loading.finishOlderLoad(Result.success(older))

        assertEquals(messages(52..149), result.messages)
        assertEquals(OlderPageCursor(53), result.nextOlderPage)
        assertEquals(latest.first().guid, result.historyAnchorGuid)
        assertFalse(result.loadingOlder)
    }

    @Test
    fun olderPageFailureKeepsMessagesAndCursorForRetryThenShortPageEndsHistory() {
        val latest = messages(50..99)
        val initial = ConversationUiState().applyLatestPage(latest)
        val failure = initial.startOlderLoad().finishOlderLoad(Result.failure(BlueBubblesException("Offline")))

        assertEquals(latest, failure.messages)
        assertEquals(initial.nextOlderPage, failure.nextOlderPage)
        assertTrue(failure.olderLoadFailed)
        assertFalse(failure.loadingOlder)

        val retry = failure.startOlderLoad()
        assertFalse(retry.olderLoadFailed)
        val result = retry.finishOlderLoad(Result.success(messages(48..49)))

        assertEquals(messages(48..99), result.messages)
        assertFalse(result.olderLoadFailed)
        assertNull(result.nextOlderPage)
        assertSame(result, result.startOlderLoad())
    }

    @Test
    fun shortInitialPageHasNoOlderActionAndEmptyOlderPageEndsHistory() {
        val short = ConversationUiState().applyLatestPage(messages(48..49))
        assertNull(short.nextOlderPage)
        assertSame(short, short.startOlderLoad())

        val latest = messages(50..99)
        val result = ConversationUiState().applyLatestPage(latest)
            .startOlderLoad().finishOlderLoad(Result.success(emptyList()))

        assertEquals(latest, result.messages)
        assertNull(result.nextOlderPage)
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
        assertNull(refreshed.nextOlderPage)
    }

    @Test
    fun disjointLatestRefreshRestartsPagingAcrossTheGap() {
        val exhausted = ConversationUiState().applyLatestPage(messages(50..99))
            .startOlderLoad().finishOlderLoad(Result.success(messages(48..49)))
        assertNull(exhausted.nextOlderPage)

        val refreshed = exhausted.applyLatestPage(messages(110..159))
        assertEquals(messages(110..159), refreshed.messages)
        assertNull(refreshed.historyAnchorGuid)
        assertEquals(OlderPageCursor(111), refreshed.nextOlderPage)

        val recovered = refreshed.startOlderLoad().finishOlderLoad(Result.success(messages(60..109)))
        assertEquals(messages(60..159), recovered.messages)
    }

    @Test
    fun deletionInTheLatestPageDoesNotSkipAnUnseenMessage() {
        val initial = ConversationUiState().applyLatestPage(messages(100..149))
        val cursor = checkNotNull(initial.nextOlderPage)
        val serverAfterDeletion = messages(50..149).filterNot { it.timestampMillis == 120L }
        val olderPage = serverAfterDeletion.asReversed()
            .filter { it.timestampMillis <= cursor.beforeMillis }
            .take(cursor.limit).asReversed()
        val result = initial.startOlderLoad().finishOlderLoad(Result.success(olderPage))

        assertEquals(messages(52..149), result.messages)
        assertTrue(result.messages.any { it.guid == "message-99" })
        assertEquals(OlderPageCursor(53), result.nextOlderPage)
    }

    @Test
    fun fullTimestampBoundaryWidensTheQueryInsteadOfSkippingTiedMessages() {
        val tied = messages(1..51).map { it.copy(timestampMillis = 100L) }
        val initial = ConversationUiState().applyLatestPage(tied.takeLast(50))
        val repeated = initial.startOlderLoad().finishOlderLoad(Result.success(tied.takeLast(50)))
        assertEquals(OlderPageCursor(101, limit = 100), repeated.nextOlderPage)

        val result = repeated.startOlderLoad().finishOlderLoad(Result.success(tied))
        assertEquals(tied.toSet(), result.messages.toSet())
        assertNull(result.nextOlderPage)
    }

    private fun messages(range: IntRange): List<Message> =
        range.map { Message("message-$it", "Message $it", false, "Ada", it.toLong()) }
}
