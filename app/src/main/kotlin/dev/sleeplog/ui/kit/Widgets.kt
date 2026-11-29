package dev.sleeplog.ui.kit

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Press feedback: the element lights up with the accent colour, like a selected terminal cell. */
class PressIndication(private val color: Color) : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource): DelegatableNode = Node(interactionSource, color)

    override fun equals(other: Any?): Boolean = other is PressIndication && other.color == color
    override fun hashCode(): Int = color.hashCode()

    private class Node(private val source: InteractionSource, private val color: Color) :
        Modifier.Node(), DrawModifierNode {
        private val alpha = Animatable(0f)

        override fun onAttach() {
            coroutineScope.launch {
                var active = 0
                source.interactions.collect { interaction ->
                    when (interaction) {
                        is PressInteraction.Press -> active++
                        is PressInteraction.Release, is PressInteraction.Cancel -> active--
                        else -> return@collect
                    }
                    val target = if (active > 0) 1f else 0f
                    launch {
                        alpha.animateTo(target, tween(if (target > 0f) 60 else 260)) { invalidateDraw() }
                        invalidateDraw()
                    }
                }
            }
        }

        override fun ContentDrawScope.draw() {
            drawContent()
            if (alpha.value > 0f) drawRect(color, alpha = 0.16f * alpha.value)
        }
    }
}

@Composable
fun TText(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Term.colors.text,
    size: TextUnit = 13.sp,
    bold: Boolean = false,
    align: TextAlign = TextAlign.Unspecified,
    maxLines: Int = Int.MAX_VALUE,
) {
    BasicText(
        text = text,
        modifier = modifier,
        style = monoStyle(color, size, bold).copy(textAlign = align),
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}

/** Rich variant for lines that mix colours. */
@Composable
fun TText(
    text: AnnotatedString,
    modifier: Modifier = Modifier,
    color: Color = Term.colors.text,
    size: TextUnit = 13.sp,
    maxLines: Int = Int.MAX_VALUE,
) {
    BasicText(
        text = text,
        modifier = modifier,
        style = monoStyle(color, size),
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}

val PanelShape = RoundedCornerShape(6.dp)

/** A framed block with its title cut into the top border: ┌─ title ──┐ */
@Composable
fun Panel(
    title: String,
    modifier: Modifier = Modifier,
    trailing: String? = null,
    borderColor: Color = Term.colors.border,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val c = Term.colors
    Box(modifier.fillMaxWidth()) {
        Column(
            Modifier
                .padding(top = 9.dp)
                .fillMaxWidth()
                .clip(PanelShape)
                .background(c.panel)
                .border(1.dp, borderColor, PanelShape)
                .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
                .padding(start = 12.dp, end = 12.dp, top = 16.dp, bottom = 12.dp),
            content = content,
        )
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            PanelLabel(title, c.dim, Modifier.semantics { heading() }.weight(1f, fill = false))
            if (trailing != null) PanelLabel(trailing, c.faint, Modifier.padding(start = 8.dp))
        }
    }
}

@Composable
private fun PanelLabel(text: String, color: Color, modifier: Modifier) {
    TText(
        text = text,
        modifier = modifier
            .background(Term.colors.bg, RoundedCornerShape(3.dp))
            .padding(horizontal = 6.dp),
        color = color,
        size = 11.sp,
        maxLines = 1,
    )
}

enum class ButtonKind { NORMAL, PRIMARY, DANGER }

@Composable
fun TermButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    kind: ButtonKind = ButtonKind.NORMAL,
    enabled: Boolean = true,
    size: TextUnit = 13.sp,
) {
    val c = Term.colors
    val haptic = rememberHaptic()
    val tint = when {
        !enabled -> c.faint
        kind == ButtonKind.DANGER -> c.err
        kind == ButtonKind.PRIMARY -> c.accent
        else -> c.text
    }
    val filled = kind == ButtonKind.PRIMARY && enabled
    Box(
        modifier
            .heightIn(min = 44.dp)
            .clip(PanelShape)
            .background(if (filled) c.accent else c.panel)
            .border(1.dp, if (filled) c.accent else tint.copy(alpha = if (kind == ButtonKind.NORMAL) 0.3f else 0.6f), PanelShape)
            .clickable(enabled = enabled, role = Role.Button) {
                haptic()
                onClick()
            }
            .padding(horizontal = 14.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        TText(label, color = if (filled) c.bg else tint, size = size, bold = filled, align = TextAlign.Center)
    }
}

/** A small selectable tag, e.g. a period switch. */
@Composable
fun Chip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = Term.colors
    val haptic = rememberHaptic()
    val glow by animateFloatAsState(if (selected) 1f else 0f, tween(180), label = "chip")
    Box(
        modifier
            .heightIn(min = 36.dp)
            .widthIn(min = 40.dp)
            .clip(PanelShape)
            .background(c.accent.copy(alpha = 0.16f * glow))
            .border(1.dp, if (selected) c.accent else c.border, PanelShape)
            .semantics { this.selected = selected }
            .clickable(role = Role.Tab) {
                if (!selected) haptic()
                onClick()
            }
            .padding(horizontal = 10.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        TText(label, color = if (selected) c.accent else c.dim, size = 12.sp, bold = selected, maxLines = 1)
    }
}

@Composable
fun <T> ChipRow(
    options: List<T>,
    selected: T,
    label: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    fill: Boolean = true,
) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        options.forEach { option ->
            Chip(
                label = label(option),
                selected = option == selected,
                onClick = { onSelect(option) },
                modifier = if (fill) Modifier.weight(1f) else Modifier,
            )
        }
    }
}

