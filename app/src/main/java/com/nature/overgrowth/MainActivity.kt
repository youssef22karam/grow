package com.nature.overgrowth

import android.animation.ValueAnimator
import android.os.Bundle
import android.view.View
import android.view.ViewTreeObserver
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.cardview.widget.CardView

class MainActivity : AppCompatActivity() {

    companion object {
        private const val OUTER_SPREAD  = 100f   // mirrors HTML config.outerSpread
        private const val TEXT_PADDING  = 10f    // mirrors HTML config.textPadding
    }

    private lateinit var natureCanvas : NatureCanvasView
    private lateinit var contentFrame : FrameLayout
    private lateinit var btnGrow      : Button
    private lateinit var btnClear     : Button
    private lateinit var leafCount    : TextView
    private lateinit var flowerCount  : TextView
    private lateinit var branchCount  : TextView

    // IDs of boxes that get vines
    private val boxIds = listOf(R.id.box1, R.id.box2, R.id.box3, R.id.box4, R.id.box5)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        natureCanvas = findViewById(R.id.natureCanvas)
        contentFrame = findViewById(R.id.contentFrame)
        btnGrow      = findViewById(R.id.btnGrow)
        btnClear     = findViewById(R.id.btnClear)
        leafCount    = findViewById(R.id.leafCount)
        flowerCount  = findViewById(R.id.flowerCount)
        branchCount  = findViewById(R.id.branchCount)

        // Counter updates
        natureCanvas.onCountsChanged = { l, f, b ->
            runOnUiThread {
                leafCount.text   = l.toString()
                flowerCount.text = f.toString()
                branchCount.text = b.toString()
            }
        }

        // Feed rects once layout is ready
        contentFrame.viewTreeObserver.addOnGlobalLayoutListener(
            object : ViewTreeObserver.OnGlobalLayoutListener {
                override fun onGlobalLayout() {
                    contentFrame.viewTreeObserver.removeOnGlobalLayoutListener(this)
                    feedRects()
                }
            }
        )

        btnGrow.setOnClickListener {
            feedRects()
            natureCanvas.grow()
            pulse(btnGrow)
        }

        btnClear.setOnClickListener {
            natureCanvas.clearGrowth()
            pulse(btnClear)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        natureCanvas.stopLoop()
    }

    /**
     * Measures each box relative to contentFrame and builds BoxRect / avoidRect / textRect
     * lists that mirror exactly what the HTML does with getBoundingClientRect().
     *
     *   boxRect  = box edges ± OUTER_SPREAD   → vines travel within this zone
     *   avoidRect = box inner area + TEXT_PADDING expansion → vines steer away
     *   textRect  = exact box inner area       → leaf/flower scale cap
     */
    private fun feedRects() {
        val frameLoc = IntArray(2)
        contentFrame.getLocationInWindow(frameLoc)

        val boxes   = mutableListOf<BoxRect>()
        val avoids  = mutableListOf<FRect>()
        val texts   = mutableListOf<FRect>()

        for (id in boxIds) {
            val v = findViewById<View>(id) ?: continue
            val loc = IntArray(2)
            v.getLocationInWindow(loc)

            // Position in contentFrame coordinate space (same as NatureCanvasView)
            val left   = (loc[0] - frameLoc[0]).toFloat()
            val top    = (loc[1] - frameLoc[1]).toFloat()
            val right  = left + v.width.toFloat()
            val bottom = top  + v.height.toFloat()

            // Travel zone = box edges ± OUTER_SPREAD
            boxes.add(BoxRect(
                left   = left   - OUTER_SPREAD,
                top    = top    - OUTER_SPREAD,
                right  = right  + OUTER_SPREAD,
                bottom = bottom + OUTER_SPREAD,
                // Spawn origin = actual box border
                spawnLeft   = left,   spawnTop    = top,
                spawnRight  = right,  spawnBottom = bottom
            ))

            // Text/avoidance zone = box inner area (with padding buffer around text)
            val p = TEXT_PADDING
            avoids.add(FRect(left + p, top + p, right - p, bottom - p))
            texts.add( FRect(left,     top,     right,     bottom))
        }

        natureCanvas.boxRects   = boxes
        natureCanvas.avoidRects = avoids
        natureCanvas.textRects  = texts
    }

    private fun pulse(v: View) {
        ValueAnimator.ofFloat(1f, 0.92f, 1f).apply {
            duration = 160
            addUpdateListener { a ->
                val s = a.animatedValue as Float
                v.scaleX = s; v.scaleY = s
            }
            start()
        }
    }
}
