package io.github.alexvishnevsky.pbrview

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import java.util.Locale
import kotlin.math.hypot

/**
 * Shows a map's source image with four draggable corners. Corners are kept as
 * fractions of the image: top-left, top-right, bottom-right, bottom-left.
 */
class QuadView(activity: Activity, private val onChange: () -> Unit) : View(activity) {
    var bitmap: Bitmap? = null
        set(value) {
            field = value
            invalidate()
        }
    val quad = MaterialStore.WHOLE.copyOf()
    private val frame = RectF()
    private var active = -1
    private val density = activity.resources.displayMetrics.density
    private val image = Paint(Paint.FILTER_BITMAP_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        color = Color.rgb(255, 216, 107)
    }
    private val handle = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 216, 107) }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        textSize = 11f * density
        textAlign = Paint.Align.CENTER
    }
    private val shade = Paint().apply { color = Color.argb(140, 0, 0, 0) }

    override fun onDraw(canvas: Canvas) {
        val b = bitmap ?: return
        // Fit the image with a margin so corners at the edges stay grabbable.
        val m = 18f * density
        val k = minOf((width - 2 * m) / b.width, (height - 2 * m) / b.height)
        val w = b.width * k
        val h = b.height * k
        frame.set((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2)
        canvas.drawBitmap(b, null, frame, image)
        val path = Path()
        for (i in 0 until 4) {
            val x = frame.left + quad[i * 2] * w
            val y = frame.top + quad[i * 2 + 1] * h
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
        // Darken everything outside the quad.
        val outside = Path().apply {
            addRect(0f, 0f, width.toFloat(), height.toFloat(), Path.Direction.CW)
            fillType = Path.FillType.EVEN_ODD
            addPath(path)
        }
        canvas.drawPath(outside, shade)
        canvas.drawPath(path, line)
        for (i in 0 until 4) {
            val x = frame.left + quad[i * 2] * w
            val y = frame.top + quad[i * 2 + 1] * h
            canvas.drawCircle(x, y, (if (i == active) 13f else 10f) * density, handle)
            canvas.drawText(NAMES[i], x, y + 4f * density, label)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (bitmap == null || frame.width() <= 0f) return false
        val fx = ((event.x - frame.left) / frame.width()).coerceIn(0f, 1f)
        val fy = ((event.y - frame.top) / frame.height()).coerceIn(0f, 1f)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                active = (0 until 4).minByOrNull {
                    hypot(frame.left + quad[it * 2] * frame.width() - event.x, frame.top + quad[it * 2 + 1] * frame.height() - event.y)
                } ?: -1
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> if (active >= 0) {
                quad[active * 2] = fx
                quad[active * 2 + 1] = fy
                onChange()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> active = -1
        }
        invalidate()
        return true
    }

    companion object {
        val NAMES = arrayOf("↖", "↗", "↘", "↙")
    }
}

/** Bottom sheet: the corner view, presets, and an X/Y slider per corner for fine work. */
object QuadEditor {
    private const val STEPS = 2000

    fun open(
        activity: Activity,
        root: FrameLayout,
        store: MaterialStore,
        slot: MaterialStore.Slot,
        onClosed: () -> Unit,
    ) {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(28))
        }
        val sheet = ScrollView(activity).apply {
            addView(column)
            background = GradientDrawable().apply {
                setColor(Color.argb(235, 16, 18, 22))
                cornerRadii = floatArrayOf(40f, 40f, 40f, 40f, 0f, 0f, 0f, 0f)
            }
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (activity.resources.displayMetrics.heightPixels * 0.62f).toInt(),
            ).apply { gravity = Gravity.BOTTOM }
        }

        val syncers = mutableListOf<() -> Unit>()
        val view = QuadView(activity) { syncers.forEach { it() } }
        store.quadOf(slot).copyInto(view.quad)

        fun row(vararg buttons: Pair<String, () -> Unit>) = LinearLayout(activity).apply {
            for ((text, action) in buttons) {
                addView(
                    Button(activity).apply {
                        this.text = text
                        isAllCaps = false
                        setOnClickListener { action() }
                    },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                )
            }
        }
        fun close() {
            root.removeView(sheet)
            onClosed()
        }
        fun preset(q: FloatArray): () -> Unit = {
            q.copyInto(view.quad)
            view.invalidate()
            syncers.forEach { it() }
        }

        column.addView(TextView(activity).apply {
            text = "${slot.title}: кути області"
            textSize = 16f
            setTextColor(Color.WHITE)
        })
        column.addView(row(
            "Застосувати" to { store.setQuad(slot, view.quad) },
            "Готово" to {
                store.setQuad(slot, view.quad)
                close()
            },
            "Скасувати" to { close() },
        ))
        column.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(300)))
        column.addView(row(
            "Ціле" to preset(MaterialStore.WHOLE),
            "↖" to preset(MaterialStore.quarter(0)),
            "↗" to preset(MaterialStore.quarter(1)),
            "↙" to preset(MaterialStore.quarter(2)),
            "↘" to preset(MaterialStore.quarter(3)),
        ))

        val corners = arrayOf("Лівий верхній ↖", "Правий верхній ↗", "Правий нижній ↘", "Лівий нижній ↙")
        for (i in 0 until 8) {
            val label = TextView(activity).apply {
                setTextColor(Color.WHITE)
                textSize = 13f
                setPadding(0, dp(6), 0, 0)
            }
            val bar = SeekBar(activity).apply { max = STEPS }
            fun show() {
                label.text = String.format(Locale.US, "%s, %s: %.4f", corners[i / 2], if (i % 2 == 0) "X" else "Y", view.quad[i])
            }
            fun sync() {
                bar.progress = (view.quad[i] * STEPS).toInt()
                show()
            }
            bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    view.quad[i] = progress.toFloat() / STEPS
                    view.invalidate()
                    show()
                }

                override fun onStartTrackingTouch(s: SeekBar) = Unit
                override fun onStopTrackingTouch(s: SeekBar) = Unit
            })
            sync()
            syncers += { sync() }
            column.addView(label)
            column.addView(bar)
        }

        root.addView(sheet)
        store.preview(slot, 1024) { bitmap ->
            if (bitmap == null) {
                column.addView(TextView(activity).apply {
                    text = "Для цієї карти ще не вибрано файл"
                    setTextColor(Color.rgb(255, 120, 100))
                }, 1)
            }
            view.bitmap = bitmap
        }
    }
}
