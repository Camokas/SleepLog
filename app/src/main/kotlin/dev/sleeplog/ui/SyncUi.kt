package dev.sleeplog.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.sleeplog.core.Changes
import dev.sleeplog.data.SyncChoice
import dev.sleeplog.sync.Encryption
import dev.sleeplog.sync.SyncCrypto
import dev.sleeplog.sync.SyncOutcome
import dev.sleeplog.sync.SyncProblem
import dev.sleeplog.sync.SyncStatus
import dev.sleeplog.ui.kit.ButtonKind
import dev.sleeplog.ui.kit.CheckLine
import dev.sleeplog.ui.kit.Cursor
import dev.sleeplog.ui.kit.Panel
import dev.sleeplog.ui.kit.PanelShape
import dev.sleeplog.ui.kit.TText
import dev.sleeplog.ui.kit.Term
import dev.sleeplog.ui.kit.TermButton
import dev.sleeplog.ui.kit.TermDialog
import dev.sleeplog.ui.kit.monoStyle

class SyncActions(
    /** Opens the sign-in dialog. */
    val connect: () -> Unit,
    val cancelSignIn: () -> Unit,
    val syncNow: () -> Unit,
    val resolve: () -> Unit,
    val setAuto: (Boolean) -> Unit,
    val overwriteCloud: () -> Unit,
    val disconnect: () -> Unit,
    /** Opens the password dialog. */
    val password: (PasswordPurpose) -> Unit,
    val disableEncryption: () -> Unit,
    val encryptAgain: () -> Unit,
)

enum class PasswordPurpose { ENABLE, UNLOCK, CHANGE, FORGOT }

@Composable
fun SyncPanel(status: SyncStatus, actions: SyncActions) {
    val c = Term.colors
    Panel(
        "синхронизация · dropbox",
        trailing = if (status.linked) "подключён" else null,
        borderColor = if (status.needsAttention) c.warn else c.border,
        modifier = Modifier.testTag("sync-panel"),
    ) {
        when {
            !status.known -> TText("проверяю…", color = c.faint, size = 12.sp)
            !status.linked -> {
                TText(
                    "Копия лога в твоём Dropbox. Телефоны с одним аккаунтом объединяют записи.",
                    color = c.dim,
                    size = 12.sp,
                )
                Problem(status)
                Spacer(Modifier.height(10.dp))
                TermButton(
                    if (status.signingIn) "продолжить подключение" else "подключить Dropbox",
                    actions.connect,
                    Modifier.fillMaxWidth().testTag("dropbox-connect"),
                    kind = ButtonKind.PRIMARY,
                )
                if (status.signingIn) {
                    Spacer(Modifier.height(8.dp))
                    TermButton("отменить вход", actions.cancelSignIn, Modifier.fillMaxWidth(), size = 12.sp)
                }
            }
            else -> {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val line = when {
                        status.busy -> "синхронизирую "
                        status.lastSyncAt == null -> "ещё не синхронизировано"
                        else -> "✓ синхронизировано ${stamp(status.lastSyncAt)}"
                    }
                    TText(line, color = if (status.busy) c.accent else c.text, size = 12.sp, modifier = Modifier.testTag("sync-line"))
                    if (status.busy) Cursor()
                }
                Problem(status)
                if (status.question != null) {
                    Spacer(Modifier.height(8.dp))
                    TermButton("разобраться", actions.resolve, Modifier.fillMaxWidth().testTag("sync-resolve"), kind = ButtonKind.PRIMARY)
                }
                if (status.problem == SyncProblem.REAUTH) {
                    Spacer(Modifier.height(8.dp))
                    TermButton("подключить заново", actions.connect, Modifier.fillMaxWidth(), kind = ButtonKind.PRIMARY)
                }
                if (status.problem == SyncProblem.CLOUD_UNREADABLE) {
                    Spacer(Modifier.height(8.dp))
                    TermButton(
                        "перезаписать файл в Dropbox",
                        actions.overwriteCloud,
                        Modifier.fillMaxWidth(),
                        kind = ButtonKind.DANGER,
                        enabled = !status.busy,
                    )
                }
                Spacer(Modifier.height(10.dp))
                TermButton(
                    "sync ⇅ сейчас",
                    actions.syncNow,
                    Modifier.fillMaxWidth().testTag("sync-now"),
                    enabled = !status.busy,
                )
                CheckLine("сам: при открытии и после изменений", status.auto, actions.setAuto)
                EncryptionBlock(status, actions)
                Spacer(Modifier.height(12.dp))
                TermButton("отключить Dropbox", actions.disconnect, Modifier.fillMaxWidth(), size = 12.sp, enabled = !status.busy)
                Spacer(Modifier.height(8.dp))
                TText(
                    "# файл sleeplog-sync.json в папке приложения внутри Dropbox/Apps. " +
                        "Закрытое приложение ничего не синхронизирует.",
                    color = c.faint,
                    size = 11.sp,
                )
            }
        }
    }
}

