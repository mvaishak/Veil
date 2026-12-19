package dev.veil.launcher.data

import android.content.Context
import android.util.Log
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap

/**
 * The Shelf: a small film shop, filled from TMDB, at the end of Continue Watching. No tracker needed.
 *
 * The shelves are restocked every Friday and stay the same for the week, so a film you saw
 * there is still there tomorrow. One request per shelf, once a week; a film's details load when you get near it.
 * Films you keep are saved on the TV only. `adb logcat -s VeilShelf`.
 */
object Shelf {
    private const val TAG = "VeilShelf"
    private const val IMG = "https://image.tmdb.org/t/p"
    /** Films on a shelf: enough for the rack to go round. */
    private const val FILMS = 18
    /** Bump when the shelves themselves change, to restock right away. */
    private const val VERSION = 4
    /** Seen films make room for others: each shelf has this many spares in the back, if TMDB has them. */
    private const val SPARES = 14

    @Immutable
    data class Film(val id: Int, val title: String, val year: String, val poster: String, val backdrop: String?, val overview: String, val score: Double, val genres: List<Int>) {
        val genre: String get() = genres.firstNotNullOfOrNull { GENRES[it] } ?: "Film"
        /** [width]: one of TMDB's poster sizes (92, 342, 780). */
        fun poster(width: Int) = image(poster, "w$width")
    }

    fun image(path: String, size: String) = "$IMG/$size$path"

    @Immutable
    data class Row(val key: String, val label: String, val films: List<Film>)

    private class Plan(val key: String, val label: String, val page: Int, val query: String)

    @Immutable
    data class Detail(val minutes: Int, val logo: String?, val backdrop: String?, val imdb: String?)

    val GENRES = linkedMapOf(
        27 to "Horror", 878 to "Sci-fi", 35 to "Comedy", 28 to "Action", 80 to "Crime", 10749 to "Romance", 53 to "Thriller",
        12 to "Adventure", 14 to "Fantasy", 9648 to "Mystery", 16 to "Animation", 10751 to "Family", 37 to "Western",
        10752 to "War", 36 to "History", 10402 to "Music", 99 to "Documentary", 18 to "Drama",
    )

    /** Everything in the shop this week, spares and films you've seen included. */
    private var stock: List<Row> = emptyList()
    /** TMDB ids of films you've watched, from your tracker. */
    private var watched: Set<Int> = emptySet()
    /** Films you pressed "Seen it" on that your tracker doesn't have (no tracker, or it couldn't be reached). */
    private var told: Set<Int> = emptySet()
    /** Just sent to your tracker, whose list is checked again within the hour. */
    private val sent = ConcurrentHashMap<Int, Long>()
    private val seen: Set<Int> get() {
        val now = System.currentTimeMillis()
        return watched + told + hidden + sent.filterValues { now - it < 2 * SyncCache.HOUR }.keys
    }
    /** This week's shelves as they stand, without your own. */
    private var weekly by mutableStateOf<List<Row>>(emptyList())
    /** Films you kept, newest first. */
    var kept by mutableStateOf<List<Film>>(emptyList())
        private set
    var failed by mutableStateOf(false)
        private set

    /** There is stock, but too little of it may be shown. */
    val emptied: Boolean get() = stock.isNotEmpty() && weekly.isEmpty()

    /** Top to bottom. Yours is on top, and only there when there's something on it. */
    val rows: List<Row> get() = if (kept.isEmpty()) weekly else listOf(Row("kept", "My shelf", kept)) + weekly
    val newArrivals: Int get() = weekly.firstOrNull { it.key == "new" }?.films?.size ?: 0

    private lateinit var app: Context
    private val file get() = File(app.filesDir, "shelf.json")
    private val keptFile get() = File(app.filesDir, "shelf_kept.json")
    private var stocked = ""
    private val restocking = Any()

