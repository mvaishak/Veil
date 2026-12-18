package dev.veil.launcher.ui

import android.view.KeyEvent
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Icon
import dev.veil.launcher.data.NowPlaying
import kotlinx.coroutines.delay

/**
 * Previous / play-pause / next in Ambient's music mode. Hidden until the D-pad is touched, gone again after
 * a few seconds. Keys arrive straight from the window (Veil's own, or the screensaver's), not through
 * Compose focus: Home keeps its focus underneath.
 */
class MusicControls(private val nowPlaying: NowPlaying) {
    var shown by mutableStateOf(false)
        private set
    /** 0 = previous, 1 = play/pause, 2 = next. */
    var selected by mutableIntStateOf(PLAY)
        private set
    /** Counts button presses: restarts the hide timer, and plays the small press animation. */
    var touches by mutableIntStateOf(0)
        private set
    var pressed by mutableStateOf(false)
        private set

    fun hide() { shown = false; pressed = false }

    /** A button while the music screen is up. False = not ours: the caller closes Ambient as before. */
    fun onKeyDown(keyCode: Int, repeat: Boolean): Boolean {
        val track = nowPlaying.track ?: return false
        if (keyCode == KeyEvent.KEYCODE_BACK && shown) { hide(); Sfx.back(); return true }
        if (keyCode !in DPAD) return false
        touches++
        if (!shown) {
            // The first press only brings them up, so nothing is paused or skipped by accident.
            selected = PLAY
            shown = true
            Sfx.move()
            return true
        }
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> move(if (selected == NEXT) PLAY else if (track.canPrevious) PREVIOUS else selected)
            KeyEvent.KEYCODE_DPAD_RIGHT -> move(if (selected == PREVIOUS) PLAY else if (track.canNext) NEXT else selected)
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> if (!repeat) {
                pressed = true
                Sfx.select()
                when (selected) {
                    PREVIOUS -> nowPlaying.previous()
                    NEXT -> nowPlaying.next()
                    else -> nowPlaying.togglePlayPause()
                }
            }
        }
        return true
    }

    fun onKeyUp() { pressed = false }

    private fun move(to: Int) {
        if (to == selected) return
        selected = to
        Sfx.move()
    }

    companion object {
        const val PREVIOUS = 0
        const val PLAY = 1
        const val NEXT = 2
        const val HIDE_AFTER_MS = 5_000L
        private val DPAD = setOf(
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
        )
    }
}

/** Hides the controls after a few seconds without a press, and whenever the music screen goes away. */
@Composable
internal fun MusicControlsTimer(controls: MusicControls) {
    LaunchedEffect(controls.shown, controls.touches) {
        if (controls.shown) { delay(MusicControls.HIDE_AFTER_MS); controls.hide() }
    }
    DisposableEffect(controls) { onDispose { controls.hide() } }
}

/**
 * The controls: a dark glass capsule, with one white disc gliding to the selected button. Everything that
 * moves is read at draw time, so the music screen isn't rebuilt while it animates.
 */
@Composable
internal fun MusicControlsBar(controls: MusicControls, track: NowPlaying.Track, modifier: Modifier = Modifier) {
    val show = animateFloatAsState(if (controls.shown) 1f else 0f, tween(if (controls.shown) 260 else 420), label = "controls")
    val disc = animateFloatAsState(
        (controls.selected - 1).toFloat(), spring(dampingRatio = 0.78f, stiffness = Spring.StiffnessMediumLow), label = "disc",
    )
    val press = animateFloatAsState(if (controls.pressed) 0.88f else 1f, spring(dampingRatio = 0.5f, stiffness = 900f), label = "press")
    Box(
        modifier.graphicsLayer {
            alpha = show.value
            translationY = (1f - show.value) * 10.dp.toPx()
        }.background(Color.Black.copy(alpha = 0.34f), RoundedCornerShape(50))
            .border(1.dp, Veil.Line, RoundedCornerShape(50))
            .padding(5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(BUTTON).graphicsLayer {
                translationX = disc.value * (BUTTON + GAP).toPx()
                scaleX = press.value; scaleY = press.value
            }.background(Veil.Text, CircleShape),
        )
        Row(horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(GAP)) {
            ControlIcon(VeilIcons.SkipPrevious, controls.selected == MusicControls.PREVIOUS, track.canPrevious)
            Crossfade(targetState = track.playing, animationSpec = tween(180), label = "play-pause") { playing ->
                ControlIcon(if (playing) VeilIcons.PauseSolid else VeilIcons.PlaySolid, controls.selected == MusicControls.PLAY, true)
            }
            ControlIcon(VeilIcons.SkipNext, controls.selected == MusicControls.NEXT, track.canNext)
        }
    }
}

private val BUTTON = 42.dp
private val GAP = 8.dp

@Composable
private fun ControlIcon(icon: ImageVector, selected: Boolean, enabled: Boolean) {
    val tint by animateColorAsState(
        when {
            selected -> Veil.Ink
            enabled -> Veil.Text.copy(alpha = 0.9f)
            else -> Veil.Text.copy(alpha = 0.28f)
        },
        tween(160), label = "control-tint",
    )
    Box(Modifier.size(BUTTON), contentAlignment = Alignment.Center) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp), tint = tint)
    }
}
