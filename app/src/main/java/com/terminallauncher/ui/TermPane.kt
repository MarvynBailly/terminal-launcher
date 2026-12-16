package com.terminallauncher.ui

import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.terminallauncher.TermSession
import com.terminallauncher.shell.Phone
import com.terminallauncher.shell.Shell
import com.terminallauncher.ui.looks.Look
import com.terminallauncher.ui.looks.LookEnv

/** The Ctrl and Alt keys of the extra row. One tap holds a key down for the next key typed. */
internal class TermMods {
    var ctrl by mutableStateOf(false)
    var alt by mutableStateOf(false)

    fun used() {
        ctrl = false
        alt = false
    }
}

/** Whatever the extra keys type into: a full terminal, or the launcher's own prompt. */
internal interface KeyTaker {
    fun press(code: Int, shift: Boolean = false)
    fun type(text: CharSequence)
}

/** The terminal view that is on screen, for whoever has to bring its keyboard up. */
internal class TermHost {
    var view: TermView? = null
}

/** How tall the two rows of extra keys are together. */
internal val EXTRA_KEYS_HEIGHT: Dp = 76.dp

/** The typeface a look's terminal text is set in, as the plain Android object a view can draw with. */
@Composable
internal fun termTypeface(font: FontFamily): Typeface {
    val resolver = LocalFontFamilyResolver.current
    return remember(font, resolver) {
        runCatching { resolver.resolve(font, FontWeight.Normal).value as? Typeface }.getOrNull() ?: Typeface.MONOSPACE
    }
}

/**
 * A full ssh session: the terminal the far end draws on, and a menu for the clipboard that opens when
 * the terminal is held. The extra keys under it belong to the screen, which has them at every prompt.
 */
@Composable
internal fun ColumnScope.TermPane(term: TermSession, shell: Shell, phone: Phone, host: TermHost, mods: TermMods, look: Look, env: LookEnv, onTouched: () -> Unit) {
    val palette = env.palette
    val density = LocalDensity.current
    val typeface = termTypeface(look.font)
    val sizePx = with(density) { shell.termSize.sp.toPx() }
    var menu by remember { mutableStateOf(false) }
    val touched by rememberUpdatedState(onTouched)
    val root = LocalView.current

    DisposableEffect(term) {
        term.onCopy = { phone.copy(it) }
        onDispose {
            term.onCopy = {}
            host.view?.session = null
            host.view = null
        }
    }

    Box(Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { context ->
                TermView(context, mods).also { view ->
                    host.view = view
                    view.onTouched = { touched() }
                    view.onMenu = { menu = it }
                    view.onZoomed = { px -> shell.termSize = px / (density.density * density.fontScale) }
                }
            },
            update = { view ->
                host.view = view
                view.style(typeface, sizePx, palette.fg.toArgb(), palette.bg.toArgb(), palette.fg.toArgb(), palette.dim.toArgb())
                view.session = term
            },
        )

        if (menu) {
            fun close() {
                host.view?.clearSelection()
                menu = false
            }
            Row(
                Modifier
                    .align(Alignment.TopEnd)
                    .background(palette.bg.copy(alpha = 0.92f))
                    .padding(start = 8.dp, bottom = 8.dp, top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MenuChip("copy", palette.accent, look, env) {
                    host.view?.selectedText()?.let { phone.copy(it) }
                    close()
                }
                MenuChip("paste", palette.fg, look, env) {
                    clipboardText(root.context)?.let { host.view?.paste(it) }
                    close()
                }
                MenuChip(Shell.KEY_DISCONNECT, palette.err, look, env) {
                    close()
                    shell.press(Shell.KEY_DISCONNECT)
                }
                MenuChip("✕", palette.dim, look, env) { close() }
            }
        }
    }
}

@Composable
private fun MenuChip(text: String, color: Color, look: Look, env: LookEnv, onClick: () -> Unit) {
    BasicText(
        text = text,
        style = look.chipStyle(color, env),
        maxLines = 1,
        modifier = Modifier.tap(onClick).then(with(look) { Modifier.chip(color, env) }),
    )
}

private fun clipboardText(context: Context): String? = try {
    context.getSystemService(ClipboardManager::class.java).primaryClip
        ?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()?.takeIf { it.isNotEmpty() }
} catch (e: Exception) {
    null
}

