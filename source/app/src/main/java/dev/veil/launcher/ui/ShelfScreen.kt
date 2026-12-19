package dev.veil.launcher.ui

import android.graphics.LightingColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.nativeKeyCode
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import dev.veil.launcher.LauncherState
import dev.veil.launcher.data.Shelf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sin

private val EDGE = 48.dp
/** From this many films on, the rack goes round: both ends are out of sight. */
private const val ROUND_FROM = 17

/** Where the racks are right now. Plain numbers, moved once a frame and read only while drawing. */
private class RackMotion {
    /** Bumped for every frame that needs drawing. */
    val frame = mutableLongStateOf(0L)
    var row = 0f
    /** Per shelf: which film is in front; between two of them while flipping. */
    val at = HashMap<String, Float>()
    /** The white edge round the film in front: gone while you're on the buttons. */
    var ring = 1f
    fun redraw() { frame.longValue++ }
}

/** How far film [i] is from the front, the short way round when the rack goes round. */
private fun away(i: Float, at: Float, n: Int): Float {
    val d = i - at
    return if (n < ROUND_FROM) d else d - n * floor(d / n + 0.5f)
}

/**
 * The Shelf: the film in front fills the screen, the others stand in a rack along the bottom. Left/Right flips
 * through it, Up/Down change shelves, OK goes to the buttons (Play first, so OK twice plays), Down or Back returns.
 */
