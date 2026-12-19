package app.telefiles

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.draw.shadow
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp

/**
 * Liquid glass for floating elements (tab strip, bottom bar, title bar, chat header, plus button, player).
 * The page under them is recorded into a layer (the "source"); each glass element draws that layer shifted to its own
 * position, with stronger colours, a light blur and a lens at the rim (Android 13+). Older Android: frosted look only.
 *
 * The glass is redrawn every frame only while something moves (touch, scrolling, a list drawing itself);
 * when the screen is still it is refreshed once a second, so a quiet screen costs (almost) nothing.
 */
object Glass {
    var frame by mutableLongStateOf(0L)
    @Volatile private var awakeUntil = 0L
    fun kick(ms: Long = 900) { awakeUntil = maxOf(awakeUntil, android.os.SystemClock.uptimeMillis() + ms) }
    val awake get() = android.os.SystemClock.uptimeMillis() < awakeUntil
}

/** Runs the glass clock: one per screen root. */
@Composable
fun GlassClock() {
    androidx.compose.runtime.LaunchedEffect(Unit) {
        var last = 0L
        while (true) {
            if (Glass.awake) androidx.compose.runtime.withFrameNanos { Glass.frame = it }
            else {
                kotlinx.coroutines.delay(120)
                val now = android.os.SystemClock.uptimeMillis()
                if (now - last > 1000) { last = now; androidx.compose.runtime.withFrameNanos { Glass.frame = it } }
            }
        }
    }
}

class GlassSource(val layer: GraphicsLayer) { var pos by mutableStateOf(Offset.Zero) }

@Composable
fun rememberGlassSource(): GlassSource { val l = rememberGraphicsLayer(); return remember(l) { GlassSource(l) } }

/** The page whose picture glass elements show. Glass must never sit inside its own source. */
fun Modifier.glassSource(s: GlassSource): Modifier = this
    .onGloballyPositioned { s.pos = it.positionInWindow() }
    .drawWithContent { s.layer.record { this@drawWithContent.drawContent() }; drawLayer(s.layer) }

/** The main page (under the tab strip, bottom bar and player). */
val LocalGlass = androidx.compose.runtime.compositionLocalOf<GlassSource?> { null }

/** Room the lists leave at the bottom for the floating bottom bar (and the navigation bar). */
val LocalBottomPad = androidx.compose.runtime.compositionLocalOf { 0.dp }

/** Room a list leaves at the top for a floating header of its own screen (the chat header). */
val LocalHeadPad = androidx.compose.runtime.compositionLocalOf { 0.dp }

/** Draws [src] behind this element as glass: refracted at the rounded rim, a little blurred, more colourful. */
class GlassPainter(private val layer: GraphicsLayer) {
    private val shader = if (android.os.Build.VERSION.SDK_INT >= 33) runCatching { android.graphics.RuntimeShader(LIQUID_GLASS) }.getOrNull() else null
    fun DrawScope.paint(src: GlassSource, own: Offset, radius: Float) = paintAt(src, own, Offset.Zero, size.width, size.height, radius)

    /** The same for a rectangle inside this drawing ([at], [w]×[h]); [own] is where this drawing starts in the window. */
    fun DrawScope.paintAt(src: GlassSource, own: Offset, at: Offset, w: Float, h: Float, radius: Float) {
        Glass.frame
        val size = androidx.compose.ui.geometry.Size(w, h)
        if (android.os.Build.VERSION.SDK_INT >= 33 && shader != null) {
            shader.setFloatUniform("size", size.width, size.height)
            shader.setFloatUniform("radius", radius.coerceAtMost(minOf(size.width, size.height) / 2f))
            shader.setFloatUniform("height", minOf(22.dp.toPx(), minOf(size.width, size.height) / 2f))
            shader.setFloatUniform("amount", 24.dp.toPx())
            val vib = android.graphics.ColorMatrix().apply { setSaturation(1.5f) }
            val vibrancy = android.graphics.RenderEffect.createColorFilterEffect(android.graphics.ColorMatrixColorFilter(vib))
            val blur = android.graphics.RenderEffect.createBlurEffect(8.dp.toPx(), 8.dp.toPx(), vibrancy, android.graphics.Shader.TileMode.CLAMP)
            val refract = android.graphics.RenderEffect.createRuntimeShaderEffect(shader, "content")
            layer.renderEffect = android.graphics.RenderEffect.createChainEffect(refract, blur).asComposeRenderEffect()
        } else if (android.os.Build.VERSION.SDK_INT >= 31 && layer.renderEffect == null) {
            layer.renderEffect = androidx.compose.ui.graphics.BlurEffect(40f, 40f, androidx.compose.ui.graphics.TileMode.Clamp)
        }
        val off = own + at - src.pos
        layer.record(IntSize(size.width.toInt().coerceAtLeast(1), size.height.toInt().coerceAtLeast(1))) {
            translate(-off.x, -off.y) { drawLayer(src.layer) }
        }
        translate(at.x, at.y) { drawLayer(layer) }
    }
}

