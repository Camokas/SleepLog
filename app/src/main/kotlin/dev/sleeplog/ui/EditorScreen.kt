package dev.sleeplog.ui

import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.sleeplog.ReadyState
import dev.sleeplog.core.DAY_MIN
import dev.sleeplog.core.Fmt
import dev.sleeplog.core.GOAL_TOLERANCE
import dev.sleeplog.core.NOTE_LIMIT
import dev.sleeplog.core.SleepEntry
import dev.sleeplog.core.clockStat
import dev.sleeplog.core.durationBetween
import dev.sleeplog.ui.kit.BigDuration
import dev.sleeplog.ui.kit.BlockBar
import dev.sleeplog.ui.kit.ButtonKind
import dev.sleeplog.ui.kit.CalendarDialog
import dev.sleeplog.ui.kit.Chip
import dev.sleeplog.ui.kit.ConfirmDialog
import dev.sleeplog.ui.kit.Panel
import dev.sleeplog.ui.kit.PanelShape
import dev.sleeplog.ui.kit.Prompt
import dev.sleeplog.ui.kit.RatingBar
import dev.sleeplog.ui.kit.TText
import dev.sleeplog.ui.kit.Term
import dev.sleeplog.ui.kit.TermButton
import dev.sleeplog.ui.kit.TimeWheels
import dev.sleeplog.ui.kit.monoStyle
import java.time.LocalDate
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

private const val UNSET = -1

fun restedWord(v: Int?): String = when (v) {
    null -> "не указана"
    0, 1 -> "полный разбор"
    2, 3 -> "тяжело"
    4 -> "так себе"
    5, 6 -> "терпимо"
    7, 8 -> "хорошо"
    9 -> "отлично"
    else -> "заряд 100%"
}

fun sleepyWord(v: Int?): String = when (v) {
    null -> "можно указать позже"
    0 -> "ни капли"
    1, 2 -> "почти нет"
    3, 4 -> "слегка"
    5, 6 -> "заметно"
    7, 8 -> "сильно клонило"
    else -> "засыпание на ходу"
}

/** Bed and wake time offered for a new record: your recent habit, or the goal at first. */
private fun typicalTimes(state: ReadyState): Pair<Int, Int> {
    val recent = state.days.takeLast(7).map { it.main }
    val settings = state.settings
    if (recent.size < 3) return settings.targetBed to settings.targetWake
    fun round(m: Int) = Math.floorMod((m + 2) / 5 * 5, DAY_MIN)
    val bed = round(clockStat(recent.map { it.bed })!!.mean)
    val wake = round(clockStat(recent.map { it.wake })!!.mean)
    return if (bed == wake) settings.targetBed to settings.targetWake else bed to wake
}

/** Logging today, earlier than the usual wake-up: you have evidently just got up. */
private fun defaultTimes(state: ReadyState, date: LocalDate, now: Int): Pair<Int, Int> {
    val (bed, wake) = typicalTimes(state)
    val step = state.settings.minuteStep
    val rounded = now / step * step
    val justUp = date == state.today && now in 3 * 60 until wake && rounded != bed
    return bed to if (justUp) rounded else wake
}

/**
 * Form for a new record ([entryId] null) or an existing one.
 * Everything typed survives rotation and the app being killed in the background.
 */
