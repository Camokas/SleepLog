package dev.sleeplog.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.sleeplog.ImportPreview
import dev.sleeplog.ReadyState
import dev.sleeplog.SleepViewModel
import dev.sleeplog.Toast
import dev.sleeplog.UiState
import dev.sleeplog.core.Fmt
import dev.sleeplog.core.Settings
import dev.sleeplog.data.BackupInfo
import dev.sleeplog.data.BackupKind
import dev.sleeplog.data.ImportMode
import dev.sleeplog.sync.SyncProblem
import dev.sleeplog.ui.kit.ButtonKind
import dev.sleeplog.ui.kit.CheckLine
import dev.sleeplog.ui.kit.ConfirmDialog
import dev.sleeplog.ui.kit.Cursor
import dev.sleeplog.ui.kit.PanelShape
import dev.sleeplog.ui.kit.TText
import dev.sleeplog.ui.kit.Term
import dev.sleeplog.ui.kit.TermButton
import dev.sleeplog.ui.kit.TermDialog
import dev.sleeplog.ui.kit.TermTheme
import dev.sleeplog.ui.kit.UiPrefs
import dev.sleeplog.ui.kit.monoStyle
import dev.sleeplog.ui.kit.rememberHaptic
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.LocalDate

enum class Tab(val label: String, val icon: String) {
    HOME("home", "~"),
    LOG("log", "≡"),
    PLOT("plot", "▂▅▇"),
    STAT("stat", "%"),
    CONFIG("cfg", "#"),
}

/** Which record the editor shows. Stored as a string so it survives process death. */
private object EditorRoute {
    fun new(date: LocalDate) = "new:${date.toEpochDay()}"
    fun edit(id: String) = "edit:$id"
    fun id(route: String): String? = if (route.startsWith("edit:")) route.removePrefix("edit:") else null
    fun date(route: String, fallback: LocalDate): LocalDate =
        route.removePrefix("new:").toLongOrNull()?.let(LocalDate::ofEpochDay) ?: fallback
}

@Composable
fun AppRoot(vm: SleepViewModel) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val settings = (ui as? UiState.Ready)?.state?.settings ?: Settings()

    // Coming to the front: the day may have changed, and this is the moment to sync.
    LifecycleResumeEffect(vm) {
        vm.onForeground()
        onPauseOrDispose { vm.onBackground() }
    }

    TermTheme(settings.accent, UiPrefs(settings.animations, settings.haptics)) {
        Box(Modifier.fillMaxSize().background(Term.colors.bg)) {
            when (val current = ui) {
                UiState.Loading -> Booting()
                is UiState.Failed -> Failure(current.message, vm::retryLoad)
                is UiState.Ready -> Main(vm, current.state)
            }
        }
    }
}

@Composable
private fun Booting() {
    // Loading normally takes a few milliseconds; only mention it when it does not.
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(400)
        visible = true
    }
    if (visible) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TText("mounting sleep.db ", color = Term.colors.dim)
                Cursor()
            }
        }
    }
}

@Composable
private fun Failure(message: String, onRetry: () -> Unit) {
    val c = Term.colors
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        TText("[err!] не удалось открыть базу", color = c.err, bold = true, size = 16.sp)
        Spacer(Modifier.height(10.dp))
        TText(message, color = c.dim, size = 12.sp, align = TextAlign.Center)
        Spacer(Modifier.height(10.dp))
        TText(
            "Данные не тронуты. Проверь, есть ли свободное место, и попробуй снова. " +
                "Не удаляй приложение и не очищай его данные.",
            size = 13.sp,
            align = TextAlign.Center,
        )
        Spacer(Modifier.height(18.dp))
        TermButton("retry", onRetry, Modifier.widthIn(min = 160.dp), kind = ButtonKind.PRIMARY)
    }
}

