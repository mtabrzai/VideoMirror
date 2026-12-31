package com.videomirror.tv

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import com.videomirror.shared.R as SharedR

/** The room code on four tiles, with their reflection underneath: the "mirror" in VideoMirror. */
class CodeView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    var code: String = ""
        set(value) {
            field = value
            // Screen readers should spell it out, not try to pronounce it.
            contentDescription = context.getString(R.string.code_spoken, value.toList().joinToString(" "))
            invalidate()
        }

    private val unit = resources.displayMetrics.density
    private val tile = 84 * unit
    private val tileHeight = 100 * unit
    private val gap = 12 * unit
    private val mirrorGap = 5 * unit
    private val mirrorHeight = 44 * unit
    private val corner = 14 * unit
    private val ink = context.getColor(SharedR.color.ink)

    private val face = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(SharedR.color.ink_raised) }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(SharedR.color.ink_line)
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * unit
    }
    private val letter = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(SharedR.color.amber)
        textAlign = Paint.Align.CENTER
        textSize = 68 * unit
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }
    private val fade = Paint()
    private val box = RectF()

    override fun onMeasure(widthSpec: Int, heightSpec: Int) = setMeasuredDimension(
        resolveSize((tile * 4 + gap * 3 + 2 * unit).toInt(), widthSpec),
        resolveSize((tileHeight + mirrorGap + mirrorHeight).toInt(), heightSpec),
    )

    override fun onSizeChanged(w: Int, h: Int, oldW: Int, oldH: Int) {
        val top = tileHeight + mirrorGap
        fade.shader = LinearGradient(0f, top, 0f, top + mirrorHeight, (ink and 0xFFFFFF) or (0xB0 shl 24), ink, Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        tiles(canvas)
        val top = tileHeight + mirrorGap
        canvas.save()
        canvas.clipRect(0f, top, width.toFloat(), top + mirrorHeight)
        canvas.translate(0f, top + tileHeight)
        canvas.scale(1f, -1f)
        tiles(canvas)
        canvas.restore()
        canvas.drawRect(0f, top, width.toFloat(), top + mirrorHeight, fade)
    }

    private fun tiles(canvas: Canvas) {
        val middle = tileHeight / 2 - (letter.ascent() + letter.descent()) / 2
        for (i in 0 until 4) {
            val left = unit + i * (tile + gap)
            box.set(left, unit, left + tile, tileHeight - unit)
            canvas.drawRoundRect(box, corner, corner, face)
            canvas.drawRoundRect(box, corner, corner, edge)
            code.getOrNull(i)?.let { canvas.drawText(it.toString(), box.centerX(), middle, letter) }
        }
    }
}