/** The state of encryption and whatever can be done about it right now. */
@Composable
private fun EncryptionBlock(status: SyncStatus, actions: SyncActions) {
    val c = Term.colors
    val ready = !status.busy
    val (text, color) = when {
        status.needsPassword -> "шифрование: нужен пароль" to c.err
        status.encryption == Encryption.ON -> "шифрование: включено (AES-256)" to c.ok
        status.encryption == Encryption.ENABLING -> "шифрование: ещё не применено к файлу" to c.warn
        status.encryption == Encryption.DISABLING -> "шифрование: выключается" to c.warn
        else -> "шифрование: выключено" to c.dim
    }
    TText(text, color = color, size = 13.sp, modifier = Modifier.padding(vertical = 6.dp).testTag("encryption-line"))
    when {
        status.needsPassword -> {
            TermButton(
                "ввести пароль",
                { actions.password(PasswordPurpose.UNLOCK) },
                Modifier.fillMaxWidth().testTag("enter-password"),
                kind = ButtonKind.PRIMARY,
                enabled = ready,
            )
            Spacer(Modifier.height(8.dp))
            TermButton(
                "забыл пароль",
                { actions.password(PasswordPurpose.FORGOT) },
                Modifier.fillMaxWidth().testTag("forgot-password"),
                size = 12.sp,
                enabled = ready,
            )
            // Harmless if the file turns out to be encrypted: then the password is still asked for.
            if (status.encryption.sealsUploads) {
                Spacer(Modifier.height(8.dp))
                TermButton(
                    "не шифровать",
                    actions.disableEncryption,
                    Modifier.fillMaxWidth().testTag("no-encryption"),
                    size = 12.sp,
                    enabled = ready,
                )
            }
        }
        status.problem == SyncProblem.CLOUD_PLAINTEXT -> {
            TermButton(
                "зашифровать снова",
                actions.encryptAgain,
                Modifier.fillMaxWidth().testTag("encrypt-again"),
                kind = ButtonKind.PRIMARY,
                enabled = ready,
            )
            Spacer(Modifier.height(8.dp))
            TermButton("выключить шифрование", actions.disableEncryption, Modifier.fillMaxWidth(), size = 12.sp, enabled = ready)
        }
        status.encryption == Encryption.OFF -> TermButton(
            "включить шифрование",
            { actions.password(PasswordPurpose.ENABLE) },
            Modifier.fillMaxWidth().testTag("enable-encryption"),
            enabled = ready,
        )
        status.encryption.sealsUploads -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TermButton(
                "сменить пароль",
                { actions.password(PasswordPurpose.CHANGE) },
                Modifier.weight(1f).testTag("change-password"),
                size = 12.sp,
                enabled = ready,
            )
            TermButton(
                "выключить",
                actions.disableEncryption,
                Modifier.weight(1f).testTag("disable-encryption"),
                size = 12.sp,
                enabled = ready,
            )
        }
    }
}

