package io.github.ayuemin.voiceauthor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.LruCache
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Page backdrop with built-in paper textures, an optional local photo, and a shared ink color.
 *
 * Standalone on purpose: this file has no dependency on preferences or MainActivity. Integration
 * only needs [PageBackdrop] (visual), [LocalPageInk] (text/editor ink) and optionally
 * [rememberPageImageImport] / [PageImageStore] for the local-file custom image.
 */

/** Built-in page looks. [Theme] follows the app's Material theme; [Graphite] is the only built-in dark page. */
enum class PageStyle { Theme, Paper, Newspaper, Linen, Cream, Gray, Graphite }

/**
 * All page-backdrop knobs. Every field is a primitive and cheap to persist later.
 *
 * @param zoom 1.0 = cover the viewport, 3.0 = zoomed in. Values below 1 are clamped to 1 so no
 *        empty edges are ever exposed.
 * @param offsetX horizontal pan in [-1, 1], measured against the slack introduced by [zoom].
 * @param offsetY vertical pan in [-1, 1].
 * @param lightScrim white veil strength over a custom photo on a light page. Clamped to
 *        [PageArtwork.MIN_LIGHT_SCRIM]..[PageArtwork.MAX_SCRIM] so the photo can never wash out
 *        the shared ink.
 * @param darkScrim black veil strength over a custom photo on a dark page. Clamped to
 *        [PageArtwork.MIN_DARK_SCRIM]..[PageArtwork.MAX_SCRIM].
 */
@Immutable
data class PageArtworkSettings(
    val style: PageStyle = PageStyle.Theme,
    val customImagePath: String? = null,
    val zoom: Float = 1f,
    val offsetX: Float = 0f,
    val offsetY: Float = 0f,
    val lightScrim: Float = PageArtwork.DEFAULT_LIGHT_SCRIM,
    val darkScrim: Float = PageArtwork.DEFAULT_DARK_SCRIM,
) {
    /** Clamps every field into its documented range; safe to call from composition. */
    fun normalized(): PageArtworkSettings = copy(
        customImagePath = customImagePath?.takeIf { it.isNotBlank() },
        zoom = if (zoom.isNaN()) 1f else zoom.coerceIn(PageArtwork.MIN_ZOOM, PageArtwork.MAX_ZOOM),
        offsetX = if (offsetX.isNaN()) 0f else offsetX.coerceIn(-1f, 1f),
        offsetY = if (offsetY.isNaN()) 0f else offsetY.coerceIn(-1f, 1f),
        lightScrim = PageArtwork.lightScrim(lightScrim),
        darkScrim = PageArtwork.darkScrim(darkScrim),
    )
}

/** Resolved colors for one page. [ink] is the one color text and editor decoration should use. */
@Immutable
data class PageArtworkColors(val background: Color, val ink: Color, val isDark: Boolean)

/** Shared page palette and read helpers. */
object PageArtwork {
    val LightInk = Color(0xFF26231F)
    val DarkInk = Color(0xFFEDE6DC)
    val PaperColor = Color(0xFFF6F1E7)
    val NewspaperColor = Color(0xFFEDE7DA)
    val LinenColor = Color(0xFFF3EDE2)
    val CreamColor = Color(0xFFFBF4E2)
    val GrayColor = Color(0xFFE4E4E2)
    val GraphiteColor = Color(0xFF24252A)

    const val MIN_ZOOM = 1f
    const val MAX_ZOOM = 3f
    const val MAX_SCRIM = 0.85f
    const val DEFAULT_LIGHT_SCRIM = 0.62f
    const val DEFAULT_DARK_SCRIM = 0.58f

    /** Readability floors: user-tuned scrims can be stronger, but never weaker than these. */
    const val MIN_LIGHT_SCRIM = 0.40f
    const val MIN_DARK_SCRIM = 0.45f

    /** One shared ink color across all light pages, and one for dark pages. */
    fun ink(isDark: Boolean): Color = if (isDark) DarkInk else LightInk