@Composable
private fun Main(vm: SleepViewModel, state: ReadyState) {
    val c = Term.colors
    val pager = rememberPagerState { Tab.entries.size }
    val scope = rememberCoroutineScope()
    val animate = Term.prefs.animations
    var route by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmWipe by rememberSaveable { mutableStateOf(false) }
    val toast by vm.toast.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val preview by vm.importPreview.collectAsStateWithLifecycle()
    val backups by vm.backups.collectAsStateWithLifecycle()
    val window by vm.window.collectAsStateWithLifecycle()
    val sync by vm.syncStatus.collectAsStateWithLifecycle()
    val update by vm.updateStatus.collectAsStateWithLifecycle()
    var signInShown by rememberSaveable { mutableStateOf(false) }
    var questionShown by rememberSaveable { mutableStateOf(false) }
    var updateShown by rememberSaveable { mutableStateOf(false) }
    var confirmDisconnect by rememberSaveable { mutableStateOf(false) }
    var confirmOverwrite by rememberSaveable { mutableStateOf(false) }
    var passwordPurpose by rememberSaveable { mutableStateOf<PasswordPurpose?>(null) }
    var confirmDecrypt by rememberSaveable { mutableStateOf(false) }

    val openNew: (LocalDate) -> Unit = { route = EditorRoute.new(it) }
    val openEdit: (String) -> Unit = { route = EditorRoute.edit(it) }
    val goTo: (Tab) -> Unit = { tab ->
        scope.launch {
            if (animate) pager.animateScrollToPage(tab.ordinal, animationSpec = tween(320, easing = FastOutSlowInEasing))
            else pager.scrollToPage(tab.ordinal)
        }
    }

    // System file pickers: the app needs no storage permission.
    val exportJson = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) {
        if (it != null) vm.exportTo(it)
    }
    val exportCsv = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) {
        if (it != null) vm.exportCsvTo(it)
    }
    val importJson = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        if (it != null) vm.prepareImport(it)
    }
    val context = LocalContext.current
    fun launchPicker(block: () -> Unit) {
        try {
            block()
        } catch (e: android.content.ActivityNotFoundException) {
            vm.show("error: на устройстве нет приложения для выбора файлов", isError = true)
        }
    }
    val actions = remember(vm, context, state.today) {
        DataActions(
            export = { launchPicker { exportJson.launch("sleeplog-${state.today}.json") } },
            // Some file managers report JSON as plain text or a binary, so accept everything.
            import = { launchPicker { importJson.launch(arrayOf("*/*")) } },
            exportCsv = { launchPicker { exportCsv.launch("sleeplog-${state.today}.csv") } },
            backups = vm::openBackups,
            deleteAll = { confirmWipe = true },
        )
    }

    val open: (String) -> Unit = { url ->
        if (!openLink(context, url)) vm.show("error: не нашлось браузера, чтобы открыть ссылку", isError = true)
    }
    val syncActions = remember(vm) {
        SyncActions(
            connect = { signInShown = true },
            cancelSignIn = vm::cancelSignIn,
            syncNow = vm::syncNow,
            resolve = { questionShown = true },
            setAuto = vm::setAutoSync,
            overwriteCloud = { confirmOverwrite = true },
            disconnect = { confirmDisconnect = true },
            password = { passwordPurpose = it },
            disableEncryption = { confirmDecrypt = true },
            encryptAgain = vm::encryptAgain,
        )
    }
    val updateActions = remember(vm) {
        UpdateActions(check = vm::checkUpdates, setAuto = vm::setAutoUpdate, details = { updateShown = true })
    }
    // Signed in: close the dialog, even if the screen was recreated while connecting.
    LaunchedEffect(sync.linked, sync.signingIn) {
        if (sync.linked && !sync.signingIn && sync.problem != SyncProblem.REAUTH) signInShown = false
    }
    // A sync that needs an answer asks straight away, unless a form is being filled in.
    LaunchedEffect(sync.question?.rev, route == null) {
        if (sync.question != null && route == null) questionShown = true
    }

    BackHandler(enabled = route == null && pager.currentPage != 0) { goTo(Tab.HOME) }

    Box(Modifier.fillMaxSize()) {
        // Hidden from accessibility services while the editor covers it.
        Column(
            Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                .then(if (route != null) Modifier.clearAndSetSemantics {} else Modifier),
        ) {
            HorizontalPager(
                state = pager,
                modifier = Modifier.weight(1f),
                beyondViewportPageCount = 1,
                userScrollEnabled = route == null,
                key = { Tab.entries[it].name },
            ) { page ->
                when (Tab.entries[page]) {
                    Tab.HOME -> HomeScreen(
                        state = state,
                        onAdd = openNew,
                        onEdit = openEdit,
                        onSleepy = vm::setSleepy,
                        onDismissNotice = vm::dismissNotice,
                        onOpenPlot = { goTo(Tab.PLOT) },
                        onOpenReport = { goTo(Tab.STAT) },
                        update = update.notice,
                        onUpdateDetails = { updateShown = true },
                        onHideUpdate = vm::hideUpdate,
                        syncAttention = if (sync.needsAttention) {
                            sync.message ?: "синхронизация ждёт решения"
                        } else null,
                        onOpenSync = { goTo(Tab.CONFIG) },
                    )
                    Tab.LOG -> LogScreen(state, openNew, openEdit)
                    Tab.PLOT -> PlotScreen(state, openNew, openEdit)
                    Tab.STAT -> {
                        val report by vm.report.collectAsStateWithLifecycle()
                        ReportScreen(state, report, window, vm::setReportWindow, openEdit)
                    }
                    Tab.CONFIG -> ConfigScreen(
                        state = state,
                        busy = busy,
                        onSettings = vm::updateSettings,
                        actions = actions,
                        sync = sync,
                        syncActions = syncActions,
                        update = update,
                        updateActions = updateActions,
                    )
                }
            }
            AnimatedVisibility(
                visible = pager.targetPage <= Tab.LOG.ordinal,
                enter = if (animate) expandVertically() + fadeIn() else EnterTransition.None,
                exit = if (animate) shrinkVertically() + fadeOut() else ExitTransition.None,
            ) {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    TermButton(
                        "+ new log",
                        { openNew(state.today) },
                        Modifier
                            .widthIn(max = MAX_WIDTH)
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 8.dp)
                            .heightIn(min = 52.dp)
                            .testTag("new-log"),
                        kind = ButtonKind.PRIMARY,
                        size = 16.sp,
                    )
                }
            }
            TabBar(pager, goTo, badge = sync.needsAttention || update.notice != null)
        }

        val shown = route
        // Remembered so the editor keeps its content while sliding away.
        var lastRoute by remember { mutableStateOf(shown) }
        if (shown != null) lastRoute = shown
        AnimatedVisibility(
            visible = shown != null,
            enter = if (animate) {
                slideInVertically(tween(300, easing = FastOutSlowInEasing)) { it / 3 } + fadeIn(tween(220))
            } else EnterTransition.None,
            exit = if (animate) {
                slideOutVertically(tween(240, easing = FastOutSlowInEasing)) { it / 3 } + fadeOut(tween(200))
            } else ExitTransition.None,
        ) {
            val active = lastRoute ?: return@AnimatedVisibility
            key(active) {
                EditorScreen(
                    state = state,
                    entryId = EditorRoute.id(active),
                    initialDate = EditorRoute.date(active, state.today),
                    onSave = vm::save,
                    onDelete = vm::delete,
                    onOpenEntry = openEdit,
                    nowMinute = vm::nowMinute,
                    // A late callback must not close a form that was opened afterwards.
                    onClose = { if (route == active) route = null },
                )
            }
        }

        ToastHost(
            toast = toast,
            onShown = vm::toastShown,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = if (route != null) 76.dp else if (pager.targetPage <= Tab.LOG.ordinal) 128.dp else 66.dp),
        )
    }

    preview?.let { ImportDialog(it, sync.linked, vm::confirmImport, vm::cancelImport) }
    if (signInShown) {
        SyncSetupDialog(
            status = sync,
            onStart = { key -> vm.startSignIn(key, open) },
            onFinish = vm::finishSignIn,
            onOpenAppsPage = open,
            onDismiss = { signInShown = false },
        )
    }
    val question = sync.question
    if (questionShown && question != null) {
        SyncQuestionDialog(
            question = question,
            onAnswer = {
                questionShown = false
                vm.answerSync(it)
            },
            onDismiss = { questionShown = false },
        )
    }
    val release = update.available
    if (updateShown && release != null) {
        UpdateDialog(release, onDownload = open, onDismiss = { updateShown = false })
    }
    if (confirmDisconnect) {
        ConfirmDialog(
            title = "disconnect",
            message = "Отключить Dropbox? Записи на телефоне и файл в Dropbox останутся, но перестанут обновляться.",
            confirm = "отключить",
            onConfirm = {
                confirmDisconnect = false
                vm.disconnectDropbox()
            },
            onDismiss = { confirmDisconnect = false },
        )
    }
    passwordPurpose?.let { purpose ->
        PasswordDialog(
            purpose = purpose,
            onSubmit = { password ->
                passwordPurpose = null
                when (purpose) {
                    PasswordPurpose.ENABLE, PasswordPurpose.UNLOCK -> vm.usePassword(password)
                    PasswordPurpose.CHANGE -> vm.changePassword(password)
                    PasswordPurpose.FORGOT -> vm.startOver(password)
                }
            },
            onWithout = {
                passwordPurpose = null
                vm.startOver(null)
            },
            onDismiss = { passwordPurpose = null },
        )
    }
    if (confirmDecrypt) {
        ConfirmDialog(
            title = "decrypt",
            message = "Выключить шифрование? Файл в Dropbox станет читаемым для всех, у кого есть доступ к аккаунту. " +
                "Другие устройства переспросят, прежде чем писать в него.",
            confirm = "выключить",
            danger = true,
            onConfirm = {
                confirmDecrypt = false
                vm.removePassword()
            },
            onDismiss = { confirmDecrypt = false },
        )
    }
    if (confirmOverwrite) {
        ConfirmDialog(
            title = "overwrite",
            message = "Заменить файл в Dropbox данными этого телефона (${Fmt.records(state.data.entries.size)})? " +
                "Прежние версии файла Dropbox хранит в истории версий.",
            confirm = "заменить",
            danger = true,
            onConfirm = {
                confirmOverwrite = false
                vm.overwriteCloud()
            },
            onDismiss = { confirmOverwrite = false },
        )
    }
    backups?.let { BackupsDialog(it, vm::restoreBackup, vm::closeBackups) }
    if (confirmWipe) {
        WipeDialog(
            count = state.data.entries.size,
            synced = sync.linked,
            onConfirm = {
                confirmWipe = false
                vm.deleteAll()
            },
            onDismiss = { confirmWipe = false },
        )
    }
}

