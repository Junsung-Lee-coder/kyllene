package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.rpc.FakeGateway
import dev.hermeskotlin.core.rpc.event
import dev.hermeskotlin.core.rpc.isCall
import dev.hermeskotlin.core.rpc.json
import dev.hermeskotlin.core.sessions.SessionsApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

/**
 * A Manual request's one-use receipt lives only on the socket and runtime session it was sent on. A dropped link
 * (as on an account or gateway switch, or a lost network) retires it: the final that arrives on the next socket, for
 * whatever request, is never handed to the voice as this request's.
 */
class ManualReplyConnectionTest {

    private suspend fun TestScope.chat(canonical: Boolean): Pair<ChatSession, FakeGateway> {
        val gw = FakeGateway(backgroundScope, reconnects = true).apply {
            ready = {
                if (canonical) """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":true}}}"""
                else FakeGateway.QUIET_READY
            }
            answer = { call ->
                when (call.method) {
                    "session.resume" -> """{"session_id":"rt1","running":false,"execution_generation":1}"""
                    "prompt.submit" -> if (canonical) """{"admission_id":"own","status":"queued","authority_epoch":1}""" else """{"status":"streaming"}"""
                    else -> "{}"
                }
            }
            http = { json("""{"session_id":"stored-1","messages":[]}""") }
            start(awaitConnected = true)
        }
        val chat = ChatSession(FakeGateway.URL, "stored-1", "Chat", gw.connection, SessionsApi(gw.client), backgroundScope)
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }
        return chat to gw
    }

    private fun stamped(type: String, admission: String, payload: String) =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"$type","session_id":"rt1","admission_id":"$admission",""" +
            """"authority_epoch":1,"execution_generation":2,"payload":$payload}}"""

    @Test
    fun wakeAuthorityIsCheckedAtTheRealPromptDispatchBeforeAwaitingTheAck() = runTest(timeout = 10.seconds) {
        val (chat, gateway) = chat(canonical = true)
        val refused = ChatSession.ManualReply { false }
        assertFailsWith<CancellationException> { chat.sendManual("Revoked before dispatch", refused) }
        assertTrue(gateway.sent("prompt.submit").isEmpty())
        assertFalse(chat.state.value.messages.any { it is ChatMessage.User && it.pending })
        chat.takeManualFinal(refused)

        var committed = false
        val received = CompletableDeferred<FakeGateway.Call>()
        val answer = gateway.answer
        gateway.answer = { call ->
            if (call.method == "prompt.submit") {
                received.complete(call)
                null // Withhold ACK so dispatch is deliberately distinct from acceptance.
            } else answer(call)
        }
        val owned = ChatSession.ManualReply { committed = true; true }
        val sending = async { chat.sendManual("One valid wake request", owned) }
        val call = received.await()
        assertTrue(committed)
        assertFalse(sending.isCompleted)
        assertEquals(1, gateway.sent("prompt.submit").size)
        gateway.socket.push(call.reply("""{"admission_id":"wake","status":"queued","authority_epoch":1}"""))
        assertTrue(sending.await())
        chat.takeManualFinal(owned)
    }

    @Test
    fun whatARequestDoesAtDispatchRunsOnlyWhereItsPromptIsHandedToTheGateway() = runTest(timeout = 10.seconds) {
        val (chat, gateway) = chat(canonical = true)
        var dispatched = 0
        // Revoked at the dispatch edge: not sent, so nothing is done for it.
        val refused = ChatSession.ManualReply(atDispatch = { dispatched++ }) { false }
        assertFailsWith<CancellationException> { chat.sendManual("Revoked before dispatch", refused) }
        assertEquals(0, dispatched, "a request revoked before dispatch was treated as sent")
        chat.takeManualFinal(refused)

        // Authorized: once, when the prompt is on the socket.
        var sentBefore = -1
        val owned = ChatSession.ManualReply(atDispatch = { sentBefore = gateway.sent("prompt.submit").size; dispatched++ }) { true }
        assertTrue(chat.sendManual("One valid request", owned))
        assertEquals(1, dispatched)
        assertEquals(1, sentBefore, "it runs once the prompt has gone onto the socket, not before")
        assertEquals(1, gateway.sent("prompt.submit").size)
        chat.takeManualFinal(owned)
    }

    @Test
    fun whatARequestDoesAtDispatchIsDoneOnceItsPromptIsOnTheSocketThoughNoAnswerComes() = runTest(timeout = 10.seconds) {
        val (chat, gateway) = chat(canonical = true)
        val received = CompletableDeferred<FakeGateway.Call>()
        val answer = gateway.answer
        gateway.answer = { call ->
            if (call.method == "prompt.submit") {
                received.complete(call)
                null // The gateway has the prompt and says nothing yet.
            } else answer(call)
        }
        var dispatched = 0
        val owner = ChatSession.ManualReply(atDispatch = { dispatched++ })
        val sending = async { chat.sendManual("Dim the lights", owner) }
        received.await()
        assertFalse(sending.isCompleted)
        assertEquals(1, dispatched, "a prompt the gateway has is sent, whether or not its answer comes")
        sending.cancelAndJoin()
        assertEquals(1, dispatched)
        chat.takeManualFinal(owner)
    }

    @Test
    fun aSpokenAnswerCountsFromWhereItIsHandedToTheGatewayAndNeverForADiscardedControl() = runTest(timeout = 10.seconds) {
        val request = InputRequest.Approval("srq-1", "ls", "List files", null, listOf(ApprovalChoice.Once, ApprovalChoice.Deny))
        var dispatched = 0

        // A control this request doesn't own (retired, or another turn's) is discarded unsent.
        val (owning, _) = chat(canonical = true)
        val owner = ChatSession.ManualReply(atDispatch = { dispatched++ })
        assertEquals(true, owning.sendManual("Write the report", owner))
        assertEquals(1, dispatched, "fixture: the prompt itself was handed over")
        assertTrue(owning.answer(request, InputAnswers.approval(ApprovalChoice.Once), owner))
        assertEquals(1, dispatched, "an answer discarded unsent was treated as sent")
        owning.takeManualFinal(owner)

        // Where a request doesn't own its controls the answer goes, and counts from there.
        val (legacy, _) = chat(canonical = false)
        val shared = ChatSession.ManualReply(atDispatch = { dispatched++ })
        assertEquals(true, legacy.sendManual("Write the report", shared))
        assertEquals(2, dispatched)
        assertTrue(legacy.answer(request, InputAnswers.approval(ApprovalChoice.Once), shared))
        assertEquals(3, dispatched)
        legacy.takeManualFinal(shared)
    }

    /**
     * Keeps one other frame on its way onto [gateway]'s socket, so the client puts nothing else on it until that
     * frame is let go: whatever is sent meanwhile waits its turn. Returns what lets it go.
     */
    private fun TestScope.holdTheSocket(gateway: FakeGateway): suspend () -> Unit {
        val client = (gateway.connection.state.value as ConnectionState.Connected).client
        val release = CompletableDeferred<Unit>()
        gateway.socket.onSend = { frame -> if (frame.isCall("other.call")) release.await() }
        val held = async { client.request("other.call") }
        runCurrent()
        check(gateway.sent("other.call").isEmpty()) { "fixture: that frame is still on its way" }
        return {
            release.complete(Unit)
            held.await()
        }
    }

    @Test
    fun aRequestEndedWhileItsPromptWaitsForTheSocketDoesNothingAtDispatch() = runTest(timeout = 10.seconds) {
        val (chat, gateway) = chat(canonical = false)
        val letGo = holdTheSocket(gateway)
        var dispatched = 0
        val owner = ChatSession.ManualReply(atDispatch = { dispatched++ })
        val sending = async { chat.sendManual("Dim the lights", owner) }
        runCurrent()
        // End, or the audio taken away, while the prompt still waits its turn at the socket.
        sending.cancelAndJoin()
        assertEquals(0, dispatched, "a prompt that never went onto the socket was treated as sent")
        letGo()
        runCurrent()
        assertTrue(gateway.sent("prompt.submit").isEmpty(), "fixture: the prompt never went")
        assertEquals(0, dispatched)
        chat.takeManualFinal(owner)
    }

    @Test
    fun aRequestRevokedWhileItsPromptWaitsForTheSocketIsNotSent() = runTest(timeout = 10.seconds) {
        val (chat, gateway) = chat(canonical = false)
        val letGo = holdTheSocket(gateway)
        var dispatched = 0
        var allowed = true
        val owner = ChatSession.ManualReply(atDispatch = { dispatched++ }) { allowed }
        val sending = async { chat.sendManual("Dim the lights", owner) }
        runCurrent()
        // Its capture is revoked while the prompt waits its turn; nothing ends the request itself.
        allowed = false
        letGo()
        assertFailsWith<CancellationException> { sending.await() }
        assertTrue(gateway.sent("prompt.submit").isEmpty(), "what the request may do is asked last where its prompt goes out")
        assertEquals(0, dispatched)
        assertFalse(chat.state.value.messages.any { it is ChatMessage.User && it.pending })
        chat.takeManualFinal(owner)
    }

    @Test
    fun aSpokenAnswerEndedWhileItWaitsForTheSocketDoesNothingAtDispatch() = runTest(timeout = 10.seconds) {
        val (chat, gateway) = chat(canonical = false)
        var dispatched = 0
        val owner = ChatSession.ManualReply(atDispatch = { dispatched++ })
        assertEquals(true, chat.sendManual("Write the report", owner))
        assertEquals(1, dispatched, "fixture: the prompt itself was handed over")
        val letGo = holdTheSocket(gateway)
        // An answer goes as the reply to the gateway's own request, or as a call of its own: both wait their turn.
        val asked = InputRequest.Approval("srq-1", "ls", "List files", null, listOf(ApprovalChoice.Once, ApprovalChoice.Deny))
        val control = asked.copy(id = "ctl-1", delivery = InputRequestDelivery.PendingControl(1L))
        listOf(asked, control).forEach { request ->
            val answering = async { chat.answer(request, InputAnswers.approval(ApprovalChoice.Once), owner) }
            runCurrent()
            answering.cancelAndJoin()
        }
        assertEquals(1, dispatched, "an answer that never went onto the socket was treated as sent")
        letGo()
        runCurrent()
        assertTrue(gateway.sent("approval.respond").isEmpty(), "fixture: neither answer went")
        assertTrue(gateway.sent.none { "result" in it })
        assertEquals(1, dispatched)
        chat.takeManualFinal(owner)
    }

    @Test
    fun aCanonicalReceiptIsRetiredWhenTheLinkDropsAndItsLaterFinalIsNotTaken() = runTest(timeout = 10.seconds) {
        val (chat, gw) = chat(canonical = true)
        val owner = ChatSession.ManualReply()
        assertEquals(true, chat.sendManual("Write the report", owner))
        assertEquals(ChatSession.ManualReply.Settlement.Pending, owner.settlement.value)

        val first = gw.socket
        first.serverClose(1006)
        owner.settlement.first { it == ChatSession.ManualReply.Settlement.Uncertain }
        chat.state.first { it.runtimeSessionId == "rt1" && gw.sockets.size == 2 }
        // The same admission's final, told on the new link: not this receipt's to hand over any more.
        gw.socket.push(stamped("message.start", "own", "{}"))
        gw.socket.push(stamped("message.complete", "own", """{"admission_id":"own","text":"Report done.","status":"complete"}"""))
        runCurrent()
        assertNull(chat.takeManualFinal(owner))
    }

    @Test
    fun aLegacyReceiptIsNotTakenFromAnotherSocket() = runTest(timeout = 10.seconds) {
        val (chat, gw) = chat(canonical = false)
        val owner = ChatSession.ManualReply()
        assertEquals(true, chat.sendManual("Write the report", owner))
        gw.socket.serverClose(1006)
        chat.state.first { it.runtimeSessionId == "rt1" && gw.sockets.size == 2 }
        gw.socket.push(event("message.start", "rt1"))
        gw.socket.push(event("message.complete", "rt1", """{"text":"Someone's final.","status":"complete"}"""))
        runCurrent()
        assertNull(chat.takeManualFinal(owner))
    }

    @Test
    fun onTheSameLinkTheReceiptHandsOverItsOwnFinalOnce() = runTest(timeout = 10.seconds) {
        val (chat, gw) = chat(canonical = false)
        val owner = ChatSession.ManualReply()
        assertEquals(true, chat.sendManual("Write the report", owner))
        gw.socket.push(event("message.start", "rt1"))
        gw.socket.push(event("message.complete", "rt1", """{"text":"Report done.","status":"complete"}"""))
        chat.state.first { !it.running && it.messages.any { m -> m is ChatMessage.Assistant && m.text.contains("Report done.") } }
        assertEquals("Report done.", chat.takeManualFinal(owner))
        // One use: taken, it's gone.
        assertNull(chat.takeManualFinal(owner))
    }
}