    fun baseColor(style: PageStyle): Color = when (style) {
        PageStyle.Paper, PageStyle.Theme -> PaperColor
        PageStyle.Newspaper -> NewspaperColor
        PageStyle.Linen -> LinenColor
        PageStyle.Cream -> CreamColor
        PageStyle.Gray -> GrayColor
        PageStyle.Graphite -> GraphiteColor
    }

    fun grainStrength(style: PageStyle): Float = when (style) {
        PageStyle.Theme -> 0f
        PageStyle.Paper -> 0.55f
        PageStyle.Newspaper -> 0.62f
        PageStyle.Linen -> 0.50f
        PageStyle.Cream -> 0.48f
        PageStyle.Gray -> 0.42f
        PageStyle.Graphite -> 0.50f
    }

    fun lightScrim(value: Float): Float = if (value.isNaN()) DEFAULT_LIGHT_SCRIM else value.coerceIn(MIN_LIGHT_SCRIM, MAX_SCRIM)
    fun darkScrim(value: Float): Float = if (value.isNaN()) DEFAULT_DARK_SCRIM else value.coerceIn(MIN_DARK_SCRIM, MAX_SCRIM)

    /** WCAG relative-luminance contrast ratio between two colors, 1f..21f. */
    fun contrastRatio(foreground: Color, background: Color): Float {
        val a = foreground.luminance()
        val b = background.luminance()
        return (max(a, b) + 0.05f) / (min(a, b) + 0.05f)
    }
}

/** Ink provided by [PageBackdrop]; falls back to [PageArtwork.LightInk] outside a backdrop. */
val LocalPageInk = staticCompositionLocalOf { PageArtwork.LightInk }

/**
 * Resolved colors for [settings]. [Theme] uses the Material theme untouched; every other page
 * uses a fixed background and the shared light/dark ink. Darkness is derived from the actual
 * background luminance, so a custom dark Material theme still gets dark-page ink and scrim.
 */
@Composable
fun pageArtworkColors(settings: PageArtworkSettings): PageArtworkColors {
    if (settings.style == PageStyle.Theme) {
        val scheme = MaterialTheme.colorScheme
        return PageArtworkColors(
            background = scheme.background,
            ink = scheme.onBackground,
            isDark = scheme.background.luminance() < 0.5f,
        )
    }
    val dark = settings.style == PageStyle.Graphite
    return PageArtworkColors(PageArtwork.baseColor(settings.style), PageArtwork.ink(dark), dark)
}

/**
 * Full-page backdrop. Draws the built-in page color, code-generated static grain, an optional
 * custom photo (cover-fit with zoom/pan), and a readability scrim. Children are laid out above.
 *
 * The photo is only read from app-private storage through [PageImageStore]; a missing or invalid
 * path silently falls back to the built-in page, never to a network request.
 */
@Composable
fun PageBackdrop(
    settings: PageArtworkSettings,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit = {},
) {
    val safe = remember(settings) { settings.normalized() }
    val colors = pageArtworkColors(safe)
    val context = LocalContext.current.applicationContext

    val photo by produceState<ImageBitmap?>(initialValue = null, safe.customImagePath, context) {
        value = safe.customImagePath?.let { path ->
            withContext(Dispatchers.IO) { PageImageStore.load(context, path) }
        }
    }

    val grain = remember(safe.style, colors.isDark) { PageGrain.get(safe.style, colors.isDark) }

    CompositionLocalProvider(LocalPageInk provides colors.ink) {
        Box(
            modifier
                .clipToBounds()
                .drawBehind {
                    drawRect(colors.background)
                    val picture = photo
                    if (picture != null) {
                        drawPhotoCover(picture, safe.zoom, safe.offsetX, safe.offsetY)
                        val scrim = if (colors.isDark) PageArtwork.darkScrim(safe.darkScrim)
                        else PageArtwork.lightScrim(safe.lightScrim)
                        drawRect(if (colors.isDark) Color.Black.copy(alpha = scrim) else Color.White.copy(alpha = scrim))
                    } else if (grain != null) {
                        drawTiledGrain(grain, PageArtwork.grainStrength(safe.style))
                    }
                },
            content = content,
        )
    }
}

