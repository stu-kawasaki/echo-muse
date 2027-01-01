package jp.nuits.echomuse.ui

import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.widget.FrameLayout
import android.widget.Toast
import jp.nuits.echomuse.R
import jp.nuits.echomuse.audio.WakeCuePlayer
import jp.nuits.echomuse.customwake.CountdownKind
import jp.nuits.echomuse.customwake.GuidedEnrollment
import jp.nuits.echomuse.customwake.GuidedStep
import jp.nuits.echomuse.customwake.MIN_HOUSEHOLD_SOUNDS
import jp.nuits.echomuse.customwake.Speaker
import jp.nuits.echomuse.customwake.SpeakerDraft
import jp.nuits.echomuse.customwake.WakeEngine
import jp.nuits.echomuse.service.ChatAction
import jp.nuits.echomuse.service.EchoMuseRuntime
import jp.nuits.echomuse.service.EchoMuseUiState
import jp.nuits.echomuse.service.Naming
import jp.nuits.echomuse.service.NamingKind
import jp.nuits.echomuse.service.NamingStep
import jp.nuits.echomuse.service.Turn
import jp.nuits.echomuse.service.WakeEnrollmentMode
import jp.nuits.echomuse.service.WakeEnrollmentRequest
import jp.nuits.echomuse.service.primaryCustomProfile
import jp.nuits.muse.protocol.CommandFailure
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Every full-screen conversation and recording: adding a voice, renaming, a new chat, and misheard words. */
internal class VoiceFlow(
    context: Context,
    private val scope: CoroutineScope,
    private val engine: WakeEngine,
    private val onOpenChanged: () -> Unit = {},
    private val onClosed: (Exit) -> Unit,
) : FrameLayout(context) {
    enum class Exit { BACK, VOICES, TRY, HOME }

    private val runtime = EchoMuseRuntime
    private val stage = StageView(context) { close() }
    private val silence = SilenceClock()
    private var job: Job? = null
    private var fromCall = false
    private var title = ""

    val isOpen get() = visibility == View.VISIBLE

    init {
        visibility = View.GONE
        addView(Backdrop(context), LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(stage, LayoutParams(Screen.W, Screen.H))
    }

    private fun str(id: Int, vararg args: Any): String = context.getString(id, *args)

    // ---------------------------------------------------------------- what can be started

    /** [startsOver] makes this the first voice of a new set. Nothing stored changes until its recording is complete. */
    fun addVoice(startsOver: Boolean) = open {
        if (startsOver) {
            title = str(R.string.stage_title_phrase)
            ask { choose ->
                Scene(
                    title, Turn.OFF, Disc.Icon(R.drawable.ic_disc_chat), str(R.string.stage_phrase_say),
                    str(R.string.stage_phrase_big), hint = str(R.string.stage_phrase_hint),
                    actions = listOf(StageAction(str(R.string.stage_phrase_done), go = true) { choose(0) }),
                )
            }
        }
        record(askVoiceName(startsOver), startsOver)
    }

    fun rename(speaker: Speaker, label: String) = open {
        title = str(R.string.stage_title_rename)
        var old = label
        while (true) {
            val name = askName(NamingKind.RENAME_VOICE, old, speaker.number)
            val choice = ask { choose ->
                Scene(
                    title, Turn.GOT, Disc.Initial(name), str(R.string.stage_rename_done), name = name,
                    hint = str(R.string.stage_rename_old, old),
                    actions = listOf(again { choose(0) }, StageAction(str(R.string.stage_finish), go = true) { choose(1) }),
                )
            }
            runtime.stopNaming()
            if (choice == 1) break
            old = name
        }
        close()
    }

    fun newChat() = open {
        title = str(R.string.stage_title_chat)
        while (true) {
            val name = askName(NamingKind.NEW_CHAT)
            fun decided(turn: Turn, say: String?, actions: List<StageAction>) = Scene(
                title, turn, Disc.Icon(R.drawable.ic_disc_chat), say, name = name,
                hint = str(R.string.stage_chat_note, str(R.string.chat_first_message)), actions = actions,
            )
            val choice = ask { choose ->
                decided(Turn.GOT, str(R.string.stage_name_decided), listOf(
                    again { choose(0) }, StageAction(str(R.string.stage_chat_create), go = true) { choose(1) },
                ))
            }
            runtime.stopNaming()
            if (choice == 0) continue
            stage.show(decided(Turn.WAIT, null, emptyList()))
            try {
                runtime.changeChat(runtime.state.value.pairedOwnerKey, name, ChatAction.CREATE_AND_SELECT)
            } catch (e: CommandFailure) {
                toast(e.message.orEmpty())
            }
            break
        }
        close()
    }

    /** What Muse started during a call with `wakeword.start_enrollment`. */
    fun continueFromCall(request: WakeEnrollmentRequest) {
        val profile = engine.store.takeIf { !it.loadFailed }?.library?.primaryCustomProfile()
        open(fromCall = true) {
            if (request.mode == WakeEnrollmentMode.SIMILAR_PHRASE) {
                if (profile != null) recordSimilar(profile.number, request.phrase)
                close()
            } else {
                val startsOver = request.mode == WakeEnrollmentMode.NEW || profile == null
                val given = request.memberName.trim()
                val taken = !startsOver && profile?.speakers.orEmpty().any { it.alias.equals(given, ignoreCase = true) }
                val name = if (given.isEmpty() || taken) askVoiceName(startsOver) else confirmVoiceName(given, startsOver)
                record(name, startsOver)
            }
        }
    }

    private fun open(fromCall: Boolean = false, block: suspend () -> Unit) {
        if (isOpen) return
        if (engine.store.loadFailed || !runtime.beginWakeTuning(allowWhenDisabled = true)) {
            toast(str(R.string.cw_unavailable))
            return onClosed(Exit.BACK)
        }
        this.fromCall = fromCall
        visibility = View.VISIBLE
        onOpenChanged()
        job = scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("EchoMuse", "Voice flow stopped after error: ${e.message}")
                toast(str(R.string.cw_save_failed))
                close()
            }
        }
    }

    /** Training goes on in the background. Everything else stops here. */
    fun close(exit: Exit = Exit.BACK) {
        if (!isOpen) return
        visibility = View.GONE
        job?.cancel()
        job = null
        runtime.stopNaming()
        runtime.clearFamilyTest()
        runtime.endWakeTuning()
        runtime.resumeTraining()
        scope.launch { engine.releaseAugmentResources() }
        onClosed(if (fromCall && exit != Exit.TRY) Exit.HOME else exit)
        onOpenChanged()
    }

    private fun toast(message: String) = Toast.makeText(context, message, Toast.LENGTH_LONG).show()

    private suspend fun ask(scene: (choose: (Int) -> Unit) -> Scene): Int {
        val answer = CompletableDeferred<Int>()
        stage.show(scene { answer.complete(it) })
        return answer.await()
    }

    // ---------------------------------------------------------------- names

    private fun again(run: () -> Unit) = StageAction(str(R.string.stage_again), face = true, width = 178, run = run)

    private suspend fun askVoiceName(startsOver: Boolean): String {
        while (true) {
            title = str(R.string.stage_title_add)
            val name = askName(NamingKind.ADD_VOICE, startsOver = startsOver)
            if (acceptVoiceName(name)) return name
        }
    }

    private suspend fun confirmVoiceName(name: String, startsOver: Boolean): String {
        title = str(R.string.stage_title_add)
        return if (acceptVoiceName(name)) name else askVoiceName(startsOver)
    }

    private suspend fun acceptVoiceName(name: String): Boolean {
        val choice = ask { choose ->
            Scene(
                title, Turn.GOT, Disc.Initial(name), str(R.string.stage_name_decided), name = name,
                hint = str(R.string.stage_add_ready), step = 0,
                actions = listOf(again { choose(0) }, StageAction(str(R.string.stage_add_record), go = true) { choose(1) }),
            )
        }
        runtime.stopNaming()
        return choice == 1
    }

    private suspend fun askName(
        kind: NamingKind, subject: String = "", speaker: Int? = null, startsOver: Boolean = false,
    ): String {
        while (true) {
            runtime.startNaming(kind, subject, speaker, startsOver)
            val naming = runtime.state.first { st ->
                val naming = st.naming ?: return@first true
                stage.show(namingScene(context, title, naming, st, silence))
                naming.step == NamingStep.DECIDED || naming.step == NamingStep.OFFLINE || naming.step == NamingStep.NO_NAME
            }.naming ?: throw CancellationException("Naming was closed")
            if (naming.step == NamingStep.DECIDED) return naming.name
            ask { choose -> namingStopped(context, title, naming) { choose(0) } }
        }
    }

    // ---------------------------------------------------------------- recording

    private suspend fun record(name: String, startsOver: Boolean) {
        runtime.pauseTraining()
        runtime.awaitCallClosed()
        title = str(R.string.stage_title_voice, name)
        val household = recordRoom()
        var draft = SpeakerDraft(alias = name)
        for (step in GuidedEnrollment.buildPlan(draft)) {
            val done = draft.clips.size + draft.talkClips.size
            when (step) {
                is GuidedStep.Countdown -> if (step.kind == CountdownKind.MOVE_FAR) {
                    WakeCuePlayer.playStepBack()
                    countDown(step.seconds, done) { str(R.string.stage_back_big) to str(R.string.stage_back_hint) }
                }
                is GuidedStep.RecordNear -> {
                    val take = Take(step.index, step.total, done, str(R.string.stage_near_big))
                    if (step.index == 1) countDown(3, done) { take.big to str(R.string.stage_near_hint) }
                    draft = draft.appendUtterance(capture(take, endsEarly = true) { at, onStart ->
                        engine.recordUtterance(startedAtElapsedMs = at, onStart = onStart)
                    })
                }
                is GuidedStep.RecordFar -> {
                    val take = Take(step.index, step.total, done, str(R.string.stage_far_big))
                    draft = draft.appendUtterance(capture(take, endsEarly = true) { at, onStart ->
                        engine.recordUtterance(startedAtElapsedMs = at, onStart = onStart)
                    })
                }
                is GuidedStep.RecordTalk -> {
                    val last = step.index == step.total
                    val take = Take(
                        step.index, step.total, done,
                        str(if (step.index % 2 == 1) R.string.stage_read_1 else R.string.stage_read_2),
                        hint = str(R.string.stage_read_hint),
                        next = str(if (last) R.string.stage_recording_over else R.string.stage_read_next),
                    )
                    countDown(3, done) { take.big to str(R.string.stage_read_wait) }
                    draft = draft.appendTalkClip(capture(take) { at, onStart ->
                        engine.recordNegativeClip(startedAtElapsedMs = at, onStart = onStart)
                    })
                }
            }
        }
        val profile = withContext(Dispatchers.IO) {
            val target = engine.store.library.primaryCustomProfile()
            if (startsOver || target == null) {
                engine.commitNewProfile(str(R.string.cw_custom_label), draft, household, replaceExisting = true)
                    .also { runtime.clearCustomTrainedSignature() }
            } else {
                engine.commitAddedSpeaker(target.number, draft, household)
            }
        }
        train(profile.number, name)
    }

    private inner class Take(
        val index: Int, val total: Int, val done: Int, val big: String,
        val hint: String = str(R.string.stage_take_hint),
        val next: String = str(R.string.stage_take_next),
        val step: Int? = 1,
    ) {
        fun scene(
            turn: Turn, hint: String, say: String? = null, got: Int = 0, actions: List<StageAction> = emptyList(),
        ) = Scene(
            title, turn, Disc.Take(index, total), say, big, hint = hint, step = step, fill = (done + got) / TAKES,
            actions = actions,
        )
    }

    /** Only the first set of voices needs the sound of the room. */
    private suspend fun recordRoom(): List<String> {
        val needed = MIN_HOUSEHOLD_SOUNDS - engine.store.library.householdSounds.size
        val clips = mutableListOf<String>()
        while (clips.size < needed) {
            awaitMicrophone(0)
            clips.clear()
            val seconds = needed * ROOM_CLIP_SECONDS
            try {
                coroutineScope {
                    val clock = launch {
                        val countdown = Countdown.of(seconds)
                        for (left in seconds downTo 1) {
                            stage.show(Scene(
                                title, Turn.COUNT, Disc.Seconds(left, str(R.string.stage_seconds)), str(R.string.stage_room_say),
                                str(R.string.stage_room_big), hint = str(R.string.stage_room_hint, seconds), step = 1, fill = 0f,
                                countdown = countdown,
                            ))
                            delay(countdown.leftMs() - (left - 1) * 1000L)
                        }
                    }
                    repeat(needed) { clips += engine.recordNegativeClip() }
                    clock.cancel()
                }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                Log.w("EchoMuse", "Room sound was not recorded: ${e.message}")
                clips.clear()
                delay(500L)
            }
        }
        if (needed > 0) WakeCuePlayer.playCapturedOk()
        return clips
    }

    private suspend fun countDown(seconds: Int, done: Int, step: Int? = 1, words: () -> Pair<String, String>) {
        awaitMicrophone(done, step)
        val countdown = Countdown.of(seconds)
        val (big, hint) = words()
        for (left in seconds downTo 1) {
            stage.show(Scene(
                title, Turn.COUNT, Disc.Seconds(left, str(R.string.stage_seconds)), null, big, hint = hint,
                step = step, fill = done / TAKES, countdown = countdown,
            ))
            WakeCuePlayer.playTick()
            delay(countdown.leftMs() - (left - 1) * 1000L)
        }
    }

    /** Records once, and asks again on its own when nothing was heard. */
    private suspend fun <T> capture(
        take: Take,
        endsEarly: Boolean = false,
        record: suspend (startedAtMs: Long, onStart: () -> Unit) -> T,
    ): T {
        var misses = 0
        while (true) {
            if (awaitMicrophone(take.done, take.step)) countDown(3, take.done, take.step) { take.big to take.hint }
            val cueAt = SystemClock.elapsedRealtime()
            WakeCuePlayer.playStartRecord()
            if (isOpen) stage.show(take.scene(Turn.GO, take.hint))
            val value = try {
                coroutineScope {
                    val watch = launch { if (endsEarly) watchVoice(take) }
                    try {
                        record(cueAt) {}
                    } finally {
                        watch.cancel()
                    }
                }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                Log.w("EchoMuse", "Nothing was recorded: ${e.message}")
                null
            }
            if (value != null) {
                stage.show(take.scene(Turn.GOT, take.next, got = 1))
                WakeCuePlayer.playCapturedOk()
                delay(GOT_MS)
                return value
            }
            if (runtime.state.value.hardwareMicMuted) continue
            WakeCuePlayer.playRetry()
            if (++misses > GuidedEnrollment.MAX_AUTO_RETRIES_PER_STEP) {
                misses = 0
                ask { choose ->
                    Scene(
                        title, Turn.MISSED, Disc.Take(take.index, take.total), str(R.string.stage_stopped_say),
                        str(R.string.stage_stopped_big),
                        hint = if (take.done > 0) str(R.string.stage_stopped_hint, take.done) else "",
                        step = take.step, fill = take.done / TAKES,
                        actions = listOf(StageAction(str(R.string.cw_rec_resume), go = true) { choose(0) }),
                    )
                }
                countDown(3, take.done, take.step) { take.big to take.hint }
            } else {
                stage.show(take.scene(Turn.MISSED, str(R.string.stage_take_retry)))
                delay(MISSED_MS)
            }
        }
    }

    /** The recording has a fixed length. Once the voice has ended, the user's turn is over. */
    private suspend fun watchVoice(take: Take) {
        val voice = VoiceEnd()
        var ended = false
        var seq = runtime.wakeLiveTelemetry.value.seq
        runtime.wakeLiveTelemetry.collect { t ->
            if (t.seq <= seq) return@collect
            seq = t.seq
            val now = voice.feed(t.micRms, SystemClock.elapsedRealtime())
            if (now != ended) {
                ended = now
                stage.show(take.scene(if (ended) Turn.WAIT else Turn.GO, if (ended) take.next else take.hint))
            }
        }
    }

    /** Returns true if the user had to turn the microphone on first. */
    private suspend fun awaitMicrophone(done: Int, step: Int? = 1): Boolean {
        if (!runtime.state.value.hardwareMicMuted) return false
        stage.show(mutedScene(context, title, step, done / TAKES))
        runtime.state.first { !it.hardwareMicMuted }
        return true
    }

    private suspend fun recordSimilar(modelNumber: Int, phrase: String) {
        runtime.pauseTraining()
        runtime.awaitCallClosed()
        title = str(R.string.cw_similar_title)
        val take = Take(
            1, 1, 0, if (phrase.isBlank()) str(R.string.stage_similar_any) else str(R.string.stage_similar_big, phrase),
            next = str(R.string.stage_recording_over), step = null,
        )
        countDown(3, 0, step = null) { take.big to str(R.string.stage_similar_wait) }
        val clip = capture(take) { at, onStart -> engine.recordNegativeClip(startedAtElapsedMs = at, onStart = onStart) }
        withContext(Dispatchers.IO) { engine.appendSimilarPhrase(modelNumber, clip) }
        runtime.trainInBackground(modelNumber)
    }

    // ---------------------------------------------------------------- training

    private suspend fun train(modelNumber: Int, name: String) {
        while (true) {
            runtime.trainInBackground(modelNumber, select = true)
            val result = runtime.state.first { st ->
                st.trainingPercent?.let { percent ->
                    stage.show(Scene(
                        title, Turn.TRAIN, Disc.Percent(percent), big = str(R.string.stage_train_big),
                        hint = str(R.string.stage_train_hint), step = 2, fill = percent / 100f, percent = percent,
                    ))
                }
                st.trainingPercent == null
            }
            if (!result.trainingFailed) break
            WakeCuePlayer.playRetry()
            val choice = ask { choose ->
                Scene(
                    title, Turn.BAD, Disc.Icon(R.drawable.ic_alert), str(R.string.stage_train_failed_say),
                    str(R.string.stage_train_failed_big), hint = str(R.string.stage_train_failed_hint), step = 2, fill = 0f,
                    actions = listOf(
                        StageAction(str(R.string.cw_later_btn), width = 150) { choose(0) },
                        StageAction(str(R.string.stage_train_retry), go = true) { choose(1) },
                    ),
                )
            }
            if (choice == 0) return close(Exit.VOICES)
        }
        scope.launch { WakeCuePlayer.playComplete() }
        val choice = ask { choose ->
            Scene(
                str(R.string.stage_title_add), Turn.GOT, Disc.Initial(name), str(R.string.stage_added_say), name = name,
                hint = str(R.string.stage_added_hint), step = 3,
                actions = listOf(
                    StageAction(str(R.string.stage_added_try), width = 200) { choose(0) },
                    StageAction(str(R.string.stage_finish), go = true) { choose(1) },
                ),
            )
        }
        close(if (choice == 0) Exit.TRY else Exit.VOICES)
    }

    private companion object {
        const val TAKES = 10f
        const val ROOM_CLIP_SECONDS = 4
        const val GOT_MS = 800L
        const val MISSED_MS = 1_000L
    }
}

