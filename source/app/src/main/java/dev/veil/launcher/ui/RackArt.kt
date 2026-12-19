package dev.veil.launcher.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import coil.imageLoader
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.request.SuccessResult
import coil.size.Scale
import dev.veil.launcher.data.Shelf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.random.Random

/**
 * Ready-made pictures for The Shelf. The gloss, the reflection and the dark fades are painted into bitmaps once, off
 * the main thread: this TV's GPU can tilt and move a picture cheaply, but not work out gradients or blurs.
 */
object RackArt {
    /** A cover in pixels, with a clear edge (so it stays smooth when tilted) and its reflection underneath. */
    const val W = 288
    const val H = 432
    const val PAD = 2
    const val GAP = 6
    const val MIRROR = 84
    private const val ROUND = 6f

    private val covers = LruCache<Int, Bitmap>(54) // three racks, about 600 kB each
    private val logos = LruCache<String, ImageBitmap>(40)

    fun cover(film: Shelf.Film): Bitmap? = covers.get(film.id)
    fun logo(url: String?): ImageBitmap? = url?.let { logos.get(it) }

    /** Off the shelf screen: keep only what's needed to open it again quickly. */
    fun rest() { covers.trimToSize(18); logos.trimToSize(10) }

    private suspend fun load(context: Context, url: String, w: Int, h: Int, software: Boolean, scale: Scale = Scale.FILL): Bitmap? {
        val req = ImageRequest.Builder(context).data(url).size(w, h).scale(scale).allowHardware(!software)
            .memoryCachePolicy(if (software) CachePolicy.DISABLED else CachePolicy.ENABLED).build()
        return ((context.imageLoader.execute(req) as? SuccessResult)?.drawable as? BitmapDrawable)?.bitmap
    }

    /** True when there's a new picture to show. */
    suspend fun loadCover(context: Context, film: Shelf.Film): Boolean {
        if (covers.get(film.id) != null) return false
        val poster = load(context, film.poster(342), W, H, software = true) ?: return false
        covers.put(film.id, withContext(Dispatchers.Default) { bake(poster) })
        return true
    }

    /** The film behind it all. [full]: TMDB's original, for when you stay on a film; otherwise the quick one. */
    suspend fun backdrop(context: Context, path: String, full: Boolean): ImageBitmap? =
        load(context, Shelf.image(path, if (full) "original" else "w1280"), 1920, 1080, software = false)?.asImageBitmap()

    /** The title logo, unless it's too dark to read on the fade behind it ([LogoCheck]). */
    suspend fun loadLogo(context: Context, url: String): Boolean {
        if (logos.get(url) != null) return false
        LogoCheck.check(context, url)
        if (LogoCheck.readable[url] != true) return false
        logos.put(url, (load(context, url, 560, 192, software = true, scale = Scale.FIT) ?: return false).asImageBitmap())
        return true
    }

    private fun fill(c: Canvas, poster: Bitmap, p: Paint) {
        // Posters are 2:3 give or take a pixel; anything else is cropped evenly.
        val z = maxOf(W / poster.width.toFloat(), H / poster.height.toFloat())
        val m = Matrix().apply { setScale(z, z); postTranslate((W - poster.width * z) / 2, (H - poster.height * z) / 2) }
        c.drawBitmap(poster, m, p)
        // The case: a bright edge along the fold, and light falling across the plastic.
        val w = W.toFloat(); val h = H.toFloat()
        val s = Paint()
        s.shader = LinearGradient(
            0f, 0f, w * 0.07f, 0f, intArrayOf(0x59000000, 0x38FFFFFF, 0x2E000000, 0), floatArrayOf(0f, 0.36f, 0.71f, 1f), Shader.TileMode.CLAMP,
        )
        c.drawRect(0f, 0f, w * 0.07f, h, s)
        s.shader = LinearGradient(0f, 0f, w * 0.62f, h * 0.33f, intArrayOf(0x29FFFFFF, 0x08FFFFFF, 0), floatArrayOf(0f, 0.985f, 1f), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w, h, s)
    }