/** "key ............ value" line used across the screens. */
@Composable
fun StatLine(
    key: String,
    value: String,
    modifier: Modifier = Modifier,
    valueColor: Color = Term.colors.text,
    hint: String? = null,
    hintColor: Color = Term.colors.faint,
) {
    Row(modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        TText(key, color = Term.colors.dim, maxLines = 2, modifier = Modifier.weight(1f))
        if (hint != null) TText(hint, color = hintColor, size = 11.sp, modifier = Modifier.padding(end = 8.dp), maxLines = 1)
        TText(value, color = valueColor, bold = true, maxLines = 1)
    }
}

/** Header of a screen, styled as a shell prompt. */
@Composable
fun Prompt(command: String, modifier: Modifier = Modifier, trailing: String? = null) {
    val c = Term.colors
    Row(modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TText("~ $ ", color = c.accent, size = 15.sp, bold = true)
            Typewriter(command, size = 15)
            Cursor()
        }
        TText(
            trailing.orEmpty(),
            color = c.faint,
            size = 12.sp,
            modifier = Modifier.weight(1f).padding(start = 8.dp),
            align = TextAlign.End,
            maxLines = 1,
        )
    }
}

/** Types the command once; later visits show it straight away. */
@Composable
private fun Typewriter(text: String, size: Int) {
    val animate = Term.prefs.animations
    var typed by rememberSaveable(text) { mutableStateOf(false) }
    var count by remember(text) { mutableIntStateOf(if (animate && !typed) 0 else text.length) }
    LaunchedEffect(text, animate) {
        while (animate && !typed && count < text.length) {
            delay(28)
            count++
        }
        count = text.length
        typed = true
    }
    TText(text.take(count), size = size.sp, bold = true, maxLines = 1)
}

/** Blinking block cursor. Only ticks while the screen is actually in front of the user. */
@Composable
fun Cursor() {
    val owner = LocalLifecycleOwner.current
    val animate = Term.prefs.animations
    var on by remember { mutableStateOf(true) }
    LaunchedEffect(owner, animate) {
        if (!animate) {
            on = true
            return@LaunchedEffect
        }
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                delay(530)
                on = !on
            }
        }
    }
    TText("▌", color = if (on) Term.colors.accent else Color.Transparent, size = 15.sp)
}

/** 0 → 1 once per [key]; used to let charts and bars grow into place. */
@Composable
fun rememberGrow(key: Any?, millis: Int = 520): Float {
    if (!Term.prefs.animations) return 1f
    // Remembers what has already been shown, so scrolling back does not replay it.
    var played by rememberSaveable { mutableStateOf<Int?>(null) }
    val hash = key.hashCode()
    val progress = remember(hash) { Animatable(if (played == hash) 1f else 0f) }
    LaunchedEffect(hash) {
        progress.animateTo(1f, tween(millis, easing = FastOutSlowInEasing))
        played = hash
    }
    return progress.value
}
