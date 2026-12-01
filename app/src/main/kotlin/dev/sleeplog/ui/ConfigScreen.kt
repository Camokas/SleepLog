package dev.sleeplog.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.sleeplog.BuildConfig
import dev.sleeplog.ReadyState
import dev.sleeplog.core.Accent
import dev.sleeplog.core.Fmt
import dev.sleeplog.core.Settings
import dev.sleeplog.core.durationBetween
import dev.sleeplog.sync.SyncStatus
import dev.sleeplog.update.UpdateStatus
import dev.sleeplog.ui.kit.ButtonKind
import dev.sleeplog.ui.kit.CheckLine
import dev.sleeplog.ui.kit.Chip
import dev.sleeplog.ui.kit.Panel
import dev.sleeplog.ui.kit.PanelShape
import dev.sleeplog.ui.kit.Prompt
import dev.sleeplog.ui.kit.TText
import dev.sleeplog.ui.kit.Term
import dev.sleeplog.ui.kit.TermButton
import dev.sleeplog.ui.kit.TimeWheels
import dev.sleeplog.ui.kit.termColors
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.ZoneId

/** Actions that need the system file picker or a confirmation dialog. */
class DataActions(
    val export: () -> Unit,
    val import: () -> Unit,
    val exportCsv: () -> Unit,
    val backups: () -> Unit,
    val deleteAll: () -> Unit,
)

