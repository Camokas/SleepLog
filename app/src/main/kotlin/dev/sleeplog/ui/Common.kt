package dev.sleeplog.ui

import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import dev.sleeplog.core.Fmt
import dev.sleeplog.core.GOAL_TOLERANCE
import dev.sleeplog.ui.kit.TermColors
import java.time.Instant
import java.time.ZoneId

/** Content never stretches wider than this on tablets and in landscape. */
val MAX_WIDTH = 560.dp

fun Modifier.tappable(onClick: () -> Unit): Modifier = clickable(onClick = onClick)

/** Colour of a sleep length compared with the goal. */
fun TermColors.sleepColor(minutes: Int, goal: Int): Color = when {
    minutes >= goal - GOAL_TOLERANCE -> accent
    minutes >= goal - 90 -> warn
    else -> err
}

/** 29.11.2026 14:05 */
fun stamp(millis: Long): String {
    val t = Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).toLocalDateTime()
    return "${Fmt.fullDate(t.toLocalDate())} ${Fmt.time(t.hour * 60 + t.minute)}"
}

/** Opens a web page in the browser; false if the phone has nothing to open it with. */
fun openLink(context: Context, url: String): Boolean = try {
    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    true
} catch (e: ActivityNotFoundException) {
    false
} catch (e: SecurityException) {
    false
}

/** Text from the clipboard, read only when the user presses "paste". */
fun clipboardText(context: Context): String? {
    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
    return manager.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
}

/** The scrolling body shared by all tab screens. */
@Composable
fun ScreenList(
    modifier: Modifier = Modifier,
    state: LazyListState = rememberLazyListState(),
    spacing: Int = 12,
    content: LazyListScope.() -> Unit,
) {
    Box(modifier.fillMaxSize().statusBarsPadding(), contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            state = state,
            modifier = Modifier.widthIn(max = MAX_WIDTH).fillMaxWidth().fillMaxSize(),
            contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(spacing.dp),
            content = content,
        )
    }
}