@Composable
private fun TabBar(pager: PagerState, onSelect: (Tab) -> Unit, badge: Boolean) {
    val c = Term.colors
    val haptic = rememberHaptic()
    Column(Modifier.fillMaxWidth().background(c.panel)) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(c.border))
        BoxWithConstraints(Modifier.fillMaxWidth().navigationBarsPadding()) {
            val width = maxWidth / Tab.entries.size
            val widthPx = with(LocalDensity.current) { width.toPx() }
            // Follows the finger while swiping between screens.
            Box(
                Modifier
                    .offset { IntOffset(((pager.currentPage + pager.currentPageOffsetFraction) * widthPx).toInt(), 0) }
                    .widthIn(min = width, max = width)
                    .height(58.dp)
                    .padding(horizontal = 6.dp, vertical = 5.dp)
                    .background(c.accent.copy(alpha = 0.13f), PanelShape)
                    .border(1.dp, c.accent.copy(alpha = 0.45f), PanelShape),
            )
            Row {
                Tab.entries.forEach { tab ->
                    val selected = pager.targetPage == tab.ordinal
                    Column(
                        Modifier
                            .weight(1f)
                            .height(58.dp)
                            .semantics { this.selected = selected }
                            .testTag("tab:${tab.label}")
                            .tappable {
                                haptic()
                                onSelect(tab)
                            },
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Row {
                            TText(tab.icon, color = if (selected) c.accent else c.faint, size = 13.sp, bold = true, maxLines = 1)
                            // Something on the settings screen wants attention.
                            if (badge && tab == Tab.CONFIG) {
                                TText("●", color = c.warn, size = 9.sp, modifier = Modifier.testTag("cfg-badge"))
                            }
                        }
                        TText(tab.label, color = if (selected) c.accent else c.dim, size = 11.sp, maxLines = 1)
                    }
                }
            }
        }
    }
}

