package jp.nuits.echomuse.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import jp.nuits.echomuse.R
import jp.nuits.echomuse.service.Turn
import kotlin.math.roundToInt

internal class StageAction(
    val label: String, val go: Boolean = false, val face: Boolean = false, val width: Int = 0, val run: () -> Unit,
)

/** One moment of a voice screen. */
internal class Scene(
    val title: String,
    val turn: Turn,
    val disc: Disc,
    /** Replaces the usual words of the turn. Ignored when the user speaks, because that always reads the same. */
    val say: String? = null,
    val big: String = "",
    val name: String = "",
    val hint: String = "",
    /** Shown in front of the hint when the time is running out. */
    val alert: String = "",
    /** 0..3 shows how far adding a voice has come. 3 means done. */
    val step: Int? = null,
    val fill: Float = 1f,
    val countdown: Countdown? = null,
    val percent: Int = 0,
    val actions: List<StageAction> = emptyList(),
)

internal fun Context.turnWords(turn: Turn): String = getString(
    when (turn) {
        Turn.WAIT -> R.string.turn_wait
        Turn.COUNT -> R.string.turn_count
        Turn.MUSE -> R.string.turn_muse
        Turn.GO, Turn.LAST -> R.string.turn_go
        Turn.THINK -> R.string.turn_think
        Turn.GOT -> R.string.turn_got
        Turn.MISSED -> R.string.turn_missed
        Turn.TRAIN -> R.string.turn_train
        Turn.OFF, Turn.WARN, Turn.BAD -> R.string.turn_none
    },
)