@Composable
fun rememberGlassPainter(): GlassPainter { val l = rememberGraphicsLayer(); return remember(l) { GlassPainter(l) } }

/**
 * A glass background with rounded corners [radius] (a pill when radius ≥ half the height).
 * Without a source (or while it is not known yet) it is a plain, slightly see-through surface.
 */
@Composable
fun Modifier.glass(src: GlassSource?, radius: Dp, shadow: Dp = 8.dp): Modifier {
    val cs = androidx.compose.material3.MaterialTheme.colorScheme
    val base = cs.surfaceContainerHighest
    val dark = androidx.compose.foundation.isSystemInDarkTheme()
    val painter = rememberGlassPainter()
    var own by remember { mutableStateOf(Offset.Zero) }
    val shape = RoundedCornerShape(radius)
    return this
        // its own layer: redrawing the glass never makes the page behind it redraw
        .graphicsLayer { shadowElevation = shadow.toPx(); this.shape = shape; clip = true; ambientShadowColor = Color.Black.copy(alpha = 0.25f); spotShadowColor = Color.Black.copy(alpha = 0.25f) }
        .onGloballyPositioned { own = it.positionInWindow() }
        .drawBehind {
            val r = radius.toPx()
            drawRect(base)
            if (src != null) with(painter) { paint(src, own, r) }
            if (src != null && android.os.Build.VERSION.SDK_INT >= 33) drawRect(if (dark) Color(0xFF121212).copy(alpha = 0.45f) else Color(0xFFFAFAFA).copy(alpha = 0.55f))
            else if (src != null) drawRect(base.copy(alpha = if (android.os.Build.VERSION.SDK_INT >= 31) 0.62f else 0.9f))
            // light catching the rim: bright at the top left, fading, a little again at the bottom right
            val w = 1.2.dp.toPx()
            drawRoundRect(Brush.linearGradient(listOf(Color.White.copy(alpha = if (dark) 0.45f else 0.7f), Color.White.copy(alpha = 0.05f), Color.White.copy(alpha = if (dark) 0.2f else 0.35f)),
                start = Offset.Zero, end = Offset(size.width, size.height)),
                topLeft = Offset(w / 2, w / 2), size = androidx.compose.ui.geometry.Size(size.width - w, size.height - w),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius((r - w / 2).coerceAtMost(minOf(size.width, size.height) / 2f)), style = Stroke(w))
            if (dark) drawRoundRect(cs.outlineVariant.copy(alpha = 0.35f), cornerRadius = androidx.compose.ui.geometry.CornerRadius(r.coerceAtMost(minOf(size.width, size.height) / 2f)), style = Stroke(0.6.dp.toPx()))
        }
}

/** Where the floating bottom bar is right now (it slides away while scrolling): floating buttons stay just above it. */
object Chrome { var bottomNow by mutableStateOf(0.dp) }

/**
 * Dialogs as glass. A dialog is a window of its own and cannot see the page's picture, so here Android itself blurs everything
 * behind the window (Android 12+, "blur behind"); the dialog is a see-through sheet over it with the same light rim as the bars.
 * Call it inside the dialog's content.
 */
