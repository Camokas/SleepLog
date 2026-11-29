package dev.sleeplog.ui.kit

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.snapping.SnapPosition
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

private val WHEEL_ITEM = 44.dp
private const val WHEEL_LOOPS = 400

/**
 * An endless spinning column of values. [values] must be ascending; the nearest one
 * to [value] is shown. Changes are reported while spinning.
 */
@Composable
fun Wheel(
    values: List<Int>,
    value: Int,
    onChange: (Int) -> Unit,
    description: String,
    modifier: Modifier = Modifier,
    width: Dp = 56.dp,
) {
    val c = Term.colors
    val count = values.size
    val index = nearestIndex(values, value)
    val middle = count * (WHEEL_LOOPS / 2)
    val state = rememberLazyListState(initialFirstVisibleItemIndex = middle + index)
    val fling = rememberSnapFlingBehavior(state, SnapPosition.Start)
    val itemPx = with(LocalDensity.current) { WHEEL_ITEM.toPx() }
    val haptic = rememberHaptic()
    val scope = rememberCoroutineScope()

    val centred by remember(state, itemPx) {
        derivedStateOf {
            state.firstVisibleItemIndex + if (state.firstVisibleItemScrollOffset > itemPx / 2) 1 else 0
        }
    }

    val currentValue by rememberUpdatedState(value)
    val currentOnChange by rememberUpdatedState(onChange)
    val currentHaptic by rememberUpdatedState(haptic)
    // Above zero while the wheel rolls by itself; those positions must not be reported back.
    val rolling = remember { IntArray(1) }
    LaunchedEffect(state, values) {
        snapshotFlow { centred }
            .distinctUntilChanged()
            .drop(1)
            .collect {
                val v = values[Math.floorMod(it, count)]
                if (rolling[0] == 0 && v != currentValue) {
                    currentHaptic()
                    currentOnChange(v)
                }
            }
    }
    // Safety net: once at rest, what the wheel shows is the value, however it got there.
    LaunchedEffect(state, values) {
        snapshotFlow { state.isScrollInProgress }
            .drop(1)
            .collect { moving ->
                val v = values[Math.floorMod(centred, count)]
                if (!moving && rolling[0] == 0 && v != currentValue) currentOnChange(v)
            }
    }
    // The value was set from outside (a shortcut button): roll to it by the shortest way.
    LaunchedEffect(value, values) {
        val free = !state.isScrollInProgress || rolling[0] > 0
        if (free && values[Math.floorMod(centred, count)] != values[index]) {
            var delta = Math.floorMod(index - centred, count)
            if (delta > count / 2) delta -= count
            val target = centred + delta
            rolling[0]++
            try {
                state.animateScrollToItem(target)
                // Let the observer see the final position while it is still muted.
                withFrameNanos { }
            } finally {
                rolling[0]--
            }
        }
    }

    Box(
        modifier
            .width(width)
            .height(WHEEL_ITEM * 3)
            .testTag("wheel:$description")
            .semantics {
                contentDescription = description
                stateDescription = values[index].toString()
                progressBarRangeInfo = ProgressBarRangeInfo(index.toFloat(), 0f..(count - 1).toFloat())
                setProgress { target ->
                    currentOnChange(values[target.roundToInt().coerceIn(0, count - 1)])
                    true
                }
            },
    ) {
        Box(
            Modifier
                .align(Alignment.Center)
                .fillMaxWidth()
                .height(WHEEL_ITEM)
                .clip(PanelShape)
                .background(c.accent.copy(alpha = 0.12f))
                .border(1.dp, c.accent.copy(alpha = 0.5f), PanelShape),
        )
        LazyColumn(
            state = state,
            flingBehavior = fling,
            contentPadding = PaddingValues(vertical = WHEEL_ITEM),
            modifier = Modifier.fillMaxWidth().height(WHEEL_ITEM * 3),
        ) {
            items(count * WHEEL_LOOPS) { i ->
                val isCentre by remember(i) { derivedStateOf { centred == i } }
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(WHEEL_ITEM)
                        .clickable(interactionSource = null, indication = null) {
                            scope.launch { state.animateScrollToItem(i) }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    TText(
                        values[Math.floorMod(i, count)].toString().padStart(2, '0'),
                        color = if (isCentre) c.accent else c.faint,
                        size = if (isCentre) 24.sp else 17.sp,
                        bold = isCentre,
                    )
                }
            }
        }
    }
}

