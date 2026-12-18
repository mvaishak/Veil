package dev.veil.launcher.data

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.text.Html
import android.util.Log
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.util.zip.ZipFile
import kotlin.concurrent.thread

/**
 * Store → "Downloader code or web link": installs an APK from an AFTVnews short code (the numbers guides and
 * videos give out) or a normal link, without the Downloader app.
 *
 * Nothing is downloaded until the person has seen where the code leads; nothing is installed until Veil has read
 * the app's real name, version and signature from the file. Unlike the Store's own apps nobody has checked
 * these, so Android always asks to confirm. The code's page is read as plain text: none of its scripts, ads or
 * cookies are used. `adb logcat -s VeilCode` (never logs the code or the link).
 */
object CodeInstall {
    private const val TAG = "VeilCode"
    /** The install's id in [Store.Receiver]. */
    const val ID = "#code"
    private const val MAX_APK = 1_500_000_000L
    private const val MAX_PAGE = 3_000_000

    /** Where a code leads, as told by the link itself (GitHub, or the page's own title): shown before downloading. */
    @Immutable
    data class Info(
        val title: String, val about: String?, val image: String?, val link: String, val host: String,
        val size: Long = -1, val stars: Int = 0,
        /** The same app in the Veil Store, if it's there. */
        val storeApp: Store.App? = null,
    )

    /** What the downloaded file really is. */
    @Immutable
    data class Apk(
        val label: String, val pkg: String, val version: String, val size: Long,
        val picture: ImageBitmap?, val wide: Boolean,
        /** "Install", "Update", "Install again"; null = can't be installed, [problem] says why. */
        val action: String?, val problem: String?,
        val good: String?, val warning: String?, internal val file: File,
    )

    sealed interface Step {
        data class Enter(val error: String? = null) : Step
        data class Busy(val text: String, val progress: Float = -1f, val info: Info? = null) : Step
        data class Found(val info: Info) : Step
        /** A web page instead of an app, with the APK links found on it (name to link). */
        data class Page(val info: Info, val apks: List<Pair<String, String>>) : Step
        data class Ready(val info: Info, val apk: Apk, val error: String? = null) : Step
        data class Installing(val info: Info, val apk: Apk, val text: String) : Step
        data class Done(val apk: Apk) : Step
    }

    var step by mutableStateOf<Step>(Step.Enter())
        private set

    /** Every lookup or download gets a number; an older one stops as soon as it notices it isn't the latest. */
    @Volatile private var gen = 0
    private val app: Context get() = Store.app
    private val dir get() = File(app.cacheDir, "store-code")

    private class Stopped : Exception()

    /** An error worth showing as it is. */
    private class Problem(text: String) : IOException(text)

    /** Opening or closing the window: stops whatever runs and deletes what was downloaded. */
    fun reset() {
        val g = ++gen
        step = Step.Enter()
        thread(name = "veil-code-clean") {
            dir.listFiles()?.forEach { f -> if ((f.nameWithoutExtension.toIntOrNull() ?: 0) <= g) f.delete() }
        }
    }

    private fun run(start: Step, block: (Int) -> Unit) {
        val g = ++gen
        step = start
        thread(name = "veil-code") {
            try {
                block(g)
            } catch (_: Stopped) {
            } catch (e: Exception) {
                Log.w(TAG, "failed: ${e.javaClass.simpleName}")
                val text = when (e) {
                    is Problem -> e.message
                    is java.net.UnknownHostException -> "Couldn't find that site. Check the code and the internet connection"
                    is javax.net.ssl.SSLException -> "That site has no secure connection, so Veil didn't open it"
                    else -> "Couldn't reach that site. Try again later"
                }
                set(g, Step.Enter(text))
            }
        }
    }

    private fun set(g: Int, s: Step) { if (g == gen) step = s }
    private fun check(g: Int) { if (g != gen) throw Stopped() }

    // ---- 1. Where does it lead? -------------------------------------------------------------------

    private val CODE = Regex("""^(?:(?:https?://)?(?:www\.)?(?:aftv\.news|go\.aftvnews\.com)/)?(\d{1,12})\+?$""", RegexOption.IGNORE_CASE)

    fun lookUp(input: String) {
        val text = input.trim()
        val code = CODE.find(text)?.groupValues?.get(1)
        if (code == null && (!text.contains('.') || text.any { it.isWhitespace() })) {
            step = Step.Enter("That isn't a code or a web link")
            return
        }
        run(Step.Busy("Looking it up…")) { g ->
            val link = if (code != null) resolve(code) else if (text.contains("://")) text else "https://$text"
            check(g)
            set(g, inspect(link))
        }
    }

    /** One of the APK links on a page. */
    fun follow(link: String) = run(Step.Busy("Looking it up…")) { g -> set(g, inspect(link)) }