/**
 * Optional convenience launcher around [PageImageStore.importImage]. Returns a `start()` action
 * that opens the system image picker once; the import itself runs off the main thread.
 */
@Composable
fun rememberPageImageImport(onResult: (Result<String>) -> Unit): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch { onResult(PageImageStore.importImage(context.applicationContext, uri)) }
    }
    return remember(launcher, onResult) { { launcher.launch(arrayOf("image/*")) } }
}

private fun DrawScope.drawPhotoCover(image: ImageBitmap, zoom: Float, offsetX: Float, offsetY: Float) {
    if (size.width <= 0f || size.height <= 0f || image.width <= 0 || image.height <= 0) return
    val sourceAspect = image.width.toFloat() / image.height.toFloat()
    val viewportAspect = size.width / size.height
    var width = size.width
    var height = size.height
    if (sourceAspect > viewportAspect) width = size.height * sourceAspect else height = size.width / sourceAspect
    width *= zoom
    height *= zoom
    val slackX = (width - size.width).coerceAtLeast(0f)
    val slackY = (height - size.height).coerceAtLeast(0f)
    val left = -slackX / 2f - offsetX.coerceIn(-1f, 1f) * slackX / 2f
    val top = -slackY / 2f - offsetY.coerceIn(-1f, 1f) * slackY / 2f
    drawImage(
        image = image,
        dstOffset = IntOffset(left.roundToInt(), top.roundToInt()),
        dstSize = IntSize(width.roundToInt().coerceAtLeast(1), height.roundToInt().coerceAtLeast(1)),
    )
}

/** Tiles a small, once-generated grain bitmap. ~140 draw calls for a phone page; no allocations per tile. */
private fun DrawScope.drawTiledGrain(grain: ImageBitmap, strength: Float) {
    val tileW = grain.width
    val tileH = grain.height
    if (tileW <= 0 || tileH <= 0) return
    var y = 0
    while (y < size.height.toInt()) {
        var x = 0
        while (x < size.width.toInt()) {
            drawImage(grain, dstOffset = IntOffset(x, y), alpha = strength)
            x += tileW
        }
        y += tileH
    }
}

/**
 * Code-generated static grain. Deterministic seeded pixel noise, one 192 px tile per
 * (style, brightness) for the whole process. No screenshots, no bundled texture assets.
 */
private object PageGrain {
    private const val SIZE = 192
    private val cache = LruCache<String, ImageBitmap>(8)

    fun get(style: PageStyle, dark: Boolean): ImageBitmap? {
        if (style == PageStyle.Theme) return null
        val key = style.name + if (dark) "-D" else "-L"
        cache.get(key)?.let { return it }
        val seed = (style.name.hashCode().toLong() shl 1) xor if (dark) 0x9E3779B9L else 0L
        val random = java.util.Random(seed)
        val pixels = IntArray(SIZE * SIZE)
        val tint = if (dark) 0xFFFFFF else when (style) {
            PageStyle.Cream -> 0x5A3A18
            PageStyle.Linen -> 0x3A2C1C
            PageStyle.Newspaper -> 0x2B2B2B
            else -> 0x1E1A16
        }
        for (y in 0 until SIZE) {
            for (x in 0 until SIZE) {
                val noise = random.nextFloat()
                val alpha = when (style) {
                    PageStyle.Paper -> (noise * 14f).toInt()
                    PageStyle.Newspaper -> if (noise < 0.006f) 45 + (random.nextFloat() * 70f).toInt() else (noise * 9f).toInt()
                    PageStyle.Linen -> (if (x % 4 == 0 || y % 4 == 0) 9 else 0) + (noise * 7f).toInt()
                    PageStyle.Cream -> (noise * 9f).toInt() + if (noise < 0.01f) 16 else 0
                    PageStyle.Gray -> (noise * 7f).toInt()
                    PageStyle.Graphite -> (noise * 9f).toInt() + if (noise < 0.012f) 18 else 0
                    PageStyle.Theme -> 0
                }
                pixels[y * SIZE + x] = (alpha shl 24) or tint
            }
        }
        val bitmap = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, SIZE, 0, 0, SIZE, SIZE)
        }
        val image = bitmap.asImageBitmap()
        cache.put(key, image)
        return image
    }
}