@Composable
private fun Problem(status: SyncStatus) {
    val message = status.message ?: return
    val c = Term.colors
    val calm = status.problem == SyncProblem.OFFLINE || status.problem == null
    TText(
        "${if (calm) "[warn]" else "[err!]"} $message",
        color = if (calm) c.warn else c.err,
        size = 12.sp,
        modifier = Modifier.padding(top = 6.dp).testTag("sync-problem"),
    )
}

private const val APPS_PAGE = "https://www.dropbox.com/developers/apps"

/** Two steps, as in Obsidian's Remotely Save: open Dropbox, then paste the code it shows. */
@Composable
fun SyncSetupDialog(
    status: SyncStatus,
    onStart: (String) -> Unit,
    onFinish: (code: String, password: String) -> Unit,
    onOpenAppsPage: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val c = Term.colors
    var key by rememberSaveable { mutableStateOf(status.appKey) }
    var code by rememberSaveable { mutableStateOf("") }
    var help by rememberSaveable { mutableStateOf(status.appKey.isEmpty()) }
    // Passwords are deliberately not saved with the screen state.
    var password by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf("") }
    val passwordIssue = if (password.isEmpty() && repeat.isEmpty()) null else newPasswordIssue(password, repeat)
    val context = LocalContext.current

    TermDialog("dropbox auth", onDismiss) {
        TText("App key твоего Dropbox-приложения", color = c.dim, size = 12.sp)
        Spacer(Modifier.height(6.dp))
        Field(key, { key = it.trim().take(32) }, "вставь App key", "app-key")
        Spacer(Modifier.height(6.dp))
        TermButton(if (help) "скрыть инструкцию" else "где взять App key?", { help = !help }, Modifier.fillMaxWidth(), size = 12.sp)
        if (help) {
            Spacer(Modifier.height(6.dp))
            TText(
                "Один раз, 3 минуты:\n" +
                    "1. dropbox.com/developers/apps → Create app\n" +
                    "2. Scoped access → App folder → любое имя\n" +
                    "3. Permissions: включи files.content.read и files.content.write → Submit\n" +
                    "4. Settings → скопируй App key\n" +
                    "App secret не нужен.",
                color = c.dim,
                size = 12.sp,
            )
            Spacer(Modifier.height(6.dp))
            TermButton("открыть сайт Dropbox ↗", { onOpenAppsPage(APPS_PAGE) }, Modifier.fillMaxWidth(), size = 12.sp)
        }
        Spacer(Modifier.height(14.dp))
        TermButton(
            "1. открыть Dropbox ↗",
            { onStart(key) },
            Modifier.fillMaxWidth().testTag("auth-open"),
            kind = if (status.signingIn) ButtonKind.NORMAL else ButtonKind.PRIMARY,
            enabled = key.isNotEmpty() && !status.busy,
        )
        Spacer(Modifier.height(10.dp))
        TText("Разреши доступ, скопируй код и вставь сюда:", color = c.dim, size = 12.sp)
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Field(code, { code = it.trim().take(512) }, "код из браузера", "auth-code", Modifier.weight(1f))
            TermButton("paste", { clipboardText(context)?.let { code = it.trim().take(512) } }, size = 12.sp)
        }
        Spacer(Modifier.height(14.dp))
        TText("Пароль шифрования (по желанию)", color = c.dim, size = 12.sp)
        Spacer(Modifier.height(6.dp))
        PasswordFields(password, { password = it }, repeat, { repeat = it })
        TText(
            passwordIssue ?: "# с паролем файл в Dropbox читается только там, где он введён",
            color = if (passwordIssue != null) c.warn else c.faint,
            size = 11.sp,
            modifier = Modifier.padding(top = 4.dp),
        )
        if (status.message != null) {
            TText("[err!] ${status.message}", color = c.err, size = 12.sp, modifier = Modifier.padding(top = 8.dp))
        }
        Spacer(Modifier.height(10.dp))
        TermButton(
            if (status.busy) "подключаю…" else "2. подключить",
            { onFinish(code, password) },
            Modifier.fillMaxWidth().testTag("auth-finish"),
            kind = ButtonKind.PRIMARY,
            enabled = status.signingIn && code.isNotEmpty() && passwordIssue == null && !status.busy,
        )
        Spacer(Modifier.height(8.dp))
        TermButton("close", onDismiss, Modifier.fillMaxWidth())
    }
}

