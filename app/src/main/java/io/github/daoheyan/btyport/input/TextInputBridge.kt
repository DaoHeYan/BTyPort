package io.github.daoheyan.btyport.input

import android.annotation.SuppressLint
import android.content.Context
import android.os.Looper
import android.view.inputmethod.InputMethodManager
import android.view.View
import android.widget.Toast
import io.github.daoheyan.btyport.BuildConfig
import androidx.appcompat.app.AppCompatActivity
import io.github.daoheyan.btyport.databinding.ActivityMainBinding
import io.github.daoheyan.btyport.hid.HidKeyboardSender
import io.github.daoheyan.btyport.hid.HidScope
import io.github.daoheyan.btyport.spp.SppDeliveryResult
import io.github.daoheyan.btyport.spp.SppTextDeadlines
import io.github.daoheyan.btyport.R
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withTimeoutOrNull
import android.os.SystemClock

/**
 * 把 IME 接到 HID keyboard / SPP text。
 *
 * 設計改成靠自訂 InputConnection 直接收 IME 的 commit / compose / delete 動作，
 * 不再用 EditText + TextWatcher diff 文字差異去倒推使用者意圖。
 */
@SuppressLint("SetTextI18n")
class TextInputBridge(
    private val activity: AppCompatActivity,
    private val binding: ActivityMainBinding,
    private val hidKeyboard: HidKeyboardSender,
    // Opaque equality key includes the binding, HID epoch and ready SPP generation.
    private val captureTextOwner: () -> Any? = { null },
) {
    private val inputSessions = InputSessionGate()
    private val pendingPointerCommands = java.util.concurrent.atomic.AtomicInteger()
    private val activeTextDeadlines = mutableMapOf<Any, Long>()
    @Volatile
    private var warningBannerVisible = false
    init {
        hidKeyboard.setInputAdmission(
            capture = inputSessions::captureNavigationPermit,
            onTimeout = {
                val session = inputSessions.capture()
                val fail: () -> Unit = { failSession(session) }
                fail
            },
            minQueueWaitMs = ::currentMinQueueWaitMs,
        )
    }

    private fun currentMinQueueWaitMs(): Long {
        val now = SystemClock.uptimeMillis()
        return synchronized(activeTextDeadlines) {
            activeTextDeadlines.entries.removeAll { it.value <= now }
            activeTextDeadlines.values.maxOrNull()?.minus(now)?.coerceAtLeast(0L) ?: 0L
        }
    }
    // IME callbacks and context resets run on main. Only this context's text is cancelled;
    // physical key/gesture jobs keep their own process lifetime and guarded release.
    private fun newInputScope() = CoroutineScope(
        HidScope.scope.coroutineContext + SupervisorJob(HidScope.scope.coroutineContext[Job])
    )
    private var inputScope = newInputScope()

    private fun invalidateInputContext() {
        inputSessions.invalidate()
        synchronized(activeTextDeadlines) { activeTextDeadlines.clear() }
        inputScope.cancel()
        inputScope = newInputScope()
        binding.hiddenInput.discardInputConnection()
    }

    private fun trace(event: String) {
        if (BuildConfig.DEBUG) {
            ImeDebugRecorder.log("bridge $event")
        }
    }

    private fun resetLocalEditorOnUi(invalidateGate: Boolean, restartInputMethod: Boolean) {
        if (invalidateGate) inputSessions.invalidate()
        inputScope.cancel()
        inputScope = newInputScope()
        binding.hiddenInput.discardInputConnection()
        if (restartInputMethod && binding.hiddenInput.hasFocus()) {
            val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.restartInput(binding.hiddenInput)
        }
    }

    private fun showWarningBanner(messageResId: Int, showContinue: Boolean) {
        showWarningBanner(activity.getString(messageResId), showContinue)
    }

    private fun showWarningBanner(message: CharSequence, showContinue: Boolean) {
        binding.textWarningMessage.text = message
        binding.btnWarningContinue.visibility = if (showContinue) View.VISIBLE else View.GONE
        binding.warningBanner.visibility = View.VISIBLE
        warningBannerVisible = true
    }

    private fun hideWarningBannerOnUi() {
        warningBannerVisible = false
        binding.warningBanner.visibility = View.GONE
    }

    private fun hideWarningBanner(sessionId: Long? = null) {
        if (!warningBannerVisible) return
        if (sessionId != null && !inputSessions.canDeliver(sessionId)) return
        activity.runOnUiThread {
            if (!activity.isFinishing && !activity.isDestroyed &&
                (sessionId == null || inputSessions.canDeliver(sessionId))) {
                hideWarningBannerOnUi()
            }
        }
    }

    private fun rejectSessionBeforeInjection(sessionId: Long) {
        val resetGeneration = inputSessions.resetIfCurrent(sessionId) ?: return
        activity.runOnUiThread {
            if (inputSessions.isCurrent(resetGeneration) &&
                !activity.isFinishing && !activity.isDestroyed) {
                // Keep the soft keyboard open so the user can move back to a standard window
                // and type immediately without repeatedly reopening the keyboard.
                resetLocalEditorOnUi(invalidateGate = false, restartInputMethod = true)
                showWarningBanner(R.string.warning_text_blocked_pre_injection, showContinue = false)
            }
        }
    }

    private fun rejectUnsupportedEncoding(sessionId: Long, modeName: String) {
        val resetGeneration = inputSessions.resetIfCurrent(sessionId) ?: return
        activity.runOnUiThread {
            if (inputSessions.isCurrent(resetGeneration) &&
                !activity.isFinishing && !activity.isDestroyed) {
                resetLocalEditorOnUi(invalidateGate = false, restartInputMethod = true)
                showWarningBanner(
                    activity.getString(R.string.warning_text_unsupported_encoding, modeName),
                    showContinue = false,
                )
            }
        }
    }

    private fun failSession(sessionId: Long) {
        val failedGeneration = inputSessions.fail(sessionId) ?: return
        activity.runOnUiThread {
            if (inputSessions.isAwaitingReopen(failedGeneration) &&
                !activity.isFinishing && !activity.isDestroyed) {
                resetLocalEditorOnUi(invalidateGate = false, restartInputMethod = true)
                showWarningBanner(R.string.toast_text_delivery_failed, showContinue = true)
            }
        }
    }

    private fun createSink(): BTyPortInputConnection.Sink {
        // Ordinary IME restart shares this generation. Failed delivery closes it, and
        // reopening the keyboard creates a new generation with a fresh local buffer.
        val sessionId = inputSessions.capture()
        fun dispatcher(accepted: HidKeyboardSender.CapturedInput): TextInputDispatcher {
            return TextInputDispatcher(
                useSpp = accepted.mode == InputMode.SPP,
                sendSpp = accepted::sendSpp,
                sendHid = accepted::sendHid,
                tapHid = accepted::tapHid,
                sendSppEditKey = if (accepted.hasSppEditKey) accepted::sendEditKey else null,
                canEncodeHid = accepted::canEncodeHid,
            )
        }

        fun failSession() {
            failSession(sessionId)
        }
        fun enqueue(kind: String, modeName: String = "", command: suspend () -> SppDeliveryResult): Job? {
            if (!inputSessions.isCurrent(sessionId)) return null
            trace("enqueue $kind session=$sessionId")
            return hidKeyboard.launchInput(ownerScope = inputScope, onRejected = ::failSession) {
                HidScope.KeyboardMutex.withLock {
                    if (!inputSessions.canDeliver(sessionId)) return@withLock
                    hidKeyboard.ensureInputCurrent()
                    val result = command()
                    trace("delivery $kind session=$sessionId result=$result")
                    when (result) {
                        SppDeliveryResult.DELIVERED -> hideWarningBanner(sessionId)
                        SppDeliveryResult.REJECTED_BEFORE_INJECTION -> rejectSessionBeforeInjection(sessionId)
                        SppDeliveryResult.UNSUPPORTED_ENCODING -> rejectUnsupportedEncoding(sessionId, modeName)
                        SppDeliveryResult.FAILED -> failSession()
                    }
                }
            }
        }
        var pendingText: Pair<PendingTextBatch, Job>? = null
        return object : BTyPortInputConnection.Sink {
            override fun sendText(text: String) {
                // 共用 process scope 與 Mutex 保持輸入順序；reset 時舊連線的工作失效，
                // 不會在切換主機後繼續送出排隊的文字、Enter 或退格。
                if (!inputSessions.isCurrent(sessionId)) return
                val accepted = hidKeyboard.captureInput()
                val modeName = accepted.mode.shortName
                val owner = if (accepted.mode == InputMode.SPP) captureTextOwner() else null
                val textBytes = text.toByteArray(Charsets.UTF_8).size
                val canBatch = owner != null && !text.contains('\n') &&
                    textBytes <= PendingTextBatch.MAX_BYTES
                val previous = pendingText
                if (canBatch && previous != null && hidKeyboard.appendIfInputTail(previous.second) {
                        previous.first.append(checkNotNull(owner), text)
                    }) {
                    trace("batchAppend session=$sessionId text=${ImeDebugRecorder.quote(text)}")
                    return
                }
                pendingText = null
                val dispatch = dispatcher(accepted)
                if (!canBatch) {
                    val deadlineToken = Any()
                    val deadlineAtMs = if (accepted.mode == InputMode.SPP && textBytes > PendingTextBatch.MAX_BYTES) {
                        SystemClock.uptimeMillis() + SppTextDeadlines.stagedMs(textBytes)
                    } else 0L
                    if (deadlineAtMs > 0L) {
                        synchronized(activeTextDeadlines) { activeTextDeadlines[deadlineToken] = deadlineAtMs }
                    }
                    val job = enqueue("text=${ImeDebugRecorder.quote(text)}", modeName) {
                        try {
                            dispatch.sendText(text)
                        } finally {
                            if (deadlineAtMs > 0L) {
                                synchronized(activeTextDeadlines) { activeTextDeadlines.remove(deadlineToken) }
                            }
                        }
                    }
                    if (deadlineAtMs > 0L) {
                        if (job == null) {
                            synchronized(activeTextDeadlines) { activeTextDeadlines.remove(deadlineToken) }
                        } else {
                            job.invokeOnCompletion {
                                synchronized(activeTextDeadlines) { activeTextDeadlines.remove(deadlineToken) }
                            }
                        }
                    }
                    return
                }
                val batch = PendingTextBatch(checkNotNull(owner), text, SystemClock.uptimeMillis())
                val job = enqueue("text=${ImeDebugRecorder.quote(text)}", modeName) {
                    val (content, remainingMs) = batch.take(SystemClock.uptimeMillis())
                    trace("batchTake session=$sessionId content=${ImeDebugRecorder.quote(content)}")
                    if (remainingMs == 0L || captureTextOwner() != owner) SppDeliveryResult.FAILED
                    else withTimeoutOrNull(remainingMs) { dispatch.sendText(content) } ?: SppDeliveryResult.FAILED
                }
                if (job != null) pendingText = batch to job
            }

            override fun sendBackspaces(count: Int) {
                if (count <= 0) return
                pendingText = null
                val dispatcher = dispatcher(hidKeyboard.captureInput())
                enqueue("backspaces count=$count") { dispatcher.sendBackspaces(count) }
            }

            override fun sendEnter() {
                pendingText = null
                val dispatcher = dispatcher(hidKeyboard.captureInput())
                enqueue("enter") { dispatcher.sendEnter() }
            }
        }
    }

    fun install() {
        ImeDebugRecorder.init(activity)
        binding.hiddenInput.setSinkFactory(::createSink)
        binding.btnKeyboardToggle.setOnClickListener { showKeyboard() }
        binding.btnKeyboardToggle.contentDescription = activity.getString(R.string.keyboard_toggle_help)
        binding.btnWarningContinue.setOnClickListener {
            hideWarningBannerOnUi()
            showKeyboard()
        }
        binding.btnWarningDismiss.setOnClickListener {
            hideWarningBannerOnUi()
            if (inputSessions.isAwaitingReopen()) {
                Toast.makeText(activity, R.string.toast_reopen_keyboard_to_resume, Toast.LENGTH_LONG).show()
            }
        }
        binding.btnKeyboardToggle.setOnLongClickListener {
            resetInputContext()
            showKeyboard()
            Toast.makeText(activity, R.string.toast_input_history_reset, Toast.LENGTH_LONG).show()
            true
        }
    }

    fun showKeyboard() {
        // A user reopen can overtake the failure toast posted from the input dispatcher.
        // Advance the generation now so that stale UI callback cannot dismiss it again.
        if (activity.hasWindowFocus() && !activity.isFinishing && !activity.isDestroyed) {
            inputSessions.reopen()
            hideWarningBannerOnUi()
        }
        binding.hiddenInput.removeCallbacks(showKeyboardRunnable)
        binding.hiddenInput.postDelayed(showKeyboardRunnable, KEYBOARD_SHOW_DELAY_MS)
    }

    /** Drop IME history after an action that may have moved the PC caret or changed its field. */
    fun resetInputContext() {
        trace("resetInputContext")
        val reset = Runnable {
            invalidateInputContext()
            if (!binding.hiddenInput.hasFocus()) return@Runnable
            val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.restartInput(binding.hiddenInput)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) reset.run()
        else binding.hiddenInput.post(reset)
    }

    /** Keyboard navigation already shares the HID FIFO; preserve its accepted predecessors. */
    fun prepareOrderedNavigation() {
        trace("prepareOrderedNavigation")
        check(Looper.myLooper() == Looper.getMainLooper())
        inputSessions.advanceForNavigation()
        binding.hiddenInput.discardInputConnection()
        if (binding.hiddenInput.hasFocus()) {
            val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.restartInput(binding.hiddenInput)
        }
    }

    fun orderPointer(captured: io.github.daoheyan.btyport.hid.MouseSink): io.github.daoheyan.btyport.hid.MouseSink {
        val accepted = inputSessions.captureNavigationPermit()
        return OrderedMouseSink(
            delegate = captured,
            onNavigation = ::prepareOrderedNavigation,
            enqueue = { release, onRejected, command ->
                pendingPointerCommands.incrementAndGet()
                val job = hidKeyboard.launchInput(
                    release = release,
                    onRejected = onRejected,
                    queueWaitMs = if (release) null else HidKeyboardSender.NAVIGATION_QUEUE_WAIT_MS,
                ) { command() }
                job.invokeOnCompletion { pendingPointerCommands.decrementAndGet() }
            },
            hasPendingNavigation = { pendingPointerCommands.get() > 0 },
            isAccepted = accepted,
        )
    }

    /**
     * 浮動視窗／分割畫面切到別的 App 時，Activity 可能仍維持 RESUMED；若輸入 anchor
     * 保留焦點，系統在使用者點回本 App 時會自動把 IME 一起恢復。失去 top-resumed
     * 狀態時結束本次輸入 session，之後只有鍵盤按鈕（或剛連線的明確流程）會再次開啟。
     */
    fun dismissKeyboard() {
        invalidateInputContext()
        binding.hiddenInput.removeCallbacks(showKeyboardRunnable)
        val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(binding.hiddenInput.windowToken, 0)
        binding.hiddenInput.clearFocus()
    }

    fun dispose() {
        inputSessions.invalidate()
        synchronized(activeTextDeadlines) { activeTextDeadlines.clear() }
        inputScope.cancel()
        binding.hiddenInput.removeCallbacks(showKeyboardRunnable)
        binding.hiddenInput.discardInputConnection()
    }

    private val showKeyboardRunnable = Runnable {
        // 連線 callback 可能晚於視窗失焦；不要在背景或未取得視窗焦點時彈出鍵盤。
        if (!activity.hasWindowFocus() || activity.isFinishing || activity.isDestroyed) {
            return@Runnable
        }
        if (binding.hiddenInput.requestFocus()) {
            inputSessions.reopen()
            hideWarningBannerOnUi()
            val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.restartInput(binding.hiddenInput)
            imm.showSoftInput(binding.hiddenInput, 0)
        }
    }

    private companion object {
        const val KEYBOARD_SHOW_DELAY_MS = 200L
    }
}