    /** The link behind a short code, read from its page (the page's script would open it after a countdown). */
    private fun resolve(code: String): String {
        val html = open("https://go.aftvnews.com/$code").first.page()
        Regex("""window\.location(?:\.href)?\s*=\s*["'](https?:[^"']+)["']""").find(html)?.let {
            return it.groupValues[1].replace("\\/", "/").replace("&amp;", "&")
        }
        throw Problem(
            if (html.contains("Redirect: $code")) "Veil couldn't read this code's page. AFTVnews may have changed it"
            else "There's nothing behind this code. Check the numbers",
        )
    }

    private fun inspect(link: String): Step {
        val (c, end) = open(link)
        val type = c.contentType.orEmpty().substringBefore(';').trim().lowercase()
        val named = Regex("""filename\*?=(?:UTF-8'')?"?([^";]+)""", RegexOption.IGNORE_CASE)
            .find(c.getHeaderField("Content-Disposition").orEmpty())?.groupValues?.get(1)
        val names = listOfNotNull(named, secure(link).path, end.path).map { Uri.decode(it).substringAfterLast('/') }
        val name = names.firstOrNull { it.endsWith(".apk", true) }
        val size = c.contentLengthLong
        val from = secure(link)
        val host = from.host.removePrefix("www.").lowercase()
        val repo = Regex("""^https://(?:www\.)?github\.com/([\w.-]+/[\w.-]+)""", RegexOption.IGNORE_CASE)
            .let { it.find(from.toString()) ?: it.find(end.toString()) }?.groupValues?.get(1)

        if (type == "text/html" || type == "application/xhtml+xml") {
            val html = c.page()
            val apks = Regex("""href\s*=\s*["']([^"']+?\.apk(?:\?[^"']*)?)["']""", RegexOption.IGNORE_CASE).findAll(html)
                .mapNotNull { m -> runCatching { URL(end, Html.fromHtml(m.groupValues[1], Html.FROM_HTML_MODE_LEGACY).toString()).toString() }.getOrNull() }
                .filter { it.startsWith("http") }.distinct().take(40)
                .map { Uri.decode(URL(it).path).substringAfterLast('/') to it }.toList()
            val meta = meta(html)
            val info = repo?.let { github(it, link) } ?: Info(
                title = meta["og:title"] ?: meta["title"] ?: host, about = meta["og:description"] ?: meta["description"],
                image = meta["og:image"]?.let { i -> runCatching { URL(end, i).toString() }.getOrNull() }?.takeIf { it.startsWith("https://") },
                link = link, host = host,
            )
            return Step.Page(info, apks)
        }
        c.disconnect()
        if (name == null) {
            if (names.any { n -> listOf(".xapk", ".apks", ".apkm").any { n.endsWith(it, true) } })
                throw Problem("This is an app bundle (XAPK or APKM). Veil can only install normal APK files")
            if (type !in setOf("application/vnd.android.package-archive", "application/octet-stream", "binary/octet-stream", ""))
                throw Problem("This leads to a file that isn't an app")
        }
        if (repo != null) return Step.Found(github(repo, link).copy(size = size))
        val nice = name?.dropLast(4)?.replace(Regex("[_+\\s-]+"), " ")?.trim()
            ?.takeIf { it.isNotEmpty() && (it.length <= 40 || ' ' in it) }
        // The site's own words about itself (its front page), shown with its name in front.
        val site = runCatching { meta(open("https://${from.host}/").first.page()) }.getOrDefault(emptyMap())
        return Step.Found(
            Info(
                title = nice ?: "An app from $host",
                about = (site["og:description"] ?: site["description"] ?: site["title"])?.let { "About $host: $it" },
                image = site["og:image"]?.takeIf { it.startsWith("https://") }, link = link, host = host, size = size,
            ),
        )
    }

    /** Name, description and picture of a GitHub project; the Store's own if the app is in it. */
    private fun github(repo: String, link: String): Info {
        val o = runCatching {
            val (code, text) = Http.call("GET", "https://api.github.com/repos/${repo.removeSuffix(".git")}")
            if (code == 200) JSONObject(text) else null
        }.getOrNull()
        // full_name: projects get renamed, and old links keep working.
        val full = o?.str("full_name") ?: repo
        val known = Store.apps.firstOrNull { it.repo.equals(full, true) || it.repo.equals(repo, true) }
        return Info(
            title = known?.name ?: full.substringAfter('/'),
            about = known?.summary ?: o?.str("description"),
            image = known?.art ?: "https://opengraph.githubassets.com/1/$full",
            link = link, host = "github.com/$full", stars = o?.optInt("stargazers_count", 0) ?: 0, storeApp = known,
        )
    }

