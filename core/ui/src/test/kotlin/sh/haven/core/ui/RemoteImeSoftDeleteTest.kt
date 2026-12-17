package sh.haven.core.ui

import android.os.Looper
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.ComposeView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowInputMethodManager

/**
 * Verifies that soft-IME `KEYCODE_DEL` events route through `deleteSurroundingText(1, 0)`
 * so Compose `BasicTextField` does not call `InputMethodManager.restartInput()` mid-hold
 * and abort Gboard's Backspace auto-repeat.
 */
@RunWith(RobolectricTestRunner::class)
@Config(shadows = [RemoteImeSoftDeleteTest.TrackingInputMethodManagerShadow::class])
class RemoteImeSoftDeleteTest {

    @Implements(InputMethodManager::class)
    class TrackingInputMethodManagerShadow : ShadowInputMethodManager() {
        @Implementation
        public override fun restartInput(view: View) {
            restartCount++
        }

        companion object {
            var restartCount = 0
        }
    }

    @Before
    fun resetShadows() {
        TrackingInputMethodManagerShadow.restartCount = 0
    }

    private class FakeBackspaceTarget(
        private var text: String,
    ) : BaseInputConnection(View(Robolectric.buildActivity(ComponentActivity::class.java).get()), false) {
        val deletedInField = mutableListOf<Int>()
        val forwardedKeyEvents = mutableListOf<Pair<Int, Int>>()
        var batchEvents = mutableListOf<String>()

        override fun beginBatchEdit(): Boolean {
            batchEvents.add("begin")
            return true
        }

        override fun endBatchEdit(): Boolean {
            batchEvents.add("end")
            return true
        }

        override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence =
            if (n <= 0 || text.isEmpty()) "" else text.takeLast(n)

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            if (beforeLength > 0 && text.isNotEmpty()) {
                val dropped = beforeLength.coerceAtMost(text.length)
                text = text.dropLast(dropped)
                deletedInField.add(dropped)
            }
            return true
        }

