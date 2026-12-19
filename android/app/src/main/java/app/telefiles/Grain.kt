package app.telefiles

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Shader
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** E-ink texture tiles generated in code (no image file): a fine micro-cell structure, every cell a slightly different grey, with faint cell borders, like the surface of an e-paper display. Very faint on purpose. */
private object GrainTiles {
    private fun make(seed: Long, n: Int, cell: Int, max: Int): Bitmap {
        val rnd = java.util.Random(seed)
        val px = IntArray(n * n)
        val cells = n / cell
        val vals = FloatArray(cells * cells) { ((rnd.nextFloat() + rnd.nextFloat()) - 1f) } // -1..1, bell shaped
        for (y in 0 until n) for (x in 0 until n) {
            val cx = x / cell; val cy = y / cell
            var d = vals[cy * cells + cx]
            val border = (x % cell == 0) || (y % cell == 0)
            val a: Int
            if (border) { a = (max * 0.45f).toInt(); px[y * n + x] = (a shl 24) } // faint dark cell border
            else {
                d += (rnd.nextFloat() - 0.5f) * 0.25f // tiny variation inside the cell
                a = (Math.abs(d).coerceIn(0f, 1f) * max * 0.9f).toInt()
                px[y * n + x] = if (d < 0) (a shl 24) else (a shl 24) or 0xFFFFFF
            }
        }
        return Bitmap.createBitmap(px, n, n, Bitmap.Config.ARGB_8888)
    }
    val brushes: List<ShaderBrush> by lazy {
        listOf(make(7, 480, 3, 30), make(11, 480, 4, 26), make(23, 480, 3, 32), make(31, 480, 5, 24))
            .map { ShaderBrush(BitmapShader(it, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)) }
    }
}

/** Grain on THIS element: drawn in the element's own coordinates, so it scrolls and moves with it. [seed] picks one of the texture variants. */
fun Modifier.grain(strength: Float = 0.5f, seed: Int = 0): Modifier = drawWithContent {
    drawContent()
    drawRect(GrainTiles.brushes[Math.floorMod(seed, GrainTiles.brushes.size)], alpha = strength)
}

/** Grain BEHIND the content (for backgrounds): the content is drawn on top and stays crisp. */
fun Modifier.grainBehind(strength: Float = 0.5f, seed: Int = 0): Modifier = drawBehind {
    drawRect(GrainTiles.brushes[Math.floorMod(seed, GrainTiles.brushes.size)], alpha = strength)
}

/** The grain as a plain Android shader (for classic Views). Anchored to the canvas it is drawn on, so inside a scrolling view it scrolls along. */
fun grainShader(seed: Int = 0): Shader = GrainTiles.brushes[Math.floorMod(seed, GrainTiles.brushes.size)].createShader(Size(1f, 1f))

/** 0 (new) .. 1 (very old) from the last-change time in seconds. */
fun ageOf(lastSec: Long?): Float {
    if (lastSec == null) return 0.3f
    val days = (System.currentTimeMillis() / 1000 - lastSec) / 86400.0
    return Math.sqrt((days / 700.0).coerceIn(0.0, 1.0)).toFloat()
}