/** Keeps the end of the silence countdown steady while the seconds arrive one by one. */
internal class SilenceClock {
    private var running: Countdown? = null
    private var lastSeconds = 0

    fun reset() {
        running = null
        lastSeconds = 0
    }

    fun of(turn: Turn, seconds: Int): Countdown? {
        if (turn != Turn.LAST) {
            reset()
            return null
        }
        if (running == null || seconds > lastSeconds) {
            running = Countdown.of(seconds, TOTAL_SECONDS)
        }
        lastSeconds = seconds
        return running
    }

    private companion object {
        const val TOTAL_SECONDS = 5
    }
}

/** Tells when a short utterance has ended, from the loudness of the microphone. */
internal class VoiceEnd {
    private var startedAt = 0L
    private var lastAt = 0L
    private var samples = 0
    private var floor = 0f
    private var spokenMs = 0L
    private var quietMs = 0L
    private var heard = false
    private var ended = false

    fun feed(rms: Int, atMs: Long): Boolean {
        val raw = rms.toFloat()
        if (startedAt == 0L) startedAt = atMs
        val dt = (atMs - lastAt).coerceIn(10L, 120L)
        lastAt = atMs
        if (atMs - startedAt < 180L && samples < 4) {
            val level = raw.coerceIn(80f, 600f)
            floor = if (samples == 0) level else floor * .65f + level * .35f
            samples++
        } else if (!heard && raw < floor * 1.4f) {
            floor = floor * .96f + raw.coerceIn(60f, 500f) * .04f
        }
        val loud = maxOf(280f, floor * 2.25f).coerceAtMost(1400f)
        val quiet = maxOf(210f, floor * 1.55f).coerceAtMost(900f)
        if (raw >= loud) {
            spokenMs += dt
            quietMs = 0L
            if (spokenMs >= 220L) heard = true
            ended = false
        } else if (heard && raw <= quiet) {
            quietMs += dt
            if (quietMs >= 340L) ended = true
        } else if (!heard) {
            // A click or a tap must not count as a voice.
            spokenMs = (spokenMs - dt).coerceAtLeast(0L)
        }
        return ended
    }
}