@Composable
fun EditorScreen(
    state: ReadyState,
    entryId: String?,
    initialDate: LocalDate,
    onSave: (SleepEntry, (Boolean) -> Unit) -> Unit,
    onDelete: (String) -> Unit,
    onOpenEntry: (String) -> Unit,
    onClose: () -> Unit,
    /** Current wall-clock minute of the day. */
    nowMinute: () -> Int,
) {
    val c = Term.colors
    // Frozen at first composition, so saving does not reshuffle the form while it closes.
    val original = remember { entryId?.let { state.byId[it] } }
    val defaults = remember { defaultTimes(state, initialDate, nowMinute()) }

    val id = rememberSaveable { original?.id ?: UUID.randomUUID().toString() }
    var dateDay by rememberSaveable { mutableStateOf((original?.date ?: initialDate).toEpochDay()) }
    var bed by rememberSaveable { mutableIntStateOf(original?.bed ?: defaults.first) }
    var wake by rememberSaveable { mutableIntStateOf(original?.wake ?: defaults.second) }
    var rested by rememberSaveable { mutableIntStateOf(original?.rested ?: UNSET) }
    var sleepy by rememberSaveable { mutableIntStateOf(original?.sleepy ?: UNSET) }
    var note by rememberSaveable { mutableStateOf(original?.note ?: "") }

    val start = rememberSaveable { listOf(dateDay, bed, wake, rested, sleepy, note).joinToString("|") }
    val dirty = listOf(dateDay, bed, wake, rested, sleepy, note).joinToString("|") != start

    var showCalendar by rememberSaveable { mutableStateOf(false) }
    var confirmDiscard by rememberSaveable { mutableStateOf(false) }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    var confirmOverlap by rememberSaveable { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }

    val date = LocalDate.ofEpochDay(dateDay)
    val today = state.today
    val duration = durationBetween(bed, wake)
    val goal = state.settings.goal
    val draft = SleepEntry(
        id = id,
        date = date,
        bed = bed,
        wake = wake,
        rested = rested.takeIf { it >= 0 },
        sleepy = sleepy.takeIf { it >= 0 },
        note = note,
    )
    // Only neighbouring days can overlap.
    val neighbours = (-1L..1L).flatMap { state.byDate[date.plusDays(it)]?.entries.orEmpty() }.filter { it.id != id }
    val overlap = if (duration > 0) neighbours.firstOrNull { it.overlaps(draft) } else null
    val sameDay = state.byDate[date]?.entries.orEmpty().filter { it.id != id }

    val focus = LocalFocusManager.current
    fun close() {
        focus.clearFocus()
        onClose()
    }

    fun requestClose() {
        if (dirty && !saving) confirmDiscard = true else close()
    }

    fun commit() {
        if (saving) return
        saving = true
        focus.clearFocus()
        onSave(draft) { ok -> if (ok) onClose() else saving = false }
    }

    var backProgress by remember { mutableFloatStateOf(0f) }
    PredictiveBackHandler { events ->
        try {
            events.collect { backProgress = it.progress }
            if (dirty) backProgress = 0f
            requestClose()
        } catch (e: CancellationException) {
            backProgress = 0f
            throw e
        }
    }

    // The record was removed from elsewhere (e.g. an import replaced everything).
    LaunchedEffect(state.byId) {
        if (original != null && state.byId[original.id] == null) onClose()
    }

    Column(
        Modifier
            .fillMaxSize()
            .graphicsLayer {
                translationY = backProgress * size.height * 0.12f
                val s = 1f - backProgress * 0.05f
                scaleX = s
                scaleY = s
            }
            .background(c.bg)
            // Swallows touches so nothing underneath reacts.
            .pointerInput(Unit) {}
            .statusBarsPadding()
            .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
            .testTag("editor"),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(
            Modifier.widthIn(max = MAX_WIDTH).fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Prompt(if (original == null) "sleeplog add" else "sleeplog edit", Modifier.weight(1f))
            TermButton("x", ::requestClose, Modifier.testTag("close"))
        }

        Column(
            Modifier
                .weight(1f)
                .widthIn(max = MAX_WIDTH)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // date
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TermButton("<", { dateDay -= 1 }, enabled = date.year > 1970)
                Column(
                    Modifier
                        .weight(1f)
                        .heightIn(min = 52.dp)
                        .background(c.panel, PanelShape)
                        .border(1.dp, c.border, PanelShape)
                        .tappable { showCalendar = true }
                        .testTag("date")
                        .padding(vertical = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    TText(Fmt.longDate(date), bold = true, size = 15.sp, maxLines = 1)
                    TText(
                        Fmt.relativeDay(date, today)?.let { "$it · день подъёма" } ?: "${date.year} · день подъёма",
                        color = c.faint,
                        size = 11.sp,
                        maxLines = 1,
                    )
                }
                TermButton(">", { dateDay += 1 }, enabled = date < today)
            }

            if (original == null && sameDay.isNotEmpty()) {
                val first = sameDay.first()
                Panel("info", borderColor = c.info.copy(alpha = 0.5f)) {
                    TText(
                        "На эту дату уже есть запись ${Fmt.time(first.bed)} → ${Fmt.time(first.wake)}. " +
                            "Новая посчитается отдельным сном.",
                        color = c.dim,
                        size = 12.sp,
                    )
                    Spacer(Modifier.height(8.dp))
                    TermButton("изменить ту запись", { onOpenEntry(first.id) }, Modifier.fillMaxWidth(), size = 12.sp)
                }
            }

            Panel("окно сна") {
                Row {
                    Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                        TText("отбой", color = c.dim, size = 12.sp)
                        Spacer(Modifier.height(6.dp))
                        TimeWheels(bed, { bed = it }, state.settings.minuteStep, "отбой")
                        Spacer(Modifier.height(8.dp))
                        Chip("цель ${Fmt.time(state.settings.targetBed)}", false, { bed = state.settings.targetBed })
                    }
                    Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                        TText("подъём", color = c.dim, size = 12.sp)
                        Spacer(Modifier.height(6.dp))
                        TimeWheels(wake, { wake = it }, state.settings.minuteStep, "подъём")
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Chip("цель", false, { wake = state.settings.targetWake })
                            Chip("сейчас", false, {
                                val step = state.settings.minuteStep
                                wake = nowMinute() / step * step
                            })
                        }
                    }
                }
                Spacer(Modifier.height(14.dp))
                Row(verticalAlignment = Alignment.Bottom) {
                    BigDuration(duration, Modifier.testTag("duration"), pixel = 6.dp)
                    Column(Modifier.weight(1f).padding(start = 12.dp), horizontalAlignment = Alignment.End) {
                        val delta = duration - goal
                        TText("цель ${Fmt.duration(goal)}", color = c.faint, size = 11.sp)
                        TText(
                            Fmt.delta(delta),
                            color = if (delta >= -GOAL_TOLERANCE) c.ok else if (delta >= -90) c.warn else c.err,
                            bold = true,
                            size = 15.sp,
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                BlockBar(duration.toFloat() / goal, Modifier.fillMaxWidth(), height = 8.dp)
            }

            Panel("выспанность", trailing = if (rested >= 0) "$rested/10" else "--") {
                RatingBar(
                    value = rested.takeIf { it >= 0 },
                    onChange = { rested = it },
                    description = "выспанность",
                )
                RatingCaption(restedWord(draft.rested), rested >= 0) { rested = UNSET }
            }

            Panel("сонливость днём", trailing = if (sleepy >= 0) "$sleepy/10" else "--") {
                RatingBar(
                    value = sleepy.takeIf { it >= 0 },
                    onChange = { sleepy = it },
                    description = "сонливость",
                    color = c.second,
                )
                RatingCaption(sleepyWord(draft.sleepy), sleepy >= 0) { sleepy = UNSET }
            }

            Panel("заметка", trailing = if (note.isEmpty()) "необязательно" else "${note.length}/$NOTE_LIMIT") {
                BasicTextField(
                    value = note,
                    onValueChange = { note = it.take(NOTE_LIMIT) },
                    textStyle = monoStyle(c.text, 14.sp),
                    cursorBrush = SolidColor(c.accent),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp).testTag("note"),
                    decorationBox = { field ->
                        Row {
                            TText("# ", color = c.faint, size = 14.sp)
                            Box(Modifier.weight(1f)) {
                                if (note.isEmpty()) TText("кофе, спорт, шум за окном…", color = c.faint, size = 14.sp)
                                field()
                            }
                        }
                    },
                )
            }

            if (original != null) {
                TermButton(
                    "rm  удалить запись",
                    { confirmDelete = true },
                    Modifier.fillMaxWidth().testTag("delete"),
                    kind = ButtonKind.DANGER,
                )
            }
            Spacer(Modifier.height(4.dp))
        }

        val warnings = buildList {
            if (duration == 0) add("отбой и подъём совпадают — поменяй одно из них")
            if (duration > 16 * 60) add("больше 16 часов сна — проверь время")
            if (duration in 1 until 60) add("меньше часа — всё верно?")
            if (date == today && wake > nowMinute() + 10) add("подъём ещё не наступил — проверь время и дату")
            if (overlap != null) {
                add(
                    "пересекается с записью ${Fmt.dayMonth(overlap.date)} " +
                        "${Fmt.time(overlap.bed)} → ${Fmt.time(overlap.wake)}",
                )
            }
        }
        // Pinned above the buttons so they are seen without scrolling.
        Column(
            Modifier.widthIn(max = MAX_WIDTH).fillMaxWidth().animateContentSize().padding(horizontal = 14.dp),
        ) {
            warnings.forEach {
                TText("[warn] $it", color = c.warn, size = 12.sp, modifier = Modifier.padding(top = 6.dp))
            }
        }

        Row(
            Modifier.widthIn(max = MAX_WIDTH).fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TermButton("cancel", ::requestClose, Modifier.weight(1f).heightIn(min = 52.dp))
            TermButton(
                if (saving) "saving…" else "save ✓",
                { if (overlap != null) confirmOverlap = true else commit() },
                Modifier.weight(2f).heightIn(min = 52.dp).testTag("save"),
                kind = ButtonKind.PRIMARY,
                enabled = duration > 0 && !saving,
                size = 15.sp,
            )
        }
    }

    if (showCalendar) {
        CalendarDialog(
            selected = date,
            today = today,
            logged = { state.byDate.containsKey(it) },
            onPick = {
                dateDay = it.toEpochDay()
                showCalendar = false
            },
            onDismiss = { showCalendar = false },
        )
    }
    if (confirmDiscard) {
        ConfirmDialog(
            title = "exit",
            message = "Выйти без сохранения? Изменения пропадут.",
            confirm = "выйти",
            cancel = "остаться",
            danger = true,
            onConfirm = {
                confirmDiscard = false
                close()
            },
            onDismiss = { confirmDiscard = false },
        )
    }
    if (confirmDelete && original != null) {
        ConfirmDialog(
            title = "rm",
            message = "Удалить запись ${Fmt.fullDate(original.date)}, " +
                "${Fmt.time(original.bed)} → ${Fmt.time(original.wake)}?",
            confirm = "удалить",
            danger = true,
            onConfirm = {
                confirmDelete = false
                onDelete(original.id)
                close()
            },
            onDismiss = { confirmDelete = false },
        )
    }
    if (confirmOverlap && overlap != null) {
        ConfirmDialog(
            title = "warn",
            message = "Эта запись пересекается по времени с записью ${Fmt.dayMonth(overlap.date)} " +
                "${Fmt.time(overlap.bed)} → ${Fmt.time(overlap.wake)}. Сохранить всё равно?",
            confirm = "сохранить",
            onConfirm = {
                confirmOverlap = false
                commit()
            },
            onDismiss = { confirmOverlap = false },
        )
    }
}

@Composable
private fun RatingCaption(word: String, canClear: Boolean, onClear: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 40.dp).padding(top = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TText("> $word", color = Term.colors.dim, size = 12.sp, modifier = Modifier.weight(1f), align = TextAlign.Start)
        if (canClear) Chip("сброс", false, onClear)
    }
}