/** A folder drawn in code: back panel with tab, lighter front panel, soft shadow and a thin highlight. */
@Composable
fun PaperFolder(color0: Color, size: Dp = 44.dp, modifier: Modifier = Modifier, age: Float = 0f, seed: Long = 0L) {
    val color = lerp(color0, Color(0xFF9A8666), age * 0.38f)
    Canvas(modifier.size(size).graphicsLayer(compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen)) {
        val w = this.size.width; val h = this.size.height
        val l = w * 0.06f; val r = w * 0.94f; val top = h * 0.2f; val bot = h * 0.82f
        val dark = lerp(color, Color.Black, 0.28f); val light = lerp(color, Color.White, 0.22f)
        val fTop = top + h * 0.2f
        val back = Path().apply {
            moveTo(l, top + h * 0.08f); lineTo(l, top + h * 0.02f)
            quadraticBezierTo(l, top - h * 0.04f, l + w * 0.07f, top - h * 0.04f)
            lineTo(w * 0.4f, top - h * 0.04f); lineTo(w * 0.48f, top + h * 0.06f); lineTo(r - w * 0.07f, top + h * 0.06f)
            quadraticBezierTo(r, top + h * 0.06f, r, top + h * 0.13f); val rr = w * 0.09f; lineTo(r, bot - rr); quadraticBezierTo(r, bot, r - rr, bot); lineTo(l + rr, bot); quadraticBezierTo(l, bot, l, bot - rr); close()
        }
        // torn corners: an irregular tear line (random walk with fine jitter); the shape is cut out BEFORE shadow and fills are drawn, so nothing is left behind
        val tornCorners = HashSet<Int>()
        var tearAll: Path? = null
        if (age > 0.45f) {
            repeat(if (age > 0.8f) 2 else 1) { t ->
                val corner = (seed + t).toInt() and 3
                tornCorners.add(corner)
                val cx = if (corner and 1 == 0) l else r; val cy = if (corner and 2 == 0) fTop else bot
                val sx = if (cx == l) 1f else -1f; val sy = if (cy == fTop) 1f else -1f
                val rad = w * (0.08f + 0.10f * age); val m = w * 0.25f
                val rnd2 = java.util.Random(seed * 31 + t * 977 + 5)
                fun q(x: Float, y: Float) = Offset(cx + sx * x, cy + sy * y)
                val tear = Path().apply {
                    val n = 16
                    var first = true
                    var off = 0f
                    for (i in 0..n) {
                        val u = i / n.toFloat()
                        off = off * 0.55f + (rnd2.nextFloat() - 0.5f) * rad * 0.28f
                        val bx = rad * u; val by = rad * (1f - u) // diagonal from the side edge to the bottom edge
                        val bulge = -rad * 0.16f * Math.sin(Math.PI * u).toFloat()
                        val p = q(bx + (off + bulge) * 0.7f, by + (off + bulge) * 0.7f)
                        if (first) { moveTo(p.x, p.y); first = false } else lineTo(p.x, p.y)
                    }
                    val e = q(rad + m * 0.3f, -m); lineTo(e.x, e.y)
                    val f = q(-m, -m); lineTo(f.x, f.y)
                    val gp = q(-m, rad + m * 0.3f); lineTo(gp.x, gp.y)
                    close()
                }
                tearAll = tearAll?.let { Path.combine(androidx.compose.ui.graphics.PathOperation.Union, it, tear) } ?: tear
            }
        }
        val silhouette = tearAll?.let { Path.combine(androidx.compose.ui.graphics.PathOperation.Difference, back, it) } ?: back
        // soft, blurred shadow that follows the (possibly torn) shape
        drawIntoCanvas { c ->
            val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                setColor(android.graphics.Color.argb(70, 0, 0, 0))
                maskFilter = android.graphics.BlurMaskFilter(w * 0.07f, android.graphics.BlurMaskFilter.Blur.NORMAL)
            }
            c.nativeCanvas.save(); c.nativeCanvas.translate(0f, h * 0.06f)
            c.nativeCanvas.drawPath(silhouette.asAndroidPath(), p)
            c.nativeCanvas.restore()
        }
        clipPath(tearAll ?: Path(), androidx.compose.ui.graphics.ClipOp.Difference) {
        drawPath(back, Brush.verticalGradient(listOf(lerp(dark, Color.White, 0.05f), dark), top, bot))
        drawRoundRect(Brush.verticalGradient(listOf(light, color), fTop, bot), Offset(l, fTop), Size(r - l, bot - fTop), CornerRadius(w * 0.09f))
        drawRoundRect(Color.White.copy(alpha = 0.35f * (1f - age * 0.8f)), Offset(l + w * 0.03f, fTop + h * 0.012f), Size(r - l - w * 0.06f, h * 0.012f), CornerRadius(h * 0.01f))
        // paper grain, variant by folder
        val gb = GrainTiles.brushes[Math.floorMod(seed.toInt(), 4)]
        drawPath(back, gb, alpha = 0.4f)
        drawRoundRect(gb, Offset(l, fTop), Size(r - l, bot - fTop), CornerRadius(w * 0.09f), alpha = 0.4f)
        if (age > 0.12f) clipPath(back) {
            val rnd = java.util.Random(seed * 7919 + 13)
            // worn edges
            drawRoundRect(Color(0xFF3E2F1C).copy(alpha = 0.22f * age), Offset(l, fTop), Size(r - l, bot - fTop), CornerRadius(w * 0.09f), style = Stroke(w * 0.022f))
            // stains
            repeat((age * 4).toInt() + 1) { drawCircle(Color(0xFF5B4426).copy(alpha = 0.07f + 0.08f * age), w * (0.06f + rnd.nextFloat() * 0.1f), Offset(l + (r - l) * rnd.nextFloat(), fTop + (bot - fTop) * rnd.nextFloat())) }
            // scratches
            repeat((age * 9).toInt()) {
                val x = l + (r - l) * (0.1f + 0.8f * rnd.nextFloat()); val y = fTop + (bot - fTop) * (0.1f + 0.8f * rnd.nextFloat())
                val dx = w * (0.08f + 0.14f * rnd.nextFloat()); val dy = h * (rnd.nextFloat() - 0.5f) * 0.12f
                drawLine(Color.White.copy(alpha = 0.18f + 0.2f * age), Offset(x, y), Offset(x + dx, y + dy), strokeWidth = maxOf(1f, w * 0.008f))
                drawLine(Color.Black.copy(alpha = 0.12f), Offset(x, y + h * 0.012f), Offset(x + dx, y + dy + h * 0.012f), strokeWidth = maxOf(1f, w * 0.006f))
            }
            // dog-ear corner at the bottom right
            if (age > 0.55f && 3 !in tornCorners) drawPath(Path().apply { moveTo(r, bot - h * 0.12f); lineTo(r - w * 0.12f, bot); lineTo(r, bot); close() }, Color.Black.copy(alpha = 0.18f))
        }
        }
    }
}
