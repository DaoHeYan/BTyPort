package io.github.daoheyan.btyport.input

import android.app.Instrumentation
import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.core.content.ContextCompat
import io.github.daoheyan.btyport.MainActivity
import io.github.daoheyan.btyport.connection.BluetoothController
import io.github.daoheyan.btyport.connection.BtServiceBinding
import io.github.daoheyan.btyport.connection.ConnectionManager
import io.github.daoheyan.btyport.spp.SppController
import io.github.daoheyan.btyport.state.ConnectionState
import io.github.daoheyan.btyport.state.SppPhase
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.cancelAndJoin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest
import java.util.UUID

/** Real Bluetooth/installed Helper; receipts require separate host content verification. */
@RunWith(AndroidJUnit4::class)
class WindowsTextDeliveryDeviceTest {
    @Test fun desktopPreeditReceivesOrderedInput() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Requires scratch with verified active IME composition", args.getString("windowsPreedit") == "1")
        val action = checkNotNull(args.getString("windowsPreeditAction"))
        require(action in listOf("text", "backspace", "enter"))
        withWindowsActivityTarget { _, activity ->
            assertTrue(checkNotNull(SppController.capabilities).editKeys)
            withProductionEditor(activity) { connection ->
                when (action) {
                    "text" -> assertTrue(connection.commitText("Z", 1))
                    "backspace" -> assertTrue(connection.sendKeyEvent(android.view.KeyEvent(
                        android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DEL)))
                    "enter" -> assertTrue(connection.sendKeyEvent(android.view.KeyEvent(
                        android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_ENTER)))
                }
            }
            // Completion is a transport/HID result, not preservation of the host preedit.
            reportPacing("SPP_PREEDIT_INPUT_COMPLETED action=$action; independently observe host preedit and final text")
        }
    }

    @Test fun emojiClusterDeletionAndReplacementReachWindows() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Requires guarded blank RichEdit", args.getString("windowsEmoji") == "1")
        val index = checkNotNull(args.getString("windowsEmojiSample")).toInt()
        val samples = listOf("👨‍👩‍👧‍👦", "👩🏽‍💻", "🇹🇼", "✈️", "1️⃣")
        require(index in samples.indices)
        val sample = samples[index]
        withWindowsActivityTarget { _, activity ->
            assertTrue("Requires SPP editKeys support", checkNotNull(SppController.capabilities).editKeys)
            withProductionEditor(activity) { connection ->
                assertTrue(connection.commitText("L$sample", 1))
                assertTrue(connection.deleteSurroundingText(sample.length, 0))
                assertTrue(connection.commitText("X", 1))
                assertTrue(connection.sendKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN,
                    android.view.KeyEvent.KEYCODE_ENTER)))
                assertTrue(connection.commitText("L${sample}R", 1))
                assertTrue(connection.replaceText(1, 1 + sample.length, "X", 1, null))
            }
            reportPacing("SPP_EMOJI_PASSED sample=$index codePoints=${sample.codePointCount(0, sample.length)} expectedSha256=${sha256("LX\nLXR")}; verify native full content")
        }
    }

    @Test fun supplementaryRejectionAndCanonicalNewlinesReachWindows() {
        assumeTrue("Requires guarded candidate Helper and blank native target",
            InstrumentationRegistry.getArguments().getString("windowsScalar") == "1")
        withWindowsActivityTarget { binding, activity ->
            val commands = checkNotNull(binding.commands)
            val destination = checkNotNull(commands.captureHidDestination())
            val original = checkNotNull(SppController.captureTextRequest("owner", destination.address))
            assertTrue(original.definiteRejection)
            assertTrue("Requires SPP editKeys support", checkNotNull(SppController.capabilities).editKeys)
            assertEquals("Supplementary Cf must be refused before any prefix is injected",
                io.github.daoheyan.btyport.spp.SppDeliveryResult.REJECTED_BEFORE_INJECTION,
                runBlocking { commands.sppSendText("before\uD834\uDD73after", destination) })
            assertSame(original.sessionOutbox,
                checkNotNull(SppController.captureTextRequest("owner", destination.address)).sessionOutbox)
            val taggedFlag = "\uD83C\uDFF4" + listOf(0xe0067, 0xe0062, 0xe0065, 0xe006e, 0xe0067, 0xe007f)
                .joinToString("") { String(Character.toChars(it)) }
            val suffix = "|👩‍💻\u200c" + taggedFlag + "漢" + String(Character.toChars(0xe0100))
            val requested = "A\r\nB\rC" + suffix
            val expected = "A\nB\nC" + suffix
            // Exercise the real Bridge: normalized LF is HID Enter between SPP segments.
            withProductionEditor(activity) { connection -> assertTrue(connection.commitText(requested, 1)) }
            assertSame(original.sessionOutbox,
                checkNotNull(SppController.captureTextRequest("owner", destination.address)).sessionOutbox)
            reportPacing("SPP_SCALAR_NEWLINE_PASSED sameOutbox=true sha256=${sha256(expected)}; verify native full content")
        }
    }

    @Test fun releaseTailKeepsNativeInputOrdered() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Requires an armed native target; opt in with windowsPacing=1", args.getString("windowsPacing") == "1")
        val part = args.getString("windowsPacingPart") ?: "keyboard"
        require(part in listOf("keyboard", "consumer"))
        val token = checkNotNull(args.getString("windowsHostToken"))
        require(token.matches(Regex("[a-f0-9]{32}")))
        withWindowsTarget { binding ->
            val commands = checkNotNull(binding.commands)
            val destination = checkNotNull(commands.captureHidDestination())
            val gate = java.io.File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "windows-keyboard-target-gate")
            fun hostReady() = gate.isFile && gate.readText().trim() == token &&
                System.currentTimeMillis() - gate.lastModified() in 0..1000
            assertTrue("Host must refresh its foreground permit", hostReady())
            val writes = java.util.concurrent.CopyOnWriteArrayList<Pair<Int, ByteArray>>()
            var lastZeroAt = 0L
            var cancelledDown: kotlinx.coroutines.CompletableDeferred<Unit>? = null
            val sink = object : io.github.daoheyan.btyport.hid.HidReportSink {
                override fun isCurrent() = commands.captureHidDestination() == destination
                override fun send(reportId: Int, data: ByteArray): Boolean {
                    // Lost foreground stops new presses; best-effort UP still uses the original host.
                    if (data.any { it != 0.toByte() } && !hostReady()) throw kotlinx.coroutines.CancellationException("Host permit expired")
                    val accepted = commands.sendHidReportTo(destination, reportId, data)
                    assertTrue("Platform must accept this measured report", accepted)
                    writes += reportId to data.copyOf()
                    if (data.all { it == 0.toByte() }) lastZeroAt = SystemClock.elapsedRealtimeNanos()
                    if (reportId == 8 && data[2] == 6.toByte()) cancelledDown?.complete(Unit)
                    return accepted
                }
            }
            val failures = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default +
                kotlinx.coroutines.CoroutineExceptionHandler { _, failure -> failures += failure })
            fun drain() = runBlocking { withTimeout(10_000) {
                scope.coroutineContext[kotlinx.coroutines.Job]!!.children.toList().forEach { it.join() }
                assertTrue("Input worker failures: $failures", failures.isEmpty())
            } }
            try {
                val started = SystemClock.elapsedRealtimeNanos()
                if (part == "keyboard") {
                    val keyboard = io.github.daoheyan.btyport.hid.HidKeyboardSender(scope, sink, { InputMode.BIG5 }, { false })
                    "aabbaabbaabbaabbaabbaabb".forEach { keyboard.tapKey(if (it == 'a') 4 else 5) }
                    drain()
                    assertEquals(24, writes.count { it.first == 8 && it.second.any { byte -> byte != 0.toByte() } })
                    assertEquals(72, writes.count { it.first == 8 && it.second.all { byte -> byte == 0.toByte() } })
                    val finished = SystemClock.elapsedRealtimeNanos()
                    reportPacing("KEYBOARD_RELEASE elapsedMs=${(finished - started) / 1_000_000} tailMs=${(finished - lastZeroAt) / 1_000_000}")

                    // Cancel after an actual DOWN, then reuse the sender; native target checks UP and no repeat.
                    cancelledDown = kotlinx.coroutines.CompletableDeferred()
                    keyboard.tapKey(6)
                    val pending = scope.coroutineContext[kotlinx.coroutines.Job]!!.children.toList()
                    runBlocking {
                        withTimeout(2_000) { cancelledDown!!.await() }
                        assertTrue("Cancellation must occur while the held-key job is active", pending.any { it.isActive })
                        pending.forEach { it.cancelAndJoin() }
                    }
                    keyboard.tapKey(7)
                    drain()
                    assertTrue("Cancellation/reuse must finish with all-up", writes.last().second.all { it == 0.toByte() })
                    assertTrue("Host foreground must remain valid before Unicode text", hostReady())
                    checkNotNull(SppController.captureTextRequest("中🙂", destination.address))
                    assertEquals(io.github.daoheyan.btyport.spp.SppDeliveryResult.DELIVERED,
                        runBlocking { commands.sppSendText("中🙂", destination) })
                    reportPacing("PACING_LOCAL_PASSED part=keyboard expected=aabbaabbaabbaabbaabbaabbcd中🙂; verify native key UP and host text")
                } else {
                    val consumer = io.github.daoheyan.btyport.hid.HidConsumerSender(scope, sink)
                    // Consumer page Application usage 4 exercises raw transport without a volume/media action.
                    repeat(6) { consumer.press(4); consumer.release(4) }
                    drain()
                    assertEquals(6, writes.count { it.first == 3 && it.second[0] == 4.toByte() })
                    assertEquals(18, writes.count { it.first == 3 && it.second.all { byte -> byte == 0.toByte() } })
                    val finished = SystemClock.elapsedRealtimeNanos()
                    reportPacing("CONSUMER_RELEASE elapsedMs=${(finished - started) / 1_000_000} tailMs=${(finished - lastZeroAt) / 1_000_000}")
                    reportPacing("PACING_LOCAL_PASSED part=consumer presses=6 zeroReports=18; verify native raw reports")
                }
            } finally {
                scope.cancel()
                try { runBlocking { withTimeout(10_000) {
                    scope.coroutineContext[kotlinx.coroutines.Job]!!.children.toList().forEach { it.join() }
                } } } finally { gate.delete() }
            }
        }
    }

    private fun reportPacing(message: String) {
        Log.i(TAG, message)
        InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
            putString(Instrumentation.REPORT_KEY_STREAMRESULT, "\n$message\n")
        })
    }

    @Test fun singleCharactersAndBatchHaveIdentifiedReceipts() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue("Requires a guarded host target", arguments.getString("windowsTyping") == "1")
        withWindowsTarget { binding ->
            val commands = checkNotNull(binding.commands)
            val destination = checkNotNull(commands.captureHidDestination())
            val original = checkNotNull(SppController.captureTextRequest("a", destination.address))
            val direct = arguments.getString("windowsTypingDirect") == "1"
            val dispatcher = TextInputDispatcher(true,
                { commands.sppSendText(it, destination) },
                { error("SPP character input must not emit HID text") },
                { error("This timing sequence contains no Enter or Backspace") })
            runBlocking {
                val characters = "aZ09!aZ09!"
                val started = SystemClock.elapsedRealtimeNanos()
                for ((index, character) in characters.withIndex()) {
                    val before = SystemClock.elapsedRealtimeNanos()
                    assertEquals(io.github.daoheyan.btyport.spp.SppDeliveryResult.DELIVERED,
                        if (direct) commands.sppSendText(character.toString(), destination)
                        else dispatcher.sendText(character.toString()))
                    reportPacing("SPP_CHARACTER index=$index receiptMs=${(SystemClock.elapsedRealtimeNanos() - before) / 1_000_000.0}")
                }
                reportPacing("SPP_CHARACTERS totalMs=${(SystemClock.elapsedRealtimeNanos() - started) / 1_000_000.0}")
                val batchStarted = SystemClock.elapsedRealtimeNanos()
                assertEquals(io.github.daoheyan.btyport.spp.SppDeliveryResult.DELIVERED,
                    if (direct) commands.sppSendText(characters, destination) else dispatcher.sendText(characters))
                reportPacing("SPP_BATCH receiptMs=${(SystemClock.elapsedRealtimeNanos() - batchStarted) / 1_000_000.0}")
            }
            val current = checkNotNull(SppController.captureTextRequest("owner-check", destination.address))
            assertSame(original.sessionOutbox, current.sessionOutbox)
            reportPacing("SPP_TYPING_PASSED direct=$direct expected=aZ09!aZ09!aZ09!aZ09!; verify native text")
        }
    }

    @Test fun editorReplacementAndUnicodeDeletionReachWindows() {
        assumeTrue("Requires guarded blank RichEdit target", InstrumentationRegistry.getArguments().getString("windowsEditor") == "1")
        withWindowsActivityTarget { _, activity ->
            assertTrue("Requires SPP editKeys support", checkNotNull(SppController.capabilities).editKeys)
            withProductionEditor(activity) { connection ->
                connection.commitText("abcd",1)
                connection.replaceText(1,3,"X",0,null)
                connection.commitText("Y",1)
                connection.setSelection(4,4)
                connection.commitText(" A😀",1)
                connection.sendKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN,android.view.KeyEvent.KEYCODE_DEL))
                connection.commitText("Z",1)
                connection.setComposingText("dp",1)
                connection.commitText("do",1)
                Log.i(TAG,"WIN_EDITOR_EXPECTED aYXd AZdo; host content must be checked")
            }
        }
    }

    private fun withProductionEditor(activity: MainActivity, edit: (BTyPortInputConnection) -> Unit) {
        lateinit var keyboard: io.github.daoheyan.btyport.hid.HidKeyboardSender
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val bridge = inputOf(activity).textInput as TextInputBridge
            keyboard = inputOf(activity).keyboard as io.github.daoheyan.btyport.hid.HidKeyboardSender
            assertEquals(InputMode.SPP, keyboard.captureInput().mode)
            val sink = bridge.javaClass.getDeclaredMethod("createSink").apply { isAccessible = true }
                .invoke(bridge) as BTyPortInputConnection.Sink
            edit(BTyPortInputConnection(android.view.View(activity), sink))
        }
        runBlocking { withTimeout(30_000) { keyboard.awaitInputIdle() } }
        assertTrue("Confirmed edits must retain the original ready transport", SppController.isConnected())
    }
    /** Host creates files/windows-cancel-after-input only after observing actual characters. */
    @Test
    fun cancelAfterHostStartsReceivingRetiresTheSessionWithoutReplay() {
        assumeTrue("Requires a focused host and coordinated signal; opt in with windowsCancel=1",
            InstrumentationRegistry.getArguments().getString("windowsCancel") == "1")
        withWindowsTarget { binding ->
            val marker = java.io.File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir,
                "windows-cancel-after-input")
            marker.delete()
            val commands = checkNotNull(binding.commands)
            val destination = checkNotNull(commands.captureHidDestination())
            val text = longText(32)
            val old = checkNotNull(SppController.captureTextRequest(text, destination.address))
            val sendingScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val send = sendingScope.launch(start = CoroutineStart.UNDISPATCHED) {
                val accepted = commands.sppSendText(text, destination)
                Log.i(TAG, "WIN_CANCEL_SEND_RETURNED accepted=$accepted")
            }
            try {
                Log.i(TAG, "WIN_CANCEL_WAITING_FOR_HOST marker=${marker.name}")
                runBlocking {
                    withTimeout(35_000) {
                        while (!marker.exists()) {
                            check(send.isActive) { "Transaction completed before host cancellation signal" }
                            delay(20)
                        }
                    }
                    withTimeout(8_000) { send.cancelAndJoin() }
                }
                assertTrue("Caller must retain cancellation", send.isCancelled)
                assertTrue("A committed uncertain transaction must retire its original outbox", await(8_000) {
                    SppController.captureTextRequest("owner-check", destination.address)?.sessionOutbox !== old.sessionOutbox
                })
                assertTrue("A fresh session must become ready", await(35_000) {
                    ConnectionManager.currentSpp.phase == SppPhase.READY
                })
                val current = checkNotNull(SppController.captureTextRequest("owner-check", destination.address))
                assertNotSame(old.sessionOutbox, current.sessionOutbox)
                val fresh = "[FRESH_AFTER_CANCEL中🙂]"
                assertEquals("New input must be accepted",
                    io.github.daoheyan.btyport.spp.SppDeliveryResult.DELIVERED,
                    runBlocking { commands.sppSendText(fresh, destination) })
                Log.i(TAG, "WIN_CANCEL_LOCAL_ASSERTIONS_PASSED freshSha256=${sha256(fresh)}; " +
                    "old injection outcome is unknown; host must check no replay or interleaving")
            } finally {
                runBlocking { withTimeout(8_000) { send.cancelAndJoin() } }
                sendingScope.cancel()
                marker.delete()
            }
        }
    }

    @Test
    fun stagedLongTextKeepsUnicodeAndFollowingTextOnTheSameSession() {
        assumeTrue("Requires a focused empty Windows target; opt in with windowsLong=1",
            InstrumentationRegistry.getArguments().getString("windowsLong") == "1")
        val size = (InstrumentationRegistry.getArguments().getString("windowsTextKiB") ?: "32").toInt()
        require(size in listOf(32, 96, 256))
        withWindowsTarget { binding ->
            val commands = checkNotNull(binding.commands)
            val destination = checkNotNull(commands.captureHidDestination())
            val text = longText(size)
            val request = checkNotNull(SppController.captureTextRequest(text, destination.address))
            assertTrue("Long text must span several frames", request.chunks.size > 1)
            Log.i(TAG, "WIN_LONG_BEGIN kib=$size bytes=${text.toByteArray(Charsets.UTF_8).size} " +
                "sha256=${sha256(text)} chunks=${request.chunks.size}")
            assertEquals("Helper must acknowledge the complete staged transaction",
                io.github.daoheyan.btyport.spp.SppDeliveryResult.DELIVERED,
                runBlocking { commands.sppSendText(text, destination) })
            val fresh = "[FRESH_AFTER_LONG中🙂]"
            assertEquals("Following text must be accepted on the original session",
                io.github.daoheyan.btyport.spp.SppDeliveryResult.DELIVERED,
                runBlocking { commands.sppSendText(fresh, destination) })
            val current = checkNotNull(SppController.captureTextRequest("owner-check", destination.address))
            assertSame(request.sessionOutbox, current.sessionOutbox)
            assertEquals(request.generation, current.generation)
            assertEquals(SppPhase.READY, ConnectionManager.currentSpp.phase)
            Log.i(TAG, "WIN_LONG_RECEIPTS_PASSED expectedBytes=${(text + fresh).toByteArray(Charsets.UTF_8).size} " +
                "expectedSha256=${sha256(text + fresh)}; host content must be checked separately")
        }
    }

    @Test fun acceptedTextFinishesBeforeNavigationAndFreshEditorText() {
        assumeTrue("Requires guarded host target", InstrumentationRegistry.getArguments().getString("windowsNavigation") == "1")
        withWindowsActivityTarget { _, activity ->
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            lateinit var keyboard: io.github.daoheyan.btyport.hid.HidKeyboardSender
            runBlocking { io.github.daoheyan.btyport.hid.HidScope.KeyboardMutex.lock() }
            try {
                instrumentation.runOnMainSync {
                    val bridge = inputOf(activity).textInput as TextInputBridge
                    keyboard = inputOf(activity).keyboard as io.github.daoheyan.btyport.hid.HidKeyboardSender
                    fun sink() = bridge.javaClass.getDeclaredMethod("createSink").apply { isAccessible = true }
                        .invoke(bridge) as BTyPortInputConnection.Sink
                    val original = sink()
                    original.sendText("abc")
                    bridge.prepareOrderedNavigation()
                    keyboard.tapKey(io.github.daoheyan.btyport.util.KeyboardUtil.KEY_LEFT)
                    original.sendText("OLD_MUST_NOT_ARRIVE")
                    sink().sendText("X")
                }
            } finally { io.github.daoheyan.btyport.hid.HidScope.KeyboardMutex.unlock() }
            runBlocking { withTimeout(30_000) { keyboard.awaitInputIdle() } }
            reportPacing("SPP_NAVIGATION_PASSED expected=abXc; verify native caret ordering and rejected old callback")
        }
    }

    @Test fun acceptedTextFinishesBeforePointerClickAndFreshEditorText() {
        assumeTrue("Requires pointer-guarded editor", InstrumentationRegistry.getArguments().getString("windowsPointerOrdering") == "1")
        withWindowsActivityTarget { binding, activity ->
            assertEquals(InputRoutes.Pointer.SPP_MOUSE, checkNotNull(binding.commands).inputRoutes().pointer)
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            lateinit var keyboard: io.github.daoheyan.btyport.hid.HidKeyboardSender
            runBlocking { io.github.daoheyan.btyport.hid.HidScope.KeyboardMutex.lock() }
            try {
                instrumentation.runOnMainSync {
                    val bridge = inputOf(activity).textInput as TextInputBridge
                    keyboard = inputOf(activity).keyboard as io.github.daoheyan.btyport.hid.HidKeyboardSender
                    val mouse = inputOf(activity).routingMouse as io.github.daoheyan.btyport.hid.RoutingMouseSink
                    fun sink() = bridge.javaClass.getDeclaredMethod("createSink").apply { isAccessible = true }
                        .invoke(bridge) as BTyPortInputConnection.Sink
                    val original = sink()
                    original.sendText("abc")
                    mouse.captureSession().click(true)
                    original.sendText("OLD_MUST_NOT_ARRIVE")
                    sink().sendText("X")
                }
            } finally { io.github.daoheyan.btyport.hid.HidScope.KeyboardMutex.unlock() }
            runBlocking { withTimeout(30_000) { keyboard.awaitInputIdle() } }
            reportPacing("SPP_POINTER_ORDERING_PASSED expected=abcX; verify native text/click/text event order")
        }
    }

    @Test fun acceptedTextFinishesBeforeHidDragAndFreshEditorText() {
        assumeTrue("Requires pointer-guarded combo editor", InstrumentationRegistry.getArguments().getString("windowsHidDrag") == "1")
        withWindowsActivityTarget { _, activity ->
            assertTrue("Native relative HID mouse requires combo descriptor", !BluetoothController.ptpDescriptorActive)
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            lateinit var keyboard: io.github.daoheyan.btyport.hid.HidKeyboardSender
            runBlocking { io.github.daoheyan.btyport.hid.HidScope.KeyboardMutex.lock() }
            try {
                instrumentation.runOnMainSync {
                    val bridge = inputOf(activity).textInput as TextInputBridge
                    keyboard = inputOf(activity).keyboard as io.github.daoheyan.btyport.hid.HidKeyboardSender
                    val mouse = inputOf(activity).let { c -> c.javaClass.getDeclaredField("mouse").apply { isAccessible = true }.get(c) } as io.github.daoheyan.btyport.hid.HidMouseSender
                    fun sink() = bridge.javaClass.getDeclaredMethod("createSink").apply { isAccessible = true }
                        .invoke(bridge) as BTyPortInputConnection.Sink
                    val original = sink()
                    original.sendText("abc")
                    val drag = bridge.orderPointer(mouse.captureSession())
                    drag.update(0, 0, true, false, 0)
                    drag.update(8, 0, true, false, 0)
                    drag.update(0, 0, false, false, 0)
                    original.sendText("OLD_MUST_NOT_ARRIVE")
                    sink().sendText("X")
                }
            } finally { io.github.daoheyan.btyport.hid.HidScope.KeyboardMutex.unlock() }
            runBlocking { withTimeout(30_000) { keyboard.awaitInputIdle() } }
            reportPacing("SPP_HID_DRAG_PASSED expected=abcX; verify native text/down/move/up/fresh and no held buttons")
        }
    }

    @Test fun queuedBridgeCharactersMergeWithoutCrossingTheReceipt() {
        assumeTrue("Requires guarded host target", InstrumentationRegistry.getArguments().getString("windowsBatch") == "1")
        withWindowsActivityTarget { _, activity ->
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val counter = io.github.daoheyan.btyport.protocol.StagedText.javaClass.getDeclaredField("nextId")
                .apply { isAccessible = true }.get(null) as java.util.concurrent.atomic.AtomicInteger
            val before = counter.get()
            lateinit var keyboard: io.github.daoheyan.btyport.hid.HidKeyboardSender
            val completed = kotlinx.coroutines.CompletableDeferred<Unit>()
            // Hold the existing FIFO lane so all five callbacks are waiting, not in flight.
            runBlocking { io.github.daoheyan.btyport.hid.HidScope.KeyboardMutex.lock() }
            try {
                instrumentation.runOnMainSync {
                    val bridge = inputOf(activity).textInput as TextInputBridge
                    keyboard = inputOf(activity).keyboard as io.github.daoheyan.btyport.hid.HidKeyboardSender
                    val sink = bridge.javaClass.getDeclaredMethod("createSink").apply { isAccessible = true }
                        .invoke(bridge) as BTyPortInputConnection.Sink
                    listOf("a", "b", "c", "中", "🙂").forEach { sink.sendText(it) }
                    keyboard.launchInput { completed.complete(Unit) }
                }
            } finally { io.github.daoheyan.btyport.hid.HidScope.KeyboardMutex.unlock() }
            runBlocking { withTimeout(30_000) { completed.await() } }
            assertEquals("Five pending callbacks must produce exactly one staged transaction", 1, counter.get() - before)
            reportPacing("SPP_BATCH_BRIDGE_PASSED transactions=1 expected=abc中🙂; verify native text")
        }
    }

    @Test fun rejectedContentStopsOldImeContextButKeepsTheTransport() {
        assumeTrue("Requires guarded candidate Helper", InstrumentationRegistry.getArguments().getString("windowsRejection") == "1")
        withWindowsActivityTarget { binding, activity ->
            assertTrue("Requires opted-in definite rejection", checkNotNull(SppController.capabilities).definiteTextRejection)
            val commands = checkNotNull(binding.commands)
            val destination = checkNotNull(commands.captureHidDestination())
            val original = checkNotNull(SppController.captureTextRequest("owner", destination.address))
            assertTrue(original.definiteRejection)
            assertEquals("Content must be refused without injection",
                io.github.daoheyan.btyport.spp.SppDeliveryResult.REJECTED_BEFORE_INJECTION,
                runBlocking { commands.sppSendText("A\tB", destination) })
            assertSame(original.sessionOutbox, checkNotNull(SppController.captureTextRequest("owner", destination.address)).sessionOutbox)
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            lateinit var bridge: TextInputBridge
            lateinit var keyboard: io.github.daoheyan.btyport.hid.HidKeyboardSender
            runBlocking { io.github.daoheyan.btyport.hid.HidScope.KeyboardMutex.lock() }
            try {
                instrumentation.runOnMainSync {
                    bridge = inputOf(activity).textInput as TextInputBridge
                    keyboard = inputOf(activity).keyboard as io.github.daoheyan.btyport.hid.HidKeyboardSender
                    fun newSink() = bridge.javaClass.getDeclaredMethod("createSink").apply { isAccessible = true }
                        .invoke(bridge) as BTyPortInputConnection.Sink
                    newSink().sendText("A\tB")
                    // A separate InputConnection cannot merge this suffix into the rejected batch.
                    newSink().sendText("AFTER_MUST_NOT_ARRIVE")
                    bridge.prepareOrderedNavigation()
                    keyboard.tapKey(io.github.daoheyan.btyport.util.KeyboardUtil.KEY_LEFT)
                    newSink().sendText("AFTER_NAVIGATION_MUST_NOT_ARRIVE")
                }
            } finally { io.github.daoheyan.btyport.hid.HidScope.KeyboardMutex.unlock() }
            runBlocking { withTimeout(30_000) { keyboard.awaitInputIdle() } }
            assertTrue(SppController.isConnected())
            val freshFinished = kotlinx.coroutines.CompletableDeferred<Unit>()
            instrumentation.runOnMainSync {
                bridge.showKeyboard()
                val sink = bridge.javaClass.getDeclaredMethod("createSink").apply { isAccessible = true }
                    .invoke(bridge) as BTyPortInputConnection.Sink
                sink.sendText("fresh👩‍💻中")
                keyboard.launchInput { freshFinished.complete(Unit) }
            }
            runBlocking { withTimeout(30_000) { freshFinished.await() } }
            assertSame(original.sessionOutbox, checkNotNull(SppController.captureTextRequest("owner", destination.address)).sessionOutbox)
            reportPacing("SPP_REJECTION_PASSED sameOutbox=true expected=fresh👩‍💻中; verify no rejected prefix or queued suffix")
        }
    }

    @Test fun pointerJoystickUsesSppInsteadOfHidMouse() {
        assumeTrue("Requires a pointer-guarded scratch target", InstrumentationRegistry.getArguments().getString("windowsPointer") == "1")
        withWindowsActivityTarget { binding, activity ->
            val routes = checkNotNull(binding.commands).inputRoutes()
            assertEquals(InputRoutes.Pointer.SPP_MOUSE, routes.pointer)
            assertEquals(InputRoutes.Media.SPP_CONTROL, routes.media)
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            lateinit var stick: io.github.daoheyan.btyport.ui.JoystickView
            lateinit var pane: io.github.daoheyan.btyport.ui.JoystickPane
            fun touch(action: Int, x: Float, y: Float) {
                val event = android.view.MotionEvent.obtain(0, SystemClock.uptimeMillis(), action, x, y, 0)
                try { stick.dispatchTouchEvent(event) } finally { event.recycle() }
            }
            try {
                instrumentation.runOnMainSync {
                    pane = activity.javaClass.getDeclaredField("joystickPane").apply { isAccessible = true }.get(activity) as io.github.daoheyan.btyport.ui.JoystickPane
                    stick = pane.javaClass.getDeclaredField("joystickView").apply { isAccessible = true }.get(pane) as io.github.daoheyan.btyport.ui.JoystickView
                    val toggle = pane.javaClass.getDeclaredField("toggleButton").apply { isAccessible = true }.get(pane) as android.widget.Button
                    pane.refreshAvailability()
                    assertTrue(toggle.isEnabled)
                    if (stick.width == 0 || stick.height == 0) stick.layout(0, 0, 200, 200)
                    toggle.performClick()
                    touch(android.view.MotionEvent.ACTION_DOWN, stick.width / 2f, stick.height / 2f)
                    touch(android.view.MotionEvent.ACTION_MOVE, stick.width * 0.54f, stick.height / 2f)
                }
                SystemClock.sleep(180)
            } finally {
                instrumentation.runOnMainSync {
                    // This test always initializes the pane before requesting movement.
                    activity.javaClass.getDeclaredField("joystickPane").apply { isAccessible = true }
                        .get(activity).let { (it as io.github.daoheyan.btyport.ui.JoystickPane).resetInteraction() }
                }
            }
            reportPacing("SPP_POINTER_PASSED route=SPP_MOUSE media=SPP_CONTROL; host must verify actual rightward cursor movement")
        }
    }

    private fun withWindowsTarget(block: (BtServiceBinding) -> Unit) =
        withWindowsActivityTarget { binding, _ -> block(binding) }

    private fun withWindowsActivityTarget(block: (BtServiceBinding, MainActivity) -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        refreshServiceDiscoveryIfRequested(instrumentation)
        val monitor = Instrumentation.ActivityMonitor(MainActivity::class.java.name, null, false)
        instrumentation.addMonitor(monitor)
        val binding = BtServiceBinding(instrumentation.targetContext.applicationContext)
        var activity: MainActivity? = null
        try {
            val command = "am start -W -n ${instrumentation.targetContext.packageName}/io.github.daoheyan.btyport.SplashScreen"
            ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
                .bufferedReader().use { Log.i(TAG, "WIN_LAUNCH ${it.readText().trim()}") }
            activity = instrumentation.waitForMonitorWithTimeout(monitor, 35_000) as? MainActivity
            assertTrue("MainActivity must launch", activity != null)
            instrumentation.runOnMainSync { binding.bind() }
            assertTrue("Paired HID/SPP and Service binding must be ready", await(35_000) {
                binding.isBound() && ConnectionManager.state.value is ConnectionState.Connected &&
                    ConnectionManager.currentSpp.phase == SppPhase.READY
            })
            val capabilities = checkNotNull(SppController.capabilities)
            Log.i(TAG, "WIN_CAPABILITIES bitmap=${capabilities.bitmap.toInt() and 0xffff} " +
                "touch=${capabilities.touchInject} media=${capabilities.mediaControl}")
            assertTrue("Requires a Windows Helper with touch support", capabilities.touchInject)
            awaitHostPermission(instrumentation)
            block(binding, checkNotNull(activity))
        } finally {
            instrumentation.removeMonitor(monitor)
            try {
                if (activity != null) {
                    instrumentation.runOnMainSync { binding.bind() }
                    assertTrue("Cleanup must bind Service", await(8_000) { binding.isBound() })
                    instrumentation.runOnMainSync {
                        checkNotNull(binding.commands).shutdownConnection()
                        activity?.takeUnless { it.isDestroyed }?.finishAffinity()
                    }
                    val prefs = instrumentation.targetContext.getSharedPreferences(
                        BluetoothController.PREFS_NAME, Context.MODE_PRIVATE)
                    assertTrue("Orderly cleanup must complete before runner exit", await(8_000) {
                        prefs.getString("app_shutdown_v2", null) == "ORDERLY"
                    })
                }
            } finally { instrumentation.runOnMainSync { binding.unbind() } }
        }
    }

    /** Diagnostic only: observe a UUID discovery request before this run initializes HID/SPP. */
    @android.annotation.SuppressLint("MissingPermission")
    private fun refreshServiceDiscoveryIfRequested(instrumentation: Instrumentation) {
        if (InstrumentationRegistry.getArguments().getString("windowsRefreshSdp") != "1") return
        val context = instrumentation.targetContext
        val address = checkNotNull(io.github.daoheyan.btyport.device.DeviceHistoryRepository(context).lastConnectedMac)
        val device = checkNotNull(context.getSystemService(BluetoothManager::class.java).adapter).getRemoteDevice(address)
        val completed = java.util.concurrent.CountDownLatch(1)
        val observedUuids = java.util.concurrent.atomic.AtomicReference<List<String>>(emptyList())
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val peer = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                if (intent.action != BluetoothDevice.ACTION_UUID || peer?.address != address) return
                observedUuids.set(intent.getParcelableArrayExtra(BluetoothDevice.EXTRA_UUID)?.map { it.toString() }.orEmpty())
                completed.countDown()
            }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(BluetoothDevice.ACTION_UUID), ContextCompat.RECEIVER_EXPORTED)
        try {
            instrumentation.runOnMainSync { assertTrue("Service discovery request must be accepted", device.fetchUuidsWithSdp()) }
            assertTrue("Service discovery must return a matching UUID broadcast", completed.await(10, java.util.concurrent.TimeUnit.SECONDS))
            val uuids = observedUuids.get()
            val sppPresent = uuids.any { it.equals("00001101-0000-1000-8000-00805f9b34fb", ignoreCase = true) }
            // SDK permits a cached/error result. Absence is diagnostic, not proof that the
            // newly started listener cannot connect; the normal guarded READY check follows.
            reportPacing("SPP_SDP_OBSERVED sppPresent=$sppPresent uuids=$uuids; broadcast can contain cached UUIDs")
        } finally { context.unregisterReceiver(receiver) }
    }

    /** A host preflight must confirm the target AFTER Bluetooth readiness, never before launch. */
    private fun awaitHostPermission(instrumentation: Instrumentation) {
        val permit = java.io.File(instrumentation.targetContext.filesDir, "windows-text-target-permit")
        val nonce = UUID.randomUUID().toString()
        check(!permit.exists() || permit.delete()) { "Cannot remove stale host permission" }
        try {
            Log.i(TAG, "WIN_TARGET_PERMISSION_REQUIRED nonce=$nonce file=${permit.name}; no input sent yet")
            instrumentation.sendStatus(2, android.os.Bundle().apply { putString("windowsTargetNonce", nonce) })
            assertTrue("Focused host target must explicitly permit this run before input", await(60_000) {
                permit.isFile && permit.readText().trim() == nonce
            })
        } finally {
            permit.delete()
        }
    }

    private fun await(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        do {
            var satisfied = false
            InstrumentationRegistry.getInstrumentation().runOnMainSync { satisfied = condition() }
            if (satisfied) return true
            SystemClock.sleep(20)
        } while (SystemClock.elapsedRealtime() < deadline)
        return false
    }

    private fun longText(sizeKiB: Int): String {
        if (InstrumentationRegistry.getArguments().getString("windowsTextPattern") == "dense") {
            return denseText(sizeKiB)
        }
        val prefix = "WIN_LONG_${sizeKiB}_BEGIN中🙂\n"
        val suffix = "\nWIN_LONG_${sizeKiB}_END中🙂"
        val remaining = sizeKiB * 1024 - (prefix + suffix).toByteArray(Charsets.UTF_8).size
        val line = "The quick brown fox jumps over the lazy dog. 0123456789\n"
        return prefix + line.repeat(remaining / line.length) + "x".repeat(remaining % line.length) + suffix
    }

    private fun denseText(sizeKiB: Int): String {
        val prefix = "WIN_LONG_${sizeKiB}_BEGIN["
        val suffix = "]WIN_LONG_${sizeKiB}_END中🙂"
        val remaining = sizeKiB * 1024 - (prefix + suffix).toByteArray(Charsets.UTF_8).size
        // Eight UTF-8 bytes per unit; surrogate pairs cross both frame and injector batches.
        return prefix + "a中🙂".repeat(remaining / 8) + "x".repeat(remaining % 8) + suffix
    }

    private fun sha256(text: String) = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private companion object { const val TAG = "WindowsTextDeviceTest" }
}
