package com.terminallauncher

import android.view.KeyEvent
import com.termux.terminal.KeyHandler
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalOutput
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.terminallauncher.shell.RemoteScreen

/**
 * The terminal a full ssh session draws on: Termux's emulator, with the connection in place of a
 * program on the phone. What the far end writes is fed in with [feed], and what is typed goes out
 * through [send]. Everything here runs on the main thread.
 */
class TermSession(
    columns: Int,
    rows: Int,
    /** Bytes for the far end: keys, pasted text, and the emulator's own answers to what it is asked. */
    private val send: (ByteArray) -> Unit,
    /** The terminal is now this many columns and rows, and the far end has to hear of it. */
    private val resized: (columns: Int, rows: Int) -> Unit,
) : RemoteScreen {
    /** Something on the terminal changed, and whoever draws it should draw it again. */
    var onChange: () -> Unit = {}

    /** A program on the far end put this on the clipboard, the way `claude` and `tmux` copy. */
    var onCopy: (String) -> Unit = {}

    private val output = object : TerminalOutput() {
        override fun write(data: ByteArray, offset: Int, count: Int) = send(data.copyOfRange(offset, offset + count))
        override fun titleChanged(oldTitle: String?, newTitle: String?) = Unit
        override fun onCopyTextToClipboard(text: String?) {
            if (!text.isNullOrEmpty()) onCopy(text)
        }

        // The far end may write the clipboard. It may never read it.
        override fun onPasteTextFromClipboard() = Unit
        override fun onBell() = Unit
        override fun onColorsChanged() = onChange()
    }

    val emulator = TerminalEmulator(output, columns.coerceAtLeast(MIN_COLUMNS), rows.coerceAtLeast(MIN_ROWS), SCROLLBACK, Quiet)

    val columns: Int get() = emulator.mColumns
    val rows: Int get() = emulator.mRows

    fun feed(bytes: ByteArray, count: Int) {
        emulator.append(bytes, count)
        onChange()
    }

    fun resize(columns: Int, rows: Int) {
        val c = columns.coerceAtLeast(MIN_COLUMNS)
        val r = rows.coerceAtLeast(MIN_ROWS)
        if (c == emulator.mColumns && r == emulator.mRows) return
        emulator.resize(c, r)
        resized(c, r)
        onChange()
    }

    fun write(text: String) {
        if (text.isNotEmpty()) send(text.toByteArray(Charsets.UTF_8))
    }

    /**
     * A key that is not a character: an arrow, Home, F5. [mods] is any of [KeyHandler]'s KEYMOD
     * flags. false if the terminal has no code for it.
     */
    fun key(code: Int, mods: Int = 0): Boolean {
        val text = KeyHandler.getCode(code, mods, emulator.isCursorKeysApplicationMode, emulator.isKeypadApplicationMode) ?: return false
        write(text)
        return true
    }

    /**
     * One typed character with the Ctrl and Alt keys applied the way a terminal applies them:
     * Ctrl+C is the byte 3, and Alt sends an escape first.
     */
    fun type(codePoint: Int, ctrl: Boolean, alt: Boolean) {
        var c = codePoint
        if (ctrl) {
            c = when (c) {
                in 'a'.code..'z'.code -> c - 'a'.code + 1
                in 'A'.code..'Z'.code -> c - 'A'.code + 1
                ' '.code, '2'.code, '@'.code -> 0
                '['.code, '3'.code -> 27
                '\\'.code, '4'.code -> 28
                ']'.code, '5'.code -> 29
                '^'.code, '6'.code -> 30
                '_'.code, '7'.code, '/'.code -> 31
                '8'.code, '?'.code -> 127
                else -> c
            }
        }
        // what keyboards type for a dash or a quote is not what a shell expects
        c = when (c) {
            0x2018, 0x2019 -> '\''.code
            0x201C, 0x201D -> '"'.code
            0x2013, 0x2014 -> '-'.code
            0x00A0 -> ' '.code
            else -> c
        }
        val text = StringBuilder()
        if (alt) text.append('\u001b')
        text.appendCodePoint(if (c == '\n'.code) '\r'.code else c)
        write(text.toString())
    }

    /** Pastes [text], telling the program on the far end that it is pasted if it asked to be told. */
    fun paste(text: String) {
        if (text.isNotEmpty()) emulator.paste(text)
    }

    /** The emulator reports what it cannot make sense of. None of it is worth a line in the log. */
    private object Quiet : TerminalSessionClient {
        override fun onTextChanged(changedSession: TerminalSession) = Unit
        override fun onTitleChanged(changedSession: TerminalSession) = Unit
        override fun onSessionFinished(finishedSession: TerminalSession) = Unit
        override fun onCopyTextToClipboard(session: TerminalSession, text: String?) = Unit
        override fun onPasteTextFromClipboard(session: TerminalSession) = Unit
        override fun onBell(session: TerminalSession) = Unit
        override fun onColorsChanged(session: TerminalSession) = Unit
        override fun onTerminalCursorStateChange(state: Boolean) = Unit
        override fun getTerminalCursorStyle(): Int? = null
        override fun logError(tag: String?, message: String?) = Unit
        override fun logWarn(tag: String?, message: String?) = Unit
        override fun logInfo(tag: String?, message: String?) = Unit
        override fun logDebug(tag: String?, message: String?) = Unit
        override fun logVerbose(tag: String?, message: String?) = Unit
        override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) = Unit
        override fun logStackTrace(tag: String?, e: Exception?) = Unit
    }

    companion object {
        const val MIN_COLUMNS = 8
        const val MIN_ROWS = 4
        private const val SCROLLBACK = 3000

        /** The codes of the keys the extra row sends, so the UI needs nothing of Android's to name them. */
        const val KEY_UP = KeyEvent.KEYCODE_DPAD_UP
        const val KEY_DOWN = KeyEvent.KEYCODE_DPAD_DOWN
        const val KEY_LEFT = KeyEvent.KEYCODE_DPAD_LEFT
        const val KEY_RIGHT = KeyEvent.KEYCODE_DPAD_RIGHT
        const val KEY_HOME = KeyEvent.KEYCODE_MOVE_HOME
        const val KEY_END = KeyEvent.KEYCODE_MOVE_END
        const val KEY_PAGE_UP = KeyEvent.KEYCODE_PAGE_UP
        const val KEY_PAGE_DOWN = KeyEvent.KEYCODE_PAGE_DOWN
        const val KEY_TAB = KeyEvent.KEYCODE_TAB
        const val KEY_ESCAPE = KeyEvent.KEYCODE_ESCAPE
        const val MOD_ALT = KeyHandler.KEYMOD_ALT
        const val MOD_CTRL = KeyHandler.KEYMOD_CTRL
        const val MOD_SHIFT = KeyHandler.KEYMOD_SHIFT
    }
}
