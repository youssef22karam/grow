package com.nature.overgrowth

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.View
import kotlin.math.*
import kotlin.random.Random

// ── Rect data classes (mirror HTML objects exactly) ────────────────────────────

data class BoxRect(
    // Travel boundary = actual box edges ± OUTER_SPREAD
    val left: Float, val top: Float, val right: Float, val bottom: Float,
    // Spawn origin = actual box border edges (vines start here)
    val spawnLeft: Float, val spawnTop: Float,
    val spawnRight: Float, val spawnBottom: Float
)

data class FRect(val left: Float, val top: Float, val right: Float, val bottom: Float)

// ── NatureCanvasView ───────────────────────────────────────────────────────────

class NatureCanvasView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    // ── Constants ─────────────────────────────────────────────────────────────
    private val OUTER_SPREAD  = 20f       // max pixels OUTSIDE the box border (user request)
    private val TEXT_PADDING  = 10f       // mirrors HTML config.textPadding
    private val GRID_SIZE     = 12
    private val GLOBAL_SPEED  = 0.25f
    private val GRID_STRIDE   = 10000L
    private val MAX_BRANCHES  = 300       // hard cap to prevent memory issues
    private val HALF_PI       = (Math.PI / 2).toFloat()
    private val TWO_PI        = (Math.PI * 2).toFloat()

    // ── Shared paints (created once, never per-frame) ─────────────────────────
    private val vinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#4a5c3c"); style = Paint.Style.FILL
    }
    private val leafPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val veinPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 1.2f; strokeCap = Paint.Cap.ROUND
    }
    private val petalPaint  = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val centerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL; color = Color.parseColor("#FFCC00")
    }

    // ── Static bitmap cache — completed entities drawn once, reused every frame ─
    // This is the key perf optimisation: only animating entities redraw each frame
    private var staticBitmap: Bitmap? = null
    private var staticCanvas: Canvas? = null
    private var staticDirty  = false     // set true whenever an entity finishes

    // ── Entity lists ──────────────────────────────────────────────────────────
    private val branches       = ArrayList<Branch>(256)
    private val leaves         = ArrayList<Leaf>(512)
    private val flowers        = ArrayList<Flower>(128)
    private val activeBranches = ArrayList<Branch>(64)
    private val activeLeaves   = ArrayList<Leaf>(128)
    private val activeFlowers  = ArrayList<Flower>(64)

    // ── Rects fed from MainActivity ───────────────────────────────────────────
    var boxRects   = emptyList<BoxRect>()
    var avoidRects = emptyList<FRect>()   // text elements expanded by TEXT_PADDING (vine avoidance)
    var textRects  = emptyList<FRect>()   // exact text bounds (leaf/flower scale cap)

    // ── State ─────────────────────────────────────────────────────────────────
    private var energyBudget    = 0f
    private val spatialGrid     = HashSet<Long>(4096)
    private var isFrozen        = true
    private var timeAccumulator = 0f
    private var loopRunning     = false

    var onCountsChanged: ((leaves: Int, flowers: Int, branches: Int) -> Unit)? = null

    init {
        // GPU-accelerated layer — hardware renders the View to a texture
        setLayerType(LAYER_TYPE_HARDWARE, null)
    }

    // ── Choreographer loop ────────────────────────────────────────────────────

    private val frameCallback = object : android.view.Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!loopRunning) return
            tick()
            invalidate()
            android.view.Choreographer.getInstance().postFrameCallback(this)
        }
    }

    fun startLoop() {
        if (!loopRunning) {
            loopRunning = true
            android.view.Choreographer.getInstance().postFrameCallback(frameCallback)
        }
    }

    fun stopLoop() { loopRunning = false }

    // ── Public API ────────────────────────────────────────────────────────────

    fun grow() {
        isFrozen = false
        autoGrow()
        postDelayed({ isFrozen = true }, 100)
        startLoop()
    }

    fun clearGrowth() {
        branches.clear(); activeBranches.clear()
        leaves.clear();   activeLeaves.clear()
        flowers.clear();  activeFlowers.clear()
        energyBudget = 0f; timeAccumulator = 0f
        spatialGrid.clear()
        isFrozen = true; staticDirty = false
        stopLoop()
        // Wipe static cache
        staticCanvas?.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        invalidate()
        onCountsChanged?.invoke(0, 0, 0)
    }

    // ── Tick ──────────────────────────────────────────────────────────────────

    private fun tick() {
        if (!isFrozen) {
            timeAccumulator += GLOBAL_SPEED
            while (timeAccumulator >= 1f) {
                stepAll()
                timeAccumulator -= 1f
            }
        }
        onCountsChanged?.invoke(leaves.size, flowers.size, branches.size)
        val stillAnimating = activeBranches.isNotEmpty() ||
                activeLeaves.isNotEmpty() || activeFlowers.isNotEmpty()
        if (!stillAnimating && isFrozen) stopLoop()
    }

    private fun stepAll() {
        for (i in activeBranches.indices.reversed()) {
            val b = activeBranches[i]
            b.update()
            if (!b.active && b.thicknessAnimating == 0) {
                activeBranches.removeAt(i)
                staticDirty = true   // branch finished → rebuild cache
            }
        }
        for (i in activeLeaves.indices.reversed()) {
            val l = activeLeaves[i]; l.update()
            if (l.scale >= l.maxScale) { activeLeaves.removeAt(i); staticDirty = true }
        }
        for (i in activeFlowers.indices.reversed()) {
            val f = activeFlowers[i]; f.update()
            if (f.scale >= f.maxScale) { activeFlowers.removeAt(i); staticDirty = true }
        }
    }

    // ── Draw — static bitmap + dynamic overlay ────────────────────────────────

    override fun onDraw(canvas: Canvas) {
        val w = width; val h = height
        if (w <= 0 || h <= 0) return

        // ── Rebuild static cache when an entity finished animating ─────────
        if (staticDirty || staticBitmap == null ||
            staticBitmap!!.width != w || staticBitmap!!.height != h) {

            if (staticBitmap == null || staticBitmap!!.width != w || staticBitmap!!.height != h) {
                staticBitmap?.recycle()
                staticBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                staticCanvas  = Canvas(staticBitmap!!)
            }
            val sc = staticCanvas!!
            sc.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            for (b in branches) if (!b.active && b.thicknessAnimating == 0) b.draw(sc)
            for (l in leaves)   if (l.scale >= l.maxScale) l.draw(sc)
            for (f in flowers)  if (f.scale >= f.maxScale) f.draw(sc)
            staticDirty = false
        }

        // 1. Blit static layer (near-zero cost)
        staticBitmap?.let { canvas.drawBitmap(it, 0f, 0f, null) }

        // 2. Draw only the currently-animating entities on top
        for (b in activeBranches) b.draw(canvas)
        for (l in activeLeaves)   l.draw(canvas)
        for (f in activeFlowers)  f.draw(canvas)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        stopLoop()
        staticBitmap?.recycle()
        staticBitmap = null
    }

    // ── Growth logic — mirrors HTML autoGrow() and spawnNewRoots() exactly ────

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

    /**
     * Spawn root branches from actual box border edges.
     * Angles mirror HTML EXACTLY:
     *   edge 0 (top)    → angle = +HALF_PI  (points DOWN = into box)
     *   edge 1 (right)  → angle = PI        (points LEFT = into box)
     *   edge 2 (bottom) → angle = -HALF_PI  (points UP   = into box)
     *   edge 3 (left)   → angle = 0         (points RIGHT = into box)
     * 25% chance: angle flipped to grow outward instead.
     */
    private fun spawnNewRoots() {
        for (box in boxRects) {
            val spawnW = box.spawnRight  - box.spawnLeft
            val spawnH = box.spawnBottom - box.spawnTop
            val count  = 4 + Random.nextInt(3)
            repeat(count) {
                val edge = Random.nextInt(4)
                val x: Float; val y: Float; var angle: Float
                when (edge) {
                    0 -> { x = box.spawnLeft + Random.nextFloat() * spawnW; y = box.spawnTop;    angle =  HALF_PI }
                    1 -> { x = box.spawnRight;  y = box.spawnTop + Random.nextFloat() * spawnH; angle =  Math.PI.toFloat() }
                    2 -> { x = box.spawnLeft + Random.nextFloat() * spawnW; y = box.spawnBottom; angle = -HALF_PI }
                    else -> { x = box.spawnLeft; y = box.spawnTop + Random.nextFloat() * spawnH; angle = 0f }
                }
                if (Random.nextFloat() > 0.75f) angle += Math.PI.toFloat()  // 25% outward
                angle += (Random.nextFloat() - 0.5f) * 1.5f
                val b = Branch(x, y, angle, 4f + Random.nextFloat() * 4f, 0, box)
                branches.add(b); activeBranches.add(b)
            }
        }
    }

    // ── Spatial helpers — exact ports of HTML functions ───────────────────────

    /** Mirrors HTML isPositionValid() */
    fun isPositionValid(x: Float, y: Float, parentBox: BoxRect): Boolean {
        if (x < parentBox.left || x > parentBox.right ||
            y < parentBox.top  || y > parentBox.bottom) return false
        for (r in avoidRects) {
            if (x > r.left && x < r.right && y > r.top && y < r.bottom) return false
        }
        return true
    }

    /** Mirrors HTML getMaxAllowedScale() */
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

    fun trySpawnLeafOrFlower(x: Float, y: Float, angle: Float) {
        val key = ((x / GRID_SIZE).toInt() + 2000).toLong() * GRID_STRIDE +
                  ((y / GRID_SIZE).toInt() + 2000).toLong()
        if (spatialGrid.add(key)) {
            val side = angle + (if (Random.nextFloat() > 0.5f) 1f else -1f) *
                    (HALF_PI + (Random.nextFloat() - 0.5f))
            if (Random.nextFloat() < 0.06f) {
                Flower(x, y, side).also { if (it.maxScale > 0.1f) { flowers.add(it); activeFlowers.add(it) } }
            } else {
                Leaf(x, y, side).also { if (it.maxScale > 0.1f) { leaves.add(it); activeLeaves.add(it) } }
            }
        }
    }

    fun spawnChildBranch(x: Float, y: Float, angle: Float, thickness: Float, gen: Int, box: BoxRect) {
        Branch(x, y, angle, thickness, gen, box).also { branches.add(it); activeBranches.add(it) }
    }

    fun consumeEnergy(): Boolean {
        if (energyBudget <= 0f) return false
        energyBudget -= 1f; return true
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // Branch — exact HTML port + cached Path for perf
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

        private var x = startX; private var y = startY; private var angle = startAngle
        private val speed = 1.0f + Random.nextFloat() * 1.5f
        private var curlDirection = if (Random.nextFloat() > 0.5f) 1f else -1f
        private var turnBias = 0f
        private var distanceCovered = 0f

        // FloatArray per point: [x, y, angle, currentThickness, targetThickness]
        private val pts = ArrayList<FloatArray>(128).also {
            it.add(floatArrayOf(startX, startY, startAngle, 0.1f, baseThickness))
        }

        // Cached path — only rebuilt when pts list grows or thickness changes
        private val cachedPath = Path()
        private var pathDirty  = true

        fun update() {
            // Animate thickness fill-in
            if (thicknessAnimating > 0) {
                val startIdx = pts.size - thicknessAnimating; var still = 0
                for (i in startIdx until pts.size) {
                    val p = pts[i]
                    if (p[3] < p[4]) { p[3] = min(p[3] + 0.025f, p[4]); still++ }
                }
                thicknessAnimating = still
                pathDirty = true
            }

            if (!active || !consumeEnergy()) return

            val lx = x + cos(angle) * 15f; val ly = y + sin(angle) * 15f
            if (!isPositionValid(lx, ly, parentBox)) {
                val la = angle - 0.7f; val ra = angle + 0.7f
                val lOk = isPositionValid(x + cos(la) * 15f, y + sin(la) * 15f, parentBox)
                val rOk = isPositionValid(x + cos(ra) * 15f, y + sin(ra) * 15f, parentBox)
                if (lOk && !rOk) curlDirection = -1f
                if (rOk && !lOk) curlDirection =  1f
                angle += 0.35f * curlDirection; turnBias = curlDirection * 0.15f
            } else {
                if (Random.nextFloat() < 0.05f) turnBias = (Random.nextFloat() - 0.5f) * 0.8f
                turnBias *= 0.85f
                angle += turnBias + (Random.nextFloat() - 0.5f) * 0.18f
            }

            x += cos(angle) * speed; y += sin(angle) * speed
            distanceCovered += speed
            val newThick = max(0.3f, baseThickness * (1f - (distanceCovered / maxDistance) * 0.85f))
            pts.add(floatArrayOf(x, y, angle, 0.1f, newThick))
            thicknessAnimating++; pathDirty = true

            if (Random.nextFloat() < 0.04f) trySpawnLeafOrFlower(x, y, angle)

            if (distanceCovered > maxDistance) {
                active = false
                if (newThick > 0.8f && generation < 5) {
                    val forks = if (Random.nextFloat() > 0.3f) 2 else 1
                    repeat(forks) {
                        spawnChildBranch(x, y, angle + (Random.nextFloat() - 0.5f) * 1.5f,
                            newThick * 0.9f, generation + 1, parentBox)
                    }
                }
            }
        }

        fun draw(canvas: Canvas) {
            val n = pts.size; if (n < 2) return

            // Rebuild path only when data changed
            if (pathDirty) {
                buildPath(n)
                pathDirty = false
            }
            canvas.drawPath(cachedPath, vinePaint)

            val first = pts[0]; val last = pts[n - 1]
            if (first[3] > 0f) canvas.drawCircle(first[0], first[1], first[3] * 0.5f, vinePaint)
            if (last[3]  > 0f) canvas.drawCircle(last[0],  last[1],  last[3]  * 0.5f, vinePaint)
        }

        private fun buildPath(n: Int) {
            cachedPath.rewind()
            if (n == 2) {
                val p0 = pts[0]; val p1 = pts[1]
                val a0 = p0[2] + HALF_PI; val r0 = p0[3] * 0.5f
                val a1 = p1[2] + HALF_PI; val r1 = p1[3] * 0.5f
                cachedPath.moveTo(p0[0] + cos(a0) * r0, p0[1] + sin(a0) * r0)
                cachedPath.lineTo(p1[0] + cos(a1) * r1, p1[1] + sin(a1) * r1)
                cachedPath.lineTo(p1[0] - cos(a1) * r1, p1[1] - sin(a1) * r1)
                cachedPath.lineTo(p0[0] - cos(a0) * r0, p0[1] - sin(a0) * r0)
            } else {
                // Right edge forward via midpoint beziers
                var p = pts[0]; var a = p[2] + HALF_PI; var r = p[3] * 0.5f
                var prevRx = p[0] + cos(a) * r; var prevRy = p[1] + sin(a) * r
                p = pts[1]; a = p[2] + HALF_PI; r = p[3] * 0.5f
                var curRx = p[0] + cos(a) * r; var curRy = p[1] + sin(a) * r
                cachedPath.moveTo((prevRx + curRx) * 0.5f, (prevRy + curRy) * 0.5f)
                prevRx = curRx; prevRy = curRy
                for (i in 2 until n) {
                    p = pts[i]; a = p[2] + HALF_PI; r = p[3] * 0.5f
                    curRx = p[0] + cos(a) * r; curRy = p[1] + sin(a) * r
                    cachedPath.quadTo(prevRx, prevRy, (prevRx + curRx) * 0.5f, (prevRy + curRy) * 0.5f)
                    prevRx = curRx; prevRy = curRy
                }
                cachedPath.lineTo(prevRx, prevRy)

                // Left edge backward
                p = pts[n - 1]; a = p[2] + HALF_PI; r = p[3] * 0.5f
                var prevLx = p[0] - cos(a) * r; var prevLy = p[1] - sin(a) * r
                cachedPath.lineTo(prevLx, prevLy)
                for (i in n - 2 downTo 1) {
                    p = pts[i]; a = p[2] + HALF_PI; r = p[3] * 0.5f
                    val curLx = p[0] - cos(a) * r; val curLy = p[1] - sin(a) * r
                    cachedPath.quadTo(prevLx, prevLy, (prevLx + curLx) * 0.5f, (prevLy + curLy) * 0.5f)
                    prevLx = curLx; prevLy = curLy
                }
                cachedPath.lineTo(prevLx, prevLy)
            }
            cachedPath.close()
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // Leaf — shared paint, cached path, exact HTML geometry
    // ═══════════════════════════════════════════════════════════════════════════

    inner class Leaf(private val x: Float, private val y: Float, private val angle: Float) {
        var scale = 0f; val maxScale: Float
        private val color: Int
        private val cachedPath  = Path()
        private val cachedVein  = Path()

        init {
            val desired = if (Random.nextFloat() < 0.25f) 1.8f + Random.nextFloat() * 1.2f
                          else 0.6f + Random.nextFloat() * 0.9f
            maxScale = getMaxAllowedScale(x, y, desired, 36f, 12f)
            val hue = 85 + (Random.nextFloat() * 30).toInt()
            val sat = (50 + (Random.nextFloat() * 25).toInt()) / 100f
            val lit = (35 + (Random.nextFloat() * 15).toInt()) / 100f
            color = hslToColor(hue, sat, lit)
            // Build geometry once (static shape — only scale changes)
            cachedPath.moveTo(0f, 0f); cachedPath.quadTo(15f, -19f, 35f, 0f)
            cachedPath.quadTo(15f, 19f, 0f, 0f); cachedPath.close()
            cachedVein.moveTo(0f, 0f); cachedVein.quadTo(18f, -3f, 30f, 0f)
        }

        fun update() { scale = min(scale + 0.05f, maxScale) }

        fun draw(canvas: Canvas) {
            if (scale <= 0f) return
            canvas.save()
            canvas.translate(x, y)
            canvas.rotate(Math.toDegrees(angle.toDouble()).toFloat())
            canvas.scale(scale, scale)
            leafPaint.color = color
            canvas.drawPath(cachedPath, leafPaint)
            veinPaint.color = Color.argb(30, 0, 0, 0)
            canvas.drawPath(cachedVein, veinPaint)
            canvas.restore()
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // Flower — shared paint, exact HTML geometry
    // ═══════════════════════════════════════════════════════════════════════════

    inner class Flower(private val x: Float, private val y: Float, private val angle: Float) {
        var scale = 0f; val maxScale: Float
        private val petalColor: Int
        private val petals: Int; private val angleStep: Float
        private val petalRect = RectF(11f - 14f, -7f, 11f + 14f, 7f)

        init {
            val desired = 0.9f + Random.nextFloat() * 1.0f
            maxScale = getMaxAllowedScale(x, y, desired, 20f, 0f)
            val hues = intArrayOf(330, 280, 0, 45)
            val hue = hues[Random.nextInt(4)]
            val sat = if (hue == 0) 0 else (70 + Random.nextInt(30))
            val lit = if (hue == 0) 95 else (60 + Random.nextInt(20))
            petalColor = hslToColor(hue, sat / 100f, lit / 100f)
            petals = 4 + Random.nextInt(3); angleStep = TWO_PI / petals
        }

        fun update() { scale = min(scale + 0.04f, maxScale) }

        fun draw(canvas: Canvas) {
            if (scale <= 0f) return
            canvas.save()
            canvas.translate(x, y)
            canvas.rotate(Math.toDegrees(angle.toDouble()).toFloat())
            canvas.scale(scale, scale)
            petalPaint.color = petalColor
            val stepDeg = Math.toDegrees(angleStep.toDouble()).toFloat()
            repeat(petals) { canvas.drawOval(petalRect, petalPaint); canvas.rotate(stepDeg) }
            canvas.drawCircle(0f, 0f, 5.5f, centerPaint)
            canvas.restore()
        }
    }
}

// ── HSL helper ─────────────────────────────────────────────────────────────────

fun hslToColor(hDeg: Int, s: Float, l: Float): Int {
    val h = hDeg / 360f
    val c = (1f - abs(2f * l - 1f)) * s
    val x = c * (1f - abs((h * 6f) % 2f - 1f))
    val m = l - c / 2f
    val (r, g, b) = when ((h * 6f).toInt()) {
        0 -> Triple(c, x, 0f); 1 -> Triple(x, c, 0f); 2 -> Triple(0f, c, x)
        3 -> Triple(0f, x, c); 4 -> Triple(x, 0f, c); else -> Triple(c, 0f, x)
    }
    return Color.rgb(((r + m) * 255).toInt(), ((g + m) * 255).toInt(), ((b + m) * 255).toInt())
}