private fun newPasswordIssue(password: String, repeat: String): String? = when {
    password.length < SyncCrypto.MIN_PASSWORD -> "минимум ${SyncCrypto.MIN_PASSWORD} символов"
    password != repeat -> "пароли не совпадают"
    else -> null
}

/** Password entry, with a second field when a new password is being chosen. */
@Composable
private fun PasswordFields(
    password: String,
    onPassword: (String) -> Unit,
    repeat: String?,
    onRepeat: (String) -> Unit,
) {
    var visible by remember { mutableStateOf(false) }
    Field(password, { onPassword(it.take(128)) }, "пароль", "password", password = true, hidden = !visible)
    if (repeat != null) {
        Spacer(Modifier.height(6.dp))
        Field(repeat, { onRepeat(it.take(128)) }, "ещё раз", "password-repeat", password = true, hidden = !visible)
    }
    Spacer(Modifier.height(6.dp))
    TermButton(if (visible) "скрыть пароль" else "показать пароль", { visible = !visible }, Modifier.fillMaxWidth(), size = 12.sp)
}

/** Choosing, entering, changing or replacing the encryption password. */
@Composable
fun PasswordDialog(
    purpose: PasswordPurpose,
    onSubmit: (String) -> Unit,
    /** Only for a forgotten password: replace the cloud file without encryption. */
    onWithout: () -> Unit,
    onDismiss: () -> Unit,
) {
    val c = Term.colors
    var password by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf("") }
    val isNew = purpose != PasswordPurpose.UNLOCK
    val issue = when {
        isNew -> newPasswordIssue(password, repeat)
        password.length < SyncCrypto.MIN_PASSWORD -> "минимум ${SyncCrypto.MIN_PASSWORD} символов"
        else -> null
    }
    val (title, explanation, action) = when (purpose) {
        PasswordPurpose.ENABLE -> Triple(
            "encrypt",
            "Файл в Dropbox будет зашифрован. Если он уже зашифрован другим устройством — введи тот же пароль.",
            "включить",
        )
        PasswordPurpose.UNLOCK -> Triple("unlock", "Введи пароль, которым зашифрован файл в Dropbox.", "открыть")
        PasswordPurpose.CHANGE -> Triple("passwd", "Новый пароль. Другие устройства попросят ввести его.", "сменить")
        PasswordPurpose.FORGOT -> Triple(
            "reset",
            "Забытый пароль не восстановить. Файл в Dropbox заменится данными этого телефона; " +
                "то, что было только в нём, вернётся лишь с других устройств.",
            "заменить с новым паролем",
        )
    }
    TermDialog(title, onDismiss, borderColor = if (purpose == PasswordPurpose.FORGOT) c.err else c.accent) {
        TText(explanation, size = 13.sp)
        Spacer(Modifier.height(10.dp))
        PasswordFields(password, { password = it }, if (isNew) repeat else null, { repeat = it })
        if (password.isNotEmpty() && issue != null) {
            TText(issue, color = c.warn, size = 11.sp, modifier = Modifier.padding(top = 4.dp))
        }
        if (isNew) {
            Spacer(Modifier.height(10.dp))
            TText(
                "# Запомни пароль: без него файл не открыть. Записи на телефоне, экспорт и локальные " +
                    "бэкапы не шифруются. Прежние незашифрованные версии файла остаются в истории версий " +
                    "Dropbox. Всем устройствам нужна версия 1.2.0 или новее.",
                color = c.faint,
                size = 11.sp,
            )
        }
        Spacer(Modifier.height(12.dp))
        TermButton(
            action,
            { onSubmit(password) },
            Modifier.fillMaxWidth().testTag("password-submit"),
            kind = if (purpose == PasswordPurpose.FORGOT) ButtonKind.DANGER else ButtonKind.PRIMARY,
            enabled = issue == null,
        )
        if (purpose == PasswordPurpose.FORGOT) {
            Spacer(Modifier.height(8.dp))
            TermButton(
                "заменить без шифрования",
                onWithout,
                Modifier.fillMaxWidth().testTag("without-encryption"),
                kind = ButtonKind.DANGER,
                size = 12.sp,
            )
        }
        Spacer(Modifier.height(8.dp))
        TermButton("cancel", onDismiss, Modifier.fillMaxWidth())
    }
}

