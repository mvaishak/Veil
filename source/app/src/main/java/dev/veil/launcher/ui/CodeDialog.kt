package dev.veil.launcher.ui

import android.content.Intent
import android.net.Uri
import android.view.KeyEvent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.nativeKeyCode
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import coil.compose.AsyncImage
import dev.veil.launcher.LauncherState
import dev.veil.launcher.data.CodeInstall
import dev.veil.launcher.data.CodeInstall.Step
import dev.veil.launcher.data.Store
import kotlinx.coroutines.delay

private const val NOT_CHECKED = "Not checked by Veil: anyone can make a code or link. Only install it if you trust where you got it."
private val WARN = Color(0xFFFFB86B)

/** The field at the top of the Store. A button that looks like a field: the keyboard never pops up in passing. */
@Composable
internal fun CodeField(onClick: () -> Unit, modifier: Modifier = Modifier) {
    Pill(onClick = onClick, modifier = modifier.width(500.dp), padding = PaddingValues(horizontal = 18.dp, vertical = 9.dp)) {
        Icon(VeilIcons.Download, contentDescription = null, modifier = Modifier.size(16.dp))
        Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text("Enter a Downloader code or web link", fontSize = 12.sp, fontWeight = FontWeight.Bold)
            Text(
                "Got a code from a guide or video? See what it is, then install it. No Downloader app needed.",
                fontSize = 9.sp, color = dimColor(), maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Type a code → see where it leads → download → see what it really is → install. */
@Composable
internal fun CodeDialog(state: LauncherState, onStoreApp: (Store.App) -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    val step = CodeInstall.step
    var code by remember { mutableStateOf("") }
    var link by remember { mutableStateOf<String?>(null) } // null = the number pad
    var needsPermission by remember { mutableStateOf(false) }
    val main = remember { FocusRequester() }
    DisposableEffect(Unit) {
        CodeInstall.reset()
        onDispose { CodeInstall.reset() }
    }
    val again = { CodeInstall.reset() }
    val install = {
        if (!Store.canInstall()) {
            needsPermission = true
            if (!dev.veil.launcher.data.SelfUpdate.openPermission(context))
                state.showToast("Allow Veil to install apps in the TV's settings (Security, Unknown sources)")
        } else { needsPermission = false; CodeInstall.install() }
    }
    // Back goes one step back first: from a typed link or a found app to the number pad.
    val back = {
        Sfx.back()
        when {
            step is Step.Enter && link != null -> link = null
            step is Step.Enter || step is Step.Done || step is Step.Installing -> onClose()
            else -> again()
        }
    }
    Dialog(onDismissRequest = back) {
        Column(
            Modifier.clearAndSetSemantics { }.width(440.dp).clip(RoundedCornerShape(20.dp)).background(Veil.Sheet)
                .border(1.dp, Veil.Line, RoundedCornerShape(20.dp)),
        ) {
            when (step) {
                is Step.Enter -> Enter(code, { code = it }, link, { link = it }, step.error, main) { CodeInstall.lookUp(link ?: code) }
                is Step.Busy -> Body(step.info, null) {
                    if (step.info == null) Text(if (link == null) "Code $code" else "Web link", fontSize = 20.sp, fontWeight = FontWeight.ExtraBold)
                    Progress(step.text, step.progress)
                    Buttons(main, "Cancel" to again)
                }
                is Step.Found -> Body(step.info, null) {
                    val i = step.info
                    val inStore = i.storeApp
                    if (inStore != null) {
                        Note("${i.title} is also in the Veil Store, where every version is checked and kept up to date.")
                        Buttons(main, "See it in the Store" to { onStoreApp(inStore) }, "Download this one" to { CodeInstall.download(i) })
                    } else {
                        Note(NOT_CHECKED)
                        Buttons(main, "Download" to { CodeInstall.download(i) }, "Cancel" to again)
                    }
                }
                is Step.Page -> Body(step.info, null) {
                    val i = step.info
                    val inStore = i.storeApp
                    if (step.apks.isNotEmpty()) {
                        Note("This is a web page with apps on it. Pick one to see more.")
                        Column(
                            Modifier.heightIn(max = 170.dp).verticalScroll(rememberScrollState()).padding(vertical = 4.dp, horizontal = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            step.apks.forEachIndexed { n, (name, url) ->
                                Pill(
                                    onClick = { CodeInstall.follow(url) }, padding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                                    modifier = if (n == 0) Modifier.focusRequester(main) else Modifier,
                                ) { Text(name, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            }
                        }
                    } else {
                        Note("This leads to a web page, not straight to an app.")
                        val browser: Pair<String, () -> Unit> = "Open in a browser" to {
                            val opened = runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(i.link)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            }.isSuccess
                            if (!opened) state.showToast("There's no web browser on this TV")
                        }
                        if (inStore != null) Buttons(main, "See it in the Store" to { onStoreApp(inStore) }, browser)
                        else Buttons(main, "Try another code" to again, browser)
                    }
                }
                is Step.Ready -> Body(step.info, step.apk) {
                    val a = step.apk
                    a.good?.let { Note(it, Veil.Accent) }
                    a.warning?.let { Note(it, WARN) }
                    a.problem?.let { Note(it, WARN) }
                    if (a.good == null && a.problem == null) Note(NOT_CHECKED)
                    step.error?.let { Note(it, WARN) }
                    if (needsPermission) Note("Allow Veil to install apps on the screen that opened, then press ${a.action ?: "Install"} again.", Veil.Accent)
                    if (a.action != null) Buttons(main, a.action to install, "Cancel" to again)
                    else Buttons(main, "Try another code" to again)
                }
                is Step.Installing -> Body(step.info, step.apk) {
                    Progress(step.text, -1f)
                    Buttons(main, "Close" to onClose)
                }
                is Step.Done -> Body(null, step.apk) {
                    val a = step.apk
                    Note("${a.label} is installed. You'll find it in All apps.", Veil.Accent)
                    Buttons(
                        main,
                        "Open" to { if (CodeInstall.openApp(context, a.pkg)) onClose() else state.showToast("${a.label} has nothing to open") },
                        "Close" to onClose,
                    )
                }
            }
        }
    }
    // Each step has its own main button (while downloading only the text changes: the focus stays put).
    LaunchedEffect(step::class, link == null) { delay(120); runCatching { main.requestFocus() } }
}

/** Picture, name, description and facts: from the link before downloading, from the app itself after. */
@Composable
private fun Body(info: CodeInstall.Info?, apk: CodeInstall.Apk?, content: @Composable () -> Unit) {
    if (apk?.picture != null || info?.image != null) Box(
        Modifier.fillMaxWidth().aspectRatio(16f / 6.5f).background(Color(0xFF22252C)), contentAlignment = Alignment.Center,
    ) {
        val p = apk?.picture
        when {
            p != null && apk.wide -> Image(p, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            p != null -> Image(p, contentDescription = null, modifier = Modifier.size(88.dp))
            else -> AsyncImage(model = info?.image, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        }
    }
    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val title = apk?.label ?: info?.title
        if (title != null) {
            Text(
                if (apk != null) "WHAT'S IN THE FILE" else "WHERE THIS LEADS",
                fontSize = 9.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.2.sp, color = Veil.Accent,
            )
            Text(title, fontSize = 20.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = (-0.5).sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            info?.about?.let { Text(it, fontSize = 12.sp, lineHeight = 17.sp, maxLines = 3, overflow = TextOverflow.Ellipsis) }
            val facts = buildList {
                if (!apk?.version.isNullOrBlank()) add("Version ${apk?.version}")
                (apk?.size ?: info?.size)?.takeIf { it > 0 }?.let { add(if (it >= 1_000_000) "${(it + 500_000) / 1_000_000} MB" else "${(it + 500) / 1000} kB") }
                if (info != null && info.stars > 0) add("${java.text.NumberFormat.getIntegerInstance().format(info.stars)} stars on GitHub")
                if (info != null) add("from ${info.host}")
                if (apk != null) add(apk.pkg)
            }
            Text(facts.joinToString(" · "), fontSize = 9.5.sp, lineHeight = 14.sp, color = Veil.Text.copy(alpha = 0.6f), maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        content()
    }
}

@Composable
private fun Note(text: String, color: Color = Veil.Text.copy(alpha = 0.8f)) =
    Text(text, fontSize = 11.sp, lineHeight = 16.sp, color = color)

@Composable
private fun Progress(text: String, progress: Float) {
    Text(
        if (progress >= 0f) "${text.removeSuffix("…")} ${(progress * 100).toInt()}%" else text,
        fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = Veil.Accent,
    )
    if (progress >= 0f) Box(Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.14f))) {
        Box(Modifier.fillMaxHeight().fillMaxWidth(progress.coerceIn(0.01f, 1f)).clip(RoundedCornerShape(50)).background(Veil.Accent))
    }
}

@Composable
private fun Buttons(main: FocusRequester, vararg buttons: Pair<String, () -> Unit>) {
    Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        buttons.forEachIndexed { i, (label, action) ->
            Pill(
                onClick = action, padding = PaddingValues(horizontal = 16.dp, vertical = 7.dp),
                modifier = if (i == 0) Modifier.focusRequester(main) else Modifier,
            ) { Text(label, fontSize = 10.sp, fontWeight = FontWeight.SemiBold) }
        }
    }
}

/** The number pad (codes are only digits), or a text field for a web link. */
@Composable
private fun Enter(
    code: String, onCode: (String) -> Unit, link: String?, onLink: (String?) -> Unit,
    error: String?, main: FocusRequester, go: () -> Unit,
) {
    val digit = { d: Int -> if (code.length < 12) onCode(code + d) }
    Column(
        Modifier.fillMaxWidth().padding(20.dp).onPreviewKeyEvent { e ->
            // Remotes and keyboards with number keys
            val d = when (val k = e.key.nativeKeyCode) {
                in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> k - KeyEvent.KEYCODE_0
                in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> k - KeyEvent.KEYCODE_NUMPAD_0
                else -> -1
            }
            if (d < 0 || link != null) return@onPreviewKeyEvent false
            if (e.type == KeyEventType.KeyDown) digit(d)
            true
        },
        verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(if (link == null) "Downloader code" else "Web link", fontSize = 20.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = (-0.5).sp)
        Text(
            if (link == null) "Type the AFTVnews code from a guide or video. You'll see what it is before anything is downloaded."
            else "Type a link to an app (APK). You'll see what it is before anything is downloaded.",
            fontSize = 11.sp, lineHeight = 16.sp, color = Veil.Text.copy(alpha = 0.7f), textAlign = TextAlign.Center,
        )
        if (link == null) {
            Box(
                Modifier.padding(vertical = 4.dp).width(220.dp).clip(RoundedCornerShape(14.dp)).background(Color.White.copy(alpha = 0.08f))
                    .border(1.dp, Veil.Line, RoundedCornerShape(14.dp)).padding(vertical = 9.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    code.ifEmpty { "12345" }, fontSize = if (code.length > 9) 18.sp else 24.sp, lineHeight = 30.sp, fontWeight = FontWeight.Bold,
                    letterSpacing = 2.sp, maxLines = 1, color = if (code.isEmpty()) Veil.Text.copy(alpha = 0.2f) else Veil.Text,
                )
            }
            error?.let { Note(it, WARN) }
            listOf(listOf(1, 2, 3), listOf(4, 5, 6), listOf(7, 8, 9)).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { d -> PadKey("$d", if (d == 5) Modifier.focusRequester(main) else Modifier) { digit(d) } }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PadKey("Delete") { onCode(code.dropLast(1)) }
                PadKey("0") { digit(0) }
                PadKey("Go") { if (code.isNotEmpty()) go() }
            }
            Spacer(Modifier.height(2.dp))
            Pill(onClick = { onLink("") }, padding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)) {
                Text("Use a web link instead", fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
            }
        } else {
            BasicTextField(
                value = link, onValueChange = { onLink(it) }, singleLine = true,
                textStyle = TextStyle(color = Veil.Text, fontSize = 13.sp, fontFamily = Manrope),
                cursorBrush = SolidColor(Veil.Accent),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { if (link.isNotBlank()) go() }),
                modifier = Modifier.fillMaxWidth().focusRequester(main).clip(RoundedCornerShape(50))
                    .background(Color.White.copy(alpha = 0.08f)).border(1.dp, Veil.Line, RoundedCornerShape(50))
                    .padding(horizontal = 16.dp, vertical = 11.dp),
                decorationBox = { inner ->
                    Box {
                        if (link.isEmpty()) Text("example.com/app.apk", fontSize = 13.sp, color = Veil.Text.copy(alpha = 0.35f))
                        inner()
                    }
                },
            )
            error?.let { Note(it, WARN) }
            Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Pill(onClick = { if (link.isNotBlank()) go() }, padding = PaddingValues(horizontal = 16.dp, vertical = 7.dp)) {
                    Text("Look it up", fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                }
                Pill(onClick = { onLink(null) }, padding = PaddingValues(horizontal = 16.dp, vertical = 7.dp)) {
                    Text("Use a code", fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun PadKey(label: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Pill(onClick = onClick, modifier = modifier.width(68.dp), padding = PaddingValues(vertical = 7.dp), soundPitch = 1.12f) {
        Text(
            label, fontSize = if (label.length == 1) 15.sp else 11.sp, lineHeight = 18.sp, fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center, modifier = Modifier.width(68.dp),
        )
    }
}
