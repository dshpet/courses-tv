package io.github.dshpet.coursestv

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.text.CueGroup
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import androidx.media3.ui.compose.ContentFrame
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Plays a course's lectures from the chosen one on, after the subscription check. Resumes where the
 * user left off and saves progress to the service, so other devices continue from here.
 */
@OptIn(UnstableApi::class)
class PlayerActivity : TvActivity() {

    private lateinit var player: ExoPlayer
    private lateinit var settings: PlayerSettings
    private var playing by mutableStateOf<Playing?>(null)
    private var released = false
    private var restored = false
    private var reached = 0
    private var resumeAt = 0

    // Lectures started by themselves since the remote was last used; after a few, playback waits.
    private var autoStarts = 0
    private var asking by mutableStateOf(false)
    private lateinit var captionLook: CaptionLook

    // Only while on screen: in the background, a remote's Play would start sound with no picture.
    private var session: MediaSession? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val courseId = intent.getIntExtra(EXTRA_COURSE, 0).takeIf { it > 0 } ?: return finish()
        // Rebuilt after process death: the lecture playback had reached, paused.
        reached = savedInstanceState?.getInt(STATE_LECTURE) ?: 0
        restored = reached > 0
        resumeAt = savedInstanceState?.getInt(STATE_SECONDS) ?: 0
        val lecture = if (restored) reached else intent.getIntExtra(EXTRA_LECTURE, 0)
        // The stream links answer the platform's own user agent.
        val http = OkHttpDataSource.Factory(app.http).setUserAgent(System.getProperty("http.agent"))
        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(http))
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            .setHandleAudioBecomingNoisy(true)
            .setUsePlatformDiagnostics(false)
            .build()
        captionLook = CaptionLook(this)
        settings = PlayerSettings(this, captionLook.enabled)
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setPreferredTextLanguage("en")
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !settings.captions)
            .withQuality(settings.quality)
            .build()
        player.setPlaybackSpeed(settings.speed)
        lifecycleScope.launch {
            while (isActive) {
                delay(TICK_MILLIS)
                // The player may have been released while waiting.
                if (released) break
                playing?.tick()
            }
        }
        show { PlayerScreen(courseId, lecture) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val now = playing?.now
        if (now != null) {
            outState.putInt(STATE_LECTURE, now.lecture.number)
            outState.putInt(STATE_SECONDS, (now.time.position / 1000).toInt())
        } else if (restored) {
            // Left again before the course had loaded.
            outState.putInt(STATE_LECTURE, reached)
            outState.putInt(STATE_SECONDS, resumeAt)
        }
    }

    override fun onStart() {
        super.onStart()
        if (!::player.isInitialized || released || session != null) return
        // A new player can start before the last one is destroyed; session IDs must differ.
        session = MediaSession.Builder(this, player).setId("player-${System.identityHashCode(this)}").build()
    }

    // Saved before the screen behind resumes and reads progress back.
    override fun onPause() {
        playing?.save()
        if (isFinishing) release()
        super.onPause()
    }

    override fun onStop() {
        if (::player.isInitialized && !released) player.pause()
        session?.release()
        session = null
        super.onStop()
    }

    override fun onDestroy() {
        release()
        super.onDestroy()
    }

    private fun release() {
        if (!::player.isInitialized || released) return
        playing?.save()
        released = true
        session?.release()
        session = null
        player.release()
    }

    private fun start(course: Course, requested: Int) {
        // Once, and not after release: the course may finish loading after the player is gone.
        if (playing != null || released || isFinishing) return
        val first = course.lectures.firstOrNull { it.number == requested } ?: course.nextUp ?: course.lectures.firstOrNull() ?: return finish()
        val from = when {
            // Exactly where it was, also in a part the service doesn't keep (first 2 min, last 10%).
            restored -> if (first.number == requested) resumeAt else first.startSeconds
            intent.getBooleanExtra(EXTRA_FROM_START, false) -> 0
            else -> first.startSeconds
        }
        val playing = Playing(course, first, from).also(player::addListener)
        this.playing = playing
        player.setMediaItems(playing.queue.map { mediaItem(course, it) }, 0, from * 1000L)
        player.prepare()
        // The user may have left while it loaded.
        player.playWhenReady = !restored && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
    }

    private fun mediaItem(course: Course, lecture: Lecture) = MediaItem.Builder()
        .setMediaId(lecture.number.toString())
        .setUri(lecture.stream)
        .setMimeType(MimeTypes.APPLICATION_M3U8)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(lecture.title)
                .setArtist(course.title)
                .setTrackNumber(lecture.number)
                .setArtworkUri(lecture.image.toUri())
                .build(),
        )
        .build()

    /** The course page at the lecture playing: the one behind the player, or a new one. */
    private fun openLectures(course: Course) {
        val lecture = playing?.now?.lecture?.number ?: 0
        setResult(RESULT_CANCELED) // the lecture goes in the new intent
        startActivity(CourseActivity.intent(this, course.id, lecture).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        finish()
    }

    private fun setQuality(height: Int) {
        settings.quality = height
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().withQuality(height).build()
        // Drops the video buffered at the old quality.
        player.seekTo(player.currentPosition)
    }

    private fun setSpeed(speed: Float) {
        settings.speed = speed
        player.setPlaybackSpeed(speed)
    }

    private fun stillHere() {
        autoStarts = 0
        asking = false
    }

    private fun setCaptions(on: Boolean) {
        settings.captions = on
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !on).build()
    }

    /**
     * What is playing, for the whole app: the screen, the remote's keys, the saves and the course page
     * behind all take it from here. The lecture changes in one place, [onMediaItemTransition].
     */
    private inner class Playing(course: Course, first: Lecture, start: Int) : Player.Listener {
        /** The player's queue: [first] and the lectures after it. */
        val queue = course.lectures.dropWhile { it.number != first.number }
        private val saver = ProgressSaver(first, start) { lecture, seconds -> catalog.saveProgress(course, lecture, seconds) }

        // When a lecture last started by itself, on the clock of key events.
        private var startedItself = 0L

        var now by mutableStateOf(at(PlaybackTime(start * 1000L, 0, 0)))
            private set

        init {
            answer()
        }

        private fun at(time: PlaybackTime) = Now(saver.lecture, queue.getOrNull(queue.indexOfFirst { it.number == saver.lecture.number } + 1), time)

        private fun read() {
            if (released) return
            now = at(PlaybackTime(player.currentPosition, player.bufferedPosition, player.duration.takeIf { it != C.TIME_UNSET } ?: 0L))
        }

        // The course page behind focuses the lecture playback reached.
        private fun answer() = setResult(RESULT_OK, Intent().putExtra(EXTRA_LECTURE, saver.lecture.number))

        fun tick() {
            read()
            if (player.isPlaying) saver.playing(seconds)
        }

        private val seconds: Int get() = (now.time.position / 1000).toInt()

        fun save() {
            read()
            saver.save(seconds)
        }

        /**
         * Plays [lecture], unless it has started already. Never "the next one": the player may have
         * moved on by itself since the user saw the choice, and that would skip a lecture.
         */
        fun goTo(lecture: Lecture) {
            if (lecture.number == now.lecture.number) return
            save()
            player.seekToDefaultPosition(queue.indexOfFirst { it.number == lecture.number })
        }

        /** Whether a key pressed at [time] was meant for the card of the lecture that has started by itself meanwhile. */
        fun startedMeanwhile(time: Long): Boolean = startedItself > 0 && time - startedItself < LATE_MILLIS

        override fun onEvents(player: Player, events: Player.Events) = read()

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (!isPlaying && player.playbackState == Player.STATE_READY) save()
        }

        // The queue's last lecture ended; the ones before it end in onMediaItemTransition.
        override fun onPlaybackStateChanged(state: Int) {
            if (state == Player.STATE_ENDED) saver.end()
        }

        override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
            val index = queue.indexOfFirst { it.number.toString() == item?.mediaId }
            val next = queue.getOrNull(index) ?: return
            if (next.number == saver.lecture.number) return
            val auto = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
            val start = saver.moveTo(next, ended = auto)
            if (start > 0) player.seekTo(index, start * 1000L)
            answer()
            read() // now, not in onEvents: a key can come before that
            if (!auto) return
            startedItself = SystemClock.uptimeMillis()
            // Asleep in front of the TV, the course would be saved as watched to its end.
            if (++autoStarts >= ASK_AFTER) {
                player.pause()
                asking = true
            }
        }

        // Play from the remote, the phone or the Assistant.
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) stillHere()
        }
    }

    @Composable
    private fun PlayerScreen(courseId: Int, lecture: Int) {
        val setup = load {
            coroutineScope {
                val allowed = async { catalog.canPlay() }
                catalog.course(courseId, Source.Exact) to allowed.await()
            }
        }
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            when (setup) {
                Load.Loading -> Spinner(Modifier.align(Alignment.Center))
                is Load.Failed -> LoadError(setup, ::signInAgain)
                is Load.Ready -> {
                    val (course, allowed) = setup.value
                    if (allowed) {
                        LaunchedEffect(course) { start(course, lecture) }
                        Playback(course)
                    } else {
                        Message(
                            "Not included in your plan",
                            "Watching lectures needs an active subscription on this account.",
                            "Back" to ::finish,
                        )
                    }
                }
            }
        }
    }

    /** Where the remote's keys go. */
    private enum class Zone { Bar, Buttons, Panel }

    @Composable
    private fun Playback(course: Course) {
        val state = remember { PlayState(player) }
        DisposableEffect(state) {
            player.addListener(state)
            onDispose { player.removeListener(state) }
        }
        val now = playing?.now
        val time = now?.time ?: PlaybackTime(0, 0, 0)
        var controls by remember { mutableStateOf(true) }
        var zone by remember { mutableStateOf(Zone.Bar) }
        var button by remember { mutableIntStateOf(0) }
        var line by remember { mutableIntStateOf(0) }
        var inputs by remember { mutableIntStateOf(0) }
        val focus = remember { FocusRequester() }

        val next = now?.next
        val upNext = if (controls) null else now?.upNext(settings.speed)

        // A height this lecture lacks plays as the highest one under it, or its lowest.
        val quality = settings.quality
        val chosen = if (quality == 0) 0 else state.heights.firstOrNull { it <= quality } ?: state.heights.lastOrNull() ?: quality
        val lines = buildList {
            add(SettingsLine("Quality"))
            add(SettingsLine(if (quality == 0 && state.height > 0) "Auto (${state.height}p)" else "Auto", quality == 0) { setQuality(0) })
            state.heights.forEach { height -> add(SettingsLine("${height}p", chosen == height) { setQuality(height) }) }
            add(SettingsLine("Speed"))
            SPEEDS.forEach { value -> add(SettingsLine(if (value == 1f) "Normal" else "${speedLabel(value)}×", settings.speed == value) { setSpeed(value) }) }
            if (settings.captions) {
                add(SettingsLine("Caption size"))
                CAPTION_SIZES.forEach { (label, value) -> add(SettingsLine(label, settings.captionSize == value) { settings.captionSize = value }) }
            }
        }
        val choices = lines.filter { it.choose != null }

        val buttons = buildList {
            add(PlayerButton("Lectures", Icons.list) { openLectures(course) })
            add(PlayerButton(if (settings.captions) "Captions on" else "Captions off", Icons.captions) { setCaptions(!settings.captions) })
            add(PlayerButton("Settings", Icons.settings) {
                zone = Zone.Panel
                line = choices.indexOfFirst { it.selected }.coerceAtLeast(0)
            })
            if (next != null) add(PlayerButton("Next lecture", Icons.next) { playing?.goTo(next) })
        }
        val selected = button.coerceAtMost(buttons.lastIndex)

        fun onKey(event: KeyEvent): Boolean {
            if (state.error != null || asking) return false // the card's buttons take the keys
            val handled = event.key in REMOTE_KEYS
            if (event.type != KeyEventType.KeyDown || !handled) return handled
            val repeat = event.nativeKeyEvent.repeatCount
            inputs++
            autoStarts = 0
            val wasShown = controls
            controls = true
            val select = event.key == Key.DirectionCenter || event.key == Key.Enter || event.key == Key.NumPadEnter
            // From the state, not this composition: keys can come faster than frames.
            val at = button.coerceAtMost(buttons.lastIndex)
            when {
                zone == Zone.Panel -> when {
                    select -> if (repeat == 0) choices.getOrNull(line)?.takeIf { !it.selected }?.choose?.invoke()
                    event.key == Key.DirectionUp -> line = (line - 1).coerceAtLeast(0)
                    event.key == Key.DirectionDown -> line = (line + 1).coerceAtMost(choices.lastIndex)
                    event.key == Key.DirectionLeft -> zone = Zone.Buttons
                }
                select -> if (repeat == 0) when {
                    !wasShown && upNext != null -> playing?.goTo(upNext.lecture)
                    !wasShown && playing?.startedMeanwhile(event.nativeKeyEvent.eventTime) == true -> Unit
                    zone == Zone.Buttons -> buttons[at].action()
                    // Not isPlaying: that is false while buffering.
                    else -> if (player.playWhenReady) player.pause() else player.play()
                }
                event.key == Key.DirectionLeft || event.key == Key.DirectionRight -> {
                    val forward = event.key == Key.DirectionRight
                    if (zone == Zone.Buttons) {
                        button = (at + if (forward) 1 else -1).coerceIn(0, buttons.lastIndex)
                    } else {
                        val step = if (repeat > 8) 30_000L else 10_000L
                        val target = player.currentPosition + if (forward) step else -step
                        val end = if (player.duration == C.TIME_UNSET) Long.MAX_VALUE else (player.duration - 1000).coerceAtLeast(0L)
                        player.seekTo(target.coerceIn(0L, end))
                    }
                }
                event.key == Key.DirectionDown -> if (wasShown) zone = Zone.Buttons
                event.key == Key.DirectionUp -> zone = Zone.Bar
            }
            return true
        }

        // Closes the settings, then hides the controls; then Back leaves.
        BackHandler(enabled = controls && state.error == null && !asking) {
            autoStarts = 0
            if (zone == Zone.Panel) {
                zone = Zone.Buttons
            } else {
                controls = false
                zone = Zone.Bar
            }
        }
        LaunchedEffect(controls, inputs, state.playing, zone) {
            if (controls && state.playing && zone != Zone.Panel) {
                delay(HIDE_AFTER_MILLIS)
                controls = false
                zone = Zone.Bar
            }
        }
        LaunchedEffect(state.playing) { if (!state.playing && !state.buffering) controls = true }
        LaunchedEffect(state.ended) { if (state.ended) finish() }
        // Also when a card closes without its buttons, as when Play comes from the phone.
        LaunchedEffect(asking, state.error) { if (!asking && state.error == null) focus.requestFocus() }
        val view = LocalView.current
        DisposableEffect(state.playing) {
            view.keepScreenOn = state.playing
            onDispose { view.keepScreenOn = false }
        }

        Box(Modifier.fillMaxSize().focusRequester(focus).focusable().onKeyEvent(::onKey)) {
            ContentFrame(player, Modifier.fillMaxSize())
            // Above the controls and the next lecture's card. Beside the settings panel while it is
            // open, so a new size can be seen.
            val panel = if (controls && zone == Zone.Panel) SETTINGS_WIDTH else 0.dp
            Captions(state.cues, captionLook, settings.captionSize, lifted = controls || upNext != null, modifier = Modifier.align(Alignment.BottomCenter).padding(end = panel))
            if (state.buffering && state.error == null) Spinner(Modifier.align(Alignment.Center))
            AnimatedVisibility(controls, enter = fadeIn(tween(150)), exit = fadeOut(tween(400))) {
                PlayerControls(course, now?.lecture, state.playWhenReady, time, settings.speed, onBar = zone == Zone.Bar, buttons, selected)
            }
            AnimatedVisibility(controls && zone == Zone.Panel, Modifier.align(Alignment.CenterEnd), enter = fadeIn(tween(150)), exit = fadeOut(tween(150))) {
                SettingsPanel(lines, choices.getOrNull(line))
            }
            // By lecture, so the card still names the one it announced while it fades.
            Crossfade(upNext?.lecture, Modifier.align(Alignment.BottomEnd), label = "up next") { lecture ->
                if (lecture != null) UpNextCard(lecture, upNext?.takeIf { it.lecture == lecture }?.seconds)
            }
            if (asking && state.error == null) {
                Box(Modifier.fillMaxSize().background(Palette.background.copy(alpha = 0.92f))) {
                    Message(
                        "Are you still watching?",
                        now?.let { "Next: ${it.lecture.numberedTitle}" }.orEmpty(),
                        "Keep watching" to {
                            stillHere()
                            player.play()
                        },
                        "Back" to ::finish,
                    )
                }
            }
            state.error?.let {
                Box(Modifier.fillMaxSize().background(Palette.background.copy(alpha = 0.92f))) {
                    Message(
                        "This lecture can’t play",
                        "Check the TV’s internet connection and try again.",
                        "Try again" to {
                            stillHere()
                            player.prepare()
                            player.play()
                        },
                        "Back" to ::finish,
                    )
                }
            }
        }
    }

    private class PlayState(player: Player) : Player.Listener {
        var playing by mutableStateOf(player.isPlaying)
        var playWhenReady by mutableStateOf(player.playWhenReady)
        var buffering by mutableStateOf(true)
        var ended by mutableStateOf(false)
        var cues by mutableStateOf(emptyList<String>())
        var error by mutableStateOf<PlaybackException?>(null)

        /** The lecture's video heights, highest first, and the one playing. */
        var heights by mutableStateOf(emptyList<Int>())
        var height by mutableIntStateOf(0)

        override fun onIsPlayingChanged(isPlaying: Boolean) { playing = isPlaying }
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) { this.playWhenReady = playWhenReady }
        override fun onPlaybackStateChanged(state: Int) {
            buffering = state == Player.STATE_BUFFERING || state == Player.STATE_IDLE
            ended = state == Player.STATE_ENDED
        }
        override fun onCues(cueGroup: CueGroup) { cues = cueGroup.cues.mapNotNull { it.text?.toString()?.trim()?.takeIf(String::isNotEmpty) } }
        // Also cleared when playback recovers.
        override fun onPlayerErrorChanged(error: PlaybackException?) { this.error = error }
        override fun onVideoSizeChanged(videoSize: VideoSize) { height = videoSize.height }
        override fun onTracksChanged(tracks: Tracks) {
            heights = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
                .flatMap { group -> (0 until group.length).filter(group::isTrackSupported).map { group.getTrackFormat(it).height } }
                .filter { it > 0 }
                .distinct()
                .sortedDescending()
        }
    }

    companion object {
        private const val EXTRA_COURSE = "course"
        private const val EXTRA_LECTURE = "lecture"
        private const val EXTRA_FROM_START = "fromStart"
        private const val STATE_LECTURE = "lecture"
        private const val STATE_SECONDS = "seconds"
        private const val HIDE_AFTER_MILLIS = 5_000L
        private const val TICK_MILLIS = 500L
        private const val LATE_MILLIS = 1_000L
        private const val ASK_AFTER = 3
        private val SPEEDS = listOf(0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)
        private val CAPTION_SIZES = listOf("Small" to 0.8f, "Normal" to 1f, "Large" to 1.3f, "Extra large" to 1.6f)

        /** [lecture] 0 plays the course's next lecture. */
        fun intent(context: Context, courseId: Int, lecture: Int, fromStart: Boolean = false): Intent =
            Intent(context, PlayerActivity::class.java)
                .putExtra(EXTRA_COURSE, courseId)
                .putExtra(EXTRA_LECTURE, lecture)
                .putExtra(EXTRA_FROM_START, fromStart)

        fun reached(result: Intent?): Int? = result?.getIntExtra(EXTRA_LECTURE, 0)?.takeIf { it > 0 }

        /** Only [height] (0: any). */
        private fun TrackSelectionParameters.Builder.withQuality(height: Int): TrackSelectionParameters.Builder =
            if (height > 0) setMaxVideoSize(Int.MAX_VALUE, height).setMinVideoSize(0, height) else clearVideoSizeConstraints().setMinVideoSize(0, 0)
    }
}

/**
 * Remembered between sessions, and followed by the screen. Quality is a video height, 0 for Auto;
 * captions start as the TV has them.
 */
private class PlayerSettings(context: Context, captionsByDefault: Boolean) {
    private val prefs = context.getSharedPreferences("player", Context.MODE_PRIVATE)

    var captions by kept(prefs.getBoolean("captions", captionsByDefault)) { putBoolean("captions", it) }
    var captionSize by kept(prefs.getFloat("captionSize", 1f)) { putFloat("captionSize", it) }
    var quality by kept(prefs.getInt("quality", 0)) { putInt("quality", it) }
    var speed by kept(prefs.getFloat("speed", 1f)) { putFloat("speed", it) }

    private fun <T> kept(first: T, write: SharedPreferences.Editor.(T) -> Unit) = object : ReadWriteProperty<PlayerSettings, T> {
        private var state by mutableStateOf(first)

        override fun getValue(thisRef: PlayerSettings, property: KProperty<*>) = state

        override fun setValue(thisRef: PlayerSettings, property: KProperty<*>, value: T) {
            state = value
            prefs.edit { write(value) }
        }
    }
}
