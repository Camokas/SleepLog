package dev.sleeplog.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.sleeplog.LogRow
import dev.sleeplog.ReadyState
import dev.sleeplog.core.Fmt
import dev.sleeplog.ui.kit.BlockBar
import dev.sleeplog.ui.kit.PanelShape
import dev.sleeplog.ui.kit.Prompt
import dev.sleeplog.ui.kit.TText
import dev.sleeplog.ui.kit.Term
import dev.sleeplog.ui.kit.TermButton
import kotlinx.coroutines.launch
import java.time.LocalDate
import androidx.compose.foundation.layout.Box

/** The whole history. Lazy, so years of records scroll as smoothly as a week. */
@Composable
fun LogScreen(state: ReadyState, onAdd: (LocalDate) -> Unit, onEdit: (String) -> Unit) {
    val c = Term.colors
    val list = rememberLazyListState()
    val goal = state.settings.goal
    // Month headers split the log into runs that are handed to the list in one piece each.
    val sections = remember(state.log) { sections(state.log) }

    Column(Modifier.fillMaxSize().statusBarsPadding().padding(top = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Prompt(
            "cat sleep.log",
            Modifier.widthIn(max = MAX_WIDTH).padding(horizontal = 14.dp),
            trailing = Fmt.records(state.data.entries.size),
        )
        Box(Modifier.weight(1f).widthIn(max = MAX_WIDTH).fillMaxWidth()) {
            if (state.log.isEmpty()) {
                TText(
                    "EOF — здесь появятся записи о сне.",
                    color = c.faint,
                    modifier = Modifier.padding(14.dp),
                )
            }
            LazyColumn(state = list, modifier = Modifier.fillMaxSize().testTag("log-list")) {
                sections.forEach { (month, rows) ->
                    stickyHeader(key = month.key, contentType = "month") { MonthHeader(month) }
                    items(rows, key = { it.key }, contentType = { it.javaClass }) { row ->
                        when (row) {
                            is LogRow.Item -> EntryRow(row, goal, state.today, Modifier.animateItem()) {
                                onEdit(row.entry.id)
                            }
                            is LogRow.Gap -> GapRow(row, Modifier.animateItem()) {
                                onAdd(row.from.plusDays(row.days - 1L))
                            }
                            is LogRow.Month -> Unit
                        }
                    }
                }
                if (state.log.isNotEmpty()) {
                    item(key = "eof") {
                        TText("-- EOF --", color = c.faint, size = 12.sp, align = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(20.dp))
                    }
                }
            }
            ToTop(list, Modifier.align(Alignment.BottomEnd).padding(12.dp))
        }
    }
}

private fun sections(rows: List<LogRow>): List<Pair<LogRow.Month, List<LogRow>>> {
    val result = ArrayList<Pair<LogRow.Month, ArrayList<LogRow>>>()
    for (row in rows) {
        if (row is LogRow.Month) result.add(row to ArrayList()) else result.last().second.add(row)
    }
    return result
}

@Composable
private fun ToTop(list: LazyListState, modifier: Modifier) {
    val scope = rememberCoroutineScope()
    val scrolled by remember(list) { derivedStateOf { list.firstVisibleItemIndex > 20 } }
    if (scrolled) {
        TermButton("↑ top", { scope.launch { list.scrollToItem(0) } }, modifier, size = 12.sp)
    }
}

@Composable
private fun MonthHeader(row: LogRow.Month) {
    val c = Term.colors
    Column(Modifier.fillMaxWidth().background(c.bg).padding(horizontal = 14.dp, vertical = 8.dp)) {
        TText("── ${row.title} ──────────────────────────────", color = c.accent, bold = true, maxLines = 1)
        val rested = row.avgRested?.let { " · выспанность ${Fmt.number(it)}" } ?: ""
        TText(
            "${Fmt.nights(row.nights)} · в среднем ${Fmt.duration(row.avgDuration)}$rested",
            color = c.dim,
            size = 11.sp,
            maxLines = 1,
        )
    }
}

@Composable
private fun EntryRow(row: LogRow.Item, goal: Int, today: LocalDate, modifier: Modifier, onClick: () -> Unit) {
    val c = Term.colors
    val e = row.entry
    val color = if (row.isNap) c.info else c.sleepColor(e.duration, goal)
    Row(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 3.dp)
            .clip(PanelShape)
            .background(c.panel)
            .tappable(onClick)
            .testTag("entry:${e.date}")
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.width(58.dp)) {
            TText(Fmt.dayMonth(e.date), bold = true, size = 13.sp, maxLines = 1)
            TText(
                if (e.date.year == today.year) Fmt.weekday(e.date) else "${Fmt.weekday(e.date)} ${e.date.year % 100}",
                color = if (e.date.dayOfWeek.value >= 6) c.second else c.faint,
                size = 11.sp,
                maxLines = 1,
            )
        }
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TText("${Fmt.time(e.bed)} → ${Fmt.time(e.wake)}", size = 13.sp, modifier = Modifier.weight(1f), maxLines = 1)
                if (row.isNap) TText("nap ", color = c.info, size = 11.sp)
                TText(Fmt.duration(e.duration), color = color, bold = true, size = 13.sp, maxLines = 1)
            }
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                BlockBar(
                    e.duration / (goal * 1.2f),
                    Modifier.weight(1f),
                    color = color,
                    height = 6.dp,
                    cell = 6.dp,
                    animate = false,
                )
                TText(
                    "R:${e.rested ?: "-"}",
                    color = if (e.rested == null) c.faint else c.accent,
                    size = 11.sp,
                    modifier = Modifier.widthIn(min = 32.dp),
                )
                TText(
                    "S:${e.sleepy ?: "-"}",
                    color = if (e.sleepy == null) c.faint else c.second,
                    size = 11.sp,
                    modifier = Modifier.widthIn(min = 32.dp),
                )
            }
            if (e.note.isNotEmpty()) {
                TText("# ${e.note}", color = c.dim, size = 11.sp, maxLines = 1, modifier = Modifier.padding(top = 3.dp))
            }
        }
    }
}

@Composable
private fun GapRow(row: LogRow.Gap, modifier: Modifier, onClick: () -> Unit) {
    Row(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 1.dp)
            .clip(PanelShape)
            .tappable(onClick)
            .heightIn(min = 32.dp)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TText(
            "┄┄ нет записей: ${Fmt.days(row.days)} ┄┄",
            color = Term.colors.faint,
            size = 11.sp,
            modifier = Modifier.weight(1f),
            maxLines = 1,
        )
        TText("[+]", color = Term.colors.dim, size = 12.sp)
    }
}
