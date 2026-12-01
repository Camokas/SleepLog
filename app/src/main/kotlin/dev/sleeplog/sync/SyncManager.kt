package dev.sleeplog.sync

import android.content.SharedPreferences
import android.util.Log
import dev.sleeplog.core.Changes
import dev.sleeplog.core.Fmt
import dev.sleeplog.data.RepoState
import dev.sleeplog.data.SleepRepository
import dev.sleeplog.data.SyncChoice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Clock

data class SyncStatus(
    /** False until the stored keys have been looked at. */
    val known: Boolean = false,
    val linked: Boolean = false,
    /** A sign-in was started and waits for the code. */
    val signingIn: Boolean = false,
    val auto: Boolean = true,
    val busy: Boolean = false,
    val lastSyncAt: Long? = null,
    val problem: SyncProblem? = null,
    val message: String? = null,
    val question: SyncOutcome.NeedsConfirmation? = null,
    /** The App key to offer when signing in. */
    val appKey: String = "",
) {
    /** Something only the user can fix. Being offline is not. */
    val needsAttention: Boolean
        get() = linked && (question != null || problem == SyncProblem.REAUTH || problem == SyncProblem.CLOUD_UNREADABLE)
}

/**
 * Decides when to synchronise and reports how it went. There are no timers or background
 * jobs: a sync happens only when the app is opened, after a change, when it is being left
 * with a change still waiting, or when asked for.
 */