        override fun sendKeyEvent(event: KeyEvent): Boolean {
            forwardedKeyEvents.add(event.action to event.keyCode)
            return true
        }
    }

    private fun softKeyEvent(
        action: Int,
        keyCode: Int = KeyEvent.KEYCODE_DEL,
        repeatCount: Int = 0,
        metaState: Int = 0,
    ): KeyEvent = KeyEvent(
        0L,
        0L,
        action,
        keyCode,
        repeatCount,
        metaState,
        KeyCharacterMap.VIRTUAL_KEYBOARD,
        0,
        KeyEvent.FLAG_SOFT_KEYBOARD or KeyEvent.FLAG_KEEP_TOUCH_MODE,
    )

    @Test
    fun `soft KEYCODE_DEL translates DOWN to deleteSurroundingText and consumes matching UP`() {
        val target = FakeBackspaceTarget("abc")
        val unbacked = mutableListOf<Int>()
        val wrapper = RemoteImeDeleteFallbackInputConnection(target) { unbacked += it }

        // Backed deletes drain "abc" through target.deleteSurroundingText inside a batch edit;
        // once empty, continued hold repeats emit via onUnbackedBackspace without forwarding DEL.
        repeat(5) { idx ->
            assertTrue(wrapper.sendKeyEvent(softKeyEvent(KeyEvent.ACTION_DOWN, repeatCount = idx)))
            assertTrue(wrapper.sendKeyEvent(softKeyEvent(KeyEvent.ACTION_UP)))
        }

        assertEquals(listOf(1, 1, 1), target.deletedInField)
        assertEquals(listOf(1, 1), unbacked)
        assertTrue(target.forwardedKeyEvents.isEmpty())
        assertEquals(List(5) { listOf("begin", "end") }.flatten(), target.batchEvents)
    }

    @Test
    fun `Ctrl+Backspace and hardware KEYCODE_DEL bypass soft-delete rewrite`() {
        val target = FakeBackspaceTarget("abc")
        val unbacked = mutableListOf<Int>()
        val wrapper = RemoteImeDeleteFallbackInputConnection(target) { unbacked += it }

        assertTrue(wrapper.sendKeyEvent(softKeyEvent(KeyEvent.ACTION_DOWN, metaState = KeyEvent.META_CTRL_ON)))
        assertTrue(wrapper.sendKeyEvent(softKeyEvent(KeyEvent.ACTION_UP, metaState = KeyEvent.META_CTRL_ON)))

        val hwDown = KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL, 0, 0, 7, 14, 0)
        val hwUp = KeyEvent(0L, 0L, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL, 0, 0, 7, 14, 0)
        assertTrue(wrapper.sendKeyEvent(hwDown))
        assertTrue(wrapper.sendKeyEvent(hwUp))

        assertTrue(target.deletedInField.isEmpty())
        assertTrue(unbacked.isEmpty())
        assertEquals(
            listOf(
                KeyEvent.ACTION_DOWN to KeyEvent.KEYCODE_DEL,
                KeyEvent.ACTION_UP to KeyEvent.KEYCODE_DEL,
                KeyEvent.ACTION_DOWN to KeyEvent.KEYCODE_DEL,
                KeyEvent.ACTION_UP to KeyEvent.KEYCODE_DEL,
            ),
            target.forwardedKeyEvents,
        )
    }

    @Test
    fun `ACTION_MULTIPLE soft KEYCODE_DEL emits multiple backspaces in one batch`() {
        val target = FakeBackspaceTarget("ab")
        val unbacked = mutableListOf<Int>()
        val wrapper = RemoteImeDeleteFallbackInputConnection(target) { unbacked += it }

        @Suppress("DEPRECATION")
        val multi = softKeyEvent(KeyEvent.ACTION_MULTIPLE, repeatCount = 4)
        assertTrue(wrapper.sendKeyEvent(multi))

        assertEquals(listOf(1, 1), target.deletedInField)
        assertEquals(listOf(1, 1), unbacked)
        assertEquals(listOf("begin", "end"), target.batchEvents)
    }

    @Test
    fun `onValueChanged releases active modifiers on pure delete`() {
        val controller = RemoteImeController()
        var released = 0
        controller.onValueChanged("ab", false, {}, {}, { }, {})
        controller.onValueChanged("a", true, {}, {}, {}, { released++ })
        assertEquals(1, released)
    }

    @Test
    fun `RemoteDesktopImeField processes repeated Gboard Backspace pairs past empty buffer without restarting IME`() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val focusRequester = FocusRequester()
        var typed = ""
        var backspaces = 0
        var released = 0

        val composeView = ComposeView(activity).apply {
            setContent {
                RemoteDesktopImeField(
                    focusRequester = focusRequester,
                    onFieldFocusChanged = {},
                    hasActiveModifier = false,
                    onBackspace = { backspaces++ },
                    onTypeChar = { typed += it },
                    onTypeText = { typed += it },
                    releaseActiveModifiers = { released++ },
                )
            }
        }
        activity.setContentView(composeView, ViewGroup.LayoutParams(200, 200))
        composeView.measure(
            View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.EXACTLY),
        )
        composeView.layout(0, 0, 200, 200)
        repeat(4) { shadowOf(Looper.getMainLooper()).idle() }

        assertTrue(composeView.requestFocus())
        focusRequester.requestFocus()
        repeat(4) { shadowOf(Looper.getMainLooper()).idle() }

        val icHost = findInputConnectionTarget(composeView)
        assertNotNull(icHost)
        val outAttrs = EditorInfo()
        val ic = icHost!!.onCreateInputConnection(outAttrs)
        assertNotNull(ic)
        assertTrue((outAttrs.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0)

        TrackingInputMethodManagerShadow.restartCount = 0

        ic!!.commitText("abc", 1)
        repeat(3) { shadowOf(Looper.getMainLooper()).idle() }
        assertEquals("abc", typed)
        assertEquals("abc", ic.getTextBeforeCursor(10, 0)?.toString())
        assertEquals(0, TrackingInputMethodManagerShadow.restartCount)

        repeat(5) {
            assertTrue(ic.sendKeyEvent(softKeyEvent(KeyEvent.ACTION_DOWN)))
            assertTrue(ic.sendKeyEvent(softKeyEvent(KeyEvent.ACTION_UP)))
            repeat(3) { shadowOf(Looper.getMainLooper()).idle() }
        }

        assertEquals(5, backspaces)
        assertEquals("", ic.getTextBeforeCursor(10, 0)?.toString())
        assertEquals(
            "Held soft Backspace must not trigger InputMethodManager.restartInput",
            0,
            TrackingInputMethodManagerShadow.restartCount,
        )
    }

    private fun findInputConnectionTarget(view: View): View? {
        if (view.onCheckIsTextEditor()) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findInputConnectionTarget(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }
}
