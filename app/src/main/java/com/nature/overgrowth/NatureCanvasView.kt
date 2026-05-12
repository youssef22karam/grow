package com.nature.overgrowth

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.View
import kotlin.math.*
import kotlin.random.Random

// ── Data models (mirrors the HTML boxRect / avoidRect / textRect objects) ──────

data class BoxRect(
    // travel boundary = box edges ± outerSpread  (vines stay inside this)
    val left: Float, val top: Float, val right: Float, val bottom: Float,
    // spawn origin  = actual box border edges  (vines start here, facing outward)
    val spawnLeft: Float,  val spawnTop: Float,
    val spawnRight: Float, val spawnBottom: Float
)

data class FRect(val left: Float, val top: Float, val right: Float, val bottom: Float)

// ── NatureCanvasView ───────────────────────────────────────────────────────────

class NatureCanvasView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    companion object {
        private const val OUTER_SPREAD   = 100f
        private const val TEXT_PADDING   = 10f
        private const val GRID_SIZE      = 12
        private const val GLOBAL_SPEED   = 0.25f
        private const val GRID_STRIDE    = 10000L
        private const val MAX_BRANCHES   = 600
        private const val HALF_PI        = (Math.PI / 2).toFloat()
        private const val TWO_PI         = (Math.PI * 2).toFloat()
    }

    // ── Entity lists ────────────────────────────────────────────────────────
    // Using ArrayDeque for O(1) indexed access + easy snapshot
    private val branches       = ArrayList<Branch>(256)
    private val leaves         = ArrayList<Leaf>(512)
    private val flowers        = ArrayList<Flower>(128)
    private val activeBranches = ArrayList<Branch>(64)
    private val activeLeaves   = ArrayList<Leaf>(128)
    private val activeFlowers  = ArrayList<Flower>(64)

    // ── Rects set from MainActivity ─────────────────────────────────────────
    var boxRects   = emptyList<BoxRect>()
    var avoidRects = emptyList<FRect>()
    var textRects  = emptyList<FRect>()

    // ── State ────────────────────────────────────────────────────────────────
    private var energyBudget    = 0f
    private val spatialGrid     = HashSet<Long>(4096)
    private var isFrozen        = true
    private var timeAccumulator = 0f
    private var loopRunning     = false

    // ── Counters callback ────────────────────────────────────────────────────
    var onCountsChanged: ((leaves: Int, flowers: Int, branches: Int) -> Unit)? = null

    // ── Paints ───────────────────────────────────────────────────────────────
    private val vinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#4a5c3c")
        style = Paint.Style.FILL
    }

    // ── Animation via Choreographer ──────────────────────────────────────────
    private val frameCallback = object : android.view.Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!loopRunning) return
            tick()
            invalidate()
            android.view.Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private fun startLoop() {
        if (!loopRunning) {
            loopRunning = true
            android.view.Choreographer.getInstance().postFrameCallback(frameCallback)
        }
    }

    fun stopLoop() {
        loopRunning = false
    }

    // ── Public API ────────────────────────────────────────────────────────────

    /** Called by button — mirrors the HTML autoGrow() */
    fun grow() {
        isFrozen = false
        autoGrow()
        postDelayed({ isFrozen = true }, 100)
        startLoop()
    }

    fun clearGrowth() {
        branches.clear();       activeBranches.clear()
        leaves.clear();         activeLeaves.clear()
        flowers.clear();        activeFlowers.clear()
        energyBudget    = 0f
        timeAccumulator = 0f
        spatialGrid.clear()
        isFrozen = true
        stopLoop()
        invalidate()
        onCountsChanged?.invoke(0, 0, 0)
    }

    // ── Tick: runs each frame ─────────────────────────────────────────────────

    private fun tick() {
        if (!isFrozen) {
            timeAccumulator += GLOBAL_SPEED
            while (timeAccumulator >= 1f) {
                updateAll()
                timeAccumulator -= 1f
            }
        }
        onCountsChanged?.invoke(leaves.size, flowers.size, branches.size)
        val stillAnimating = activeBranches.isNotEmpty() ||
                activeLeaves.isNotEmpty() || activeFlowers.isNotEmpty()
        if (!stillAnimating && isFrozen) stopLoop()
    }

    private fun updateAll() {
        // Iterate backwards so we can remove without index shift
        for (i in activeBranches.indices.reversed()) {
            val b = activeBranches[i]
            b.update()
            if (!b.active && b.thicknessAnimating == 0) activeBranches.removeAt(i)
        }
        for (i in activeLeaves.indices.reversed()) {
            val l = activeLeaves[i]; l.update()
            if (l.scale >= l.maxScale) activeLeaves.removeAt(i)
        }
        for (i in activeFlowers.indices.reversed()) {
            val f = activeFlowers[i]; f.update()
            if (f.scale >= f.maxScale) activeFlowers.removeAt(i)
        }
    }

    // ── Draw ──────────────────────────────────────────────────────────────────

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        for (b in branches) b.draw(canvas)
        for (l in leaves)   l.draw(canvas)
        for (f in flowers)  f.draw(canvas)
    }

    // ── autoGrow — mirrors HTML autoGrow() exactly ────────────────────────────

    private fun autoGrow() {
        if (branches.size > MAX_BRANCHES) return
        energyBudget += 6000f
        if (activeBranches.size < 20) {
            spawnNewRoots()
        } else {
            for (b in branches) {
                if (!b.active && Random.nextFloat() < 0.35f && b.baseThickness > 0.8f) {
                    b.active = true
                    b.maxDistance += 100f
                    activeBranches.add(b)
                }
            }
        }
    }

    /** Spawn root branches from actual box border edges — mirrors HTML spawnNewRoots() */
    private fun spawnNewRoots() {
        for (box in boxRects) {
            val spawnW = box.spawnRight  - box.spawnLeft
            val spawnH = box.spawnBottom - box.spawnTop
            val count  = 4 + Random.nextInt(3)
            repeat(count) {
                val edge = Random.nextInt(4)
                val x: Float; val y: Float; val baseAngle: Float
                when (edge) {
                    0 -> { // top edge → grow upward (away from box)
                        x = box.spawnLeft + Random.nextFloat() * spawnW
                        y = box.spawnTop
                        baseAngle = -HALF_PI
                    }
                    1 -> { // right edge → grow rightward
                        x = box.spawnRight
                        y = box.spawnTop + Random.nextFloat() * spawnH
                        baseAngle = 0f
                    }
                    2 -> { // bottom edge → grow downward
                        x = box.spawnLeft + Random.nextFloat() * spawnW
                        y = box.spawnBottom
                        baseAngle = HALF_PI
                    }
                    else -> { // left edge → grow leftward
                        x = box.spawnLeft
                        y = box.spawnTop + Random.nextFloat() * spawnH
                        baseAngle = Math.PI.toFloat()
                    }
                }
                // 25% chance: flip inward (grow into box padding area)
                var angle = if (Random.nextFloat() > 0.75f) baseAngle + Math.PI.toFloat() else baseAngle
                // jitter
                angle += (Random.nextFloat() - 0.5f) * 1.5f
                val b = Branch(x, y, angle, 4f + Random.nextFloat() * 4f, 0, box)
                branches.add(b); activeBranches.add(b)
            }
        }
    }

    // ── Spatial helpers (mirrors HTML exactly) ────────────────────────────────

    fun isPositionValid(x: Float, y: Float, parentBox: BoxRect): Boolean {
        if (x < parentBox.left || x > parentBox.right ||
            y < parentBox.top  || y > parentBox.bottom) return false
        for (r in avoidRects) {
            if (x > r.left && x < r.right && y > r.top && y < r.bottom) return false
        }
        return true
    }

    fun getMaxAllowedScale(
        x: Float, y: Float, baseMax: Float, unitRadius: Float, overlapAllowance: Float = 12f
    ): Float {
        var allowed = baseMax
        for (rect in textRects) {
            val cx   = x.coerceIn(rect.left, rect.right)
            val cy   = y.coerceIn(rect.top,  rect.bottom)
            val dist = sqrt((x - cx).pow(2) + (y - cy).pow(2))
            val cap  = (dist + overlapAllowance) / unitRadius
            if (cap < allowed) allowed = cap
        }
        return allowed
    }

    /** Called by Branch to plant a leaf or flower at (x,y) */
    fun trySpawnLeafOrFlower(x: Float, y: Float, angle: Float) {
        val gx  = (x / GRID_SIZE).toInt()
        val gy  = (y / GRID_SIZE).toInt()
        val key = (gx + 2000).toLong() * GRID_STRIDE + (gy + 2000)
        if (!spatialGrid.contains(key)) {
            spatialGrid.add(key)
            val sideAngle = angle + (if (Random.nextFloat() > 0.5f) 1f else -1f) *
                    (HALF_PI + (Random.nextFloat() - 0.5f))
            if (Random.nextFloat() < 0.06f) {
                val f = Flower(x, y, sideAngle)
                if (f.maxScale > 0.1f) { flowers.add(f); activeFlowers.add(f) }
            } else {
                val l = Leaf(x, y, sideAngle)
                if (l.maxScale > 0.1f) { leaves.add(l); activeLeaves.add(l) }
            }
        }
    }

    /** Called by Branch to fork */
    fun spawnChildBranch(x: Float, y: Float, angle: Float, thickness: Float, gen: Int, box: BoxRect) {
        val b = Branch(x, y, angle, thickness, gen, box)
        branches.add(b); activeBranches.add(b)
    }

    fun consumeEnergy(): Boolean {
        if (energyBudget <= 0f) return false
        energyBudget -= 1f
        return true
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // Branch inner class — exact port of the HTML Branch class
    // ═══════════════════════════════════════════════════════════════════════════

    inner class Branch(
        startX: Float, startY: Float, startAngle: Float,
        val baseThickness: Float,
        private val generation: Int,
        private val parentBox: BoxRect
    ) {
        var active = true
        var thicknessAnimating = 1
        var maxDistance = 200f + Random.nextFloat() * 350f

        private var x = startX
        private var y = startY
        private var angle = startAngle
        private val speed = 1.0f + Random.nextFloat() * 1.5f
        private var curlDirection = if (Random.nextFloat() > 0.5f) 1f else -1f
        private var turnBias = 0f
        private var distanceCovered = 0f

        // Each point: [x, y, angle, currentThickness, targetThickness]
        // Using FloatArray for less GC pressure
        private val pts = ArrayList<FloatArray>(128).also {
            it.add(floatArrayOf(startX, startY, startAngle, 0.1f, baseThickness))
        }

        fun update() {
            // Animate thickness for recently-added points
            if (thicknessAnimating > 0) {
                val startIdx = pts.size - thicknessAnimating
                var still = 0
                for (i in startIdx until pts.size) {
                    val p = pts[i]
                    if (p[3] < p[4]) {
                        p[3] = min(p[3] + 0.025f, p[4])
                        still++
                    }
                }
                thicknessAnimating = still
            }

            if (!active || !consumeEnergy()) return

            val lookAhead = 15f
            val turnSpeed = 0.35f
            val lx = x + cos(angle) * lookAhead
            val ly = y + sin(angle) * lookAhead

            if (!isPositionValid(lx, ly, parentBox)) {
                val la = angle - 0.7f
                val ra = angle + 0.7f
                val leftOk  = isPositionValid(x + cos(la) * lookAhead, y + sin(la) * lookAhead, parentBox)
                val rightOk = isPositionValid(x + cos(ra) * lookAhead, y + sin(ra) * lookAhead, parentBox)
                if (leftOk && !rightOk)  curlDirection = -1f
                if (rightOk && !leftOk)  curlDirection =  1f
                angle    += turnSpeed * curlDirection
                turnBias  = curlDirection * 0.15f
            } else {
                if (Random.nextFloat() < 0.05f) turnBias = (Random.nextFloat() - 0.5f) * 0.8f
                turnBias *= 0.85f
                angle    += turnBias + (Random.nextFloat() - 0.5f) * 0.18f
            }

            x += cos(angle) * speed
            y += sin(angle) * speed
            distanceCovered += speed

            val progression = distanceCovered / maxDistance
            val newThick    = max(0.3f, baseThickness * (1f - progression * 0.85f))
            pts.add(floatArrayOf(x, y, angle, 0.1f, newThick))
            thicknessAnimating++

            // Leaf/flower spawn
            if (Random.nextFloat() < 0.04f) {
                trySpawnLeafOrFlower(x, y, angle)
            }

            // End of travel → fork
            if (distanceCovered > maxDistance) {
                active = false
                if (newThick > 0.8f && generation < 5) {
                    val forks = if (Random.nextFloat() > 0.3f) 2 else 1
                    repeat(forks) {
                        val forkAngle = angle + (Random.nextFloat() - 0.5f) * 1.5f
                        spawnChildBranch(x, y, forkAngle, newThick * 0.9f, generation + 1, parentBox)
                    }
                }
            }
        }

        fun draw(canvas: Canvas) {
            val n = pts.size
            if (n < 2) return

            val path = Path()

            if (n == 2) {
                // Two-point branch: simple quad
                val p0 = pts[0]; val p1 = pts[1]
                val a0 = p0[2] + HALF_PI; val r0 = p0[3] * 0.5f
                val a1 = p1[2] + HALF_PI; val r1 = p1[3] * 0.5f
                path.moveTo(p0[0] + cos(a0) * r0, p0[1] + sin(a0) * r0)
                path.lineTo(p1[0] + cos(a1) * r1, p1[1] + sin(a1) * r1)
                path.lineTo(p1[0] - cos(a1) * r1, p1[1] - sin(a1) * r1)
                path.lineTo(p0[0] - cos(a0) * r0, p0[1] - sin(a0) * r0)
                path.close()
            } else {
                // Right edge forward with bezier through midpoints
                var p = pts[0]
                var a = p[2] + HALF_PI; var r = p[3] * 0.5f
                var prevRx = p[0] + cos(a) * r; var prevRy = p[1] + sin(a) * r

                p = pts[1]; a = p[2] + HALF_PI; r = p[3] * 0.5f
                var curRx = p[0] + cos(a) * r; var curRy = p[1] + sin(a) * r
                path.moveTo((prevRx + curRx) * 0.5f, (prevRy + curRy) * 0.5f)
                prevRx = curRx; prevRy = curRy

                for (i in 2 until n) {
                    p = pts[i]; a = p[2] + HALF_PI; r = p[3] * 0.5f
                    curRx = p[0] + cos(a) * r; curRy = p[1] + sin(a) * r
                    path.quadTo(prevRx, prevRy, (prevRx + curRx) * 0.5f, (prevRy + curRy) * 0.5f)
                    prevRx = curRx; prevRy = curRy
                }
                path.lineTo(prevRx, prevRy) // tip-right

                // Left edge backward
                p = pts[n - 1]; a = p[2] + HALF_PI; r = p[3] * 0.5f
                var prevLx = p[0] - cos(a) * r; var prevLy = p[1] - sin(a) * r
                path.lineTo(prevLx, prevLy)

                for (i in n - 2 downTo 1) {
                    p = pts[i]; a = p[2] + HALF_PI; r = p[3] * 0.5f
                    val curLx = p[0] - cos(a) * r; val curLy = p[1] - sin(a) * r
                    path.quadTo(prevLx, prevLy, (prevLx + curLx) * 0.5f, (prevLy + curLy) * 0.5f)
                    prevLx = curLx; prevLy = curLy
                }
                path.lineTo(prevLx, prevLy)
                path.close()
            }

            canvas.drawPath(path, vinePaint)

            // Rounded caps
            val first = pts[0]; val last = pts[n - 1]
            if (first[3] > 0f) canvas.drawCircle(first[0], first[1], first[3] * 0.5f, vinePaint)
            if (last[3]  > 0f) canvas.drawCircle(last[0],  last[1],  last[3]  * 0.5f, vinePaint)
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // Leaf inner class — exact port of HTML Leaf
    // ═══════════════════════════════════════════════════════════════════════════

    inner class Leaf(
        private val x: Float, private val y: Float, private val angle: Float
    ) {
        var scale   = 0f
        val maxScale: Float

        private val leafColor: Int
        private val veinAlpha: Int = 30

        private val leafPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val veinPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.2f
            strokeCap = Paint.Cap.ROUND
        }

        init {
            val desired = if (Random.nextFloat() < 0.25f)
                1.8f + Random.nextFloat() * 1.2f
            else
                0.6f + Random.nextFloat() * 0.9f
            maxScale  = getMaxAllowedScale(x, y, desired, 36f, 12f)
            val hue   = (85 + (Random.nextFloat() * 30).toInt())
            val sat   = (50 + (Random.nextFloat() * 25).toInt()) / 100f
            val lit   = (35 + (Random.nextFloat() * 15).toInt()) / 100f
            leafColor = hslToColor(hue, sat, lit)
        }

        fun update() {
            scale = min(scale + 0.05f, maxScale)
        }

        fun draw(canvas: Canvas) {
            if (scale <= 0f) return
            canvas.save()
            canvas.translate(x, y)
            canvas.rotate(Math.toDegrees(angle.toDouble()).toFloat())
            canvas.scale(scale, scale)

            // Leaf shape: two quadratic curves meeting at origin
            val path = Path()
            path.moveTo(0f, 0f)
            path.quadTo(15f, -19f, 35f, 0f)
            path.quadTo(15f,  19f,  0f, 0f)
            leafPaint.color = leafColor
            canvas.drawPath(path, leafPaint)

            // Midrib vein
            val veinPath = Path()
            veinPath.moveTo(0f, 0f)
            veinPath.quadTo(18f, -3f, 30f, 0f)
            veinPaint.color = Color.argb(veinAlpha, 0, 0, 0)
            canvas.drawPath(veinPath, veinPaint)

            canvas.restore()
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // Flower inner class — exact port of HTML Flower
    // ═══════════════════════════════════════════════════════════════════════════

    inner class Flower(
        private val x: Float, private val y: Float, private val angle: Float
    ) {
        var scale    = 0f
        val maxScale: Float

        private val petalColor: Int
        private val petals:     Int
        private val angleStep:  Float

        private val petalPaint  = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val centerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL; color = Color.parseColor("#FFCC00")
        }

        init {
            val desired  = 0.9f + Random.nextFloat() * 1.0f
            maxScale     = getMaxAllowedScale(x, y, desired, 20f, 0f)
            val hues     = intArrayOf(330, 280, 0, 45)
            val hue      = hues[Random.nextInt(4)]
            val sat      = if (hue == 0) 0 else (70 + Random.nextInt(30))
            val lit      = if (hue == 0) 95 else (60 + Random.nextInt(20))
            petalColor   = hslToColor(hue, sat / 100f, lit / 100f)
            petals       = 4 + Random.nextInt(3)
            angleStep    = TWO_PI / petals
        }

        fun update() { scale = min(scale + 0.04f, maxScale) }

        fun draw(canvas: Canvas) {
            if (scale <= 0f) return
            canvas.save()
            canvas.translate(x, y)
            canvas.rotate(Math.toDegrees(angle.toDouble()).toFloat())
            canvas.scale(scale, scale)

            petalPaint.color = petalColor
            repeat(petals) {
                canvas.drawOval(RectF(11f - 14f, -7f, 11f + 14f, 7f), petalPaint)
                canvas.rotate(Math.toDegrees(angleStep.toDouble()).toFloat())
            }
            canvas.drawCircle(0f, 0f, 5.5f, centerPaint)
            canvas.restore()
        }
    }
}

// ── HSL → ARGB ────────────────────────────────────────────────────────────────

fun hslToColor(hDeg: Int, s: Float, l: Float): Int {
    val h = hDeg / 360f
    val c = (1f - abs(2f * l - 1f)) * s
    val x = c * (1f - abs((h * 6f) % 2f - 1f))
    val m = l - c / 2f
    val (r, g, b) = when ((h * 6f).toInt()) {
        0 -> Triple(c, x, 0f); 1 -> Triple(x, c, 0f)
        2 -> Triple(0f, c, x); 3 -> Triple(0f, x, c)
        4 -> Triple(x, 0f, c); else -> Triple(c, 0f, x)
    }
    return Color.rgb(((r + m) * 255).toInt(), ((g + m) * 255).toInt(), ((b + m) * 255).toInt())
}