@Composable
fun ShelfScreen(state: LauncherState) {
    val context = LocalContext.current
    val rows = Shelf.rows
    val motion = remember { RackMotion() }
    var rowKey by remember { mutableStateOf(state.shelfRow ?: rows.firstOrNull { it.key != "kept" }?.key) }
    // By film, not by place: a shelf can change while you're looking at it.
    val picked = remember { mutableStateMapOf<String, Int>().apply { putAll(state.shelfPicked) } }
    val rack = remember { FocusRequester() }
    val buttons = remember { List(4) { FocusRequester() } }
    var onButtons by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { Shelf.refresh() } }

    // After the last shelf comes the Genres page (and, going round, before the first).
    val onGenres = rowKey == GENRES
    val rowIndex = if (onGenres) rows.size else rows.indexOfFirst { it.key == rowKey }.takeIf { it >= 0 } ?: 0
    val row = rows.getOrNull(rowIndex)
    fun indexIn(s: Shelf.Row) = s.films.indexOfFirst { it.id == picked[s.key] }.coerceAtLeast(0)
    val index = row?.let { indexIn(it) } ?: 0
    val film = row?.films?.getOrNull(index)

    // Remember the place for when you come back from the player.
    LaunchedEffect(row?.key, film?.id) {
        if (row != null && film != null) { state.shelfRow = row.key; state.shelfPicked[row.key] = film.id }
    }
    // Your own shelf appearing or going away shifts the others: jump along with them instead of scrolling.
    LaunchedEffect(rows.map { it.key }) { motion.row = rowIndex.toFloat(); motion.redraw() }

    var shade by remember { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(Unit) { shade = withContext(Dispatchers.Default) { RackArt.shade } }
    DisposableEffect(Unit) { onDispose { RackArt.rest() } }

    // Pictures: this shelf from the front outwards, then the ones above and below.
    LaunchedEffect(rows, rowIndex) {
        for (r in listOf(rowIndex, (rowIndex + 1) % rows.size.coerceAtLeast(1), rowIndex - 1).distinct()) {
            val s = rows.getOrNull(r) ?: continue
            val from = indexIn(s).toFloat()
            val near = s.films.withIndex().sortedBy { (i, _) -> abs(away(i.toFloat(), from, s.films.size)) }.map { it.value }.take(18)
            for (few in near.chunked(3)) coroutineScope {
                few.forEach { f -> launch { if (RackArt.loadCover(context, f)) motion.redraw() } }
            }
        }
    }
    // A long shelf (your own) doesn't keep every cover: load the next ones as you go.
    LaunchedEffect(film?.id) {
        val s = row ?: return@LaunchedEffect
        s.films.withIndex().filter { (i, _) -> abs(away(i.toFloat(), index.toFloat(), s.films.size)) <= 8f }
            .sortedBy { (i, _) -> abs(away(i.toFloat(), index.toFloat(), s.films.size)) }
            .forEach { (_, f) -> if (RackArt.loadCover(context, f)) motion.redraw() }
    }

    // Running time and title logo: this film first, then its neighbours, so they're there when you get to them.
    val details = remember { mutableStateMapOf<Int, Shelf.Detail>() }
    suspend fun look(f: Shelf.Film) {
        val d = details[f.id] ?: withContext(Dispatchers.IO) { Shelf.detail(f.id) } ?: return
        d.logo?.let { runCatching { RackArt.loadLogo(context, it) } }
        details[f.id] = d
    }
    LaunchedEffect(film?.id) {
        val s = row ?: return@LaunchedEffect
        film?.let { look(it) }
        delay(250)
        for (d in listOf(1, -1, 2, -2, 3, -3, 4, -4)) s.films.getOrNull(Math.floorMod(index + d, s.films.size))?.let { look(it) }
    }

    // The film behind it all changes once you stop flipping, and gets its full-size picture if you stay.
    val arriving = remember { mutableStateOf<ImageBitmap?>(null) }
    val behind = remember { arrayOfNulls<ImageBitmap>(2) } // now, before
    val mix = remember { Animatable(1f) }
    val path = film?.let { it.backdrop ?: details[it.id]?.backdrop }
    LaunchedEffect(path) {
        if (path == null) return@LaunchedEffect
        if (behind[0] != null) delay(160)
        RackArt.backdrop(context, path, full = false)?.let { arriving.value = it }
        delay(700)
        RackArt.backdrop(context, path, full = true)?.let { arriving.value = it }
    }
    LaunchedEffect(Unit) {
        // One fade at a time; only the newest picture is waited for.
        snapshotFlow { arriving.value }.filterNotNull().collect {
            if (it === behind[0]) return@collect
            behind[1] = behind[0]; behind[0] = it
            mix.snapTo(0f); mix.animateTo(1f, tween(420))
            behind[1] = null
        }
    }

    // Glides everything to its place, then stops asking for frames.
    LaunchedEffect(rows, rowIndex, index, onButtons) {
        // Round from the last shelf to the first, or back: straight there, not past all the others.
        if (motion.row - rowIndex > 1.5f) motion.row = rowIndex - 1f
        else if (rowIndex - motion.row > 1.5f) motion.row = rowIndex + 1f
        var last = withFrameMillis { it }
        while (true) {
            val now = withFrameMillis { it }
            val dt = (now - last).coerceIn(1, 50) / 1000f; last = now
            val quick = 1f - exp(-dt * 13f)
            var moving = false
            fun glide(from: Float, left: Float, near: Float): Float =
                if (abs(left) < near) from + left else { moving = true; from + left * quick }
            motion.row = glide(motion.row, rowIndex - motion.row, 0.003f)
            motion.ring = glide(motion.ring, (if (onButtons) 0f else 1f) - motion.ring, 0.01f)
            row?.let { s ->
                val n = s.films.size
                val at = motion.at[s.key] ?: index.toFloat()
                val left = away(index.toFloat(), at, n)
                // Too far to flip through (the shelf changed): just be there.
                val to = if (abs(left) > 6f) index.toFloat() else glide(at, left, 0.002f)
                motion.at[s.key] = if (n < ROUND_FROM) to else to - n * floor(to / n)
            }
            motion.redraw()
            if (!moving) break
        }
    }

    Box(Modifier.fillMaxSize().background(Color(0xFF08090C))) {
        Canvas(Modifier.fillMaxSize()) {
            val t = mix.value; val full = IntSize(size.width.roundToInt(), size.height.roundToInt())
            fun put(i: ImageBitmap, alpha: Float) = drawImage(i, dstSize = full, alpha = alpha, filterQuality = FilterQuality.Low)
            behind[1]?.takeIf { t < 1f }?.let { put(it, 1f) }
            behind[0]?.let { put(it, t) }
        }
        val pen = remember { RackPen() }
        Canvas(Modifier.fillMaxSize().graphicsLayer()) {
            motion.frame.longValue // draw again whenever something moved or a picture arrived
            shade?.let { drawImage(it, dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()), filterQuality = FilterQuality.Low) }
            rows.forEachIndexed { r, s ->
                val off = r - motion.row
                if (abs(off) < 1f) drawRack(s, motion.at[s.key] ?: indexIn(s).toFloat(), off, motion.ring, pen)
            }
        }

        if (film == null && !onGenres) {
            // Everything loaded, but too little left over after the genres you turned off.
            val none = rows.isEmpty() && !Shelf.failed && Shelf.emptied
            Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(if (Shelf.failed || none) "The shelves are empty" else "Stocking the shelves…", fontSize = 24.sp, fontWeight = FontWeight.ExtraBold)
                if (none) Text("There are too few films left with these genres off. Press Down to change them.", fontSize = 12.sp, color = Veil.Text.copy(alpha = 0.75f))
                if (Shelf.failed) Text("Veil couldn't reach TMDB. Check the internet connection and press OK to try again.", fontSize = 12.sp, color = Veil.Text.copy(alpha = 0.75f))
            }
        }

        fun toShelf(d: Int) {
            // Round at both ends, past the Genres page.
            val to = Math.floorMod(rowIndex + d, rows.size + 1)
            val key = if (to == rows.size && !onGenres) GENRES else rows.getOrNull(to)?.key ?: return
            if (key != rowKey) { rowKey = key; Sfx.move(0.8f) }
        }
        // The whole rack is one stop for the remote: the covers aren't separate buttons.
        val okDown = remember { booleanArrayOf(false) }
        Box(
            Modifier.fillMaxSize().focusRequester(rack).onKeyEvent { e ->
                val down = e.type == KeyEventType.KeyDown
                fun step(d: Int): Boolean {
                    if (down && row != null) {
                        val n = row.films.size
                        val to = if (n < ROUND_FROM) (index + d).coerceIn(0, n - 1) else Math.floorMod(index + d, n)
                        if (to != index) { picked[row.key] = row.films[to].id; Sfx.move(if (d > 0) 1.04f else 0.96f) }
                    }
                    return true
                }
                when (e.key.nativeKeyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> step(-1)
                    KeyEvent.KEYCODE_DPAD_RIGHT -> step(1)
                    KeyEvent.KEYCODE_DPAD_UP -> { if (down && e.nativeKeyEvent.repeatCount == 0) toShelf(-1); true }
                    KeyEvent.KEYCODE_DPAD_DOWN -> { if (down && e.nativeKeyEvent.repeatCount == 0) toShelf(1); true }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                        // On release, so the same press can't also hit Play.
                        if (down) okDown[0] = true
                        else if (okDown[0]) {
                            okDown[0] = false
                            if (film != null) runCatching { buttons[0].requestFocus() } else scope.launch(Dispatchers.IO) { Shelf.refresh() }
                        }
                        true
                    }
                    else -> false
                }
            }.focusable(),
        )

        BackHandler(enabled = onButtons) { Sfx.back(); runCatching { rack.requestFocus() } }
        if (film != null && row != null) Column(Modifier.padding(start = EDGE, top = 18.dp).width(520.dp)) {
            Row(Modifier.height(18.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(row.label, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                if (rows.size > 1) Text(
                    "Shelf ${rowIndex + 1} of ${rows.size}" + (if (rowIndex == rows.lastIndex) "  ·  Down for genres" else if (rowIndex == 0) "  ·  Up for genres" else ""),
                    fontSize = 10.sp, color = Veil.Text.copy(alpha = 0.65f))
            }
            val detail = details[film.id]
            key(film.id) {
                Box(Modifier.padding(top = 4.dp).height(92.dp), contentAlignment = Alignment.CenterStart) {
                    val logo = RackArt.logo(detail?.logo)
                    if (logo != null) Image(
                        logo, contentDescription = film.title, contentScale = ContentScale.Fit, alignment = Alignment.CenterStart,
                        filterQuality = FilterQuality.Medium, modifier = Modifier.size(260.dp, 86.dp),
                    ) else Text(
                        film.title, fontSize = 32.sp, lineHeight = 36.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = (-1).sp,
                        maxLines = 2, overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    listOfNotNull(film.year.ifEmpty { null }, film.genre, detail?.minutes?.takeIf { it > 0 }?.let { durationText(it) },
                        film.score.takeIf { it > 0 }?.let { "TMDB %.1f".format(it) }).joinToString(" · "),
                    fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 6.dp),
                )
                Text(
                    film.overview, fontSize = 12.5.sp, lineHeight = 19.sp, color = Veil.Text.copy(alpha = 0.88f), maxLines = 3, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 5.dp).width(400.dp).height(58.dp),
                )
            }
            var button by remember { mutableStateOf(0) }
            Row(
                Modifier.padding(top = 8.dp).onFocusChanged { onButtons = it.hasFocus }.onPreviewKeyEvent { e ->
                    val down = e.type == KeyEventType.KeyDown
                    when (e.key.nativeKeyCode) {
                        KeyEvent.KEYCODE_DPAD_DOWN -> { if (down) runCatching { rack.requestFocus() }; true }
                        KeyEvent.KEYCODE_DPAD_UP -> true // nothing above
                        KeyEvent.KEYCODE_DPAD_LEFT -> { if (down && button > 0) runCatching { buttons[button - 1].requestFocus() }; true }
                        KeyEvent.KEYCODE_DPAD_RIGHT -> { if (down && button < 3) runCatching { buttons[button + 1].requestFocus() }; true }
                        else -> false
                    }
                },
                horizontalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                val pad = PaddingValues(horizontal = 16.dp, vertical = 8.dp)
                fun at(i: Int) = Modifier.focusRequester(buttons[i]).onFocusChanged { if (it.isFocused) button = i }
                Pill(onClick = { state.playFilm(film) }, padding = pad, modifier = at(0)) {
                    Icon(VeilIcons.PlaySolid, contentDescription = null, modifier = Modifier.size(12.dp))
                    Text("Play in ${state.filmPlayer}", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
                val kept = Shelf.isKept(film)
                Pill(
                    onClick = {
                        val first = Shelf.kept.isEmpty()
                        // Taken off your own shelf: the next film moves up, and an empty shelf goes away.
                        if (kept && row.key == "kept") { nextAfter(row, index)?.let { picked[row.key] = it }; runCatching { rack.requestFocus() } }
                        if (kept && row.key == "kept" && row.films.size == 1) rowKey = rows.getOrNull(1)?.key
                        Shelf.toggleKept(film)
                        state.showToast(if (kept) "Taken off My shelf" else if (first) "Kept. My shelf is now at the top" else "Kept on My shelf")
                    },
                    padding = pad, modifier = at(1),
                ) { Text(if (kept) "Don't keep it" else "Keep it", fontSize = 11.sp, fontWeight = FontWeight.SemiBold) }
                Pill(
                    onClick = {
                        runCatching { rack.requestFocus() }
                        nextAfter(row, index)?.let { picked[row.key] = it }
                        if (row.films.size == 1) rowKey = rows.getOrNull(1)?.key
                        state.seenFilm(film)
                    },
                    padding = pad, modifier = at(2),
                ) { Text("Seen it", fontSize = 11.sp, fontWeight = FontWeight.SemiBold) }
                Pill(
                    onClick = {
                        runCatching { rack.requestFocus() }
                        nextAfter(row, index)?.let { picked[row.key] = it }
                        if (row.films.size == 1) rowKey = rows.getOrNull(1)?.key
                        state.hideFilm(film)
                    },
                    padding = pad, modifier = at(3),
                ) { Text("Hide it", fontSize = 11.sp, fontWeight = FontWeight.SemiBold) }
            }
        }
        if (onGenres) GenresPage(state) { toShelf(it) }
    }
    LaunchedEffect(onGenres) { if (!onGenres) { delay(60); runCatching { rack.requestFocus() } } }
}

private const val GENRES = "genres"
private const val COLUMNS = 6

/** Which genres get a shelf, and which are left out. OK steps through the three; saved when you leave. */
@Composable
private fun GenresPage(state: LauncherState, leave: (Int) -> Unit) {
    val always = remember { mutableStateMapOf<Int, Boolean>().apply { Shelf.always.forEach { put(it, true) } } }
    val never = remember { mutableStateMapOf<Int, Boolean>().apply { Shelf.never.forEach { put(it, true) } } }
    val genres = remember { Shelf.GENRES.entries.sortedBy { it.value }.map { it.key to it.value } }
    // The last one is "Bring back hidden films", there only when there are any.
    val chips = remember { List(genres.size + 1) { FocusRequester() } }
    val hidden = Shelf.hidden.size
    val last = if (hidden > 0) genres.size else genres.lastIndex
    val scope = rememberCoroutineScope()
    var on by remember { mutableStateOf(0) }
    DisposableEffect(Unit) { onDispose { state.setShelfGenres(always.keys.toSet(), never.keys.toSet()) } }
    LaunchedEffect(Unit) { delay(40); runCatching { chips[0].requestFocus() } }

    Column(Modifier.fillMaxSize().background(Color(0xB308090C)).padding(start = EDGE, end = EDGE, top = 92.dp)) {
        Text("Genres", fontSize = 32.sp, lineHeight = 36.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = (-1).sp)
        Text(
            "Press OK to give a genre its own shelf every week, once more to leave it out. With none picked, Veil chooses three each Friday.",
            fontSize = 12.5.sp, lineHeight = 19.sp, color = Veil.Text.copy(alpha = 0.88f), modifier = Modifier.padding(top = 6.dp).width(560.dp),
        )
        Column(
            Modifier.padding(top = 22.dp).onPreviewKeyEvent { e ->
                val down = e.type == KeyEventType.KeyDown
                fun go(to: Int): Boolean { if (down && to in 0..last) runCatching { chips[to].requestFocus() }; return true }
                when (e.key.nativeKeyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> if (on % COLUMNS > 0) go(on - 1) else true
                    KeyEvent.KEYCODE_DPAD_RIGHT -> if (on % COLUMNS < COLUMNS - 1 && on < genres.lastIndex) go(on + 1) else true
                    KeyEvent.KEYCODE_DPAD_UP -> if (on >= COLUMNS) go(on - COLUMNS) else { if (down && e.nativeKeyEvent.repeatCount == 0) leave(-1); true }
                    KeyEvent.KEYCODE_DPAD_DOWN -> if (on + COLUMNS <= last) go(on + COLUMNS) else if (on < genres.size && last == genres.size) go(last) else { if (down && e.nativeKeyEvent.repeatCount == 0) leave(1); true }
                    else -> false
                }
            },
            verticalArrangement = Arrangement.spacedBy(11.dp),
        ) {
            genres.chunked(COLUMNS).forEachIndexed { r, line ->
                Row(horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                    line.forEachIndexed { c, (id, name) ->
                        val i = r * COLUMNS + c
                        Pill(
                            onClick = {
                                when (id) {
                                    in always -> { always.remove(id); never[id] = true }
                                    in never -> never.remove(id)
                                    else -> always[id] = true
                                }
                            },
                            padding = PaddingValues(horizontal = 14.dp, vertical = 9.dp),
                            modifier = Modifier.width(136.dp).focusRequester(chips[i]).onFocusChanged { if (it.isFocused) on = i },
                        ) {
                            val off = id in never
                            Text(
                                name, fontSize = 11.5.sp, maxLines = 1, modifier = Modifier.weight(1f),
                                fontWeight = if (id in always) FontWeight.Bold else FontWeight.Medium,
                                color = if (off) dimColor() else androidx.tv.material3.LocalContentColor.current,
                                textDecoration = if (off) androidx.compose.ui.text.style.TextDecoration.LineThrough else null,
                            )
                            if (off || id in always) Icon(if (off) VeilIcons.Cross else VeilIcons.Check, contentDescription = null, modifier = Modifier.size(13.dp))
                        }
                    }
                }
            }
            if (hidden > 0) Pill(
                onClick = {
                    runCatching { chips[0].requestFocus() } // this button goes away
                    scope.launch(Dispatchers.IO) { Shelf.bringBack() }
                    state.showToast(if (hidden == 1) "Brought back 1 film" else "Brought back $hidden films")
                },
                padding = PaddingValues(horizontal = 14.dp, vertical = 9.dp),
                modifier = Modifier.focusRequester(chips[genres.size]).onFocusChanged { if (it.isFocused) on = genres.size },
            ) { Text(if (hidden == 1) "Bring back 1 hidden film" else "Bring back $hidden hidden films", fontSize = 11.5.sp, fontWeight = FontWeight.Medium) }
        }
        val (id, name) = genres.getOrNull(on) ?: (0 to "")
        Text(
            when {
                id == 0 -> "Films you pressed Hide it on"
                id in always -> "$name: its own shelf every week"
                id in never -> "$name: left off every shelf except My shelf"
                always.isEmpty() -> "$name: on the shelves as usual"
                else -> "$name: no shelf of its own, but still on the others"
            },
            fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 20.dp),
        )
    }
}