    /** From VeilApplication: whatever was on the shelves last time, at once. */
    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        runCatching {
            val o = JSONObject(file.readText())
            stock = rowsOf(o.getJSONArray("rows")); stocked = o.getString("week")
            watched = saved("seen"); told = saved("told")
            hidden = idsSaved("shelf_hidden")
            always = genresSaved("shelf_always"); never = genresSaved("shelf_never")
            arrange()
        }
        runCatching { kept = films(JSONArray(keptFile.readText())) }
    }

    private fun saved(key: String) =
        app.getSharedPreferences("shelf", Context.MODE_PRIVATE).getString(key, "").orEmpty().split(',').mapNotNull { it.toIntOrNull() }.toSet()

    private fun save(key: String, ids: Set<Int>) =
        app.getSharedPreferences("shelf", Context.MODE_PRIVATE).edit().putString(key, ids.joinToString(",")).apply()

    // ---- Genres, yours to change (the stop after the last shelf) -----------------------------------------

    /** Genres with their own shelf every week. With none, Veil picks three each week. */
    var always by mutableStateOf<Set<Int>>(emptySet())
        private set
    /** Genres kept off every shelf but your own. */
    var never by mutableStateOf<Set<Int>>(emptySet())
        private set
    /** Films you don't want to see here ("Hide it"), by TMDB id. */
    var hidden by mutableStateOf<Set<Int>>(emptySet())
        private set
    // With Veil's other settings, so they're in its backup.
    private val settings get() = app.getSharedPreferences("veil", Context.MODE_PRIVATE)
    private fun idsSaved(key: String) = settings.getString(key, "").orEmpty().split(',').mapNotNull { it.toIntOrNull() }.toSet()
    private fun genresSaved(key: String) = idsSaved(key).filter { it in GENRES }.toSet()

    /** Never goes at once; the rest once TMDB has answered. Off the main thread. */
    fun setGenres(always: Set<Int>, never: Set<Int>) {
        if (always == this.always && never == this.never) return
        this.always = always; this.never = never
        settings.edit().putString("shelf_always", always.joinToString(",")).putString("shelf_never", never.joinToString(",")).apply()
        arrange()
        refresh()
    }

    /** Weeks run Friday to Thursday, like a shop getting its new films in. */
    private fun week(d: LocalDate) = (d.toEpochDay() - 1).floorDiv(7L).toInt()

    /**
     * Fills the shelves from the stock: nothing you've seen or hidden, and no film on two shelves. When one leaves,
     * the next in stock joins at the end. [fresh]: new stock, so films needn't stay on the shelf they're on.
     */
    @Synchronized private fun arrange(fresh: Boolean = false) {
        val seen = seen; val never = never
        val place = if (fresh) emptyMap() else weekly.flatMap { r -> r.films.map { it.id to r.key } }.toMap()
        val used = HashSet<Int>()
        weekly = stock.mapNotNull { s ->
            val films = s.films.filter { it.id !in seen && it.id !in used && it.genres.none(never::contains) && (place[it.id] ?: s.key) == s.key }.take(FILMS)
            if (films.size < 8) return@mapNotNull null
            used += films.map { it.id }
            s.copy(films = films)
        }
    }

    private var checkedAt = 0L
    private var checkedWith: Service? = null

    /** Asks your tracker what you've watched (a small request, only when something changed there). */
    private fun checkSeen() {
        val tracker = currentTracker(app)
        // WeTrakr's daily limit is shared by everyone using Veil, and Simkl asks apps not to poll: hourly there.
        val gap = if (tracker.service == Service.WETRAKR || tracker.service == Service.SIMKL) SyncCache.HOUR else SyncCache.CHECK_EVERY
        val now0 = android.os.SystemClock.elapsedRealtime()
        if (tracker.isConnected && checkedWith == tracker.service && now0 - checkedAt < gap) return
        checkedAt = now0; checkedWith = tracker.service.takeIf { tracker.isConnected }
        val now = if (!tracker.isConnected) emptySet()
        else runCatching { kotlinx.coroutines.runBlocking { tracker.watchedFilms() } }
            .onFailure { Log.w(TAG, "couldn't read watched films: ${it.message}") }.getOrNull() ?: return
        if (now == watched) return
        watched = now
        save("seen", now)
        Log.i(TAG, "${tracker.service.title}: ${now.size} films watched")
        arrange()
    }

    /** Restocks if a new week has started. Off the main thread. An old stock stays up while offline. */
    fun refresh() = synchronized(restocking) {
        checkSeen()
        val today = LocalDate.now()
        val w = week(today)
        val always = always; val never = never
        val stamp = "$VERSION:$w" + (if (always.isEmpty() && never.isEmpty()) "" else ":${always.sorted()}:${never.sorted()}")
        if (stocked == stamp && stock.isNotEmpty() || !Tmdb.shared.enabled) return@synchronized
        failed = false
        run {
            val used = HashSet<Int>(); val seen = seen
            val plan = plan(today, w, always, never)
            val rows = plan.mapNotNull { p ->
                val list = LinkedHashMap<Int, Film>()
                // More pages for those who've seen most of them.
                for (page in p.page until p.page + 5) {
                    val found = films(Tmdb.shared.discover(p.query, page) ?: break)
                    found.filter { it.id !in used && it.genres.none(never::contains) }.forEach { list.putIfAbsent(it.id, it) }
                    if (found.isEmpty() || list.keys.count { it !in seen } >= FILMS + SPARES) break
                }
                if (list.isEmpty()) return@mapNotNull null
                used += list.values.filter { it.id !in seen }.take(FILMS).map { it.id }
                Row(p.key, p.label, list.values.toList())
            }
            Log.i(TAG, "restocked: ${rows.size} shelves, ${rows.sumOf { it.films.size }} films in stock")
            failed = rows.isEmpty()
            if (rows.isEmpty()) return@synchronized
            stock = rows
            arrange(fresh = true)
            // A shelf that didn't load is tried again next time.
            if (rows.size >= plan.size - 1) {
                stocked = stamp
                file.writeText(JSONObject().put("week", stamp).put("rows", JSONArray(rows.map {
                    JSONObject().put("key", it.key).put("label", it.label).put("films", json(it.films))
                })).toString())
            }
        }
    }

    /** What's on each shelf this week: key, label, TMDB search. */
    private fun plan(today: LocalDate, week: Int, always: Set<Int>, never: Set<Int>): List<Plan> {
        // Out to watch at home (digital release), not just in cinemas. The US list is by far the most complete.
        fun home(from: Long, to: Long) =
            "region=US&with_release_type=4&release_date.gte=${today.minusDays(from)}&release_date.lte=${today.minusDays(to)}"
        val year = 1975 + Math.floorMod(week * 11, 35)
        val genres = listOf(35, 27, 878, 28, 80, 10749, 53, 12, 9648).filter { it !in never }
        // TMDB leaves out films with any of these genres.
        val out = never.joinToString(",")
        fun without(query: String) = when {
            never.isEmpty() -> query
            "without_genres=" in query -> query.replace("without_genres=", "without_genres=$out,")
            else -> "$query&without_genres=$out"
        }
        val christmas = (today.monthValue == 12) || (today.monthValue == 1 && today.dayOfMonth <= 6)
        return buildList {
            add(Plan("new", "New arrivals", 1, "${home(60, 0)}&vote_count.gte=20&sort_by=popularity.desc"))
            if (christmas) add(Plan("christmas", "Christmas", 1 + week % 2, "with_keywords=207317&sort_by=vote_count.desc"))
            add(Plan("popular", "Popular", 1, "${home(400, 61)}&vote_count.gte=200&sort_by=popularity.desc"))
            add(Plan("staff", "Staff picks", 1 + week % 15, "vote_average.gte=7.2&vote_count.gte=400&vote_count.lte=3000&with_runtime.gte=75" +
                "&without_genres=16,99,10402,10770&sort_by=vote_average.desc"))
            add(Plan("year", "Straight from $year", 1, "primary_release_year=$year&sort_by=vote_count.desc"))
            // Yours come every week, so they turn a page every week; Veil's own picks come round every third.
            if (always.isNotEmpty()) GENRES.keys.filter { it in always }.forEach { g ->
                add(Plan("genre$g", GENRES.getValue(g), 1 + week % 8, "with_genres=$g&sort_by=vote_count.desc"))
            } else repeat(minOf(3, genres.size)) { i ->
                val g = genres[Math.floorMod(week * 3 + i, genres.size)]
                add(Plan("genre$g", GENRES.getValue(g), 1 + (week / 3) % 8, "with_genres=$g&sort_by=vote_count.desc"))
            }
        }.map { Plan(it.key, it.label, it.page, without(it.query)) }
    }

    // ---- Your own shelf ----------------------------------------------------------------------------

    fun isKept(f: Film) = kept.any { it.id == f.id }

    /** Keeps the film, or takes it off your shelf again. */
    @Synchronized fun toggleKept(f: Film) {
        kept = if (isKept(f)) kept.filter { it.id != f.id } else listOf(f) + kept
        val text = json(kept).toString()
        runCatching { keptFile.writeText(text) }.onFailure { Log.w(TAG, "couldn't save the kept films", it) }
    }

    /** "Seen it": off every shelf at once, yours too. Follow with [seenSaved] once your tracker has answered. */
    fun markSeen(f: Film) {
        sent[f.id] = System.currentTimeMillis()
        takeOff(f)
    }

    /** "Hide it": off every shelf for good, until [bringBack]. */
    fun hide(f: Film) {
        saveHidden(hidden + f.id)
        takeOff(f)
    }

    fun bringBack() { saveHidden(emptySet()); arrange() }

    @Synchronized private fun saveHidden(ids: Set<Int>) {
        hidden = ids
        settings.edit().putString("shelf_hidden", ids.joinToString(",")).apply()
    }

    private fun takeOff(f: Film) {
        val full = weekly.filter { it.films.size == FILMS }.map { it.key }
        if (isKept(f)) toggleKept(f)
        arrange()
        // The spares have just run out: look further down TMDB's list on the next refresh.
        if (weekly.any { it.key in full && it.films.size < FILMS }) stocked = ""
    }

    /** [onTracker]: your tracker remembers it from here. If not, Veil does, on this TV. */
    @Synchronized fun seenSaved(f: Film, onTracker: Boolean) {
        if (onTracker) return
        told = told + f.id
        save("told", told)
    }

    // ---- One film ----------------------------------------------------------------------------------

    private val details = ConcurrentHashMap<Int, Detail>()

    /** Running time, title logo and IMDb id. Off the main thread; null when TMDB can't be reached. */
    fun detail(id: Int): Detail? {
        details[id]?.let { return it }
        val j = Tmdb.shared.movie(id) ?: return null
        return Detail(
            minutes = j.int("runtime") ?: 0,
            logo = Tmdb.bestLogo(j)?.let { image(it, "w500") },
            backdrop = j.str("backdrop_path"),
            imdb = j.obj("external_ids")?.str("imdb_id")?.takeIf { it.startsWith("tt") },
        ).also { details[id] = it }
    }

    // ---- JSON (TMDB's own field names, also for the saved files) --------------------------------------

    private fun films(a: JSONArray): List<Film> = (0 until a.length()).mapNotNull { i ->
        val o = a.optJSONObject(i) ?: return@mapNotNull null
        val g = o.optJSONArray("genre_ids")
        Film(
            id = o.int("id") ?: return@mapNotNull null,
            title = o.str("title") ?: return@mapNotNull null,
            year = o.str("release_date")?.take(4).orEmpty(),
            poster = o.str("poster_path") ?: return@mapNotNull null,
            backdrop = o.str("backdrop_path"),
            overview = o.str("overview").orEmpty(),
            score = o.optDouble("vote_average", 0.0),
            genres = (0 until (g?.length() ?: 0)).map { g!!.getInt(it) },
        )
    }

    private fun json(list: List<Film>) = JSONArray(list.map {
        JSONObject().put("id", it.id).put("title", it.title).put("release_date", it.year).put("poster_path", it.poster)
            .put("backdrop_path", it.backdrop).put("overview", it.overview).put("vote_average", it.score).put("genre_ids", JSONArray(it.genres))
    })

    private fun rowsOf(a: JSONArray) = (0 until a.length()).map { i ->
        val o = a.getJSONObject(i)
        Row(o.getString("key"), o.getString("label"), films(o.getJSONArray("films")))
    }
}
