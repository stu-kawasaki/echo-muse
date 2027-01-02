package jp.nuits.echomuse.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import jp.nuits.echomuse.R
import jp.nuits.echomuse.audio.WakeCuePlayer
import jp.nuits.echomuse.customwake.Speaker
import jp.nuits.echomuse.customwake.WakeEngine
import jp.nuits.echomuse.customwake.WakeProfile
import jp.nuits.echomuse.customwake.WakeSensitivity
import jp.nuits.echomuse.service.ChatAction
import jp.nuits.echomuse.service.ChatTargets
import jp.nuits.echomuse.service.EchoMuseRuntime
import jp.nuits.echomuse.service.EchoMuseUiState
import jp.nuits.echomuse.service.HomeEntry
import jp.nuits.echomuse.service.Turn
import jp.nuits.echomuse.service.primaryCustomProfile
import jp.nuits.muse.protocol.CommandFailure
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The settings: three tabs at the top and the values below. Pages opened from a tab use the whole screen. No page scrolls. */
internal class SettingsView(
    context: Context,
    private val scope: CoroutineScope,
    private val engine: WakeEngine,
    private val flow: () -> VoiceFlow,
    private val enterToken: () -> Unit,
    private val onOpenChanged: () -> Unit = {},
) : FrameLayout(context) {
    enum class Page(val parent: Page? = null) {
        TALK, WAKE, LINK, DEVICE, TRY(WAKE), VOICES(WAKE), PAIR(LINK), TOKEN(LINK);

        val menu: Page get() = parent ?: this
    }

    private val runtime = EchoMuseRuntime
    /** One at a time, so that quick taps are stored in their order. */
    private val writing = Dispatchers.IO.limitedParallelism(1)
    private val menu = FrameLayout(context)
    private val body = FrameLayout(context)
    private val dialogs = FrameLayout(context).apply { visibility = View.GONE }
    private var page = Page.TALK
    private var menuKey: Any? = null
    private var pageKey: Any? = null
    private var chatPage = 0
    private var voicePage = 0
    private var selectedVoice: Int? = null
    private var pairingStarted = false
    private var paired = false
    private var listening: Job? = null
    private var progress: TextView? = null

    val isOpen get() = visibility == View.VISIBLE
    val isPairing get() = isOpen && page == Page.PAIR

    init {
        visibility = View.GONE
        isClickable = true
        addView(Backdrop(context), LayoutParams(MATCH_PARENT, MATCH_PARENT))
        addView(menu, LayoutParams(Screen.W, Screen.H))
        addView(body, LayoutParams(Screen.W, Screen.H))
        addView(dialogs, LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    private fun str(id: Int, vararg args: Any): String = context.getString(id, *args)

    // ---------------------------------------------------------------- opening and closing

    fun open(next: Page = Page.TALK) {
        val wasOpen = isOpen
        visibility = View.VISIBLE
        if (!wasOpen) onOpenChanged()
        go(next)
    }

    fun close() {
        if (!isOpen) return
        leave()
        dismissDialog()
        visibility = View.GONE
        onOpenChanged()
    }

    fun back() {
        when {
            dialogs.visibility == View.VISIBLE -> dismissDialog()
            page.parent != null -> go(page.menu)
            else -> close()
        }
    }

    /** Listening for a test must not go on while another app is in front. */
    fun pause() {
        if (isOpen && page == Page.TRY) go(Page.WAKE)
    }

    fun showPaired() {
        paired = true
        refresh()
    }

    private fun go(next: Page) {
        leave()
        if (next == Page.TRY && !runtime.beginWakeTuning(allowWhenDisabled = true)) {
            toast(str(R.string.cw_unavailable))
            return go(Page.WAKE)
        }
        page = next
        if (next != Page.VOICES) selectedVoice = null
        refresh()
    }

    private fun leave() {
        if (page == Page.TRY && listening != null) {
            listening?.cancel()
            listening = null
            runtime.clearFamilyTest()
            runtime.endWakeTuning()
        }
        if (page == Page.PAIR) {
            if (runtime.state.value.pairingWindowOpen) runtime.stopBlePairing()
            pairingStarted = false
            paired = false
        }
    }

    private fun toast(message: String) = Toast.makeText(context, message, Toast.LENGTH_LONG).show()

    private fun refresh() = render(runtime.state.value)

    /** Writes to the stored voices off the main thread, then shows the result. */
    private fun change(write: () -> Unit) {
        scope.launch {
            try {
                withContext(writing) { write() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("EchoMuse", "Wake-word data was not saved: ${e.message}")
                toast(str(R.string.cw_save_failed))
            }
            refresh()
        }
    }

    // ---------------------------------------------------------------- drawing

    private fun profile(): WakeProfile? = engine.store.takeIf { !it.loadFailed }?.library?.primaryCustomProfile()
    private fun active(): WakeProfile? = engine.store.takeIf { !it.loadFailed }?.library?.active
    private fun sensitivity() = Sensitivity.of(active(), runtime.getStandardWakeThreshold())
    private fun readout(cutoff: Int) = String.format(Locale.ROOT, "%.2f", cutoff / 100f)
    private fun chatLabel(key: String?) = when (key) {
        null -> str(R.string.settings_chat_load_error)
        ChatTargets.MAIN -> str(R.string.chat_main)
        else -> key
    }

    fun render(st: EchoMuseUiState) {
        if (!isOpen) return
        val library = if (engine.store.loadFailed) null else engine.store.library
        val common = listOf(
            st.chats, st.videoCallEnabled, st.wakeDataError, st.canTalkWithMuse, st.linkStatusText, library,
            st.wakeWordEnabled, runtime.getStandardWakeThreshold(),
        )
        val nextMenu = listOf(page.menu) + common
        menu.visibility = if (page.parent == null) View.VISIBLE else View.GONE
        if (nextMenu != menuKey) {
            menuKey = nextMenu
            menu.removeAllViews()
            buildMenu(st)
        }
        val activeProfile = active()
        val nextPage = if (page == Page.TRY) {
            listOf(page, activeProfile?.number, activeProfile?.model?.weightsIdentity, activeProfile?.recommendedThreshold)
        } else common + listOf(
            page, chatPage, voicePage, selectedVoice, st.callLimitMinutes, st.trainingPercent != null, st.trainingFailed,
            st.hasSdkToken, st.bleName, MuseFace.bitmap, pairingStarted, paired,
            if (page == Page.PAIR) listOf(st.pairingWindowOpen, st.pairingRemainingSec, st.pairingStatusText) else null,
        )
        if (nextPage != pageKey || (page == Page.TRY && listening == null)) {
            pageKey = nextPage
            progress = null
            body.removeAllViews()
            when (page) {
                Page.TALK -> body.buildTalk(st)
                Page.WAKE -> body.buildWake(st)
                Page.LINK -> body.buildLink(st)
                Page.DEVICE -> body.buildDevice()
                Page.TRY -> body.buildTry()
                Page.VOICES -> body.buildVoices(st)
                Page.PAIR -> body.buildPairing(st)
                Page.TOKEN -> body.buildToken()
            }
        }
        st.trainingPercent?.let { progress?.text = str(R.string.settings_training_percent, it) }
    }

    private fun buildMenu(st: EchoMuseUiState) {
        menu.place(context.roundButton(R.drawable.ic_close, str(R.string.cd_close)) { close() }, 24, 12, 54, 54)
        menu.place(context.text(str(R.string.settings_title), 26, bold = true).fit(110), 92, 12, 110, 54)
        val separator = str(R.string.settings_separator)
        val sens = sensitivity().preset.let {
            str(when (it) {
                0 -> R.string.cw_sens_low
                1 -> R.string.cw_sens_default
                2 -> R.string.cw_sens_high
                else -> R.string.cw_sens_adjusted
            })
        }
        val word = str(if (active() != null) R.string.cw_custom_label else R.string.wake_default)
        listOf(
            Triple(Page.TALK, R.drawable.ic_chat, str(R.string.settings_group_chat)) to
                chatLabel(st.chats?.selected) + separator +
                str(if (st.videoCallEnabled) R.string.settings_mode_video else R.string.settings_mode_voice),
            Triple(Page.WAKE, R.drawable.ic_wave, str(R.string.settings_group_wake)) to
                if (st.wakeDataError) str(R.string.settings_wake_stopped) else word + separator + sens,
            Triple(Page.LINK, R.drawable.ic_link, str(R.string.settings_group_link)) to
                if (st.canTalkWithMuse) str(R.string.settings_linked) else st.linkStatusText,
            Triple(Page.DEVICE, R.drawable.ic_gear, str(R.string.settings_group_device)) to "",
        ).forEachIndexed { i, (item, summary) ->
            val (target, image, name) = item
            val (x, w) = TABS[i]
            val on = page.menu == target
            val warn = (target == Page.WAKE && st.wakeDataError) || (target == Page.LINK && !st.canTalkWithMuse)
            val row = FrameLayout(context).apply {
                background = if (on) shape(0x24FFFFFF, 24f, 0x38FFFFFF) else shape(0, 24f)
                place(context.icon(image, if (warn) Tone.amber else if (on) Tone.mint else Tone.text2), (w - 28) / 2, 7, 28, 28)
                place(context.text(name, 18, if (on) Color.WHITE else Tone.text2, bold = true, gravity = Gravity.CENTER).fit(w - 8), 4, 38, w - 8, 26)
                isSelected = on
                contentDescription = "$name $summary".trim()
                setOnClickListener { go(target) }
            }
            menu.place(row, x, 72, w, 70)
            // The tabs have no room for the values, so the header shows those of the open one.
            if (on && summary.isNotEmpty()) menu.place(
                context.text(summary, 18, if (warn) Tone.amber else Tone.text2, gravity = Gravity.END or Gravity.CENTER_VERTICAL), 212, 12, 244, 54,
            )
        }
    }

    private fun FrameLayout.tile(
        x: Int, y: Int, w: Int, h: Int, title: String = "", note: String = "", noteColor: Int = Tone.text3,
        content: FrameLayout.() -> Unit,
    ) {
        val tile = FrameLayout(context).apply { background = shape(0x8F0D1937.toInt(), 32f, Tone.edge) }
        if (title.isNotEmpty()) tile.place(context.text(title, 19, Tone.text2, bold = true).fit(w - 44), 22, if (h < 130) 14 else 18, w - 44, 30)
        if (note.isNotEmpty()) {
            tile.place(context.text(note, 17, noteColor, gravity = Gravity.END or Gravity.CENTER_VERTICAL).fit(w - 130), 110, 20, w - 130, 26)
        }
        tile.content()
        place(tile, x, y, w, h)
    }

    /** [noteWidth] is what the page shows to the right of the title. */
    private fun FrameLayout.header(title: String, noteWidth: Int = 0) {
        val row = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(context.roundButton(R.drawable.ic_back, str(R.string.cw_back_cd)) { back() }, LinearLayout.LayoutParams(54, 54))
            addView(context.text(title, 26, bold = true).fit(358 - noteWidth), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = 14 })
        }
        place(row, 24, 12, 432 - noteWidth, 54)
    }

    private fun FrameLayout.headerNote(value: String, color: Int = Tone.text2) =
        context.text(value, 18, color, gravity = Gravity.END or Gravity.CENTER_VERTICAL).fit(NOTE_W - 8).also { place(it, 456 - NOTE_W, 12, NOTE_W, 54) }

    private fun option(height: Int, selected: Boolean, action: (() -> Unit)?) = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        background = shape(if (selected) Tone.mint else Tone.glass, height / 2f)
        setPadding(18, 0, 18, 0)
        isSelected = selected
        if (action != null) setOnClickListener { action() }
    }

    /** "New" always starts a conversation with Muse, so it carries the face and needs the connection. */
    private fun addOption(label: String, height: Int, lead: Int, enabled: Boolean, action: () -> Unit) = option(height, false) { action() }.apply {
        background = shape(0, height / 2f, 0x66FFFFFF, 1, 5f)
        setPadding(if (lead > 24) 10 else 18, 0, 12, 0)
        addView(FrameLayout(context).apply {
            addView(context.icon(R.drawable.ic_plus), LayoutParams(24, 24, Gravity.CENTER))
        }, LinearLayout.LayoutParams(lead, 40))
        addView(context.text(label, 22, bold = true).fit(250), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = 10 })
        addView(FaceView(context), LinearLayout.LayoutParams(38, 38))
        isEnabled = enabled
        if (!enabled) alpha = .42f
    }

    private fun pagerRow(label: String, height: Int, now: Int, pages: Int, enabled: Boolean, add: () -> Unit, turn: (Int) -> Unit) =
        LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(FrameLayout(context).apply {
                background = shape(0, height / 2f, 0x66FFFFFF, 1, 5f)
                addView(context.icon(R.drawable.ic_plus), LayoutParams(26, 26, Gravity.CENTER))
                contentDescription = label
                isEnabled = enabled
                if (!enabled) alpha = .42f
                setOnClickListener { add() }
            }, LinearLayout.LayoutParams(74, height))
            addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
            addView(context.roundButton(R.drawable.ic_back, str(R.string.settings_previous_page), 24, if (now > 0) ({ turn(now - 1) }) else null), LinearLayout.LayoutParams(54, 54))
            addView(context.text("${now + 1} / $pages", 20, Tone.text2, gravity = Gravity.CENTER), LinearLayout.LayoutParams(66, height))
            addView(context.roundButton(R.drawable.ic_next, str(R.string.settings_next_page), 24, if (now < pages - 1) ({ turn(now + 1) }) else null), LinearLayout.LayoutParams(54, 54))
        }

    // ---------------------------------------------------------------- 会話

    private fun FrameLayout.buildTalk(st: EchoMuseUiState) {
        val chats = st.chats
        val offline = if (st.canTalkWithMuse) "" else str(R.string.settings_offline_chat)
        tile(24, 150, 432, 298, str(R.string.settings_row_chat), offline, Tone.amber) {
            if (chats == null) {
                place(context.text(str(R.string.chat_error_invalid_chats), 20, Tone.amber, lines = 3, lineHeight = 30), 22, 56, 388, 90)
                return@tile
            }
            val keys = listOf(ChatTargets.MAIN) + chats.threads.keys
            val pages = (keys.size + ROWS - 1) / ROWS
            chatPage = chatPage.coerceIn(0, pages - 1)
            val create = { flow().newChat() }
            keys.drop(chatPage * ROWS).take(ROWS).forEachIndexed { i, key ->
                val on = key == chats.selected
                val row = option(54, on) { if (!on) selectChat(st.pairedOwnerKey, key) }.apply {
                    addView(
                        context.text(chatLabel(key), 22, if (on) Tone.ink else Color.WHITE, bold = true),
                        LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
                    )
                    if (on) addView(context.icon(R.drawable.ic_check, Tone.ink), LinearLayout.LayoutParams(26, 26))
                }
                place(row, 16, 50 + i * 60, 400, 54)
            }
            val label = str(R.string.settings_chat_new)
            if (pages == 1) {
                place(addOption(label, 54, 24, st.canTalkWithMuse, create), 16, 50 + keys.size * 60, 400, 54)
            } else {
                place(pagerRow(label, 54, chatPage, pages, st.canTalkWithMuse, create) {
                    chatPage = it
                    refresh()
                }, 16, 50 + ROWS * 60, 400, 54)
            }
        }
        tile(24, 458, 186, 170, str(R.string.settings_row_call_mode)) {
            listOf(
                Triple(false, R.drawable.ic_mic, R.string.settings_mode_voice),
                Triple(true, R.drawable.ic_video, R.string.settings_mode_video),
            ).forEachIndexed { i, (video, image, name) ->
                val on = st.videoCallEnabled == video
                val color = if (on) Tone.ink else Color.WHITE
                val cell = option(48, on) { if (!on) runtime.toggleVideoCallMode() }.apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    setPadding(0, 0, 0, 0)
                    addView(context.icon(image, color), LinearLayout.LayoutParams(36, 36))
                    addView(context.text(str(name), 20, color, bold = true).fit(66), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = 10 })
                }
                place(cell, 14 + i * 82, 52, 76, 104)
            }
        }
        tile(220, 458, 236, 170, str(R.string.settings_row_call_limit)) {
            val number = NumberView(context, 54f, str(R.string.settings_minutes), 17f).apply { value = st.callLimitMinutes.toString() }
            fun step(by: Int): (() -> Unit)? = (st.callLimitMinutes + by).takeIf { it in 1..60 }?.let { { runtime.setCallLimitMinutes(it) } }
            place(context.roundButton(R.drawable.ic_minus, str(R.string.settings_limit_less), 28, step(-1)), 12, 48, 54, 54)
            place(number, 62, 46, 114, 58)
            place(context.roundButton(R.drawable.ic_plus, str(R.string.settings_limit_more), 28, step(1)), 170, 48, 54, 54)
            place(MinuteSlider(context, st.callLimitMinutes, { number.value = it.toString() }) { runtime.setCallLimitMinutes(it) }, 16, 112, 204, 48)
        }
    }

    private fun selectChat(owner: String, name: String) {
        scope.launch {
            try {
                runtime.changeChat(owner, name, ChatAction.SELECT)
            } catch (e: CancellationException) {
                throw e
            } catch (e: CommandFailure) {
                toast(e.message.orEmpty())
            } catch (e: Exception) {
                Log.w("EchoMuse", "Chat switch failed: ${e.message}")
            }
        }
    }

    // ---------------------------------------------------------------- ウェイクワード

    private fun FrameLayout.buildWake(st: EchoMuseUiState) {
        val broken = st.wakeDataError
        val profile = profile()
        val custom = active() != null
        tile(24, 150, 432, 130) {
            contentDescription = str(R.string.settings_wake_title)
            val toggle = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                val on = st.wakeWordEnabled && !broken
                addView(context.text(str(R.string.settings_wake_switch), 22, bold = true).fit(290), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(FrameLayout(context).apply {
                    background = shape(if (on) Tone.mint else 0x33FFFFFF, 23f)
                    place(View(context).apply { background = shape(if (on) Tone.ink else Color.WHITE, 18f) }, if (on) 43 else 5, 5, 36, 36)
                }, LinearLayout.LayoutParams(84, 46))
                contentDescription = str(R.string.settings_wake_switch) + " " + str(if (on) R.string.settings_on else R.string.settings_off)
                isEnabled = !broken
                if (broken) alpha = .45f
                setOnClickListener { runtime.setWakeWordEnabled(!on) }
            }
            place(toggle, 22, 8, 388, 52)
            place(segment(listOf(str(R.string.wake_default), str(R.string.cw_custom_label)), if (custom) 1 else 0, 20) { i ->
                when {
                    broken || (i == 1) == custom -> Unit
                    i == 1 && profile == null ->
                        if (st.canTalkWithMuse) flow().addVoice(startsOver = true) else toast(str(R.string.settings_offline_first))
                    else -> change { runtime.useCustomWake(i == 1) }
                }
            }.apply { if (broken) alpha = .45f }, 16, 64, 400, 54)
        }
        val sens = sensitivity()
        tile(24, 290, 432, 148, str(R.string.cw_sensitivity_title), str(R.string.cw_threshold_value, readout(sens.cutoff))) {
            listOf(R.string.cw_sens_low to 22, R.string.cw_sens_default to 38, R.string.cw_sens_high to 54).forEachIndexed { i, (name, height) ->
                val cell = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                    addView(View(context).apply { background = shape(if (i < sens.bars) Tone.mint else 0x24FFFFFF, 14f) }, LinearLayout.LayoutParams(MATCH_PARENT, height))
                    val on = sens.preset == i
                    addView(context.text(str(name), 20, if (on) Tone.mint else Tone.text2, bold = true, gravity = Gravity.CENTER).fit(56), LinearLayout.LayoutParams(MATCH_PARENT, 26).apply { topMargin = 4 })
                    isSelected = on
                    contentDescription = str(name)
                    setOnClickListener { if (!broken) setCutoff(sens.presets[i]) }
                }
                place(cell, 16 + i * 66, 50, 60, 86)
            }
            place(context.pill(str(R.string.settings_try), 20, 196, tail = R.drawable.ic_next, enabled = !broken) { go(Page.TRY) }, 220, 64, 196, 58)
            if (broken) alpha = .45f
        }
        voicesTile(st, profile, custom)
    }

    private fun FrameLayout.voicesTile(st: EchoMuseUiState, profile: WakeProfile?, custom: Boolean) {
        fun avatar(value: String, edge: Int) = context.text(value, if (value.length > 1) 20 else 23, gravity = Gravity.CENTER)
            .apply { background = shape(0x1FFFFFFF, 32f, edge, 2) }
        fun symbol(id: Int, color: Int) = FrameLayout(context).apply {
            background = shape(0, 32f, 0x66FFFFFF, 2, 5f)
            addView(context.icon(id, color), LayoutParams(30, 30, Gravity.CENTER))
        }
        val title = str(R.string.settings_voices_title)
        if (st.wakeDataError) return tile(24, 448, 432, 180, title) {
            place(symbol(R.drawable.ic_alert, Tone.amber), 18, 50, 54, 54)
            place(context.text(str(R.string.settings_voices_broken), 19, Tone.text2).fit(324), 88, 50, 328, 54)
            place(context.pill(str(R.string.cw_reset), 20, 282, PillStyle.DANGER) { confirmReset() }, 16, 116, 400, 52)
        }
        if (profile == null) return tile(24, 448, 432, 180, title) {
            place(symbol(R.drawable.ic_people, Tone.text2), 18, 50, 54, 54)
            val note = str(if (st.canTalkWithMuse) R.string.settings_voices_none else R.string.settings_offline_first)
            place(context.text(note, 19, if (st.canTalkWithMuse) Tone.text2 else Tone.amber).fit(324), 88, 50, 328, 54)
            place(context.pill(str(R.string.settings_voices_first), 20, 282, PillStyle.GO, enabled = st.canTalkWithMuse) {
                flow().addVoice(startsOver = true)
            }, 16, 116, 400, 52)
        }
        val note = trainingNote(st, profile) ?: str(if (custom) R.string.settings_trained else R.string.settings_for_custom)
        tile(24, 448, 432, 180, title, note, if (isDirty(st, profile)) Tone.amber else Tone.text3) {
            val names = profile.speakers.mapIndexed { i, s -> label(i, s) }
            val row = LinearLayout(context).apply { isBaselineAligned = false }
            names.take(3).forEach { row.addView(avatar(initialOf(it), Tone.mint), LinearLayout.LayoutParams(50, 50).apply { marginEnd = 8 }) }
            if (names.size > 3) row.addView(avatar("+${names.size - 3}", 0x59FFFFFF), LinearLayout.LayoutParams(50, 50))
            row.setOnClickListener { go(Page.VOICES) }
            row.contentDescription = str(R.string.settings_voices_edit)
                        val line = if (st.canTalkWithMuse) context.text(names.joinToString(str(R.string.settings_separator)), 18, Tone.text2, lines = 2, lineHeight = 24)
            else context.text(str(R.string.settings_offline_add), 18, Tone.amber, lines = 2, lineHeight = 24)
            val left = 24 + 58 * minOf(names.size, 4)
            place(row, 18, 50, left - 26, 50)
            place(line, left, 48, 416 - left, 54)
            if (!custom) {
                row.alpha = .5f
                if (st.canTalkWithMuse) line.alpha = .5f
            }
            place(context.pill(str(R.string.settings_voices_add), 20, 180, PillStyle.OUTLINE, lead = R.drawable.ic_plus, enabled = st.canTalkWithMuse) {
                flow().addVoice(startsOver = false)
            }, 16, 116, 180, 52)
            place(context.pill(str(R.string.settings_voices_edit), 20, 208, tail = R.drawable.ic_next) { go(Page.VOICES) }, 208, 116, 208, 52)
        }
    }

    private fun label(index: Int, speaker: Speaker) = speaker.alias.ifBlank { str(R.string.cw_member_default, index + 1) }

    private fun isDirty(st: EchoMuseUiState, profile: WakeProfile) = st.trainingPercent == null &&
        runtime.isCustomProfileDirty(profile, engine.store.library.householdSounds.size)

    private fun trainingNote(st: EchoMuseUiState, profile: WakeProfile): String? = when {
        st.trainingPercent != null -> str(R.string.settings_training)
        isDirty(st, profile) -> str(R.string.settings_dirty)
        else -> null
    }

    private fun segment(names: List<String>, selected: Int?, size: Int, choose: (Int) -> Unit) = LinearLayout(context).apply {
        background = shape(Tone.glass, 32f, Tone.edge)
        setPadding(4, 4, 4, 4)
        names.forEachIndexed { i, name ->
            val on = i == selected
            addView(context.text(name, size, if (on) Tone.ink else Tone.text2, bold = true, gravity = Gravity.CENTER).apply {
                if (on) background = shape(Tone.mint, 28f)
                isSelected = on
                setOnClickListener { choose(i) }
            }, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        }
    }

    private fun setCutoff(cutoff: Int) {
        val profile = active()
        if (profile == null) {
            runtime.setStandardWakeThreshold(cutoff)
            return refresh()
        }
        change {
            engine.updateLibrary { library ->
                if (library.profileOrNull(profile.number) == null) library
                else library.update(profile.number) { it.withThreshold(cutoff) }
            }
        }
    }

    // ---------------------------------------------------------------- 感度を試す

    private fun FrameLayout.buildTry() {
        header(str(R.string.settings_try_title), NOTE_W)
        headerNote(str(R.string.settings_try_note))
        val model = active()?.model
        var sens = sensitivity()
        if (model != null) {
            runtime.stopStandardLiveTest()
            engine.startLiveTest(model, sens.cutoff)
        } else {
            engine.stopLiveTest()
            runtime.startStandardLiveTest(sens.cutoff)
        }
        runtime.suppressLiveTestFor(TOUCH_MS)
        val mic = SmallOrb(context)
        val caption = context.text("", 20, bold = true, gravity = Gravity.CENTER)
        tile(24, 78, 432, 236) {
            place(mic, 116, 0, 200, 200)
            place(caption, 16, 194, 400, 34)
        }
        val chart = WakeScoreChartView(context).apply { configure(sens.cutoff, standardMode = model == null) }
        tile(24, 324, 432, 164) { place(chart, 16, 10, 400, 144) }
        tile(24, 498, 432, 130) {
            val controls = FrameLayout(context)
            addView(controls, MATCH_PARENT, MATCH_PARENT)
            fun show() {
                controls.removeAllViews()
                fun set(cutoff: Int) {
                    sens = sens.copy(cutoff = cutoff)
                    // The sound of the touch must not count.
                    runtime.suppressLiveTestFor(TOUCH_MS)
                    if (model != null) engine.updateLiveTestThreshold(cutoff) else runtime.updateStandardLiveTestThreshold(cutoff)
                    chart.configure(cutoff, standardMode = model == null)
                    setCutoff(cutoff)
                    show()
                }
                fun step(by: Int): (() -> Unit)? = (sens.cutoff + by).takeIf { it in sens.range }?.let { { set(it) } }
                val names = listOf(R.string.cw_sens_low, R.string.cw_sens_default, R.string.cw_sens_high).map { str(it) }
                controls.place(segment(names, sens.preset, 20) { set(sens.presets[it]) }, 16, 8, 400, 54)
                controls.place(context.roundButton(R.drawable.ic_minus, str(R.string.cw_decrease_threshold), 28, step(-1)), 92, 68, 54, 54)
                controls.place(NumberView(context, 48f).apply { value = readout(sens.cutoff) }, 152, 68, 128, 54)
                controls.place(context.roundButton(R.drawable.ic_plus, str(R.string.cw_increase_threshold), 28, step(1)), 286, 68, 54, 54)
            }
            show()
        }
        fun turn(next: Turn) {
            mic.turn = next
            caption.text = when (next) {
                Turn.GOT -> str(R.string.settings_try_hit)
                Turn.WARN -> str(R.string.standby_mic_off)
                else -> context.turnWords(next)
            }
            caption.setTextColor(next.textColor)
            caption.textSize = 1f
            caption.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 24f)
            caption.fit(396)
        }
        turn(Turn.GO)
        listening?.cancel()
        listening = scope.launch {
            launch {
                runtime.state.collect { st ->
                    if (st.hardwareMicMuted && mic.turn != Turn.WARN) turn(Turn.WARN)
                    if (!st.hardwareMicMuted && mic.turn == Turn.WARN) turn(Turn.GO)
                }
            }
            val back = Runnable { if (mic.turn == Turn.GOT) turn(Turn.GO) }
            var seq = runtime.wakeLiveTelemetry.value.seq
            var hits = runtime.wakeLiveTelemetry.value.hitCount
            runtime.wakeLiveTelemetry.collect { t ->
                if (t.seq <= seq) return@collect
                seq = t.seq
                val hit = t.hitCount > hits
                hits = t.hitCount
                if (hit) {
                    turn(Turn.GOT)
                    removeCallbacks(back)
                    postDelayed(back, HIT_MS)
                    launch { WakeCuePlayer.playCapturedOk() }
                }
                chart.pushFrame(t.score, hit)
            }
        }
    }

    // ---------------------------------------------------------------- 登録した声

    private fun FrameLayout.buildVoices(st: EchoMuseUiState) {
        val waiting = st.trainingPercent == null && profile()?.let { isDirty(st, it) } == true
        header(str(R.string.settings_voices_title), if (waiting) 232 else NOTE_W)
        val profile = profile()
        if (profile == null) {
            post { if (page == Page.VOICES) go(Page.WAKE) }
            return
        }
        val dirty = isDirty(st, profile)
        when {
            st.trainingPercent != null -> progress = headerNote(str(R.string.settings_training_percent, st.trainingPercent))
            dirty -> {
                place(context.text(str(R.string.settings_dirty), 18, Tone.amber, gravity = Gravity.END or Gravity.CENTER_VERTICAL).fit(100), 226, 12, 104, 54)
                place(context.pill(str(R.string.settings_train), 20, 118, PillStyle.GO) { runtime.trainInBackground(profile.number) }, 338, 12, 118, 54)
            }
            !st.canTalkWithMuse -> headerNote(st.linkStatusText, Tone.amber)
            else -> headerNote(str(R.string.settings_trained))
        }
        val people = profile.speakers
        val selected = people.firstOrNull { it.number == selectedVoice } ?: people.first()
        val pages = (people.size + ROWS - 1) / ROWS
        voicePage = voicePage.coerceIn(0, pages - 1)
        val add = { flow().addVoice(startsOver = false) }
        tile(24, 78, 432, 242) {
            people.withIndex().drop(voicePage * ROWS).take(ROWS).forEachIndexed { i, (index, speaker) ->
                val on = speaker.number == selected.number
                val color = if (on) Tone.ink else Color.WHITE
                val name = label(index, speaker)
                val row = option(50, on) {
                    selectedVoice = speaker.number
                    refresh()
                }.apply {
                    setPadding(10, 0, 14, 0)
                    addView(context.text(initialOf(name), 19, color, gravity = Gravity.CENTER).apply {
                        background = shape(0, 20f, if (on) Tone.ink else Tone.mint, 2)
                    }, LinearLayout.LayoutParams(40, 40))
                    addView(context.text(name, 22, color, bold = true), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = 10 })
                }
                place(row, 16, 12 + i * 56, 400, 50)
            }
            val label = str(R.string.stage_title_add)
            if (pages == 1) {
                place(addOption(label, 50, 40, st.canTalkWithMuse, add), 16, 12 + people.size * 56, 400, 50)
            } else {
                place(pagerRow(label, 50, voicePage, pages, st.canTalkWithMuse, add) {
                    voicePage = it
                    selectedVoice = people[it * ROWS].number
                    refresh()
                }, 16, 12 + ROWS * 56, 400, 50)
            }
        }
        val name = label(people.indexOf(selected), selected)
        tile(24, 330, 432, 186) {
            place(context.text(initialOf(name), 24, gravity = Gravity.CENTER).apply { background = shape(0x1FFFFFFF, 25f, Tone.mint, 2) }, 18, 8, 50, 50)
            place(context.text(name, 27, bold = true), 82, 8, 334, 50)
            val rename = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                background = shape(Tone.glass, 32f, Tone.edge)
                setPadding(12, 0, 14, 0)
                addView(FaceView(context).apply { if (!st.canTalkWithMuse) alpha = .42f }, LinearLayout.LayoutParams(44, 44))
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(context.text(str(R.string.stage_title_rename), 21, bold = true).fit(310).apply { if (!st.canTalkWithMuse) alpha = .42f })
                    val about = if (st.canTalkWithMuse) R.string.settings_rename_note else R.string.settings_offline_rename
                    addView(context.text(str(about), 17, if (st.canTalkWithMuse) Tone.text2 else Tone.amber).fit(310), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = 3 })
                }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = 14 })
                isEnabled = st.canTalkWithMuse
                contentDescription = str(R.string.stage_title_rename)
                setOnClickListener { flow().rename(selected, name) }
            }
            place(rename, 16, 64, 400, 60)
            if (people.size > 1) {
                place(context.pill(str(R.string.settings_voice_remove), 20, 400, PillStyle.DANGER, lead = R.drawable.ic_trash, leadSize = 22) {
                    confirm(
                        str(R.string.settings_remove_title, name), str(R.string.settings_remove_body), str(R.string.settings_remove_do),
                        PillStyle.DANGER_GO,
                    ) {
                        selectedVoice = null
                        change {
                            engine.removeSpeaker(profile.number, selected.number)
                            runtime.trainInBackground(profile.number)
                        }
                    }
                }, 16, 130, 400, 48)
            } else {
                place(context.text(str(R.string.settings_last_voice), 18, Tone.text3, gravity = Gravity.CENTER).fit(396), 16, 130, 400, 48)
            }
        }
        tile(24, 526, 432, 102, str(R.string.settings_everyone)) {
            place(context.pill(str(R.string.cw_recreate_btn), 20, 194, enabled = st.canTalkWithMuse) {
                confirm(str(R.string.settings_recreate_title), str(R.string.settings_recreate_body), str(R.string.cw_recreate_btn), PillStyle.GO) {
                    flow().addVoice(startsOver = true)
                }
            }, 16, 44, 194, 50)
            place(context.pill(str(R.string.settings_clear), 20, 194, PillStyle.DANGER) {
                confirm(
                    str(R.string.settings_clear_title, str(R.string.wake_default)), str(R.string.settings_clear_body), str(R.string.settings_clear),
                    PillStyle.DANGER_GO,
                ) {
                    runtime.cancelTraining()
                    change {
                        engine.clearAllProfiles()
                        runtime.clearCustomTrainedSignature()
                    }
                }
            }, 222, 44, 194, 50)
        }
    }

    // ---------------------------------------------------------------- 接続

    private fun FrameLayout.linkTile(y: Int, title: String, orb: View, state: String, sub: String, action: View) = tile(24, y, 432, 234, title) {
        place(orb, 20, 50, 108, 108)
        place(context.text(state, 30, bold = true).fit(264), 148, 56, 268, 42)
        place(context.text(sub, 19, Tone.text2, gravity = Gravity.START or Gravity.TOP, lines = 2, lineHeight = 26), 148, 102, 268, 54)
        place(action, 16, 168, 400, 54)
    }

    private fun FrameLayout.buildLink(st: EchoMuseUiState) {
        val linked = st.canTalkWithMuse
        val noWifi = st.linkStatusText == str(R.string.status_wifi_disconnected)
        linkTile(
            150, "Muse", faceOrb(linked), if (linked) str(R.string.settings_linked) else st.linkStatusText,
            if (linked) st.bleName else str(R.string.settings_link_returns),
            if (noWifi) {
                context.pill(str(R.string.settings_wifi), 20, 400, PillStyle.GO, lead = R.drawable.ic_wifi, leadSize = 26) {
                    context.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
                }
            } else {
                context.pill(str(R.string.settings_action_repair), 20, 400, tail = R.drawable.ic_next) { go(Page.PAIR) }
            },
        )
        linkTile(
            394, str(R.string.settings_row_token), symbolOrb(R.drawable.ic_key, 48),
            str(if (st.hasSdkToken) R.string.settings_token_registered else R.string.settings_token_unregistered),
            str(R.string.settings_token_from),
            context.pill(str(R.string.settings_token_change), 20, 400, tail = R.drawable.ic_next) { go(Page.TOKEN) },
        )
    }

    /** The ways out of Echo Muse. As the home app it has no app list of its own. */
    private fun FrameLayout.buildDevice() = tile(24, 150, 432, 212, str(R.string.settings_device_title)) {
        place(context.pill(str(R.string.settings_open_android), 20, 400, tail = R.drawable.ic_next) {
            leaveTo(Intent(Settings.ACTION_SETTINGS))
        }, 16, 62, 400, 60)
        place(context.pill(str(R.string.settings_open_launcher), 20, 400, tail = R.drawable.ic_next) {
            leaveTo(context.packageManager.getLaunchIntentForPackage(HomeEntry.OTHER_LAUNCHER))
        }, 16, 134, 400, 60)
    }

    private fun leaveTo(target: Intent?) {
        try {
            if (target != null) return context.startActivity(target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
        }
        toast(str(R.string.settings_open_failed))
    }

    private fun faceOrb(linked: Boolean) = FrameLayout(context).apply {
        background = shape(if (linked) Tone.mint else Turn.WARN.color, 99f)
        addView(FaceView(context, gray = !linked), LayoutParams(MATCH_PARENT, MATCH_PARENT).apply { setMargins(5, 5, 5, 5) })
    }

    private fun symbolOrb(id: Int, size: Int) = FrameLayout(context).apply {
        background = shape(0x1AFFFFFF, 99f, Tone.edge)
        addView(context.icon(id, Tone.text2), LayoutParams(size, size, Gravity.CENTER))
    }

    private fun FrameLayout.buildPairing(st: EchoMuseUiState) {
        header(str(R.string.settings_action_repair))
        tile(24, 78, 432, 250) {
            val waiting = st.pairingWindowOpen
            place(
                if (paired) faceOrb(true) else if (waiting) PairingClock(context, st.pairingRemainingSec) else symbolOrb(R.drawable.ic_link, 56),
                18, 18, 150, 150,
            )
            val state = if (paired) R.string.settings_pair_done else if (waiting) R.string.settings_pair_waiting else R.string.settings_pair_title
            place(context.text(str(state), 30, bold = true).fit(226), 186, 40, 230, 42)
            val sub = if (paired || waiting) st.bleName
            else if (pairingStarted && st.pairingStatusText.isNotEmpty()) st.pairingStatusText else str(R.string.settings_pair_note)
            place(context.text(sub, 19, Tone.text2, gravity = Gravity.START or Gravity.TOP, lines = 3, lineHeight = 26), 186, 88, 230, 80)
            val button = when {
                paired -> context.pill(str(R.string.stage_finish), 20, 400, PillStyle.GO) { go(Page.LINK) }
                waiting -> context.pill(str(R.string.settings_pair_stop), 20, 400) { runtime.stopBlePairing() }
                else -> context.pill(str(R.string.settings_pair_start), 20, 400, PillStyle.GO) {
                    pairingStarted = true
                    runtime.startBlePairing(force = true)
                }
            }
            place(button, 16, 182, 400, 56)
        }
        tile(24, 338, 432, 290, str(R.string.settings_pair_how)) {
            val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            listOf(R.string.settings_pair_how_1, R.string.settings_pair_how_2, R.string.settings_pair_how_3).forEachIndexed { i, step ->
                list.addView(LinearLayout(context).apply {
                    isBaselineAligned = false
                    addView(context.text("${i + 1}", 18, gravity = Gravity.CENTER).apply { background = shape(0, 18f, Tone.mint, 2) }, LinearLayout.LayoutParams(36, 36))
                    addView(context.text(str(step), 20, lines = 3, lineHeight = 29), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = 14 })
                }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = 14 })
            }
            place(list, 20, 60, 392, 218)
        }
    }

    private fun FrameLayout.buildToken() {
        header(str(R.string.settings_row_token))
        fun note(value: String) = context.text(value, 19, Tone.text2, lines = 4, lineHeight = 30)
        tile(24, 78, 432, 306, str(R.string.settings_token_pc)) {
            val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            list.addView(note(str(R.string.settings_token_pc_how)))
            list.addView(context.text("pwsh scripts/set-sdk-token.ps1 mgst_…", 19, lines = 3, lineHeight = 28).apply {
                background = shape(0x57000000, 16f)
                setPadding(16, 14, 16, 14)
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { setMargins(0, 14, 0, 14) })
            list.addView(note(str(R.string.settings_token_pc_done)))
            place(list, 20, 54, 392, 242)
        }
        tile(24, 394, 432, 234, str(R.string.settings_token_here)) {
            place(note(str(R.string.settings_token_here_how)).apply { gravity = Gravity.TOP }, 20, 54, 392, 100)
            place(context.pill(str(R.string.settings_token_enter), 20, 400) { enterToken() }, 16, 164, 400, 56)
        }
    }

    // ---------------------------------------------------------------- 確認

    private fun confirm(title: String, body: String, label: String, style: PillStyle, action: () -> Unit) {
        dialogs.removeAllViews()
        dialogs.setBackgroundColor(0xB8050B1C.toInt())
        dialogs.isClickable = true
        dialogs.visibility = View.VISIBLE
        dialogs.addView(FrameLayout(context).apply {
            background = shape(0xFF1A2547.toInt(), 36f, 0x33FFFFFF)
            place(context.text(hanging(title), 29, bold = true, lines = 2, lineHeight = 36).fit(376, 22), 28, 24, 376, 76)
            place(context.text(body, 20, Tone.text2, lines = 5, lineHeight = 31, gravity = Gravity.TOP), 28, 106, 376, 158)
            place(context.pill(str(R.string.settings_dialog_no), 22, 182) { dismissDialog() }, 28, 276, 182, 62)
            place(context.pill(label, 22, 182, style) {
                dismissDialog()
                action()
            }, 222, 276, 182, 62)
        }, LayoutParams(Screen.INNER, 362, Gravity.CENTER))
    }

    private fun confirmReset() =
        confirm(str(R.string.settings_reset_title), str(R.string.settings_clear_body), str(R.string.cw_reset), PillStyle.DANGER_GO) {
            runtime.cancelTraining()
            change {
                engine.resetUnreadableLibrary()
                runtime.clearCustomTrainedSignature()
            }
        }

    private fun dismissDialog() {
        dialogs.visibility = View.GONE
        dialogs.removeAllViews()
    }

    private companion object {
        const val TOUCH_MS = 220L
        /** Left edge and width of each tab. The names differ too much in length for equal widths. */
        val TABS = listOf(24 to 112, 140 to 130, 274 to 100, 378 to 78)
        const val NOTE_W = 196
        const val ROWS = 3
        const val HIT_MS = 1_200L
    }
}