@Composable
fun GlassWindow() {
    val view = androidx.compose.ui.platform.LocalView.current
    val dark = androidx.compose.foundation.isSystemInDarkTheme()
    androidx.compose.runtime.DisposableEffect(view) {
        val w = (view.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window
        if (w != null && android.os.Build.VERSION.SDK_INT >= 31) {
            w.addFlags(android.view.WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
            w.attributes = w.attributes.apply { blurBehindRadius = 64 }
            w.setDimAmount(if (dark) 0.35f else 0.12f)
        }
        onDispose { }
    }
}

/** The sheet of a glass dialog: see-through over the blurred page, rounded, with the light rim. */
@Composable
fun Modifier.glassSheet(radius: Dp = 28.dp): Modifier {
    val cs = androidx.compose.material3.MaterialTheme.colorScheme
    val dark = androidx.compose.foundation.isSystemInDarkTheme()
    val canBlur = android.os.Build.VERSION.SDK_INT >= 31
    val fill = if (dark) cs.surfaceContainerHigh.copy(alpha = if (canBlur) 0.72f else 0.97f) else Color(0xFFFAFAFA).copy(alpha = if (canBlur) 0.68f else 0.97f)
    val shape = RoundedCornerShape(radius)
    return this.graphicsLayer { this.shape = shape; clip = true }
        .drawBehind {
            drawRect(fill)
            val w = 1.2.dp.toPx(); val r = radius.toPx()
            drawRoundRect(Brush.linearGradient(listOf(Color.White.copy(alpha = if (dark) 0.40f else 0.85f), Color.White.copy(alpha = 0.06f), Color.White.copy(alpha = if (dark) 0.18f else 0.4f)),
                start = Offset.Zero, end = Offset(size.width, size.height)),
                topLeft = Offset(w / 2, w / 2), size = androidx.compose.ui.geometry.Size(size.width - w, size.height - w),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(r - w / 2), style = Stroke(w))
        }
}

/** Material's AlertDialog, made of glass (same parameters as the ones used in the app). */
@Composable
fun GlassAlertDialog(
    onDismissRequest: () -> Unit, confirmButton: @Composable () -> Unit, modifier: Modifier = Modifier,
    dismissButton: (@Composable () -> Unit)? = null, icon: (@Composable () -> Unit)? = null, title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null, shape: androidx.compose.ui.graphics.Shape = RoundedCornerShape(28.dp),
    properties: androidx.compose.ui.window.DialogProperties = androidx.compose.ui.window.DialogProperties(),
) {
    androidx.compose.material3.AlertDialog(onDismissRequest = onDismissRequest, confirmButton = { GlassWindow(); confirmButton() }, modifier = modifier.glassSheet(28.dp),
        dismissButton = dismissButton, icon = icon, title = title, text = text, shape = shape, containerColor = Color.Transparent, tonalElevation = 0.dp, properties = properties)
}

/**
 * Segments in the app's glass look (like the tabs at the bottom): a frosted track, the chosen part as a light pill.
 * [onGlass]: inside a glass card already (the chat header) – then the track is only a soft tint, not glass on glass.
 */
@Composable
fun GlassSegmented(options: List<String>, selected: Int, modifier: Modifier = Modifier, onGlass: Boolean = false, onSelect: (Int) -> Unit) {
    val cs = androidx.compose.material3.MaterialTheme.colorScheme
    val track = if (onGlass) Modifier.clip(RoundedCornerShape(20.dp)).background(cs.onSurface.copy(alpha = 0.07f)) else Modifier.glass(LocalGlass.current, 20.dp, shadow = 4.dp)
    androidx.compose.foundation.layout.Row(modifier.height(40.dp).then(track).padding(3.dp)) {
        options.forEachIndexed { i, label ->
            val on = i == selected
            val bg by androidx.compose.animation.animateColorAsState(if (on) cs.surfaceContainerLowest.copy(alpha = 0.95f) else Color.Transparent, label = "seg")
            Box(Modifier.weight(1f).fillMaxHeight().shadow(if (on) 2.dp else 0.dp, RoundedCornerShape(17.dp), clip = false).clip(RoundedCornerShape(17.dp)).background(bg)
                .clickable { onSelect(i) }, contentAlignment = androidx.compose.ui.Alignment.Center) {
                androidx.compose.material3.Text(label, style = androidx.compose.material3.MaterialTheme.typography.labelLarge, maxLines = 1,
                    color = if (on) cs.onSurface else cs.onSurfaceVariant)
            }
        }
    }
}

/** A filter chip in the glass look: frosted when off, the chosen one filled like the selected tab. */
@Composable
fun GlassChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val cs = androidx.compose.material3.MaterialTheme.colorScheme
    val bg by androidx.compose.animation.animateColorAsState(if (selected) cs.secondaryContainer.copy(alpha = 0.92f) else cs.surfaceContainerLowest.copy(alpha = 0.45f), label = "chip")
    Box(Modifier.height(34.dp).clip(RoundedCornerShape(17.dp)).background(bg)
        .border(1.dp, if (selected) Color.Transparent else Color.White.copy(alpha = 0.35f), RoundedCornerShape(17.dp))
        .clickable(onClick = onClick).padding(horizontal = 14.dp), contentAlignment = androidx.compose.ui.Alignment.Center) {
        androidx.compose.material3.Text(label, style = androidx.compose.material3.MaterialTheme.typography.labelLarge, maxLines = 1,
            color = if (selected) cs.onSecondaryContainer else cs.onSurface)
    }
}

/**
 * The pull-to-refresh sign in the app's glass look: a small frosted circle slides out under the title bar while you pull,
 * a thin ring fills up with the pull and turns while it loads; it shrinks away when done.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun androidx.compose.foundation.layout.BoxScope.GlassRefresh(state: androidx.compose.material3.pulltorefresh.PullToRefreshState, refreshing: Boolean, top: Dp, src: GlassSource?) {
    val cs = androidx.compose.material3.MaterialTheme.colorScheme
    val frac = state.distanceFraction
    val shown by androidx.compose.animation.core.animateFloatAsState(if (refreshing) 1f else frac.coerceIn(0f, 1f), androidx.compose.animation.core.spring(0.8f, androidx.compose.animation.core.Spring.StiffnessMediumLow), label = "refresh")
    if (shown < 0.01f && !refreshing) return
    Box(Modifier.align(androidx.compose.ui.Alignment.TopCenter).padding(top = top)
        .graphicsLayer { translationY = (shown - 1f) * 24.dp.toPx(); alpha = shown.coerceIn(0f, 1f); val s = 0.6f + 0.4f * shown; scaleX = s; scaleY = s }
        .size(40.dp).glass(src, 20.dp, shadow = 6.dp), contentAlignment = androidx.compose.ui.Alignment.Center) {
        if (refreshing) androidx.compose.material3.CircularProgressIndicator(Modifier.size(20.dp), color = cs.primary, strokeWidth = 2.dp, trackColor = cs.primary.copy(alpha = 0.15f))
        else androidx.compose.material3.CircularProgressIndicator(progress = { frac.coerceIn(0f, 1f) }, modifier = Modifier.size(20.dp).graphicsLayer { rotationZ = frac * 180f },
            color = cs.primary, strokeWidth = 2.dp, trackColor = cs.primary.copy(alpha = 0.15f))
    }
}


/**
 * A dropdown menu as glass: rounded like everything else (24 dp), see-through with the light rim. A menu is a small window of its own
 * and cannot blur the page, so the fill is a little more solid than in the dialogs to keep the text under it from showing through.
 */
@Composable
fun GlassDropdownMenu(expanded: Boolean, onDismissRequest: () -> Unit, modifier: Modifier = Modifier, content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    val cs = androidx.compose.material3.MaterialTheme.colorScheme
    val dark = androidx.compose.foundation.isSystemInDarkTheme()
    val shape = RoundedCornerShape(24.dp)
    val fill = if (dark) cs.surfaceContainerHigh.copy(alpha = 0.90f) else Color(0xFFFAFAFA).copy(alpha = 0.90f)
    androidx.compose.material3.DropdownMenu(expanded, onDismissRequest, modifier.drawBehind {
        drawRect(fill)
        val w = 1.2.dp.toPx(); val r = 24.dp.toPx()
        drawRoundRect(Brush.linearGradient(listOf(Color.White.copy(alpha = if (dark) 0.40f else 0.85f), Color.White.copy(alpha = 0.06f), Color.White.copy(alpha = if (dark) 0.18f else 0.4f)),
            start = Offset.Zero, end = Offset(size.width, size.height)),
            topLeft = Offset(w / 2, w / 2), size = androidx.compose.ui.geometry.Size(size.width - w, size.height - w),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(r - w / 2), style = Stroke(w))
    }, shape = shape, containerColor = Color.Transparent, tonalElevation = 0.dp, shadowElevation = 8.dp, content = content)
}


/** A small see-through glass plate (for buttons floating over a picture): light fill and a bright rim. */
@Composable
fun Modifier.softGlass(shape: androidx.compose.ui.graphics.Shape): Modifier {
    val dark = androidx.compose.foundation.isSystemInDarkTheme()
    return this.clip(shape).background(if (dark) Color.Black.copy(alpha = 0.28f) else Color.White.copy(alpha = 0.34f), shape)
        .border(1.dp, Brush.linearGradient(listOf(Color.White.copy(alpha = if (dark) 0.40f else 0.9f), Color.White.copy(alpha = 0.08f), Color.White.copy(alpha = if (dark) 0.18f else 0.45f))), shape)
}
