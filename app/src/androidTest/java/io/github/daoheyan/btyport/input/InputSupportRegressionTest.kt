package io.github.daoheyan.btyport.input

import android.view.View
import android.view.MotionEvent
import android.view.KeyEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.daoheyan.btyport.hid.*
import io.github.daoheyan.btyport.keys.KeyButtonBinder
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(AndroidJUnit4::class)
class InputSupportRegressionTest {
    @Test fun discardedViewConnectionCannotDeliverLateRawKeys() {
        main {
            val output = StringBuilder()
            val view = BTyPortInputView(instrumentation.targetContext)
            view.setSinkFactory {
                object : BTyPortInputConnection.Sink {
                    override fun sendText(text: String) { output.append(text) }
                    override fun sendBackspaces(count: Int) { repeat(count) { output.deleteCharAt(output.lastIndex) } }
                    override fun sendEnter() { output.append('\n') }
                }
            }
            view.onCreateInputConnection(android.view.inputmethod.EditorInfo())!!.commitText("abc", 1)
            view.discardInputConnection()
            view.onKeyDown(KeyEvent.KEYCODE_DEL, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
            assertEquals("abc", output.toString())
            view.onCreateInputConnection(android.view.inputmethod.EditorInfo())!!.commitText("x", 1)
            assertEquals("abcx", output.toString())
        }
    }
    @Test fun rejectedReplacementPreservesPendingComposition() {
        val e=Editor(View(instrumentation.targetContext))
        e.connection.setComposingText("中文",1)
        assertFalse(e.connection.replaceText(0,2,"\uD83D",1,null))
        val snapshot=e.connection.takeSnapshot()
        assertEquals(0,snapshot.compositionStart)
        assertEquals(2,snapshot.compositionEnd)
        e.connection.finishComposingText()
        assertEquals("中文",e.output.toString())
    }
    @Test fun rawBackspaceUsesTheCursorInsideComposition() {
        val e=Editor(View(instrumentation.targetContext))
        e.connection.setComposingText("abc",1)
        e.connection.setSelection(1,1)
        e.connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN,KeyEvent.KEYCODE_DEL))
        assertEquals("bc",e.output.toString())
        assertEquals("",e.connection.getTextBeforeCursor(10,0).toString())
        assertEquals("bc",e.connection.getTextAfterCursor(10,0).toString())
    }
    @Test fun rawComposingBackspaceKeepsCursorAfterHistoryTrim() {
        val e=Editor(View(instrumentation.targetContext))
        val prefix="h".repeat(300)
        e.connection.commitText(prefix,1)
        e.connection.setComposingText("abc".repeat(134),1)
        e.connection.setSelection(1,1)
        e.connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN,KeyEvent.KEYCODE_DEL))
        assertEquals(prefix+"bc"+"abc".repeat(133),e.output.toString())
        assertEquals("",e.connection.getTextBeforeCursor(1000,0).toString())
        assertEquals("bc"+"abc".repeat(133),e.connection.getTextAfterCursor(1000,0).toString())
    }
    @Test fun snapshotIncludesTheCurrentCompositionAndSelection() {
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 33)
        val e=Editor(View(instrumentation.targetContext))
        e.connection.commitText("prefix ",1)
        e.connection.setComposingText("中文",1)
        val snapshot=e.connection.takeSnapshot()
        assertEquals("prefix 中文",snapshot.surroundingText.text.toString())
        assertEquals(7,snapshot.compositionStart)
        assertEquals(9,snapshot.compositionEnd)
        assertEquals(9,snapshot.selectionStart)
    }
    @Test fun consumerReleaseKeepsTheDownRouteAfterModeChange()=runBlocking {
        val scope=CoroutineScope(SupervisorJob()); val destination=Destination()
        val keyboard=HidKeyboardSender(scope,destination,{InputMode.BIG5},{false})
        val consumer=HidConsumerSender(scope,destination)
        var ptp=false
        lateinit var view:View
        try {
            main {
                view=View(instrumentation.targetContext)
                KeyButtonBinder.bindRemoteKey(view,4,0,0xe9,keyboard,consumer,{ptp})
                touch(view,MotionEvent.ACTION_DOWN)
            }
            drain(scope); destination.reports.clear(); ptp=true
            main {touch(view,MotionEvent.ACTION_UP)}
            drain(scope)
            assertTrue(destination.reports.isNotEmpty())
            assertTrue(destination.reports.all {it.second.size==2 && it.second.all {b->b==0.toByte()}})
        } finally {scope.cancel()}
    }
    @Test fun invalidUtf16AndSplitSelectionLeaveBothEditorsUntouched() {
        val e=Editor(View(instrumentation.targetContext))
        e.connection.commitText("a😀b",1)
        assertFalse(e.connection.setSelection(2,2))
        assertFalse(e.connection.commitText("\uD83D",1))
        assertEquals("a😀b",e.output.toString())
        assertEquals("a😀b",e.connection.getTextBeforeCursor(10,0).toString())
    }
    @Test fun composingCursorAndDeletionAfterCursorPreserveSuffix() {
        val e=Editor(View(instrumentation.targetContext))
        e.connection.commitText("abcd",1)
        e.connection.setSelection(1,3)
        e.connection.setComposingText("XY",0)
        assertEquals("a",e.connection.getTextBeforeCursor(10,0).toString())
        assertEquals("aXYd",e.output.toString())
        e.connection.finishComposingText()
        e.connection.deleteSurroundingTextInCodePoints(0,1)
        assertEquals("aYd",e.output.toString())
    }
    @Test fun middleReplacementPreservesSuffixAndSubsequentCursorInsertion() {
        val e=Editor(View(instrumentation.targetContext))
        e.connection.commitText("abcd",1)
        e.connection.replaceText(1,3,"X",0,null)
        assertEquals("aXd",e.output.toString())
        assertEquals("a",e.connection.getTextBeforeCursor(10,0).toString())
        e.connection.commitText("Y",1)
        assertEquals("aYXd",e.output.toString())
    }
    @Test fun codePointDeletionAndSurroundingQueryUseTheSameEditor() {
        val e=Editor(View(instrumentation.targetContext))
        e.connection.commitText("a😀b",1)
        val surrounding=e.connection.getSurroundingText(10,0,0)!!
        assertEquals("a😀b",surrounding.text.toString())
        assertEquals(4,surrounding.selectionStart)
        e.connection.deleteSurroundingTextInCodePoints(2,0)
        assertEquals("a",e.output.toString())
        assertEquals("a",e.connection.getTextBeforeCursor(10,0).toString())
    }
    @Test fun middleUnicodeCompositionKeepsCommittedSuffix() {
        val e=Editor(View(instrumentation.targetContext))
        e.connection.commitText("abcd",1)
        e.connection.setSelection(1,3)
        e.connection.setComposingText("中文",1)
        assertEquals("ad",e.output.toString())
        e.connection.finishComposingText()
        assertEquals("a中文d",e.output.toString())
    }
    private val instrumentation=InstrumentationRegistry.getInstrumentation()
    private fun main(action:()->Unit)=instrumentation.runOnMainSync(action)
    private class Destination: HidReportSink {
        @Volatile var epoch=1
        val reports=CopyOnWriteArrayList<Pair<Int,ByteArray>>()
        override fun send(reportId:Int,data:ByteArray):Boolean { reports+=epoch to data.copyOf(); return true }
        override fun captureSession():HidReportSink {
            val accepted=epoch
            return object:HidReportSink {
                override fun isCurrent()=accepted==epoch
                override fun send(reportId:Int,data:ByteArray):Boolean {
                    reports+=accepted to data.copyOf(); return true
                }
            }
        }
    }
    private inner class ScheduledView:View(instrumentation.targetContext) {
        val tasks=mutableListOf<Runnable>()
        override fun postDelayed(action:Runnable,delayMillis:Long):Boolean { tasks+=action; return true }
        override fun removeCallbacks(action:Runnable):Boolean { tasks.remove(action); return true }
        fun fire() { val pending=tasks.toList(); tasks.clear(); pending.forEach {it.run()} }
    }
    private fun touch(view:View,action:Int) {
        val e=MotionEvent.obtain(0,0,action,10f,10f,0)
        try { assertTrue(view.dispatchTouchEvent(e)) } finally {e.recycle()}
    }
    private suspend fun drain(scope:CoroutineScope) {
        withTimeout(3000) {scope.coroutineContext[Job]!!.children.toList().joinAll()}
    }
    @Test fun delayedButtonMustNotPressReplacementAfterReset()=runBlocking {
        val scope=CoroutineScope(SupervisorJob()); val destination=Destination()
        val keyboard=HidKeyboardSender(scope,destination,{InputMode.BIG5},{false})
        lateinit var view:ScheduledView
        try {
            main {
                view=ScheduledView()
                KeyButtonBinder.bindHoldWithDelay(view,0x3A,keyboard)
                touch(view,MotionEvent.ACTION_DOWN)
                keyboard.resetImmediately(); destination.epoch++
                view.fire()
            }
            drain(scope)
            assertTrue("Old delayed DOWN reached replacement",destination.reports.none {it.first==2 && it.second[2]!=0.toByte()})
        } finally {scope.cancel()}
    }
    @Test fun oldButtonUpMustNotReleaseReplacementKey()=runBlocking {
        val scope=CoroutineScope(SupervisorJob()); val destination=Destination()
        val keyboard=HidKeyboardSender(scope,destination,{InputMode.BIG5},{false})
        lateinit var view:View
        try {
            main {
                view=View(instrumentation.targetContext)
                KeyButtonBinder.bindHold(view,4,keyboard)
                touch(view,MotionEvent.ACTION_DOWN)
            }
            drain(scope); destination.epoch++
            keyboard.pressKey(5); drain(scope)
            main {touch(view,MotionEvent.ACTION_UP)}
            drain(scope)
            assertTrue("Old UP cleared the replacement key",destination.reports.none {it.first==2 && it.second.all {b->b==0.toByte()}})
        } finally {scope.cancel()}
    }
    private class Editor(view:View) {
        val output=StringBuilder()
        val connection=BTyPortInputConnection(view,object:BTyPortInputConnection.Sink {
            override fun sendText(text:String) {output.append(text)}
            override fun sendBackspaces(count:Int) {output.delete(output.offsetByCodePoints(output.length, -count),output.length)}
            override fun sendEnter()=Unit
        })
    }
    @Test fun rawBackspaceMustNotLeaveHalfASurrogate() {
        val e=Editor(View(instrumentation.targetContext))
        e.connection.commitText("A😀",1)
        e.connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN,KeyEvent.KEYCODE_DEL))
        assertEquals("A",e.connection.getTextBeforeCursor(10,0).toString())
    }
    @Test fun cursorPositionRequestMustNotBeSilentlyIgnored() {
        val e=Editor(View(instrumentation.targetContext))
        e.connection.commitText("ab",0)
        assertEquals("",e.connection.getTextBeforeCursor(10,0).toString())
    }
}
