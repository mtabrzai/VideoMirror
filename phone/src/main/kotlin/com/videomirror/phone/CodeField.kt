package com.videomirror.phone

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.InputFilter
import android.text.InputType
import android.util.AttributeSet
import android.view.inputmethod.EditorInfo
import androidx.appcompat.widget.AppCompatEditText
import com.videomirror.core.RoomCode
import com.videomirror.shared.R as SharedR

/** Four boxes for the room code. Underneath it's one ordinary text field, so any keyboard or screen reader works. */
class CodeField @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : AppCompatEditText(context, attrs) {
    /** Called when the last letter is typed. */
    var onComplete: (String) -> Unit = {}

    private val unit = resources.displayMetrics.density
    private val gap = 10 * unit
    private val corner = 14 * unit
    private val face = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(SharedR.color.ink_raised) }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.5f * unit }
    private val letter = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(SharedR.color.amber)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }
    private val line = context.getColor(SharedR.color.ink_line)
    private val cyan = context.getColor(SharedR.color.cyan)
    private val box = RectF()

    init {
        background = null
        isCursorVisible = false
        setTextIsSelectable(false)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        imeOptions = EditorInfo.IME_ACTION_GO or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        // Letters that are never in a code are left out as they're typed.
        val clean = InputFilter { source, start, end, _, _, _ ->
            val typed = source.subSequence(start, end).toString()
            val kept = typed.uppercase(java.util.Locale.ROOT).filter { it in RoomCode.LETTERS }
            if (kept == typed) null else kept
        }
        filters = arrayOf(clean, InputFilter.LengthFilter(RoomCode.LENGTH))
    }

    override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) {
        super.onTextChanged(text, start, before, count)
        invalidate()
        if (count > 0 && text?.length == RoomCode.LENGTH) post { if (length() == RoomCode.LENGTH) onComplete(getText().toString()) }
    }

    override fun onSelectionChanged(start: Int, end: Int) {
        // Typing always goes on at the end.
        val last = length()
        if (start != last || end != last) setSelection(last) else super.onSelectionChanged(start, end)
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val width = resolveSize((4 * 68 * unit + 3 * gap).toInt(), widthSpec)
        val height = minOf((width - 3 * gap) / 4 * 1.2f, 84 * unit)
        setMeasuredDimension(width, height.toInt())
    }

    override fun onDraw(canvas: Canvas) {
        val tile = (width - 3 * gap) / 4
        letter.textSize = height * 0.62f
        val middle = height / 2f - (letter.ascent() + letter.descent()) / 2
        val now = length()
        for (i in 0 until 4) {
            val left = i * (tile + gap) + scrollX
            box.set(left + unit, unit, left + tile - unit, height - unit)
            canvas.drawRoundRect(box, corner, corner, face)
            edge.color = if (isEnabled && i == minOf(now, 3)) cyan else line
            canvas.drawRoundRect(box, corner, corner, edge)
            text?.getOrNull(i)?.let { canvas.drawText(it.toString(), box.centerX(), middle, letter) }
        }
    }
}