/** A number in the middle with its unit to the right. */
private class NumberView(
    context: Context, private val size: Float, private val unit: String = "", private val unitSize: Float = 0f,
) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    var value = ""
        set(next) {
            field = next
            contentDescription = next + unit
            invalidate()
        }

    override fun onDraw(canvas: Canvas) = drawNumber(canvas, paint, width / 2f, height / 2f, value, size, unit, unitSize)
}

private class MinuteSlider(
    context: Context, private var value: Int, private val moved: (Int) -> Unit, private val chosen: (Int) -> Unit,
) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    init {
        contentDescription = context.getString(R.string.settings_row_call_limit)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        value = (1 + ((event.x - KNOB) / (width - 2 * KNOB) * 59)).let(Math::round).coerceIn(1, 60)
        moved(value)
        invalidate()
        if (event.action == MotionEvent.ACTION_UP || event.action == MotionEvent.ACTION_CANCEL) chosen(value)
        return true
    }

    override fun onDraw(canvas: Canvas) {
        val y = height / 2f
        val x = KNOB + (value - 1) / 59f * (width - 2 * KNOB)
        paint.color = 0x33FFFFFF
        canvas.drawRoundRect(0f, y - 3, width.toFloat(), y + 3, 3f, 3f, paint)
        paint.color = Tone.mint
        canvas.drawRoundRect(0f, y - 3, x, y + 3, 3f, 3f, paint)
        paint.color = Color.WHITE
        canvas.drawCircle(x, y, KNOB, paint)
    }

    private companion object {
        const val KNOB = 13f
    }
}