/** The film that takes the place of the one leaving the shelf. */
private fun nextAfter(s: Shelf.Row, index: Int): Int? = (s.films.getOrNull(index + 1) ?: s.films.getOrNull(index - 1))?.id

/** Everything needed to draw a cover, made once. */
private class RackPen {
    val matrix = Matrix()
    val from = FloatArray(8)
    val to = FloatArray(8)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 4.5f; color = android.graphics.Color.WHITE }
    val blank = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF1B1E25.toInt() }
    /** Covers further away are darker: 33 ready steps. */
    val dark = Array(33) { i -> ((1f - i / 64f) * 255).roundToInt().let { v -> LightingColorFilter((v shl 16) or (v shl 8) or v, 0) } }
}

/**
 * One rack, [off] shelves away from the middle of a change (0 = the one you're on). Laid out on a 1280 x 720 page
 * seen from 1100 in front: the middle cover faces you, the others stand turned to either side of it.
 */
private fun DrawScope.drawRack(s: Shelf.Row, at: Float, off: Float, ring: Float, pen: RackPen) {
    val shelfAlpha = (1f - abs(off) * 1.7f).coerceIn(0f, 1f)
    if (shelfAlpha <= 0f) return
    val u = size.width / 1280f
    val n = s.films.size
    val reach = if (n < ROUND_FROM) 9f else 8.6f
    // Furthest first, so nearer covers stand in front.
    val order = s.films.indices.map { it to away(it.toFloat(), at, n) }.filter { abs(it.second) < reach }.sortedByDescending { abs(it.second) }
    drawIntoCanvas { canvas ->
        val c = canvas.nativeCanvas
        for ((i, p) in order) {
            val a = abs(p); val side = sign(p)
            val first = a.coerceAtMost(1f)
            val x = side * (168f * first + 84f * (a - first))
            val z = 40f - 108f * first - 8f * (a - first)
            val turn = side * first * 48f * (Math.PI / 180).toFloat()
            val cosT = cos(turn); val sinT = sin(turn)
            val h = RackArt.H / 1.5f; val half = 96f
            val top = 380f + off * 70f
            // The four corners of the cover, as seen from the sofa.
            fun corner(k: Int, cx: Float, cy: Float) {
                val near = 1100f / (1100f - (z + cx * sinT))
                pen.to[k] = (640f + (x + cx * cosT) * near) * u
                pen.to[k + 1] = (549f + (cy - 549f) * near) * u
            }
            corner(0, -half, top); corner(2, half, top); corner(4, half, top + h); corner(6, -half, top + h)
            val l = RackArt.PAD.toFloat(); val r = l + RackArt.W; val b = l + RackArt.H
            pen.from[0] = l; pen.from[1] = l; pen.from[2] = r; pen.from[3] = l; pen.from[4] = r; pen.from[5] = b; pen.from[6] = l; pen.from[7] = b
            if (!pen.matrix.setPolyToPoly(pen.from, 0, pen.to, 0, 4)) continue
            // At the far ends of a round rack, covers fade instead of popping in.
            val alpha = shelfAlpha * ((reach - a) / 0.6f).coerceIn(0f, 1f)
            val dim = (0.06f + a * 0.06f).coerceAtMost(0.5f) * first
            c.save()
            c.concat(pen.matrix)
            val cover = RackArt.cover(s.films[i])
            if (cover != null) {
                pen.paint.alpha = (alpha * 255).roundToInt()
                pen.paint.colorFilter = if (dim < 0.01f) null else pen.dark[(dim * 64).roundToInt().coerceIn(0, 32)]
                c.drawBitmap(cover, 0f, 0f, pen.paint)
            } else {
                pen.blank.alpha = (alpha * 255).roundToInt()
                c.drawRoundRect(l, l, r, b, 6f, 6f, pen.blank)
            }
            val edge = ring * (1f - a * 2.5f) * shelfAlpha
            if (edge > 0.01f) {
                pen.ring.alpha = (edge * 255).roundToInt()
                c.drawRoundRect(l - 2f, l - 2f, r + 2f, b + 2f, 8f, 8f, pen.ring)
            }
            c.restore()
        }
    }
}