@Composable
private fun Field(
    value: String,
    onChange: (String) -> Unit,
    hint: String,
    tag: String,
    modifier: Modifier = Modifier,
    /** The keyboard must not learn or suggest it, even while it is shown. */
    password: Boolean = false,
    hidden: Boolean = false,
) {
    val c = Term.colors
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .background(c.panel, PanelShape)
            .border(1.dp, c.border, PanelShape)
            .padding(horizontal = 10.dp, vertical = 12.dp),
    ) {
        TText("$ ", color = c.accent, size = 13.sp)
        BasicTextField(
            value = value,
            onValueChange = onChange,
            textStyle = monoStyle(c.text, 13.sp),
            cursorBrush = SolidColor(c.accent),
            singleLine = true,
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false,
                keyboardType = if (password) KeyboardType.Password else KeyboardType.Ascii,
            ),
            visualTransformation = if (hidden) PasswordVisualTransformation() else VisualTransformation.None,
            modifier = Modifier.fillMaxWidth().testTag(tag).semantics { contentDescription = hint },
            decorationBox = { field ->
                if (value.isEmpty()) TText(hint, color = c.faint, size = 13.sp, maxLines = 1)
                field()
            },
        )
    }
}

private fun describe(changes: Changes): String = listOfNotNull(
    changes.added.takeIf { it > 0 }?.let { "добавится $it" },
    changes.changed.takeIf { it > 0 }?.let { "изменится $it" },
    changes.removed.takeIf { it > 0 }?.let { "удалится $it" },
).joinToString(", ").ifEmpty { "без изменений" }

/** Asked before a sync overwrites or removes more than half of the records on either side. */
@Composable
fun SyncQuestionDialog(
    question: SyncOutcome.NeedsConfirmation,
    onAnswer: (SyncChoice) -> Unit,
    onDismiss: () -> Unit,
) {
    val c = Term.colors
    TermDialog("sync: внимание", onDismiss, borderColor = c.warn) {
        TText("Синхронизация сильно меняет данные, поэтому пока ничего не тронуто.", size = 13.sp)
        Spacer(Modifier.height(10.dp))
        TText("если объединить как есть:", color = c.dim, size = 12.sp)
        TText("телефон: ${describe(question.local)}", size = 12.sp)
        TText("Dropbox: ${describe(question.cloud)}", size = 12.sp)
        Spacer(Modifier.height(12.dp))
        Choice("объединить как есть", "побеждает более поздняя правка", "choice-merge") { onAnswer(SyncChoice.MERGE) }
        Choice("прав телефон", "спорные записи — как на этом телефоне", "choice-phone") { onAnswer(SyncChoice.PHONE) }
        Choice("прав Dropbox", "спорные записи — как в облаке", "choice-cloud") { onAnswer(SyncChoice.CLOUD) }
        TText(
            "# Записи, которые есть только на одной стороне и не удалялись, сохранятся при любом выборе. " +
                "Копия телефона перед изменениями попадёт в локальные бэкапы.",
            color = c.faint,
            size = 11.sp,
        )
        Spacer(Modifier.height(10.dp))
        TermButton("не сейчас", onDismiss, Modifier.fillMaxWidth())
    }
}

@Composable
private fun Choice(label: String, hint: String, tag: String, onClick: () -> Unit) {
    Column(Modifier.padding(bottom = 10.dp)) {
        TermButton(label, onClick, Modifier.fillMaxWidth().testTag(tag))
        TText("# $hint", color = Term.colors.faint, size = 11.sp, modifier = Modifier.padding(top = 3.dp))
    }
}
