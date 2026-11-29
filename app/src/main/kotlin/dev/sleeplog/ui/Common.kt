package dev.sleeplog.ui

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
import dev.sleeplog.core.GOAL_TOLERANCE
import dev.sleeplog.ui.kit.TermColors

/** Content never stretches wider than this on tablets and in landscape. */
val MAX_WIDTH = 560.dp

fun Modifier.tappable(onClick: () -> Unit): Modifier = clickable(onClick = onClick)

/** Colour of a sleep length compared with the goal. */
fun TermColors.sleepColor(minutes: Int, goal: Int): Color = when {
    minutes >= goal - GOAL_TOLERANCE -> accent
    minutes >= goal - 90 -> warn
    else -> err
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
