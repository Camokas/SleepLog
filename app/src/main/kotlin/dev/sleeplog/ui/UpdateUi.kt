package dev.sleeplog.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.sleeplog.BuildConfig
import dev.sleeplog.update.Release
import dev.sleeplog.update.UpdateStatus
import dev.sleeplog.ui.kit.ButtonKind
import dev.sleeplog.ui.kit.CheckLine
import dev.sleeplog.ui.kit.Panel
import dev.sleeplog.ui.kit.TText
import dev.sleeplog.ui.kit.Term
import dev.sleeplog.ui.kit.TermButton
import dev.sleeplog.ui.kit.TermDialog

class UpdateActions(
    val check: () -> Unit,
    val setAuto: (Boolean) -> Unit,
    /** Opens the dialog with release notes and the download button. */
    val details: () -> Unit,
)

@Composable
fun UpdatePanel(status: UpdateStatus, actions: UpdateActions) {
    val c = Term.colors
    val release = status.available
    Panel(
        "обновления",
        trailing = "v${BuildConfig.VERSION_NAME}",
        borderColor = if (release != null) c.accent else c.border,
        modifier = Modifier.testTag("update-panel"),
    ) {
        if (release != null) {
            TText("доступна версия ${release.version}", color = c.accent, bold = true, size = 14.sp)
            Spacer(Modifier.height(8.dp))
            TermButton("что нового и скачать", actions.details, Modifier.fillMaxWidth().testTag("update-details"), kind = ButtonKind.PRIMARY)
            Spacer(Modifier.height(8.dp))
        }
        TText(
            status.checkedAt?.let { "проверено ${stamp(it)}" } ?: "ещё не проверялось",
            color = c.dim,
            size = 12.sp,
        )
        status.message?.let {
            TText("> $it", size = 12.sp, modifier = Modifier.testTag("update-message"))
        }
        Spacer(Modifier.height(8.dp))
        TermButton(
            if (status.checking) "проверяю…" else "проверить обновления",
            actions.check,
            Modifier.fillMaxWidth().testTag("update-check"),
            enabled = !status.checking,
        )
        CheckLine("проверять при открытии", status.auto, actions.setAuto)
        TText(
            "# спрашивает у GitHub номер последней версии, ничего о тебе не отправляет",
            color = c.faint,
            size = 11.sp,
        )
    }
}

/** The reminder on the main screen. */
@Composable
fun UpdateNotice(release: Release, onDetails: () -> Unit, onHide: () -> Unit) {
    val c = Term.colors
    Panel("update", borderColor = c.accent, modifier = Modifier.testTag("update-notice")) {
        TText("[info] доступна новая версия ${release.version}", color = c.accent, size = 13.sp)
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TermButton("пропустить", onHide, Modifier.weight(1f))
            TermButton("подробнее", onDetails, Modifier.weight(1f), kind = ButtonKind.PRIMARY)
        }
    }
}

@Composable
fun UpdateDialog(release: Release, onDownload: (String) -> Unit, onDismiss: () -> Unit) {
    val c = Term.colors
    TermDialog("update ${release.version}", onDismiss) {
        TText("установлена ${BuildConfig.VERSION_NAME} → новая ${release.version}", bold = true, size = 13.sp)
        if (release.notes.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            TText(plain(release.notes), color = c.dim, size = 12.sp)
        }
        Spacer(Modifier.height(10.dp))
        TText(
            "# Открой скачанный файл — версия поставится поверх, записи сохранятся.",
            color = c.faint,
            size = 11.sp,
        )
        Spacer(Modifier.height(10.dp))
        TermButton(
            "скачать APK ↗",
            { onDownload(release.downloadUrl) },
            Modifier.fillMaxWidth().testTag("update-download"),
            kind = ButtonKind.PRIMARY,
        )
        Spacer(Modifier.height(8.dp))
        TermButton("позже", onDismiss, Modifier.fillMaxWidth())
    }
}

/** Release notes are Markdown; strip the marks that would only be noise here. */
private fun plain(markdown: String): String = markdown
    .replace("\r", "")
    .lines()
    .joinToString("\n") { it.trimStart('#').replace("**", "").replace("`", "").trimEnd() }
    .replace(Regex("\n{3,}"), "\n\n")
    .trim()