@Composable
private fun ToastHost(toast: Toast?, onShown: (Long) -> Unit, modifier: Modifier = Modifier) {
    val c = Term.colors
    var last by remember { mutableStateOf(toast) }
    if (toast != null) last = toast
    LaunchedEffect(toast?.id) {
        val current = toast ?: return@LaunchedEffect
        delay(if (current.action != null || current.isError) 6000 else 3000)
        onShown(current.id)
    }
    AnimatedVisibility(
        visible = toast != null,
        modifier = modifier,
        enter = slideInVertically { it / 2 } + fadeIn(),
        exit = slideOutVertically { it / 2 } + fadeOut(),
    ) {
        val shown = last ?: return@AnimatedVisibility
        val color = if (shown.isError) c.err else c.accent
        Row(
            Modifier
                .widthIn(max = MAX_WIDTH)
                .fillMaxWidth()
                .padding(horizontal = 14.dp)
                .background(c.raised, PanelShape)
                .border(1.dp, color, PanelShape)
                .testTag("toast")
                .tappable { onShown(shown.id) }
                .heightIn(min = 48.dp)
                .padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TText("> ${shown.text}", color = if (shown.isError) c.err else c.text, size = 12.sp, modifier = Modifier.weight(1f))
            if (shown.action != null) {
                TermButton(
                    shown.action,
                    {
                        shown.onAction?.invoke()
                        onShown(shown.id)
                    },
                    size = 12.sp,
                )
            }
        }
    }
}