/**
 * One key of the extra row. [press] is what a tap does. A key that [repeats] does it again and again
 * while it is held. Otherwise [hold], if there is one, is what holding the key does instead.
 */
private class ExtraKey(
    val label: String,
    val repeats: Boolean = false,
    val mod: ((TermMods) -> Boolean)? = null,
    val hold: ((KeyTaker) -> Unit)? = null,
    val press: (KeyTaker) -> Unit,
)

private fun key(label: String, code: Int, repeats: Boolean = false) = ExtraKey(label, repeats) { it.press(code) }

/** The same two rows Termux has, so the fingers already know them. */
private fun extraKeys(mods: TermMods): List<List<ExtraKey>> = listOf(
    listOf(
        key("ESC", TermSession.KEY_ESCAPE),
        ExtraKey("/") { it.type("/") },
        ExtraKey("-") { it.type("-") },
        key("HOME", TermSession.KEY_HOME),
        key("↑", TermSession.KEY_UP, repeats = true),
        key("END", TermSession.KEY_END),
        key("PGUP", TermSession.KEY_PAGE_UP, repeats = true),
    ),
    listOf(
        // held, Tab goes backwards: what Shift+Tab does on a keyboard
        ExtraKey("TAB", hold = { it.press(TermSession.KEY_TAB, shift = true) }) { it.press(TermSession.KEY_TAB) },
        ExtraKey("CTRL", mod = { it.ctrl }) { mods.ctrl = !mods.ctrl },
        ExtraKey("ALT", mod = { it.alt }) { mods.alt = !mods.alt },
        key("←", TermSession.KEY_LEFT, repeats = true),
        key("↓", TermSession.KEY_DOWN, repeats = true),
        key("→", TermSession.KEY_RIGHT, repeats = true),
        key("PGDN", TermSession.KEY_PAGE_DOWN, repeats = true),
    ),
)

private const val HOLD_MS = 380L
private const val REPEAT_MS = 55L

/**
 * The keys a phone keyboard lacks, in two rows above it. They are there at every prompt, the login
 * included, so the bottom of the screen is the same wherever the typing goes.
 */
@Composable
internal fun ExtraKeys(mods: TermMods, palette: Palette, env: LookEnv, act: ((KeyTaker) -> Unit) -> Unit) {
    val keys = remember(mods) { extraKeys(mods) }
    val send by rememberUpdatedState(act)
    val style = env.base.copy(fontSize = 12.sp, lineHeight = 14.sp, color = palette.fg)
    Column(
        Modifier
            .fillMaxWidth()
            .height(EXTRA_KEYS_HEIGHT)
            .drawBehind { drawLine(palette.line, Offset(0f, 0f), Offset(size.width, 0f), 1.dp.toPx()) },
    ) {
        for (row in keys) {
            Row(Modifier.weight(1f).fillMaxWidth()) {
                for (k in row) {
                    var down by remember(k) { mutableStateOf(false) }
                    val lit = k.mod?.invoke(mods) == true
                    Box(
                        Modifier
                            .weight(1f)
                            .fillMaxSize()
                            .background(if (lit) palette.accent else if (down) palette.line else Color.Transparent)
                            .pointerInput(k) {
                                awaitEachGesture {
                                    awaitFirstDown().consume()
                                    down = true
                                    var held = false
                                    if (k.hold == null) send(k.press)
                                    var wait = HOLD_MS
                                    while (true) {
                                        val lifted = withTimeoutOrNull(wait) {
                                            waitForUpOrCancellation()
                                            true
                                        } ?: false
                                        if (lifted) break
                                        when {
                                            k.repeats -> {
                                                send(k.press)
                                                wait = REPEAT_MS
                                            }
                                            k.hold != null && !held -> {
                                                held = true
                                                send(k.hold)
                                                wait = Long.MAX_VALUE / 4
                                            }
                                            else -> wait = Long.MAX_VALUE / 4
                                        }
                                    }
                                    if (k.hold != null && !held) send(k.press)
                                    down = false
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        BasicText(k.label, style = if (lit) style.copy(color = palette.bg) else style, maxLines = 1)
                    }
                }
            }
        }
    }
}