/** The circle of the voice screens in small. */
private class SmallOrb(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val mark = MarkPainter(context)
    private val light = RadialGradient(
        100f, 100f, 100f, intArrayOf(0x8C00D4FF.toInt(), 0x8C00D4FF.toInt(), 0x0000D4FF), floatArrayOf(0f, .7f, 1f), Shader.TileMode.CLAMP,
    )
    var turn = Turn.GO
        set(value) {
            field = value
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        if (turn.speakNow) {
            paint.shader = light
            canvas.drawCircle(100f, 100f, 100f, paint)
            paint.shader = null
        }
        paint.color = turn.color
        canvas.drawCircle(100f, 100f, 72f, paint)
        if (turn == Turn.WARN) {
            canvas.translate(64f, 64f)
            context.tinted(R.drawable.ic_muted, Tone.markInk, 72).draw(canvas)
        } else {
            mark.draw(canvas, 100f, 100f, turn, small = true)
        }
        if (turn.speakNow) postInvalidateDelayed(33L)
    }
}

/** How long this device can still be found. */
private class PairingClock(context: Context, private val seconds: Int) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(canvas: Canvas) {
        val c = width / 2f
        paint.style = Paint.Style.FILL
        paint.color = 0x9909152D.toInt()
        canvas.drawCircle(c, c, c, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 8f
        paint.color = 0x2EFFFFFF
        canvas.drawCircle(c, c, c - 4, paint)
        paint.color = Tone.mint
        val sweep = 360f * seconds / 600f
        canvas.drawArc(4f, 4f, width - 4f, width - 4f, 270f - sweep, sweep, false, paint)
        paint.style = Paint.Style.FILL
        drawNumber(canvas, paint, c, c, String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60), 48f)
    }
}