/** Shows whose turn it is in the three places that never move: the ring, the mark, and the line above the big words. */
internal class StageView(context: Context, private val onClose: () -> Unit) : FrameLayout(context) {
    private val orb = TurnOrb(context)
    private val title = context.text("", 24, Tone.text2, bold = true)
    private val steps = StepsView(context)
    private val say = context.text("", 24, bold = true, gravity = Gravity.CENTER).apply {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val words = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val actions = LinearLayout(context)
    private var shownWords: Any? = null
    private var shownActions: List<Any> = emptyList()
    private var scene: Scene? = null

    init {
        isClickable = true
        placeOrb(orb, 240, 218, .46f)
        place(title, 24, 12, 366, 54)
        place(context.roundButton(R.drawable.ic_close, context.getString(R.string.cd_close)) { onClose() }, 402, 12, 54, 54)
        place(steps, 24, 70, 432, 40)
        place(say, 24, 326, 432, 42)
        place(words, 24, WORDS_TOP, 432, Screen.H - 12 - WORDS_TOP)
        place(actions, 24, ACTIONS_TOP, 432, 64)
    }

    fun show(next: Scene) {
        scene = next
        orb.show(next.turn, next.disc, next.countdown, next.percent)
        title.text = next.title
        steps.visibility = if (next.step == null) View.GONE else View.VISIBLE
        next.step?.let { steps.show(it, next.fill) }
        showTurn(say, next.turn, next.say)
        val key = listOf(next.big, next.name, next.hint, next.alert, next.actions.isEmpty())
        if (key != shownWords) {
            shownWords = key
            fillWords(next)
        }
        val actionKey = next.actions.map { listOf(it.label, it.width, it.face, it.go) }
        if (actionKey != shownActions) {
            shownActions = actionKey
            actions.removeAllViews()
            next.actions.forEachIndexed { i, action ->
                val rest = Screen.INNER - next.actions.sumOf { it.width } - 14 * (next.actions.size - 1)
                val width = if (action.width > 0) action.width else rest
                val pill = context.pill(
                    action.label, 22, width, if (action.go) PillStyle.GO else PillStyle.PLAIN, face = if (action.face) 34 else 0,
                ) { scene?.actions?.getOrNull(i)?.run?.invoke() }
                actions.addView(pill, LinearLayout.LayoutParams(width, 64).apply { if (i > 0) marginStart = 14 })
            }
        }
        actions.visibility = if (next.actions.isEmpty()) View.GONE else View.VISIBLE
    }

    /** Long words get smaller until they end above the buttons. */
    private fun fillWords(next: Scene) {
        val room = (if (next.actions.isEmpty()) Screen.H - 12 else ACTIONS_TOP - 8) - WORDS_TOP
        for (scale in floatArrayOf(1f, .9f, .8f, .7f)) {
            fillWords(next, scale)
            words.measure(
                MeasureSpec.makeMeasureSpec(Screen.INNER, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
            )
            if (words.measuredHeight <= room) return
        }
    }

    private fun fillWords(next: Scene, scale: Float) {
        fun size(value: Int) = (value * scale).roundToInt()
        words.removeAllViews()
        fun add(view: View) = words.addView(view, LinearLayout.LayoutParams(Screen.INNER, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            if (words.childCount > 0) topMargin = size(10)
        })
        if (next.name.isNotEmpty()) {
            val middle = Gravity.CENTER_HORIZONTAL
            val large = context.text(next.name, size(64), bold = true, lineHeight = size(78), gravity = middle)
            add(if (large.paint.measureText(next.name) <= Screen.INNER) large
            else context.text(next.name, size(35), bold = true, lines = 2, lineHeight = size(43), gravity = middle))
        }
        if (next.big.isNotEmpty()) {
            add(context.text(next.big, size(42), bold = true, lines = 3, lineHeight = size(55), gravity = Gravity.CENTER_HORIZONTAL).fit(Screen.INNER))
        }
        if (next.hint.isNotEmpty() || next.alert.isNotEmpty()) {
            val line = SpannableStringBuilder()
            if (next.alert.isNotEmpty()) {
                line.append(next.alert)
                line.setSpan(ForegroundColorSpan(Tone.amber), 0, line.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                line.setSpan(StyleSpan(android.graphics.Typeface.BOLD), 0, line.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            line.append(context.withMic(next.hint))
            add(context.text(line, size(20).coerceAtLeast(17), Tone.text2, lines = 4, lineHeight = size(32).coerceAtLeast(29), gravity = Gravity.CENTER_HORIZONTAL))
        }
    }

    companion object {
        private const val WORDS_TOP = 372
        private const val ACTIONS_TOP = 564

        fun showTurn(line: android.widget.TextView, turn: Turn, words: String?) {
            val value = if (turn.speakNow || words == null) line.context.turnWords(turn) else words
            if (line.text.toString() != value) line.text = value
            line.setTextColor(turn.textColor)
            line.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, if (turn.speakNow) 30f else 24f)
            line.fit(line.layoutParams.width)
        }
    }
}

/** Name, recording, training: the three parts of adding a voice. */
private class StepsView(context: Context) : LinearLayout(context) {
    private val labels = listOf(R.string.stage_step_name, R.string.stage_step_record, R.string.stage_step_train)
        .map { context.text(context.getString(it), 18, gravity = Gravity.START or Gravity.TOP) }
    private val bars = labels.map { Bar(context) }

    init {
        labels.forEachIndexed { i, label ->
            val column = LinearLayout(context).apply {
                orientation = VERTICAL
                addView(bars[i], LayoutParams(LayoutParams.MATCH_PARENT, 6))
                addView(label, LayoutParams(LayoutParams.MATCH_PARENT, 28).apply { topMargin = 9 })
            }
            addView(column, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply { if (i > 0) marginStart = 10 })
        }
    }

    fun show(now: Int, fill: Float) = labels.forEachIndexed { i, label ->
        label.setTextColor(if (i == now) Color.WHITE else Tone.text3)
        label.typeface = if (i == now) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT
        bars[i].fill = if (i < now) 1f else if (i == now) fill else 0f
    }

    private class Bar(context: Context) : View(context) {
        var fill = 0f
            set(value) {
                if (field != value) {
                    field = value
                    invalidate()
                }
            }
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onDraw(canvas: Canvas) {
            paint.color = 0x33FFFFFF
            canvas.drawRoundRect(0f, 0f, width.toFloat(), 6f, 3f, 3f, paint)
            if (fill <= 0f) return
            paint.color = Tone.mint
            canvas.drawRoundRect(0f, 0f, width * fill.coerceAtMost(1f), 6f, 3f, 3f, paint)
        }
    }
}
