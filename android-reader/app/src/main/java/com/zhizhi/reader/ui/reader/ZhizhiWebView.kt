package com.zhizhi.reader.ui.reader

import android.content.Context
import android.graphics.Rect
import android.util.AttributeSet
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.webkit.WebView

/**
 * Custom WebView providing:
 * 1. Strict stream-owned native Android MotionEvent TOOL_TYPE_STYLUS vs TOOL_TYPE_FINGER separation
 *    BEFORE Chromium's scroll recognizer sees stylus events—eliminating MIUI 13 WebView pointercancel
 *    bugs while preserving 120Hz native finger scrolling and clean multi-pointer handoff.
 * 2. Native text-selection ActionMode takeover with deferred mode.finish().
 */
class ZhizhiWebView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = android.R.attr.webViewStyle
) : WebView(context, attrs, defStyleAttr) {

    interface SelectionActionListener {
        fun onHighlightSelection(style: String, color: String, finishMode: () -> Unit)
        fun onAnnotateSelection(finishMode: () -> Unit)
        fun onCopySelection(finishMode: () -> Unit)
    }

    interface NativeStylusListener {
        fun onStylusDown(nx: Float, ny: Float, eventTimeMs: Long, eraserOverride: Boolean)
        fun onStylusMoveBatch(points: FloatArray, timesMs: LongArray)
        fun onStylusUp(nx: Float, ny: Float, eventTimeMs: Long)
        fun onStylusCancel()
    }

    private enum class StreamOwner { NONE, NATIVE_STYLUS, WEBVIEW }

    var selectionActionListener: SelectionActionListener? = null
    var nativeStylusListener: NativeStylusListener? = null

    /** True in highlight / draw / eraser modes; false in browse mode. */
    @Volatile
    var markupActive: Boolean = false

    /** False (default) = pen-only markup + native finger scrolling; True = finger also marks up. */
    @Volatile
    var touchMarkupEnabled: Boolean = false

    /** Measured height (in px) of the page's own sticky header bar (0 on generic HTML without header.top). */
    @Volatile
    var topPassthroughGuardPx: Float = 0f

    /** True while an in-page overlay (floating TOC drawer or progress popover) is open so stylus interacts with it cleanly. */
    @Volatile
    var passthroughOverlayActive: Boolean = false

    @Volatile
    var isEditableInputFocused: Boolean = false

    private var activeActionMode: ActionMode? = null
    private var streamOwner: StreamOwner = StreamOwner.NONE
    private var capturedPointerId: Int = MotionEvent.INVALID_POINTER_ID

    fun finishActiveActionMode() {
        activeActionMode?.finish()
        activeActionMode = null
    }

    fun cancelNativeStylusSession() {
        if (capturedPointerId != MotionEvent.INVALID_POINTER_ID) {
            capturedPointerId = MotionEvent.INVALID_POINTER_ID
            nativeStylusListener?.onStylusCancel()
        }
        // Note: if a stream is currently in progress under NATIVE_STYLUS, keep streamOwner
        // until final UP/CANCEL so remaining contacts never leak orphan events into Chromium.
    }

    private fun normX(rawX: Float): Float {
        val cw = (width - paddingLeft - paddingRight).coerceAtLeast(1).toFloat()
        return ((rawX - paddingLeft) / cw).coerceIn(0f, 1f)
    }

    private fun normY(rawY: Float): Float {
        val ch = (height - paddingTop - paddingBottom).coerceAtLeast(1).toFloat()
        return ((rawY - paddingTop) / ch).coerceIn(0f, 1f)
    }

    private fun isStylusTool(toolType: Int): Boolean =
        toolType == MotionEvent.TOOL_TYPE_STYLUS || toolType == MotionEvent.TOOL_TYPE_ERASER

    private fun isEraserContact(ev: MotionEvent, pointerIndex: Int): Boolean =
        ev.getToolType(pointerIndex) == MotionEvent.TOOL_TYPE_ERASER ||
            (ev.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val action = ev.actionMasked
        val listener = nativeStylusListener

        if (action == MotionEvent.ACTION_DOWN) {
            // Reset any stale capture cleanly before starting a new stream
            if (capturedPointerId != MotionEvent.INVALID_POINTER_ID) {
                capturedPointerId = MotionEvent.INVALID_POINTER_ID
                listener?.onStylusCancel()
            }
            streamOwner = StreamOwner.NONE

            if (!markupActive || passthroughOverlayActive || listener == null) {
                streamOwner = StreamOwner.WEBVIEW
                return super.dispatchTouchEvent(ev)
            }

            val toolType = ev.getToolType(0)
            val isStylus = isStylusTool(toolType)
            val isFinger = toolType == MotionEvent.TOOL_TYPE_FINGER
            val inTopGuard = topPassthroughGuardPx > 0f && ev.y < topPassthroughGuardPx

            // Finger in pen-only mode OR touch inside measured HTML sticky header: pass 100% to WebView
            if ((isFinger && !touchMarkupEnabled) || inTopGuard) {
                streamOwner = StreamOwner.WEBVIEW
                return super.dispatchTouchEvent(ev)
            }

            if (isStylus || (isFinger && touchMarkupEnabled)) {
                streamOwner = StreamOwner.NATIVE_STYLUS
                capturedPointerId = ev.getPointerId(0)
                listener.onStylusDown(normX(ev.x), normY(ev.y), ev.eventTime, isEraserContact(ev, 0))
                return true
            }

            streamOwner = StreamOwner.WEBVIEW
            return super.dispatchTouchEvent(ev)
        }

        when (streamOwner) {
            StreamOwner.NATIVE_STYLUS -> {
                if (!markupActive || listener == null) {
                    if (capturedPointerId != MotionEvent.INVALID_POINTER_ID) {
                        capturedPointerId = MotionEvent.INVALID_POINTER_ID
                        nativeStylusListener?.onStylusCancel()
                    }
                    if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                        streamOwner = StreamOwner.NONE
                    }
                    return true
                }

                val idx = if (capturedPointerId != MotionEvent.INVALID_POINTER_ID) {
                    ev.findPointerIndex(capturedPointerId)
                } else {
                    -1
                }

                when (action) {
                    MotionEvent.ACTION_MOVE -> {
                        if (idx >= 0) {
                            val hist = ev.historySize
                            val coords = FloatArray((hist + 1) * 2)
                            val times = LongArray(hist + 1)
                            var out = 0
                            for (i in 0 until hist) {
                                coords[out++] = normX(ev.getHistoricalX(idx, i))
                                coords[out++] = normY(ev.getHistoricalY(idx, i))
                                times[i] = ev.getHistoricalEventTime(i)
                            }
                            coords[out++] = normX(ev.getX(idx))
                            coords[out] = normY(ev.getY(idx))
                            times[hist] = ev.eventTime
                            listener.onStylusMoveBatch(coords, times)
                        }
                    }

                    MotionEvent.ACTION_POINTER_DOWN -> {
                        // Swallow secondary palm/finger contacts while native stylus stream owns the gesture
                    }

                    MotionEvent.ACTION_POINTER_UP -> {
                        val pIdx = ev.actionIndex
                        if (capturedPointerId != MotionEvent.INVALID_POINTER_ID &&
                            ev.getPointerId(pIdx) == capturedPointerId
                        ) {
                            capturedPointerId = MotionEvent.INVALID_POINTER_ID
                            val isFlagCanceled = (ev.flags and MotionEvent.FLAG_CANCELED) != 0
                            if (isFlagCanceled) {
                                listener.onStylusCancel()
                            } else {
                                listener.onStylusUp(normX(ev.getX(pIdx)), normY(ev.getY(pIdx)), ev.eventTime)
                            }
                        }
                        // Keep streamOwner = NATIVE_STYLUS so remaining resting fingers never leak orphan events
                    }

                    MotionEvent.ACTION_UP -> {
                        if (capturedPointerId != MotionEvent.INVALID_POINTER_ID) {
                            val isFlagCanceled = (ev.flags and MotionEvent.FLAG_CANCELED) != 0
                            val nx = if (idx >= 0) normX(ev.getX(idx)) else normX(ev.x)
                            val ny = if (idx >= 0) normY(ev.getY(idx)) else normY(ev.y)
                            capturedPointerId = MotionEvent.INVALID_POINTER_ID
                            if (isFlagCanceled) {
                                listener.onStylusCancel()
                            } else {
                                listener.onStylusUp(nx, ny, ev.eventTime)
                            }
                        }
                        streamOwner = StreamOwner.NONE
                    }

                    MotionEvent.ACTION_CANCEL -> {
                        if (capturedPointerId != MotionEvent.INVALID_POINTER_ID) {
                            capturedPointerId = MotionEvent.INVALID_POINTER_ID
                            listener.onStylusCancel()
                        }
                        streamOwner = StreamOwner.NONE
                    }
                }
                return true
            }

            StreamOwner.WEBVIEW -> {
                // If user's palm touched first and stylus tip joins mid-stream while markup is active,
                // cleanly cancel Chromium's stream before transferring ownership to native stylus capture.
                if (action == MotionEvent.ACTION_POINTER_DOWN && markupActive && !passthroughOverlayActive && listener != null) {
                    val pIdx = ev.actionIndex
                    val pt = ev.getToolType(pIdx)
                    val inTopGuard = topPassthroughGuardPx > 0f && ev.getY(pIdx) < topPassthroughGuardPx
                    if (isStylusTool(pt) && !inTopGuard) {
                        val cancelEv = MotionEvent.obtain(ev)
                        try {
                            cancelEv.action = MotionEvent.ACTION_CANCEL
                            super.dispatchTouchEvent(cancelEv)
                        } finally {
                            cancelEv.recycle()
                        }
                        streamOwner = StreamOwner.NATIVE_STYLUS
                        capturedPointerId = ev.getPointerId(pIdx)
                        listener.onStylusDown(normX(ev.getX(pIdx)), normY(ev.getY(pIdx)), ev.eventTime, isEraserContact(ev, pIdx))
                        return true
                    }
                }

                val handled = super.dispatchTouchEvent(ev)
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    streamOwner = StreamOwner.NONE
                }
                return handled
            }

            StreamOwner.NONE -> {
                return super.dispatchTouchEvent(ev)
            }
        }
    }

    override fun startActionMode(callback: ActionMode.Callback?): ActionMode? {
        if (callback == null || isEditableInputFocused || selectionActionListener == null) {
            return super.startActionMode(callback)
        }
        return super.startActionMode(wrapCallback(callback))
    }

    override fun startActionMode(callback: ActionMode.Callback?, type: Int): ActionMode? {
        if (callback == null || isEditableInputFocused || selectionActionListener == null) {
            return super.startActionMode(callback, type)
        }
        return super.startActionMode(wrapCallback(callback), type)
    }

    private fun wrapCallback(delegate: ActionMode.Callback): ActionMode.Callback {
        return object : ActionMode.Callback2() {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                val created = delegate.onCreateActionMode(mode, menu)
                if (!created) return false
                activeActionMode = mode
                populateZhizhiMenu(menu)
                return true
            }

            override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
                delegate.onPrepareActionMode(mode, menu)
                populateZhizhiMenu(menu)
                return true
            }

            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                val listener = selectionActionListener
                val finishThisMode: () -> Unit = {
                    if (activeActionMode === mode) {
                        mode.finish()
                        activeActionMode = null
                    }
                }
                return when (item.itemId) {
                    ID_HL_YELLOW -> {
                        listener?.onHighlightSelection("highlight", "yellow", finishThisMode)
                        true
                    }
                    ID_HL_GREEN -> {
                        listener?.onHighlightSelection("highlight", "green", finishThisMode)
                        true
                    }
                    ID_HL_BLUE -> {
                        listener?.onHighlightSelection("highlight", "blue", finishThisMode)
                        true
                    }
                    ID_HL_PINK -> {
                        listener?.onHighlightSelection("highlight", "pink", finishThisMode)
                        true
                    }
                    ID_UNDERLINE -> {
                        listener?.onHighlightSelection("underline", "blue", finishThisMode)
                        true
                    }
                    ID_NOTE -> {
                        listener?.onAnnotateSelection(finishThisMode)
                        true
                    }
                    ID_COPY -> {
                        listener?.onCopySelection(finishThisMode)
                        true
                    }
                    else -> delegate.onActionItemClicked(mode, item)
                }
            }

            override fun onDestroyActionMode(mode: ActionMode) {
                if (activeActionMode === mode) activeActionMode = null
                delegate.onDestroyActionMode(mode)
            }

            override fun onGetContentRect(mode: ActionMode, view: View, outRect: Rect) {
                if (delegate is ActionMode.Callback2) {
                    delegate.onGetContentRect(mode, view, outRect)
                } else {
                    super.onGetContentRect(mode, view, outRect)
                }
            }
        }
    }

    private fun populateZhizhiMenu(menu: Menu) {
        menu.clear()
        addItem(menu, ID_HL_YELLOW, 0, "荧光黄")
        addItem(menu, ID_HL_GREEN, 1, "薄荷绿")
        addItem(menu, ID_HL_BLUE, 2, "晴空蓝")
        addItem(menu, ID_HL_PINK, 3, "重点红")
        addItem(menu, ID_UNDERLINE, 4, "下划线")
        addItem(menu, ID_NOTE, 5, "记批注")
        addItem(menu, ID_COPY, 6, "复制")
    }

    private fun addItem(menu: Menu, id: Int, order: Int, title: String) {
        menu.add(Menu.NONE, id, order, title)
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
    }

    companion object {
        private const val ID_HL_YELLOW = 0x7A01
        private const val ID_HL_GREEN = 0x7A02
        private const val ID_HL_BLUE = 0x7A03
        private const val ID_HL_PINK = 0x7A04
        private const val ID_UNDERLINE = 0x7A05
        private const val ID_NOTE = 0x7A06
        private const val ID_COPY = 0x7A07
    }
}
