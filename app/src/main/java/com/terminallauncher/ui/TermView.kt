package com.terminallauncher.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.InputType
import android.util.TypedValue
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.Scroller
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TextStyle
import com.termux.terminal.WcWidth
import com.terminallauncher.TermSession
import com.terminallauncher.shell.Shell
import kotlin.math.abs
import kotlin.math.ceil

/** The size of one character of a terminal set in [typeface] at [sizePx]: how far it advances, and the height of a line. */
internal fun termCell(typeface: Typeface, sizePx: Float): Pair<Float, Int> {
    val paint = Paint().apply {
        this.typeface = typeface
        textSize = sizePx
    }
    return paint.measureText("X").coerceAtLeast(1f) to ceil(paint.fontSpacing).toInt().coerceAtLeast(1)
}

/**
 * A full terminal on screen: draws a [TermSession], and turns touches and keys into what the far
 * end is sent.
 *
 * - The keyboard types straight into it, one key at a time, with no suggestions or corrections.
 * - A drag scrolls back through what has scrolled off the top. In a program that fills the screen,
 *   such as `less` or `vim`, it sends that program the arrow keys or the mouse wheel instead.
 * - Holding a finger down starts a selection at the word under it and opens the menu. Dragging on
 *   stretches the selection, and so does a tap anywhere after that.
 * - A pinch changes the size of the text.
 *
 * The ground is not painted: whatever is behind the view shows through wherever the terminal has
 * its plain background.
 */
@SuppressLint("ViewConstructor")
internal class TermView(context: Context, private val mods: TermMods) : View(context), KeyTaker {
    var session: TermSession? = null
        set(value) {
            if (field === value) return
            field?.onChange = {}
            field = value
            topRow = 0
            selecting = false
            fitted = false
            value?.let {
                it.onChange = ::changed
                colour(it)
                it.emulator.clearScrollCounter()
            }
            fit()
            invalidate()
        }

    /** Any touch or key, for whoever keeps track of the user being there. */
    var onTouched: () -> Unit = {}

    /** The menu with copy and paste should show, or go away. */
    var onMenu: (Boolean) -> Unit = {}