internal fun mutedScene(context: Context, title: String, step: Int?, fill: Float) = Scene(
    title, Turn.WARN, Disc.Icon(R.drawable.ic_disc_muted), context.getString(R.string.standby_mic_off),
    context.getString(R.string.stage_muted_big), hint = context.getString(R.string.stage_muted_hint), step = step, fill = fill,
)

/** The moments of the conversation in which Muse asks for a name. */
internal fun namingScene(context: Context, title: String, naming: Naming, st: EchoMuseUiState, silence: SilenceClock): Scene {
    fun str(id: Int, vararg args: Any) = context.getString(id, *args)
    val turn = naming.turn(st)
    val countdown = silence.of(turn, st.hangupSeconds)
    val step = if (naming.kind == NamingKind.ADD_VOICE) 0 else null
    if (turn == Turn.WARN) return mutedScene(context, title, step, .1f)
    if (naming.step == NamingStep.CONNECTING) {
        val about = when (naming.kind) {
            NamingKind.ADD_VOICE -> R.string.stage_connect_add
            NamingKind.RENAME_VOICE -> R.string.stage_connect_rename
            NamingKind.NEW_CHAT -> R.string.stage_connect_chat
        }
        return Scene(
            title, turn, Disc.Face(Disc.Look.DIMMED), big = str(R.string.stage_connect_big),
            hint = str(about) + "\n" + str(R.string.stage_wait_for_mic), step = step, fill = .1f,
        )
    }
    val question = when {
        naming.duplicate.isNotEmpty() -> str(R.string.stage_duplicate_big, naming.duplicate)
        naming.kind == NamingKind.ADD_VOICE -> str(R.string.stage_question_add)
        naming.kind == NamingKind.RENAME_VOICE -> str(R.string.stage_question_rename, naming.subject)
        else -> str(R.string.stage_question_chat)
    }
    val hint = when (turn) {
        Turn.LAST -> str(R.string.stage_last_hint)
        Turn.GO -> when {
            naming.duplicate.isNotEmpty() -> str(R.string.stage_duplicate_hint)
            naming.kind == NamingKind.ADD_VOICE -> str(R.string.stage_example_add)
            naming.kind == NamingKind.RENAME_VOICE -> str(R.string.stage_example_rename)
            else -> str(R.string.stage_example_chat)
        }
        Turn.THINK -> ""
        else -> str(R.string.stage_wait_for_mic)
    }
    return Scene(
        title, turn, Disc.Face(), big = question, hint = hint,
        alert = if (turn == Turn.LAST) str(R.string.call_ends_in, st.hangupSeconds) else "", step = step,
        fill = when (turn) {
            Turn.GO, Turn.LAST -> .5f
            Turn.THINK -> .8f
            else -> .3f
        },
        countdown = countdown,
    )
}

internal fun namingStopped(context: Context, title: String, naming: Naming, retry: () -> Unit): Scene {
    val offline = naming.step == NamingStep.OFFLINE
    fun pick(a: Int, b: Int) = context.getString(if (offline) a else b)
    return Scene(
        title, Turn.WARN, Disc.Face(if (offline) Disc.Look.GRAY else Disc.Look.DIMMED),
        pick(R.string.stage_offline_say, R.string.stage_no_name_say), pick(R.string.stage_offline_big, R.string.stage_no_name_big),
        hint = pick(R.string.stage_offline_hint, R.string.stage_no_name_hint),
        step = if (naming.kind == NamingKind.ADD_VOICE) 0 else null, fill = if (offline) .1f else .5f,
        actions = listOf(StageAction(context.getString(R.string.stage_reconnect), go = true, face = !offline, run = retry)),
    )
}