private fun nearestIndex(values: List<Int>, value: Int): Int {
    var best = 0
    for (i in values.indices) if (abs(values[i] - value) < abs(values[best] - value)) best = i
    return best
}

private val HOURS = (0..23).toList()
private val MINUTES_BY_5 = (0..55 step 5).toList()
private val MINUTES_BY_1 = (0..59).toList()

/** Two wheels, hours : minutes. [minute] is a wall-clock minute of the day. */
@Composable
fun TimeWheels(
    minute: Int,
    onChange: (Int) -> Unit,
    step: Int,
    description: String,
    modifier: Modifier = Modifier,
) {
    // An existing odd value such as 23:42 must not be silently rounded. Once the fine
    // list is needed it stays, so the wheel never changes under the user's finger.
    var odd by remember { mutableStateOf(minute % 5 != 0) }
    if (minute % 5 != 0 && !odd) odd = true
    val minutes = if (step == 5 && !odd) MINUTES_BY_5 else MINUTES_BY_1
    val hour = minute / 60
    val mins = minute % 60
    val latest by rememberUpdatedState(minute)
    Row(modifier, horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        Wheel(HOURS, hour, { onChange(it * 60 + latest % 60) }, "$description, часы", width = 52.dp)
        TText(":", color = Term.colors.dim, size = 22.sp, modifier = Modifier.padding(horizontal = 3.dp))
        key(minutes.size) {
            Wheel(minutes, mins, { onChange(latest / 60 * 60 + it) }, "$description, минуты", width = 52.dp)
        }
    }
}

/**
 * Eleven cells, 0..10. Tap a cell or slide across them.
 * [onFinished] fires once when the finger lifts.
 */
@Composable
fun RatingBar(
    value: Int?,
    onChange: (Int) -> Unit,
    description: String,
    modifier: Modifier = Modifier,
    color: Color = Term.colors.accent,
    onFinished: (Int) -> Unit = {},
) {
    val c = Term.colors
    val haptic = rememberHaptic()
    val currentValue by rememberUpdatedState(value)
    val change by rememberUpdatedState(onChange)
    val finished by rememberUpdatedState(onFinished)
    val tick by rememberUpdatedState(haptic)

    Row(
        modifier
            .fillMaxWidth()
            .height(46.dp)
            .testTag("rating:$description")
            .semantics {
                contentDescription = description
                stateDescription = value?.let { "$it из 10" } ?: "не задано"
                progressBarRangeInfo = ProgressBarRangeInfo((value ?: 0).toFloat(), 0f..10f, 9)
                setProgress { target ->
                    val v = target.roundToInt().coerceIn(0, 10)
                    change(v)
                    finished(v)
                    true
                }
            }
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    val v = (offset.x / size.width * 11).toInt().coerceIn(0, 10)
                    tick()
                    change(v)
                    finished(v)
                }
            }
            .pointerInput(Unit) {
                var last = -1
                detectHorizontalDragGestures(
                    onDragStart = { last = -1 },
                    onDragEnd = { if (last >= 0) finished(last) },
                ) { pointer, _ ->
                    val v = (pointer.position.x / size.width * 11).toInt().coerceIn(0, 10)
                    if (v != last) {
                        last = v
                        if (v != currentValue) tick()
                        change(v)
                    }
                    pointer.consume()
                }
            },
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        for (i in 0..10) {
            val selected = value == i
            val filled = value != null && i <= value
            Box(
                Modifier
                    .weight(1f)
                    .height(46.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(
                        when {
                            selected -> color
                            filled -> color.copy(alpha = 0.22f)
                            else -> c.raised
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                TText(
                    i.toString(),
                    color = when {
                        selected -> c.bg
                        filled -> color
                        else -> c.dim
                    },
                    size = 13.sp,
                    bold = selected,
                    align = TextAlign.Center,
                    maxLines = 1,
                )
            }
        }
    }
}

/** A switch drawn as a checkbox: [x] haptics */
@Composable
fun CheckLine(label: String, checked: Boolean, onChange: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    val c = Term.colors
    val haptic = rememberHaptic()
    Row(
        modifier
            .fillMaxWidth()
            .clip(PanelShape)
            .clickable {
                haptic()
                onChange(!checked)
            }
            .semantics { stateDescription = if (checked) "включено" else "выключено" }
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TText(if (checked) "[x]" else "[ ]", color = if (checked) c.accent else c.faint, size = 14.sp, bold = true)
        TText(label, size = 14.sp, modifier = Modifier.padding(start = 10.dp))
    }
}