    /** A page's title and its og: / description tags. */
    private fun meta(html: String): Map<String, String> {
        fun clean(s: String) = Html.fromHtml(s, Html.FROM_HTML_MODE_LEGACY).toString().replace(Regex("\\s+"), " ").trim()
        val out = HashMap<String, String>()
        Regex("""<title[^>]*>(.*?)</title>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .find(html)?.let { out["title"] = clean(it.groupValues[1]) }
        val key = Regex("""(?:property|name)\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        val value = Regex("""content\s*=\s*(?:"([^"]*)"|'([^']*)')""", RegexOption.IGNORE_CASE)
        Regex("""<meta\b[^>]*>""", RegexOption.IGNORE_CASE).findAll(html).forEach { m ->
            val k = key.find(m.value)?.groupValues?.get(1)?.lowercase() ?: return@forEach
            val v = value.find(m.value)?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } } ?: return@forEach
            if (k in setOf("og:title", "og:description", "og:image", "description") && k !in out) out[k] = clean(v)
        }
        return out.filterValues { it.isNotEmpty() }
    }

    // ---- 2. Download, and read what it is ---------------------------------------------------------

    fun download(info: Info) = run(Step.Busy("Downloading…", 0f, info)) { g ->
        dir.mkdirs()
        val file = File(dir, "$g.apk")
        var kept = false
        try {
            val c = open(info.link).first
            val size = c.contentLengthLong
            if (size > MAX_APK) throw Problem("This file is too big for an app")
            if (size > 0 && dir.usableSpace < size * 3) throw Problem("Not enough free space on the TV")
            var done = 0L; var shown = -1L
            c.inputStream.use { input ->
                file.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf); if (n < 0) break
                        check(g)
                        done += n
                        if (done > MAX_APK) throw Problem("This file is too big for an app")
                        if (size <= 0 && dir.usableSpace < 200_000_000L) throw Problem("Not enough free space on the TV")
                        out.write(buf, 0, n)
                        val mark = if (size > 0) done * 100 / size else done / 1_000_000
                        if (mark != shown) {
                            shown = mark
                            set(g, if (size > 0) Step.Busy("Downloading…", done.toFloat() / size, info) else Step.Busy("Downloading… $mark MB", -1f, info))
                        }
                    }
                }
            }
            if (size > 0 && done != size) throw Problem("The download stopped halfway. Try again")
            set(g, Step.Busy("Reading the app…", -1f, info))
            val apk = read(file, done)
            check(g)
            kept = true
            set(g, Step.Ready(info, apk))
        } finally {
            if (!kept) file.delete()
        }
    }

    private fun read(file: File, size: Long): Apk {
        val abis = try {
            ZipFile(file).use { z ->
                if (z.getEntry("AndroidManifest.xml") == null) throw Problem("This file isn't an app Veil can install")
                z.entries().asSequence().map { it.name }.filter { it.startsWith("lib/") }.map { it.split('/')[1] }.toSet()
            }
        } catch (e: java.util.zip.ZipException) {
            throw Problem("This file isn't an app")
        }
        val pm = app.packageManager
        val info = pm.getPackageArchiveInfo(file.path, Store.signingFlags() or PackageManager.GET_CONFIGURATIONS)
            ?: throw Problem("This TV can't read this app. It may need a newer Android version")
        val ai = info.applicationInfo ?: throw Problem("This TV can't read this app")
        ai.sourceDir = file.path; ai.publicSourceDir = file.path // so its own name and picture are used
        val banner = runCatching { ai.loadBanner(pm) }.getOrNull()
        val picture = runCatching {
            if (banner != null) banner.toBitmap(640, 360).asImageBitmap() else ai.loadIcon(pm)?.toBitmap(192, 192)?.asImageBitmap()
        }.getOrNull()
        val label = runCatching { ai.loadLabel(pm).toString() }.getOrNull()?.takeIf { it.isNotBlank() } ?: info.packageName
        val keys = Store.certs(info)
        val old = runCatching { pm.getPackageInfo(info.packageName, Store.signingFlags()) }.getOrNull()
        val forTv = banner != null || info.reqFeatures.orEmpty().any { it.name == "android.software.leanback" }
        val known = Store.apps.firstOrNull { it.pkg == info.packageName }
        val genuine = known != null && known.cert in keys
        val problem = when {
            info.packageName == app.packageName -> "This is Veil itself. Update Veil from the Veil menu instead."
            ai.minSdkVersion > Build.VERSION.SDK_INT -> "$label needs a newer Android version than this TV has."
            abis.isNotEmpty() && abis.none { it in Build.SUPPORTED_ABIS } ->
                "This file is made for a different processor. Look for a version of $label for ${Build.SUPPORTED_ABIS.first()}."
            old != null && Store.certs(old).intersect(keys).isEmpty() ->
                "The $label on this TV is signed by someone else, so Android won't replace it. To switch, remove it first."
            old != null && Store.code(info) < Store.code(old) ->
                "This TV already has a newer $label (${old.versionName}). Android doesn't install older versions over it."
            else -> null
        }
        return Apk(
            label = label, pkg = info.packageName, version = info.versionName.orEmpty(), size = size,
            picture = picture, wide = banner != null, problem = problem,
            action = when {
                problem != null -> null
                old == null -> "Install"
                Store.code(info) > Store.code(old) -> "Update"
                else -> "Install again"
            },
            good = if (genuine) "Signed by ${known?.name}'s own developer, the same as in the Veil Store." else null,
            warning = when {
                known != null && !genuine -> "Careful: this says it's ${known.name}, but it isn't signed by the developer the Veil Store knows. Get it from the Store instead."
                !forTv && problem == null -> "This looks like a phone app. It may not work well with a remote."
                else -> null
            },
            file = file,
        )
    }

    // ---- 3. Install -------------------------------------------------------------------------------

    fun install() {
        val s = step as? Step.Ready ?: return
        if (s.apk.action == null) return
        val g = gen
        step = Step.Installing(s.info, s.apk, "Preparing…")
        thread(name = "veil-code") {
            try {
                Store.commit(ID, s.apk.pkg, s.apk.file, silent = false, code = 0, ask = true)
            } catch (e: Exception) {
                Log.w(TAG, "install failed: ${e.javaClass.simpleName}")
                set(g, Step.Ready(s.info, s.apk, "Couldn't hand the app to Android. Try again"))
            }
        }
    }

    /** Android's answer, from [Store.Receiver]. */
    internal fun onStatus(status: Int) {
        Log.i(TAG, "install status $status")
        val s = step as? Step.Installing ?: return
        step = when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> s.copy(text = "Confirm on the screen")
            PackageInstaller.STATUS_SUCCESS -> { s.apk.file.delete(); Step.Done(s.apk) }
            PackageInstaller.STATUS_FAILURE_ABORTED -> Step.Ready(s.info, s.apk)
            PackageInstaller.STATUS_FAILURE_STORAGE -> Step.Ready(s.info, s.apk, "Not enough free space on the TV")
            else -> Step.Ready(s.info, s.apk, "Android couldn't install ${s.apk.label}")
        }
    }

    fun openApp(context: Context, pkg: String): Boolean {
        val pm = context.packageManager
        val i = pm.getLeanbackLaunchIntentForPackage(pkg) ?: pm.getLaunchIntentForPackage(pkg) ?: return false
        return runCatching { context.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true }.getOrDefault(false)
    }

    // ---- Connections ------------------------------------------------------------------------------

    /**
     * Opens a link, following redirects itself: only over HTTPS (an http link is tried as https) and never to
     * an address on the home network, so a code can't make the TV talk to the router.
     */
    private fun open(link: String): Pair<HttpURLConnection, URL> {
        var url = secure(link)
        repeat(10) {
            if (InetAddress.getAllByName(url.host).any(::isPrivate))
                throw Problem("This leads to an address on your home network, so Veil didn't open it")
            val c = url.openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 15_000; c.readTimeout = 30_000
            c.setRequestProperty("User-Agent", "Veil/1.0")
            c.setRequestProperty("Accept-Encoding", "identity") // so the size is the file's real size
            val code = c.responseCode
            if (code in 300..399) {
                val next = c.getHeaderField("Location") ?: throw Problem("That link is broken")
                c.disconnect()
                url = secure(URL(url, next).toString())
            } else {
                if (code == 404 || code == 410) throw Problem("The file behind this link is gone")
                if (code !in 200..299) throw Problem("The site refused the request (error $code)")
                return c to url
            }
        }
        throw Problem("That link goes round in circles")
    }

    private fun isPrivate(a: InetAddress) =
        a.isLoopbackAddress || a.isSiteLocalAddress || a.isLinkLocalAddress || a.isAnyLocalAddress ||
            (a is java.net.Inet6Address && (a.address[0].toInt() and 0xFE) == 0xFC)

    private fun secure(link: String): URL {
        val u = runCatching { URL(link.replaceFirst(Regex("^http://", RegexOption.IGNORE_CASE), "https://")) }.getOrNull()
        if (u == null || u.protocol != "https" || u.host.isNullOrEmpty()) throw Problem("That isn't a web link Veil can open")
        return u
    }

    private fun HttpURLConnection.page(): String {
        val out = java.io.ByteArrayOutputStream()
        inputStream.use { i ->
            val b = ByteArray(16 * 1024)
            while (out.size() < MAX_PAGE) { val n = i.read(b); if (n < 0) break; out.write(b, 0, n) }
        }
        disconnect()
        return out.toString("UTF-8")
    }
}
