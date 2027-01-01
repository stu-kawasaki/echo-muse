package jp.nuits.echomuse.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import android.graphics.Color
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import jp.nuits.echomuse.R
import jp.nuits.echomuse.service.CallPhase
import jp.nuits.echomuse.service.EchoMuseRuntime
import jp.nuits.echomuse.service.EchoMuseUiState
import jp.nuits.echomuse.service.Turn
import jp.nuits.echomuse.service.callTurn

/** The ordinary call. The ring and turn line show whose turn it is without covering Muse inside the circle. */
internal class CallView(context: Context) : FrameLayout(context) {
    val orb = TurnOrb(context, showMark = false)
    private val name = context.text("", 24, Tone.text2, bold = true)
    private val mode = context.text("", 18, Tone.text3, gravity = Gravity.END or Gravity.CENTER_VERTICAL)
    private val say = context.text("", 24, bold = true, gravity = Gravity.CENTER).apply { accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE }
    private val big = context.text("", 42, bold = true, lines = 2, lineHeight = 55, gravity = Gravity.CENTER_HORIZONTAL)
    private val hint = context.text("", 20, Tone.text2, lines = 3, lineHeight = 32, gravity = Gravity.CENTER_HORIZONTAL)
    private val caption = context.text("", 28, lines = Int.MAX_VALUE, lineHeight = 41, gravity = Gravity.START)
        .apply { ellipsize = null }
    private val scroll = FadingScroll(context)
    private val latest = context.roundButton(R.drawable.ic_down, context.getString(R.string.call_jump_latest), 30) { follow() }
    private val bargeIn = context.pill(context.getString(R.string.call_barge_in), 22, 190, PillStyle.GO) {
        if (EchoMuseRuntime.state.value.callPhase == CallPhase.SPEAKING) EchoMuseRuntime.bargeInCall()
    }
    private val ending = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val endsIn = context.text("", 20, Tone.amber, bold = true)
    private val silence = SilenceClock()
    private val followLater = Runnable { follow() }
    private var scrolledBack = false
    private var lastCaption = ""
    private var lastUserParts = emptyList<IntRange>()

    init {
        placeOrb(orb, 240, 188, .54f)
        place(name, 24, 12, 240, 44)
        place(mode, 272, 12, 184, 44)
        place(say, 24, 318, 432, 44)
        place(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(big, LinearLayout.LayoutParams(Screen.INNER, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(hint, LinearLayout.LayoutParams(Screen.INNER, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = 10 })
        }, 24, 370, 432, 220)
        scroll.addView(caption, LayoutParams(Screen.INNER, LayoutParams.WRAP_CONTENT))
        scroll.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_MOVE) {
                scrolledBack = scroll.canScrollVertically(1)
                showLatest()
                removeCallbacks(followLater)
                if (scrolledBack) postDelayed(followLater, RETURN_MS)
            }
            false
        }
        place(scroll, 24, 366, 432, 186)
        place(latest, 226, 562, 64, 64)
        place(bargeIn, 24, 562, 190, 64)
        ending.addView(endsIn)
        ending.addView(
            context.text(context.getString(R.string.call_goes_on), 20, Tone.text2),
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = 6 },
        )
        place(ending, 24, 562, 266, 64)
        place(
            context.pill(context.getString(R.string.call_hangup), 23, 154, PillStyle.END, lead = R.drawable.ic_phone, leadSize = 26) {
                EchoMuseRuntime.hangupCall()
            },
            302, 562, 154, 64,
        )
    }

    fun start() {
        removeCallbacks(followLater)
        silence.reset()
        follow()
    }

    private fun follow() {
        scrolledBack = false
        showLatest()
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun showLatest() {
        latest.visibility = if (scrolledBack) View.VISIBLE else View.GONE
        scroll.fade = scrolledBack
    }

    /** [live] is true while moving pictures of Muse fill the circle. */
    fun render(st: EchoMuseUiState, live: Boolean) {
        val turn = st.callTurn
        val waiting = turn == Turn.WAIT
        val muted = turn == Turn.WARN
        orb.show(
            turn,
            when {
                muted -> Disc.Icon(R.drawable.ic_disc_muted)
                live -> Disc.Own
                else -> Disc.Face(if (waiting) Disc.Look.DIMMED else Disc.Look.NORMAL)
            },
            silence.of(turn, st.hangupSeconds),
        )
        set(name, st.museName)
        set(mode, context.getString(when {
            !st.videoCallEnabled -> R.string.call_mode_voice
            st.liveVideoActive -> R.string.call_mode_video_live
            else -> R.string.call_mode_video
        }))
        StageView.showTurn(say, turn, when {
            muted -> context.getString(R.string.standby_mic_off)
            turn == Turn.MUSE && st.callPhase == CallPhase.LISTENING -> context.getString(R.string.call_phase_sound_playing)
            else -> null
        })
        val waking = st.callPhase == CallPhase.WAKING_VM
        set(big, when {
            muted -> context.getString(R.string.stage_muted_big)
            waking -> context.getString(R.string.call_waking_big)
            waiting -> context.getString(R.string.stage_connect_big)
            else -> ""
        })
        set(hint, when {
            muted -> context.getString(R.string.stage_muted_hint)
            waking -> context.getString(R.string.call_waking_hint)
            waiting -> context.getString(R.string.call_connecting_hint)
            else -> ""
        })

        val words = if (waiting || muted) "" else st.transcriptText
        val userParts = if (waiting || muted) emptyList() else st.transcriptUserParts
        if (words != lastCaption || userParts != lastUserParts) {
            lastCaption = words
            lastUserParts = userParts
            caption.text = captionText(words, userParts)
            if (!scrolledBack) follow()
        }
        caption.setTextColor(if (st.callPhase == CallPhase.SPEAKING) Color.WHITE else Tone.text3)
        scroll.visibility = if (words.isEmpty()) View.GONE else View.VISIBLE
        bargeIn.visibility = if (st.callPhase == CallPhase.SPEAKING) View.VISIBLE else View.GONE
        ending.visibility = if (turn == Turn.LAST) View.VISIBLE else View.GONE
        if (turn == Turn.LAST) set(endsIn, context.getString(R.string.call_ends_in, st.hangupSeconds))
    }

    private fun set(view: android.widget.TextView, value: String) {
        if (view.text.toString() != value) view.text = value
    }

    private companion object {
        const val RETURN_MS = 4_000L
    }
}

/** Scrolled back in a long answer, the text fades out where more of it follows. */
private class FadingScroll(context: Context) : ScrollView(context) {
    var fade = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }
    private val paint = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) }

    init {
        isVerticalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_NEVER
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        paint.shader = LinearGradient(0f, h - 44f, 0f, h.toFloat(), Color.BLACK, 0, Shader.TileMode.CLAMP)
    }

    override fun draw(canvas: Canvas) {
        if (!fade) return super.draw(canvas)
        val top = scrollY.toFloat()
        val layer = canvas.saveLayer(0f, top, width.toFloat(), top + height, null)
        super.draw(canvas)
        canvas.translate(0f, top)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
        canvas.restoreToCount(layer)
    }
}