    /** A pinch ended with the text at this size, in pixels. */
    var onZoomed: (Float) -> Unit = {}

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.MONOSPACE }
    private val fill = Paint()
    private var cellWidth = 1f
    private var lineSpacing = 1
    private var ascent = 0

    /** Every character of the typeface is as wide as the next, so a run of them can be drawn in one go. */
    private var mono = true

    private var ink = 0xFFD6D8D2.toInt()
    private var ground = 0xFF000000.toInt()
    private var cursorInk = 0xFFD6D8D2.toInt()
    private var selectInk = 0xFF7B8086.toInt()

    /** The row at the top of the view: 0 while it shows the live screen, negative when scrolled back. */
    private var topRow = 0
    private var scrollLeft = 0f
    private var fitted = false
    private var scaling = false

    /** A selection runs from the anchor to the head, both in the emulator's rows, where history is negative. */
    private var selecting = false
    private var anchorX = 0
    private var anchorY = 0
    private var headX = 0
    private var headY = 0

    /** The finger that started the selection is still down, and stretches it as it moves. */
    private var dragging = false

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        // Android greys a focused view over when a key was the last thing pressed. This one always has the focus.
        defaultFocusHighlightEnabled = false
        measure()
    }

    /* ---------------- how it looks ---------------- */

    /** The typeface, the size of the text in pixels, and the colors of the text, the ground, the cursor and a selection. */
    fun style(typeface: Typeface, sizePx: Float, ink: Int, ground: Int, cursor: Int, select: Int) {
        val colors = ink != this.ink || ground != this.ground || cursor != cursorInk || select != selectInk
        this.ink = ink
        this.ground = ground
        cursorInk = cursor
        selectInk = select
        if (colors) session?.let(::colour)
        // a pinch under way has the last word on the size
        val size = if (scaling) paint.textSize else sizePx
        if (typeface != paint.typeface || size != paint.textSize) {
            paint.typeface = typeface
            paint.textSize = size
            measure()
            fit()
        }
        if (colors) invalidate()
    }

    private fun measure() {
        cellWidth = paint.measureText("X").coerceAtLeast(1f)
        lineSpacing = ceil(paint.fontSpacing).toInt().coerceAtLeast(1)
        ascent = ceil(paint.ascent()).toInt()
        mono = abs(paint.measureText("i") - paint.measureText("M")) < 0.01f
        invalidate()
    }

    /** The terminal's own default colors follow the look, so plain text is the look's ink. */
    private fun colour(session: TermSession) {
        val colors = session.emulator.mColors.mCurrentColors
        colors[TextStyle.COLOR_INDEX_FOREGROUND] = ink
        colors[TextStyle.COLOR_INDEX_BACKGROUND] = ground
        colors[TextStyle.COLOR_INDEX_CURSOR] = cursorInk
    }

    /* ---------------- its size ---------------- */

    private val fitLater = Runnable { fitNow() }

    /**
     * Makes the terminal as many columns and rows as fit. The first time that happens at once.
     * After that it waits for the size to settle: the keyboard sliding in changes it every frame,
     * and each change makes the far end draw everything again.
     */
    private fun fit() {
        removeCallbacks(fitLater)
        if (fitted) postDelayed(fitLater, FIT_AFTER_MS) else fitNow()
    }

    private fun fitNow() {
        val s = session ?: return
        if (width <= 0 || height <= 0) return
        fitted = true
        s.resize((width / cellWidth).toInt(), height / lineSpacing)
        topRow = topRow.coerceIn(-s.emulator.screen.activeTranscriptRows, 0)
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        fit()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        post { raise() }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(fitLater)
        removeCallbacks(flinger)
        super.onDetachedFromWindow()
    }

    /** Takes the keys and brings the keyboard up. */
    fun raise() {
        if (!isAttachedToWindow) return
        requestFocus()
        context.getSystemService(InputMethodManager::class.java)?.showSoftInput(this, 0)
    }

    /* ---------------- what the far end wrote ---------------- */

    private fun changed() {
        val em = session?.emulator ?: return
        val scrolled = em.scrollCounter
        em.clearScrollCounter()
        // Lines that scroll off the top take a selection, and a view that is scrolled back, with them.
        if (scrolled != 0) {
            val history = em.screen.activeTranscriptRows
            if (topRow != 0) topRow = (topRow - scrolled).coerceIn(-history, 0)
            if (selecting) {
                anchorY -= scrolled
                headY -= scrolled
                if (maxOf(anchorY, headY) < -history) clearSelection()
            }
        }
        invalidate()
    }

    /* ---------------- drawing ---------------- */

    override fun onDraw(canvas: Canvas) {
        val s = session ?: return
        val em = s.emulator
        val columns = em.mColumns
        val rows = em.mRows
        val screen = em.screen
        val palette = em.mColors.mCurrentColors
        val plain = palette[TextStyle.COLOR_INDEX_BACKGROUND]
        val reverse = em.isReverseVideo
        val cursorRow = if (em.shouldCursorBeVisible()) em.cursorRow else Int.MIN_VALUE
        val cursorCol = em.cursorCol
        topRow = topRow.coerceIn(-screen.activeTranscriptRows, 0)

        // A terminal taller than the view, as it is for a moment while the keyboard comes up, shows its end.
        val shift = minOf(0, height - rows * lineSpacing)
        val selFirst = selecting && (anchorY < headY || (anchorY == headY && anchorX <= headX))
        val x1 = if (selFirst) anchorX else headX
        val y1 = if (selFirst) anchorY else headY
        val x2 = if (selFirst) headX else anchorX
        val y2 = if (selFirst) headY else anchorY

        for (r in 0 until rows) {
            val top = shift + r * lineSpacing
            if (top + lineSpacing <= 0) continue
            val row = topRow + r
            val line = screen.allocateFullLineIfNecessary(screen.externalToInternalRow(row))
            val text = line.mText
            val used = line.spaceUsed

            var runCol = -1
            var runAt = 0
            var runLength = 0
            var runCells = 0
            var runInk = 0
            var runGround = 0
            var runEffect = 0
            var runMarks = false
            fun flush() {
                if (runCol >= 0) drawRun(canvas, text, runAt, runLength, runCol, runCells, top, runInk, runGround, plain, runEffect, runMarks, fitTo = false)
                runCol = -1
            }

            var col = 0
            var i = 0
            while (col < columns && i < used) {
                val c = text[i]
                val pair = Character.isHighSurrogate(c) && i + 1 < used
                val point = if (pair) Character.toCodePoint(c, text[i + 1]) else c.code
                val wide = WcWidth.width(point).coerceIn(1, 2)
                var next = i + if (pair) 2 else 1
                // what combines with this character is drawn with it
                while (next < used && WcWidth.width(text, next) <= 0) next += if (Character.isHighSurrogate(text[next])) 2 else 1

                val style = line.getStyle(col)
                val effect = TextStyle.decodeEffect(style)
                var fore = TextStyle.decodeForeColor(style)
                var back = TextStyle.decodeBackColor(style)
                val bold = effect and (TextStyle.CHARACTER_ATTRIBUTE_BOLD or TextStyle.CHARACTER_ATTRIBUTE_BLINK) != 0
                if (fore and OPAQUE != OPAQUE) {
                    if (bold && fore in 0..7) fore += 8      // bold text in one of the eight plain colors is its bright one
                    fore = palette[fore]
                }
                if (back and OPAQUE != OPAQUE) back = palette[back]
                if (reverse != (effect and TextStyle.CHARACTER_ATTRIBUTE_INVERSE != 0)) {
                    val swap = fore
                    fore = back
                    back = swap
                }
                if (effect and TextStyle.CHARACTER_ATTRIBUTE_DIM != 0) fore = dimmed(fore)
                if (selecting && row in y1..y2 && (row > y1 || col >= x1) && (row < y2 || col <= x2)) {
                    fore = ground
                    back = selectInk
                }
                if (row == cursorRow && (col == cursorCol || (wide == 2 && col + 1 == cursorCol))) {
                    fore = ground
                    back = cursorInk
                }
                val shown = effect and SHAPING
                val simple = mono && point in 32..126 && next == i + 1

                if (simple && runCol >= 0 && fore == runInk && back == runGround && shown == runEffect) {
                    runLength++
                    runCells++
                    if (point != 32) runMarks = true
                } else {
                    flush()
                    if (simple) {
                        runCol = col
                        runAt = i
                        runLength = 1
                        runCells = 1
                        runInk = fore
                        runGround = back
                        runEffect = shown
                        runMarks = point != 32
                    } else {
                        drawRun(canvas, text, i, next - i, col, wide, top, fore, back, plain, shown, point != 32, fitTo = true)
                    }
                }
                col += wide
                i = next
            }
            flush()
        }
    }

    /**
     * Draws [length] characters of [text] over [cells] cells from column [col] of the row whose top is
     * at [top]. With [fitTo] the characters are stretched or squeezed to the width of their cells:
     * a character the typeface lacks comes from another one, which has its own idea of how wide it is.
     */
    private fun drawRun(
        canvas: Canvas, text: CharArray, at: Int, length: Int, col: Int, cells: Int, top: Int,
        fore: Int, back: Int, plain: Int, effect: Int, marks: Boolean, fitTo: Boolean,
    ) {
        val left = col * cellWidth
        val width = cells * cellWidth
        if (back != plain) {
            fill.color = back
            canvas.drawRect(left, top.toFloat(), left + width, (top + lineSpacing).toFloat(), fill)
        }
        val struck = effect and (TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE or TextStyle.CHARACTER_ATTRIBUTE_STRIKETHROUGH) != 0
        if (effect and TextStyle.CHARACTER_ATTRIBUTE_INVISIBLE != 0 || (!marks && !struck)) return
        paint.color = fore
        paint.isFakeBoldText = effect and (TextStyle.CHARACTER_ATTRIBUTE_BOLD or TextStyle.CHARACTER_ATTRIBUTE_BLINK) != 0
        paint.textSkewX = if (effect and TextStyle.CHARACTER_ATTRIBUTE_ITALIC != 0) -0.25f else 0f
        paint.isUnderlineText = effect and TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE != 0
        paint.isStrikeThruText = effect and TextStyle.CHARACTER_ATTRIBUTE_STRIKETHROUGH != 0
        val baseline = (top - ascent).toFloat()
        val measured = if (fitTo) paint.measureText(text, at, length) else width
        if (fitTo && measured > 0f && abs(measured - width) > 0.5f) {
            canvas.save()
            canvas.scale(width / measured, 1f, left, 0f)
            canvas.drawText(text, at, length, left, baseline, paint)
            canvas.restore()
        } else {
            canvas.drawText(text, at, length, left, baseline, paint)
        }
    }

    private fun dimmed(color: Int): Int {
        val r = (color shr 16 and 0xff) * 2 / 3
        val g = (color shr 8 and 0xff) * 2 / 3
        val b = (color and 0xff) * 2 / 3
        return OPAQUE or (r shl 16) or (g shl 8) or b
    }

    /* ---------------- touch ---------------- */

    private val scroller = Scroller(context)
    private val flinger = object : Runnable {
        var last = 0
        override fun run() {
            if (!scroller.computeScrollOffset()) return
            scrollBy((scroller.currY - last).toFloat())
            last = scroller.currY
            postOnAnimation(this)
        }
    }

    private val gestures = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                scroller.forceFinished(true)
                return true
            }

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (selecting) stretchTo(e) else raise()
                return true
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
                if (!scaling) scrollBy(distanceY)
                return true
            }

            override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                val em = session?.emulator ?: return true
                // only the terminal's own history coasts; a program that is sent the keys gets no more of them
                if (scaling || em.isMouseTrackingActive || em.isAlternateBufferActive) return true
                flinger.last = 0
                scroller.fling(0, 0, 0, -velocityY.toInt(), 0, 0, -FLING_REACH, FLING_REACH)
                postOnAnimation(flinger)
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                if (scaling) return
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                selectWordAt(e)
                dragging = true
                onMenu(true)
            }
        },
    )

    private val pinch = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                scaling = true
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                fun px(sp: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, resources.displayMetrics)
                val size = (paint.textSize * detector.scaleFactor).coerceIn(px(Shell.TERM_SIZE_MIN), px(Shell.TERM_SIZE_MAX))
                if (abs(size - paint.textSize) < 0.25f) return false
                paint.textSize = size
                measure()
                fit()
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                scaling = false
                onZoomed(paint.textSize)
            }
        },
    )

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        onTouched()
        if (event.actionMasked == MotionEvent.ACTION_DOWN) parent?.requestDisallowInterceptTouchEvent(true)
        pinch.onTouchEvent(event)
        gestures.onTouchEvent(event)
        when (event.actionMasked) {
            // after a long press the gesture detector says no more of the finger that made it
            MotionEvent.ACTION_MOVE -> if (dragging && !scaling) stretchTo(event)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dragging = false
        }
        return true
    }

    /** [pixels] up the screen is toward what is newer. */
    private fun scrollBy(pixels: Float) {
        scrollLeft += pixels
        val lines = (scrollLeft / lineSpacing).toInt()
        if (lines == 0) return
        scrollLeft -= lines * lineSpacing
        val s = session ?: return
        val em = s.emulator
        when {
            em.isMouseTrackingActive -> repeat(abs(lines)) {
                val wheel = if (lines < 0) TerminalEmulator.MOUSE_WHEELUP_BUTTON else TerminalEmulator.MOUSE_WHEELDOWN_BUTTON
                em.sendMouseEvent(wheel, em.mColumns / 2, em.mRows / 2, true)
            }
            em.isAlternateBufferActive -> repeat(abs(lines)) { s.key(if (lines < 0) TermSession.KEY_UP else TermSession.KEY_DOWN) }
            else -> {
                val to = (topRow + lines).coerceIn(-em.screen.activeTranscriptRows, 0)
                if (to == topRow) scroller.forceFinished(true)
                topRow = to
                invalidate()
            }
        }
    }

    /* ---------------- selecting ---------------- */

    private fun cellAt(e: MotionEvent): Pair<Int, Int> {
        val em = session?.emulator ?: return 0 to 0
        val shift = minOf(0, height - em.mRows * lineSpacing)
        val col = (e.x / cellWidth).toInt().coerceIn(0, em.mColumns - 1)
        val row = ((e.y - shift) / lineSpacing).toInt().coerceIn(0, em.mRows - 1)
        return col to topRow + row
    }

    private fun selectWordAt(e: MotionEvent) {
        val em = session?.emulator ?: return
        val (col, row) = cellAt(e)
        fun blank(c: Int) = em.screen.getSelectedText(c, row, c, row).isBlank()
        var from = col
        var to = col
        if (!blank(col)) {
            while (from > 0 && !blank(from - 1)) from--
            while (to < em.mColumns - 1 && !blank(to + 1)) to++
        }
        anchorX = from
        anchorY = row
        headX = to
        headY = row
        selecting = true
        invalidate()
    }

    /** Moves whichever end of the selection is nearer to where the finger is. */
    private fun stretchTo(e: MotionEvent) {
        val em = session?.emulator ?: return
        val (col, row) = cellAt(e)
        val columns = em.mColumns
        fun spot(x: Int, y: Int) = y.toLong() * columns + x
        val here = spot(col, row)
        val anchor = spot(anchorX, anchorY)
        val head = spot(headX, headY)
        // the far end stays where it is: while dragging that is always the anchor
        if (!dragging && abs(here - anchor) < abs(here - head)) {
            anchorX = headX
            anchorY = headY
        } else if (dragging && here < minOf(anchor, head) && anchor < head) {
            // dragged back past the start of the word the long press chose: keep the whole word
            anchorX = headX
            anchorY = headY
        }
        headX = col
        headY = row
        invalidate()
    }

    /** The text that is selected, with the line breaks the far end wrote and not the ones the screen's width made. */
    fun selectedText(): String? {
        val em = session?.emulator ?: return null
        if (!selecting) return null
        val first = anchorY < headY || (anchorY == headY && anchorX <= headX)
        val text = if (first) em.getSelectedText(anchorX, anchorY, headX, headY) else em.getSelectedText(headX, headY, anchorX, anchorY)
        return text?.takeIf { it.isNotEmpty() }
    }

    fun clearSelection() {
        if (!selecting) return
        selecting = false
        dragging = false
        invalidate()
    }

    /* ---------------- keys ---------------- */

    /** A key of the extra row, or of a keyboard: an arrow, Tab, Escape. The Ctrl and Alt of the extra row apply. */
    override fun press(code: Int, shift: Boolean) {
        val s = session ?: return
        var held = if (shift) TermSession.MOD_SHIFT else 0
        if (mods.ctrl) held = held or TermSession.MOD_CTRL
        if (mods.alt) held = held or TermSession.MOD_ALT
        s.key(code, held)
        typedSomething()
    }

    /** Characters from the keyboard or the extra row. */
    override fun type(text: CharSequence) {
        val s = session ?: return
        var i = 0
        while (i < text.length) {
            val point = Character.codePointAt(text, i)
            s.type(point, mods.ctrl, mods.alt)
            mods.used()
            i += Character.charCount(point)
        }
        typedSomething()
    }

    fun paste(text: String) {
        session?.paste(text)
        typedSomething()
    }

    /** Typing brings the view back to where the cursor is. */
    private fun typedSomething() {
        mods.used()
        onTouched()
        scroller.forceFinished(true)
        if (topRow != 0) {
            topRow = 0
            invalidate()
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val s = session
        if (s == null || event.isSystem) return super.onKeyDown(keyCode, event)
        val ctrl = event.isCtrlPressed || mods.ctrl
        val alt = event.isAltPressed || mods.alt
        var held = 0
        if (ctrl) held = held or TermSession.MOD_CTRL
        if (alt) held = held or TermSession.MOD_ALT
        if (event.isShiftPressed) held = held or TermSession.MOD_SHIFT
        if (s.key(keyCode, held)) {
            typedSomething()
            return true
        }
        // the character the key gives with Shift but without Ctrl and Alt, which are applied afterwards
        val point = event.getUnicodeChar(event.metaState and (KeyEvent.META_CTRL_MASK or KeyEvent.META_ALT_MASK).inv())
        if (point == 0 || point and KeyCharacterMap.COMBINING_ACCENT != 0) return super.onKeyDown(keyCode, event)
        s.type(point, ctrl, alt)
        typedSomething()
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        if (session == null || event.isSystem) super.onKeyUp(keyCode, event) else true

    override fun onCheckIsTextEditor(): Boolean = true

    /**
     * What the on-screen keyboard types into. It is told this is a password that may be seen, which
     * is how a keyboard is asked for plain keys: no suggestions, no corrections, nothing learned.
     */
    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        return object : BaseInputConnection(this, true) {
            /** Whatever the keyboard has written into its own buffer goes to the far end, and the buffer is emptied. */
            private fun hand() {
                val buffer = editable ?: return
                if (buffer.isEmpty()) return
                val text = buffer.toString()
                buffer.clear()
                type(text)
            }

            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                super.commitText(text, newCursorPosition)
                hand()
                return true
            }

            override fun finishComposingText(): Boolean {
                super.finishComposingText()
                hand()
                return true
            }

            // nothing typed stays here, so there is nothing to delete but what is on the far end
            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                repeat(beforeLength) { press(KeyEvent.KEYCODE_DEL) }
                return super.deleteSurroundingText(beforeLength, afterLength)
            }
        }
    }

    private companion object {
        const val OPAQUE = 0xff000000.toInt()

        /** The effects that change how a character is drawn, as opposed to its colors. */
        const val SHAPING = TextStyle.CHARACTER_ATTRIBUTE_BOLD or TextStyle.CHARACTER_ATTRIBUTE_BLINK or
            TextStyle.CHARACTER_ATTRIBUTE_ITALIC or TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE or
            TextStyle.CHARACTER_ATTRIBUTE_STRIKETHROUGH or TextStyle.CHARACTER_ATTRIBUTE_INVISIBLE
        const val FIT_AFTER_MS = 140L
        const val FLING_REACH = 1_000_000
    }
}