@Composable
fun ConfigScreen(
    state: ReadyState,
    busy: Boolean,
    onSettings: ((Settings) -> Settings) -> Unit,
    actions: DataActions,
    sync: SyncStatus,
    syncActions: SyncActions,
    update: UpdateStatus,
    updateActions: UpdateActions,
) {
    val c = Term.colors
    val settings = state.settings
    ScreenList {
        item(key = "prompt") { Prompt("nano ~/.sleeplogrc") }
        item(key = "goal") { Goal(settings, onSettings) }
        item(key = "data") {
            Panel("файл сохранения", trailing = Fmt.records(state.data.entries.size)) {
                val exported = state.data.lastExportAt?.let {
                    Fmt.fullDate(Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toLocalDate())
                }
                TText(
                    if (exported == null) "Ещё ни разу не экспортировался." else "Последний export: $exported",
                    color = if (exported == null) c.warn else c.dim,
                    size = 12.sp,
                )
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TermButton(
                        "export ↑",
                        actions.export,
                        Modifier.weight(1f).testTag("export"),
                        kind = ButtonKind.PRIMARY,
                        enabled = !busy,
                    )
                    TermButton("import ↓", actions.import, Modifier.weight(1f).testTag("import"), enabled = !busy)
                }
                Spacer(Modifier.height(8.dp))
                TermButton("локальные бэкапы", actions.backups, Modifier.fillMaxWidth().testTag("backups"), enabled = !busy)
                Spacer(Modifier.height(8.dp))
                TermButton("export .csv (для таблиц)", actions.exportCsv, Modifier.fillMaxWidth(), enabled = !busy, size = 12.sp)
                Spacer(Modifier.height(10.dp))
                TText(
                    "# Каждая запись сразу сохраняется в базу, копии за последние 14 дней " +
                        "лежат в памяти приложения. Удаление приложения стирает их — " +
                        "храни экспортированный файл отдельно.",
                    color = c.faint,
                    size = 11.sp,
                )
            }
        }
        item(key = "sync") { SyncPanel(sync, syncActions) }
        item(key = "updates") { UpdatePanel(update, updateActions) }
        item(key = "ui") {
            Panel("интерфейс") {
                TText("цвет", color = c.dim, size = 12.sp)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Accent.entries.forEach { accent ->
                        val selected = accent == settings.accent
                        val color = termColors(accent).accent
                        Column(
                            Modifier
                                .weight(1f)
                                .clip(PanelShape)
                                .border(1.dp, if (selected) color else c.border, PanelShape)
                                .tappable { onSettings { it.copy(accent = accent) } }
                                .semantics {
                                    contentDescription = "цвет ${accent.key}"
                                    this.selected = selected
                                }
                                .padding(vertical = 8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Box(Modifier.size(18.dp).background(color, PanelShape))
                            TText(accent.key, color = if (selected) color else c.faint, size = 11.sp, modifier = Modifier.padding(top = 4.dp))
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                CheckLine("анимации", settings.animations, { v -> onSettings { it.copy(animations = v) } })
                CheckLine("виброотклик", settings.haptics, { v -> onSettings { it.copy(haptics = v) } })
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TText("шаг минут", size = 14.sp, modifier = Modifier.weight(1f))
                    Chip("1", settings.minuteStep == 1, { onSettings { it.copy(minuteStep = 1) } })
                    Chip("5", settings.minuteStep == 5, { onSettings { it.copy(minuteStep = 5) } })
                }
            }
        }
        item(key = "danger") {
            Panel("опасная зона", borderColor = c.err.copy(alpha = 0.5f)) {
                TermButton(
                    "rm -rf  удалить все записи",
                    actions.deleteAll,
                    Modifier.fillMaxWidth(),
                    kind = ButtonKind.DANGER,
                    enabled = !busy && state.data.entries.isNotEmpty(),
                )
            }
        }
        item(key = "about") {
            TText(
                "sleeplog v${BuildConfig.VERSION_NAME}\nбез фоновой работы · интернет только для обновлений и Dropbox\nшрифт JetBrains Mono (OFL)",
                color = c.faint,
                size = 11.sp,
                align = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
            )
        }
    }
}

/** Desired bedtime and wake-up. Saved shortly after the wheels stop. */
@Composable
private fun Goal(settings: Settings, onSettings: ((Settings) -> Settings) -> Unit) {
    val c = Term.colors
    var bed by rememberSaveable { mutableIntStateOf(settings.targetBed) }
    var wake by rememberSaveable { mutableIntStateOf(settings.targetWake) }
    // What the wheels were last synchronised with, to notice changes made by an import.
    var syncedBed by rememberSaveable { mutableIntStateOf(settings.targetBed) }
    var syncedWake by rememberSaveable { mutableIntStateOf(settings.targetWake) }
    var edited by remember { mutableStateOf(false) }
    // The values last sent for saving.
    val sent = remember { intArrayOf(-1, -1) }
    if (settings.targetBed != syncedBed || settings.targetWake != syncedWake) {
        syncedBed = settings.targetBed
        syncedWake = settings.targetWake
        if (settings.targetBed != sent[0] || settings.targetWake != sent[1]) {
            bed = settings.targetBed
            wake = settings.targetWake
            edited = false
        }
    }
    val save by rememberUpdatedState(onSettings)
    val valid = bed != wake
    fun commit() {
        if (bed == wake || (bed == syncedBed && wake == syncedWake)) return
        val b = bed
        val w = wake
        sent[0] = b
        sent[1] = w
        save { it.copy(targetBed = b, targetWake = w) }
    }
    LaunchedEffect(bed, wake) {
        if (edited) {
            delay(400)
            commit()
        }
    }
    // Leaving the screen before the delay is over must not lose the change.
    val latestCommit by rememberUpdatedState(::commit)
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose { if (edited) latestCommit() }
    }

    Panel("цель сна") {
        Row {
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                TText("отбой", color = c.dim, size = 12.sp)
                Spacer(Modifier.height(6.dp))
                TimeWheels(bed, { bed = it; edited = true }, settings.minuteStep, "желаемый отбой")
            }
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                TText("подъём", color = c.dim, size = 12.sp)
                Spacer(Modifier.height(6.dp))
                TimeWheels(wake, { wake = it; edited = true }, settings.minuteStep, "желаемый подъём")
            }
        }
        Spacer(Modifier.height(10.dp))
        TText(
            if (valid) "=> ${Fmt.duration(durationBetween(bed, wake))} сна" else "[err!] отбой и подъём совпадают",
            color = if (valid) c.accent else c.err,
            bold = true,
            size = 15.sp,
            align = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().heightIn(min = 22.dp).testTag("goal"),
        )
    }
}