/**
 * Local-only storage for a custom page image.
 *
 * Safeguards:
 * - [importImage] reads through `ContentResolver` only, caps the source at [MAX_SOURCE_BYTES],
 *   rejects non-image / degenerate / oversized / extreme-aspect files and images above
 *   [MAX_SOURCE_PIXELS];
 * - decodes with power-of-two subsampling and scales the longest edge to `maxEdge`, clamped to
 *   [MIN_EDGE]..[MAX_EDGE] (1600–2048), so the stored file is never larger than a viewport needs;
 * - writes a unique temp file in the private directory and renames it into place (atomic on the
 *   same filesystem); temp files are deleted on failure;
 * - [load] and [delete] accept only paths inside the app's own page-artwork directory, which also
 *   blocks path traversal;
 * - nothing leaves the device: no upload, no network permission, no external storage.
 */
object PageImageStore {
    const val MIN_EDGE = 1600
    const val MAX_EDGE = 2048
    const val MAX_SOURCE_BYTES = 32L * 1024 * 1024
    const val MAX_SOURCE_PIXELS = 40_000_000L
    private const val MAX_ASPECT = 8f
    private const val JPEG_QUALITY = 88
    private const val DIRECTORY = "page-artwork"

    fun directory(context: Context): File {
        val dir = File(context.filesDir, DIRECTORY)
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
            throw IllegalStateException("Каталог фонов недоступен")
        }
        return dir
    }

    /**
     * Imports an image chosen via the system picker. Returns the absolute path of the stored file,
     * suitable for [PageArtworkSettings.customImagePath]. Safe to call from the main thread: all
     * file work hops to `Dispatchers.IO`. Cancellation leaves the previously stored image untouched.
     */
    suspend fun importImage(context: Context, uri: Uri, maxEdge: Int = MAX_EDGE): Result<String> = withContext(Dispatchers.IO) {
        // Cancellation must propagate; runCatching would otherwise swallow it as a failure.
        val outcome = runCatching {
            val edge = maxEdge.coerceIn(MIN_EDGE, MAX_EDGE)
            val dir = directory(context).canonicalFile
            val work = File(dir, ".import-${UUID.randomUUID()}.tmp")
            try {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    work.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            total += read
                            if (total > MAX_SOURCE_BYTES) throw IllegalArgumentException("Файл больше 32 МБ")
                            output.write(buffer, 0, read)
                        }
                    }
                } ?: throw IllegalArgumentException("Файл недоступен")

                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(work.path, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IllegalArgumentException("Не изображение")
                val pixels = bounds.outWidth.toLong() * bounds.outHeight.toLong()
                if (pixels > MAX_SOURCE_PIXELS) throw IllegalArgumentException("Слишком большое изображение")
                val aspect = max(bounds.outWidth, bounds.outHeight).toFloat() / max(1, minOf(bounds.outWidth, bounds.outHeight))
                if (aspect > MAX_ASPECT) throw IllegalArgumentException("Недопустимые пропорции")

                val decoded = decodeBounded(work, bounds, edge)
                    ?: throw IllegalArgumentException("Изображение не читается")
                val scaled = try { scaleWithin(decoded, edge) } catch (error: Throwable) { decoded.recycle(); throw error }
                val target = File(dir, "page-${UUID.randomUUID()}.jpg")
                val part = File(dir, target.name + ".part")
                try {
                    part.outputStream().use { output ->
                        if (!scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)) {
                            throw IllegalStateException("Не удалось закодировать изображение")
                        }
                    }
                    if (!part.renameTo(target)) throw IllegalStateException("Не удалось сохранить изображение")
                } catch (error: Throwable) {
                    part.delete()
                    throw error
                } finally {
                    scaled.recycle()
                }
                target.absolutePath
            } finally {
                work.delete()
            }
        }
        // If the caller went away mid-import, drop the just-written file instead of leaking it.
        if (!coroutineContext.isActive) {
            outcome.getOrNull()?.let { runCatching { File(it).delete() } }
            coroutineContext.ensureActive()
        }
        outcome
    }

    /** Decoded pages kept across recompositions/rotation, bounded by decoded pixel bytes (24 MB). */
    private val loaded = object : LruCache<String, ImageBitmap>(24 * 1024) {
        override fun sizeOf(key: String, value: ImageBitmap): Int =
            (value.width.toLong() * value.height * 4L / 1024L).toInt().coerceAtLeast(1)
    }

    /**
     * Loads a stored page image; null for an unsafe path, a missing file or unreadable bytes.
     * Blocking disk/bitmap work: call it from a background dispatcher, as [PageBackdrop] does.
     */
    fun load(context: Context, path: String, maxEdge: Int = MAX_EDGE): ImageBitmap? {
        val dir = runCatching { directory(context).canonicalFile }.getOrNull() ?: return null
        val file = safeFile(dir, path) ?: return null
        if (!file.isFile || file.length() <= 0L || file.length() > MAX_SOURCE_BYTES) return null
        val edge = maxEdge.coerceIn(MIN_EDGE, MAX_EDGE)
        val cacheKey = "${file.path}:${file.length()}:${file.lastModified()}:$edge"
        loaded.get(cacheKey)?.let { return it }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        if (bounds.outWidth.toLong() * bounds.outHeight.toLong() > MAX_SOURCE_PIXELS) return null
        val decoded = runCatching { decodeBounded(file, bounds, edge) }.getOrNull() ?: return null
        if (decoded.width <= 0 || decoded.height <= 0) { decoded.recycle(); return null }
        return runCatching { scaleWithin(decoded, edge).asImageBitmap() }
            .onSuccess { loaded.put(cacheKey, it) }
            .getOrElse {
                if (!decoded.isRecycled) decoded.recycle()
                null
            }
    }

    /** Deletes a stored page image. Only paths inside the app's page-artwork directory are accepted. */
    fun delete(context: Context, path: String): Boolean {
        val dir = runCatching { directory(context).canonicalFile }.getOrNull() ?: return false
        val file = safeFile(dir, path) ?: return false
        val deleted = file.isFile && file.delete()
        if (deleted) loaded.snapshot().keys.filter { it.startsWith(file.path + ":") }.forEach { loaded.remove(it) }
        return deleted
    }

    private fun safeFile(dir: File, path: String): File? {
        val file = runCatching { File(path).canonicalFile }.getOrNull() ?: return null
        val prefix = dir.path + File.separator
        return file.takeIf { it.path.startsWith(prefix) }
    }

    /** Decodes with power-of-two subsampling so the bitmap stays within roughly 1.5× the target edge. */
    private fun decodeBounded(file: File, bounds: BitmapFactory.Options, edge: Int): Bitmap? {
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, edge)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeFile(file.path, options)
    }

    private fun sampleSize(width: Int, height: Int, target: Int): Int {
        // Bound the decoded bitmap to ~2560 px on the long edge; the exact target comes from [scaleWithin].
        val decodeCap = target + target / 2
        var sample = 1
        var longest = max(width, height)
        while (longest / sample > decodeCap) sample *= 2
        return sample
    }

    private fun scaleWithin(source: Bitmap, edge: Int): Bitmap {
        val longest = max(source.width, source.height)
        if (longest <= edge) return source
        val ratio = edge.toFloat() / longest.toFloat()
        val width = (source.width * ratio).roundToInt().coerceAtLeast(1)
        val height = (source.height * ratio).roundToInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(source, width, height, true)
        if (scaled !== source) source.recycle()
        return scaled
    }
}