    private fun bake(poster: Bitmap): Bitmap {
        val w = W.toFloat(); val h = H.toFloat()
        val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val flat = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        fill(Canvas(flat), poster, p)

        val out = Bitmap.createBitmap(W + 2 * PAD, H + GAP + MIRROR + 2 * PAD, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.translate(PAD.toFloat(), PAD.toFloat())
        val box = RectF(0f, 0f, w, h)
        c.save()
        c.clipPath(Path().apply { addRoundRect(box, ROUND, ROUND, Path.Direction.CW) })
        c.drawBitmap(flat, 0f, 0f, p)
        c.restore()
        p.style = Paint.Style.STROKE; p.strokeWidth = 1.5f; p.color = 0x2EFFFFFF
        c.drawRoundRect(RectF(0.75f, 0.75f, w - 0.75f, h - 0.75f), ROUND, ROUND, p)

        // The floor: the bottom of the cover upside down, fading away.
        val top = h + GAP
        val strip = c.saveLayer(0f, top, w, top + MIRROR, null)
        c.save()
        c.translate(0f, top + h); c.scale(1f, -1f)
        c.drawBitmap(flat, 0f, 0f, null)
        c.restore()
        val fade = Paint().apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
            shader = LinearGradient(0f, top, 0f, top + MIRROR, 0x4D000000, 0, Shader.TileMode.CLAMP)
        }
        c.drawRect(0f, top, w, top + MIRROR, fade)
        c.restoreToCount(strip)
        flat.recycle()
        // Straight to the GPU, so the first time it's drawn doesn't cost a frame.
        return runCatching { out.copy(Bitmap.Config.HARDWARE, false) }.getOrNull()?.also { out.recycle() } ?: out
    }

    /** Dark to the left for the text and to the bottom for the rack. Dithered, so it has no bands. */
    val shade: ImageBitmap by lazy {
        val w = 960; val h = 540
        fun ramp(x: Float, vararg s: Pair<Float, Float>): Float {
            if (x <= s[0].first) return s[0].second
            for (i in 1 until s.size) if (x <= s[i].first) {
                val (x0, a0) = s[i - 1]; val (x1, a1) = s[i]
                val t = (x - x0) / (x1 - x0)
                return a0 + (a1 - a0) * (t * t * (3 - 2 * t))
            }
            return s.last().second
        }
        val across = FloatArray(w) { ramp(it / (w - 1f), 0f to 0.9f, 0.34f to 0.68f, 0.72f to 0f) }
        val down = FloatArray(h) { ramp(it / (h - 1f), 0f to 0.15f, 0.36f to 0.04f, 0.66f to 0.72f, 0.92f to 0.95f, 1f to 1f) }
        val rnd = Random(7)
        val px = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val a = 1f - (1f - across[x]) * (1f - down[y])
            px[y * w + x] = Color.argb((a * 255f + rnd.nextFloat() * 2f - 1f).toInt().coerceIn(0, 255), 8, 9, 12)
        }
        Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888).asImageBitmap()
    }

    /** The card on Home: the first three covers of the shelf, the middle one in front. Null until they're loaded. */
    suspend fun card(context: Context, films: List<Shelf.Film>): ImageBitmap? {
        val posters = films.take(3).mapNotNull { load(context, it.poster(92), 92, 138, software = true) }
        if (posters.size < 3) return null
        return withContext(Dispatchers.Default) {
            val out = Bitmap.createBitmap(134, 84, Bitmap.Config.ARGB_8888) // 67 x 42 dp
            val c = Canvas(out); val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            fun put(b: Bitmap, x: Float, y: Float, w: Float, h: Float, dark: Int) {
                val r = RectF(x, y, x + w, y + h)
                c.save(); c.clipPath(Path().apply { addRoundRect(r, 4f, 4f, Path.Direction.CW) })
                c.drawBitmap(b, null, r, p)
                if (dark > 0) c.drawColor(Color.argb(dark, 0, 0, 0))
                c.restore()
            }
            put(posters[1], 6f, 8f, 45f, 68f, 70)
            put(posters[2], 83f, 8f, 45f, 68f, 70)
            put(posters[0], 39f, 0f, 56f, 84f, 0)
            out.asImageBitmap()
        }
    }
}