class SyncManager(
    private val repo: SleepRepository,
    private val client: DropboxClient,
    private val prefs: SharedPreferences,
    private val scope: CoroutineScope,
    private val clock: Clock,
    private val io: CoroutineDispatcher,
    private val builtInKey: String = "",
    private val debounceMillis: Long = 2_500,
) {
    private val engine = SyncEngine(repo, client, clock, io)
    private val mutex = Mutex()
    @Volatile
    private var pending: Job? = null
    @Volatile
    private var lastAttempt = 0L

    private val _status = MutableStateFlow(SyncStatus(auto = prefs.getBoolean(KEY_AUTO, true)))
    val status: StateFlow<SyncStatus> = _status.asStateFlow()

    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 4)
    /** Short messages worth showing, e.g. that records arrived from another device. */
    val events: SharedFlow<String> = _events.asSharedFlow()

    private val started: Job = scope.launch {
        // Reading the keys touches the Keystore, so it never happens on the main thread.
        val account = withContext(io) { client.account() }
        val linked = account?.refreshToken != null
        val at = if (linked) runCatching { ready(); repo.syncMark().at }.getOrNull() else null
        _status.update {
            it.copy(
                known = true,
                linked = linked,
                signingIn = account?.verifier != null,
                lastSyncAt = at,
                appKey = account?.appKey ?: prefs.getString(KEY_APP_KEY, null) ?: builtInKey,
            )
        }
    }

    // region account

    /** Returns the Dropbox page to open, or null after reporting why it cannot be opened. */
    suspend fun startSignIn(appKey: String): String? = guarded {
        val url = withContext(io) { client.startSignIn(appKey) }
        prefs.edit().putString(KEY_APP_KEY, appKey.trim()).apply()
        _status.update { it.copy(signingIn = true, appKey = appKey.trim(), problem = null, message = null) }
        url
    }

    /** True when the account is connected; the first sync starts right away. */
    suspend fun finishSignIn(code: String): Boolean {
        val connected = guarded {
            mutex.withLock {
                withContext(io) { client.finishSignIn(code) }
                ready()
                // A new connection knows nothing about what the cloud holds.
                repo.setSyncMark(null)
            }
            true
        } ?: false
        if (connected) {
            _status.update {
                it.copy(linked = true, signingIn = false, problem = null, message = null, question = null, lastSyncAt = null)
            }
            request()
        }
        return connected
    }

    fun cancelSignIn() {
        if (_status.value.linked) return
        scope.launch {
            guarded { withContext(io) { client.signOut() } }
            _status.update { it.copy(signingIn = false, problem = null, message = null) }
        }
    }

    /** Local records stay; the file in Dropbox stays. */
    fun disconnect() {
        pending?.cancel()
        scope.launch {
            guarded {
                mutex.withLock {
                    withContext(io) { client.signOut() }
                    ready()
                    repo.setSyncMark(null)
                }
            }
            _status.update {
                it.copy(
                    linked = false, signingIn = false, busy = false, lastSyncAt = null,
                    problem = null, message = null, question = null,
                )
            }
        }
    }

    // endregion

    // region triggers

    fun setAuto(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO, enabled).apply()
        _status.update { it.copy(auto = enabled) }
        if (enabled) request() else pending?.cancel()
    }

    /** The app came to the front. */
    fun onForeground() {
        scope.launch {
            started.join()
            val s = _status.value
            if (s.linked && s.auto && clock.millis() - lastAttempt >= FOREGROUND_GAP) run(null)
        }
    }

    /** Something was saved or deleted. Waits a moment so a burst of edits becomes one sync. */
    fun onLocalChange() {
        val s = _status.value
        if (!s.linked || !s.auto) return
        pending?.cancel()
        pending = scope.launch {
            delay(debounceMillis)
            pending = null
            run(null)
        }
    }

    /** The app is being left: send a waiting change now, while the process is still alive. */
    fun onBackground() {
        val waiting = pending ?: return
        if (!waiting.isActive) return
        waiting.cancel()
        pending = null
        request()
    }

    /** Sync once, now. */
    fun request() {
        scope.launch { run(null) }
    }

    fun answer(choice: SyncChoice) {
        val question = _status.value.question ?: return
        _status.update { it.copy(question = null) }
        scope.launch { run(SyncResolution(question.rev, choice)) }
    }

    fun overwriteCloud() {
        scope.launch {
            exclusive {
                engine.overwriteCloud()
                _events.emit("sync ✓  файл в Dropbox перезаписан")
            }
        }
    }

    // endregion

    private suspend fun run(resolution: SyncResolution?) {
        exclusive {
            // A sync that was waiting its turn must not repeat an unanswered question.
            when (val outcome = engine.sync(resolution)) {
                SyncOutcome.UpToDate -> _status.update { it.copy(question = null) }
                is SyncOutcome.Done -> {
                    _status.update { it.copy(question = null) }
                    if (!outcome.local.isEmpty) _events.emit("sync ✓  из Dropbox: ${describe(outcome.local)}")
                    else if (resolution != null) _events.emit("sync ✓  Dropbox обновлён")
                }
                is SyncOutcome.NeedsConfirmation -> _status.update {
                    it.copy(question = outcome, message = "нужно твоё решение: изменения слишком большие")
                }
            }
        }
    }

    /** One network operation at a time; every failure becomes a status line. */
    private suspend fun exclusive(block: suspend () -> Unit) {
        started.join()
        mutex.withLock {
            if (!_status.value.linked) return
            lastAttempt = clock.millis()
            _status.update { it.copy(busy = true, message = null, problem = null) }
            try {
                ready()
                block()
                val at = repo.syncMark().at
                _status.update { it.copy(lastSyncAt = at) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                report(e)
            } finally {
                _status.update { it.copy(busy = false) }
            }
        }
    }

    private suspend fun ready() {
        repo.load()
        val state = repo.state.first { it !is RepoState.Loading }
        if (state is RepoState.Failed) throw SyncException(SyncProblem.OTHER, state.message)
    }

    private suspend fun <T> guarded(block: suspend () -> T): T? {
        started.join()
        _status.update { it.copy(busy = true) }
        return try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            report(e)
            null
        } finally {
            _status.update { it.copy(busy = false) }
        }
    }

    private fun report(e: Exception) {
        // Messages never contain tokens: they are built from fixed text and error summaries.
        Log.w(TAG, "sync: ${e.message}")
        val problem = (e as? SyncException)?.problem ?: SyncProblem.OTHER
        val message = if (e is SyncException) e.message else "ошибка синхронизации: ${e.message ?: e.javaClass.simpleName}"
        _status.update { it.copy(problem = problem, message = message) }
    }

    private fun describe(changes: Changes): String = listOfNotNull(
        changes.added.takeIf { it > 0 }?.let { "+${Fmt.records(it)}" },
        changes.changed.takeIf { it > 0 }?.let { "изменено $it" },
        changes.removed.takeIf { it > 0 }?.let { "удалено $it" },
    ).joinToString(", ")

    private companion object {
        const val KEY_AUTO = "auto"
        const val KEY_APP_KEY = "appKey"
        const val FOREGROUND_GAP = 30_000L
        const val TAG = "sleeplog"
    }
}