@Composable
private fun ImportDialog(
    preview: ImportPreview,
    synced: Boolean,
    onImport: (ImportMode, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val c = Term.colors
    val save = preview.save
    var settings by rememberSaveable { mutableStateOf(preview.currentCount == 0) }
    var confirmReplace by rememberSaveable { mutableStateOf(false) }
    if (confirmReplace) {
        ConfirmDialog(
            title = "replace",
            message = "Все текущие записи (${preview.currentCount}) будут заменены записями из файла " +
                "(${save.entries.size}). Копия текущих останется в локальных бэкапах." +
                if (synced) " Замена уйдёт и в Dropbox." else "",
            confirm = "заменить",
            danger = true,
            onConfirm = { onImport(ImportMode.REPLACE, settings) },
            onDismiss = { confirmReplace = false },
        )
        return
    }
    TermDialog("import", onDismiss) {
        TText("Файл прочитан:", bold = true)
        Spacer(Modifier.height(6.dp))
        TText("записей: ${save.entries.size}", size = 13.sp)
        if (save.entries.isNotEmpty()) {
            TText(
                "период: ${Fmt.fullDate(save.entries.first().date)} — ${Fmt.fullDate(save.entries.last().date)}",
                size = 13.sp,
            )
        }
        save.exportedAt?.let { TText("создан: ${it.replace('T', ' ')}", color = c.dim, size = 12.sp) }
        if (save.skipped > 0) {
            TText("[warn] повреждённых записей пропущено: ${save.skipped}", color = c.warn, size = 12.sp)
        }
        Spacer(Modifier.height(10.dp))
        TText("сейчас в приложении: ${preview.currentCount}", color = c.dim, size = 12.sp)
        TText(
            "merge добавит: ${preview.merge.added}, обновит: ${preview.merge.updated}",
            color = c.dim,
            size = 12.sp,
        )
        if (save.settings != null) {
            CheckLine("взять настройки из файла", settings, { settings = it })
        }
        Spacer(Modifier.height(8.dp))
        TermButton(
            "merge — объединить",
            { onImport(ImportMode.MERGE, settings) },
            Modifier.fillMaxWidth().testTag("merge"),
            kind = ButtonKind.PRIMARY,
        )
        Spacer(Modifier.height(8.dp))
        TermButton(
            "replace — заменить всё",
            {
                if (preview.currentCount == 0) onImport(ImportMode.REPLACE, settings) else confirmReplace = true
            },
            Modifier.fillMaxWidth().testTag("replace"),
            kind = ButtonKind.DANGER,
            enabled = save.entries.isNotEmpty(),
        )
        Spacer(Modifier.height(8.dp))
        TermButton("cancel", onDismiss, Modifier.fillMaxWidth())
    }
}

@Composable
private fun BackupsDialog(backups: List<BackupInfo>, onRestore: (String) -> Unit, onDismiss: () -> Unit) {
    val c = Term.colors
    var chosen by rememberSaveable { mutableStateOf<String?>(null) }
    val target = backups.firstOrNull { it.name == chosen }
    if (target != null) {
        ConfirmDialog(
            title = "restore",
            message = "Вернуть состояние от ${stamp(target.modified)} (${Fmt.records(target.count ?: 0)})? " +
                "Текущие записи заменятся, их копия тоже сохранится в бэкапах.",
            confirm = "вернуть",
            onConfirm = { onRestore(target.name) },
            onDismiss = { chosen = null },
        )
        return
    }
    TermDialog("ls backups/", onDismiss) {
        if (backups.isEmpty()) {
            TText("Пока пусто. Копия появится после первого изменения.", color = c.dim)
        }
        backups.forEach { backup ->
            val readable = backup.count != null
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = 3.dp)
                    .background(c.panel, PanelShape)
                    .tappable { if (readable) chosen = backup.name }
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    TText(stamp(backup.modified), bold = true, size = 12.sp)
                    TText(kindName(backup), color = if (backup.kind == BackupKind.AUTO) c.dim else c.warn, size = 11.sp)
                }
                TText(
                    backup.count?.let { Fmt.records(it) } ?: "повреждён",
                    color = if (readable) c.accent else c.err,
                    size = 12.sp,
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        TermButton("close", onDismiss, Modifier.fillMaxWidth())
    }
}

private fun kindName(backup: BackupInfo): String = when {
    backup.kind == BackupKind.AUTO -> "автокопия за день"
    backup.name.contains("before-import") -> "перед импортом"
    backup.name.contains("before-restore") -> "перед восстановлением"
    backup.name.contains("before-delete-all") -> "перед удалением всего"
    backup.name.contains("before-sync") -> "перед синхронизацией"
    else -> "страховочный"
}

/** Wiping everything asks to type the command, so it cannot happen by accident. */
@Composable
private fun WipeDialog(count: Int, synced: Boolean, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val c = Term.colors
    var typed by rememberSaveable { mutableStateOf("") }
    TermDialog("rm -rf", onDismiss, borderColor = c.err) {
        TText("Будут удалены все записи (${count}). Настройки останутся.", size = 14.sp)
        Spacer(Modifier.height(6.dp))
        TText("Копия сохранится в локальных бэкапах.", color = c.dim, size = 12.sp)
        if (synced) {
            Spacer(Modifier.height(6.dp))
            TText(
                "[warn] Dropbox подключён: удаление дойдёт и до облака с другими устройствами. " +
                    "Если записей много, синхронизация сначала переспросит.",
                color = c.warn,
                size = 12.sp,
            )
        }
        Spacer(Modifier.height(12.dp))
        TText("Для подтверждения набери  rm", size = 13.sp)
        Spacer(Modifier.height(6.dp))
        Row(
            Modifier.fillMaxWidth().background(c.panel, PanelShape).border(1.dp, c.border, PanelShape).padding(12.dp),
        ) {
            TText("$ ", color = c.err, size = 15.sp)
            BasicTextField(
                value = typed,
                onValueChange = { typed = it.take(10) },
                textStyle = monoStyle(c.text, 15.sp),
                cursorBrush = SolidColor(c.err),
                singleLine = true,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
                modifier = Modifier.weight(1f).testTag("wipe-input"),
            )
        }
        Spacer(Modifier.height(14.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TermButton("cancel", onDismiss, Modifier.weight(1f))
            TermButton(
                "удалить",
                onConfirm,
                Modifier.weight(1f).testTag("wipe-confirm"),
                kind = ButtonKind.DANGER,
                enabled = typed.trim().lowercase() == "rm",
            )
        }
    }
}
