package dev.sleeplog.ui.kit

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.sleeplog.core.Fmt
import java.time.LocalDate

@Composable
fun TermDialog(
    title: String,
    onDismiss: () -> Unit,
    borderColor: Color = Term.colors.accent.copy(alpha = 0.6f),
    content: @Composable ColumnScope.() -> Unit,
) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val animate = Term.prefs.animations
        val appear = remember { Animatable(if (animate) 0f else 1f) }
        LaunchedEffect(Unit) { appear.animateTo(1f, tween(180, easing = FastOutSlowInEasing)) }
        Box(
            Modifier
                .padding(20.dp)
                .widthIn(max = 420.dp)
                .graphicsLayer {
                    alpha = appear.value
                    val s = 0.94f + 0.06f * appear.value
                    scaleX = s
                    scaleY = s
                }
                .background(Term.colors.bg, PanelShape),
        ) {
            Panel(title, borderColor = borderColor) {
                Column(Modifier.verticalScroll(rememberScrollState()), content = content)
            }
        }
    }
}

@Composable
fun ConfirmDialog(
    title: String,
    message: String,
    confirm: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    danger: Boolean = false,
    cancel: String = "cancel",
) {
    TermDialog(title, onDismiss) {
        TText(message, size = 14.sp)
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TermButton(cancel, onDismiss, Modifier.weight(1f))
            TermButton(
                confirm,
                onConfirm,
                Modifier.weight(1f),
                kind = if (danger) ButtonKind.DANGER else ButtonKind.PRIMARY,
            )
        }
    }
}

/** Month calendar. Days that already have a record carry a dot. */
@Composable
fun CalendarDialog(
    selected: LocalDate,
    today: LocalDate,
    logged: (LocalDate) -> Boolean,
    onPick: (LocalDate) -> Unit,
    onDismiss: () -> Unit,
) {
    val c = Term.colors
    var monthDay by rememberSaveable { mutableStateOf(selected.withDayOfMonth(1).toEpochDay()) }
    val month = LocalDate.ofEpochDay(monthDay)
    TermDialog("cal", onDismiss) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TermButton("<<", { monthDay = month.minusYears(1).toEpochDay() }, size = 12.sp)
            Spacer(Modifier.size(4.dp))
            TermButton("<", { monthDay = month.minusMonths(1).toEpochDay() })
            TText(
                Fmt.month(month),
                modifier = Modifier.weight(1f),
                align = TextAlign.Center,
                bold = true,
                size = 13.sp,
            )
            val canForward = month.plusMonths(1) <= today
            TermButton(">", { monthDay = month.plusMonths(1).toEpochDay() }, enabled = canForward)
            Spacer(Modifier.size(4.dp))
            TermButton(">>", { monthDay = minOf(month.plusYears(1), today.withDayOfMonth(1)).toEpochDay() }, enabled = canForward, size = 12.sp)
        }
        Spacer(Modifier.height(8.dp))
        Row {
            for (i in 0..6) {
                TText(
                    Fmt.weekdayByIndex(i),
                    modifier = Modifier.weight(1f),
                    color = if (i >= 5) c.second else c.faint,
                    size = 11.sp,
                    align = TextAlign.Center,
                )
            }
        }
        val lead = month.dayOfWeek.value - 1
        val length = month.lengthOfMonth()
        // Always six rows so the dialog does not jump between months.
        for (week in 0 until 6) {
            Row {
                for (weekday in 0 until 7) {
                    val number = week * 7 + weekday - lead + 1
                    if (number < 1 || number > length) {
                        Spacer(Modifier.weight(1f).aspectRatio(1f))
                    } else {
                        val date = month.withDayOfMonth(number)
                        val enabled = date <= today
                        val isSelected = date == selected
                        val hasRecord = logged(date)
                        Box(
                            Modifier
                                .weight(1f)
                                .aspectRatio(1f)
                                .padding(1.dp)
                                .clip(PanelShape)
                                .background(if (isSelected) c.accent else Color.Transparent)
                                .then(if (date == today) Modifier.border(1.dp, c.accent, PanelShape) else Modifier)
                                .clickable(enabled = enabled) { onPick(date) }
                                .semantics {
                                    contentDescription = Fmt.longDate(date) + if (hasRecord) ", есть запись" else ""
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            TText(
                                number.toString(),
                                color = when {
                                    isSelected -> c.bg
                                    !enabled -> c.border
                                    hasRecord -> c.text
                                    else -> c.dim
                                },
                                size = 13.sp,
                                bold = isSelected || hasRecord,
                            )
                            if (hasRecord) {
                                Box(
                                    Modifier
                                        .align(Alignment.BottomCenter)
                                        .padding(bottom = 4.dp)
                                        .size(4.dp)
                                        .background(if (isSelected) c.bg else c.accent, CircleShape),
                                )
                            }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        TText("• — на этот день уже есть запись", color = c.faint, size = 11.sp)
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TermButton("cancel", onDismiss, Modifier.weight(1f))
            TermButton("сегодня", { onPick(today) }, Modifier.weight(1f), kind = ButtonKind.PRIMARY)
        }
    }
}
