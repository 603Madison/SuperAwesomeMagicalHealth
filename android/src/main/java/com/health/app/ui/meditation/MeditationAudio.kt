package com.health.app.ui.meditation

import android.content.Context
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaPlayer
import android.os.Process
import android.util.Log
import com.health.api.MeditationClip
import com.health.app.attempt
import com.health.app.container
import com.health.app.net.meditationClip
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

/*
 * What the meditation player hears, on Android: the recordings, fetched from the person's own
 * server and kept on the phone for good (they're named by what's in them and never change), played
 * one at a time; the phone's own offline voice, opened only when a recording can't play; and the
 * background sound, made as it plays (MeditationSound) and played on its own track, under the voice.
 */

/** The recordings kept on the phone: files/meditation-audio/<voice>/<file>, kept until there are more than [ClipPlan.KEEP_BYTES]. */
class ClipCache(private val dir: File, private val fetch: suspend (voice: String, file: String) -> ByteArray) {
    private val fetching = ConcurrentHashMap<String, CompletableDeferred<File?>>()

    fun file(voice: String, clip: MeditationClip): File? = if (ClipPlan.safe(voice, clip.file)) File(File(dir, voice), clip.file) else null

    fun has(voice: String, clip: MeditationClip): Boolean = file(voice, clip)?.let { it.length() > 0 } == true

    /** The recording on the phone, fetched first if it isn't yet; null when it can't be. */
    suspend fun ensure(voice: String, clip: MeditationClip): File? {
        val file = file(voice, clip) ?: return null
        if (file.length() > 0) return file
        val mine = CompletableDeferred<File?>()
        fetching.putIfAbsent(file.path, mine)?.let { return it.await() }
        try {
            val got = download(voice, clip.file, file)
            mine.complete(got)
            return got
        } finally {
            if (!mine.isCompleted) mine.complete(null)
            fetching.remove(file.path, mine)
        }
    }

    private suspend fun download(voice: String, name: String, file: File): File? {
        val bytes = attempt { fetch(voice, name) }.onFailure { Log.w(TAG, "Couldn't fetch a recording: ${it.javaClass.simpleName}") }.getOrNull()
        if (bytes == null || bytes.isEmpty()) return null
        return withContext(Dispatchers.IO) {
            attempt {
                file.parentFile?.mkdirs()
                // Written aside and moved into place, so a half-written file is never played.
                val part = File(file.parentFile, "${file.name}.part")
                part.writeBytes(bytes)
                if (!part.renameTo(file)) {
                    part.delete()
                    error("Couldn't keep the recording")
                }
                file
            }.getOrNull()
        }
    }

    /** Fetches each of [clips] not on the phone yet, a few at a time; how many couldn't be. */
    suspend fun prefetch(voice: String, clips: List<MeditationClip>): Int = coroutineScope {
        val gate = Semaphore(FETCHING)
        clips.filterNot { has(voice, it) }.map { clip -> async { gate.withPermit { ensure(voice, clip) == null } } }.awaitAll().count { it }
    }

    /** Lets the longest unplayed go when there are more than [ClipPlan.KEEP_BYTES], never [keep] (the names of the meditation about to play). */
    suspend fun trim(keep: Set<String>) = withContext(Dispatchers.IO) {
        attempt {
            val files = dir.listFiles().orEmpty().flatMap { it.listFiles().orEmpty().toList() }.filter { it.isFile }
            files.filter { it.name.endsWith(".part") }.forEach { it.delete() }
            val kept = files.filter { it.name.endsWith(".mp3") }
            val drop = ClipPlan.trim(kept.map { ClipPlan.Kept(it.path, it.length(), it.lastModified()) }, kept.filter { it.name in keep }.map { it.path }.toSet()).toSet()
            kept.filter { it.path in drop }.forEach { it.delete() }
        }
    }

    /** Marks [file] as played just now, so it's kept over the ones not played for longest. */
    fun used(file: File) {
        attempt { file.setLastModified(System.currentTimeMillis()) }
    }

    /** One that couldn't be played: it goes, to be fetched again next time. */
    fun forget(file: File) {
        attempt { file.delete() }
    }

    companion object {
        private const val TAG = "Meditation"
        private const val FETCHING = 4

        @Volatile
        private var shared: ClipCache? = null

        /** The phone's one cache, fetching from the person's server with the app's own signed-in client. */
        fun of(context: Context): ClipCache = shared ?: synchronized(this) {
            shared ?: run {
                val app = context.applicationContext
                ClipCache(File(app.filesDir, "meditation-audio")) { voice, file -> app.container.api.meditationClip(voice, file) }.also { shared = it }
            }
        }
    }
}

/** The recordings, played one at a time with MediaPlayer (on the main thread, which hears when each ends). */
class RecordedVoice(private val cache: ClipCache) : ClipPlayer {
    private var player: MediaPlayer? = null
    private var waiting: CancellableContinuation<Boolean>? = null

    override suspend fun play(voice: String, clip: MeditationClip): Boolean {
        // Normally on the phone already; else fetched now, but not waited on for long.
        val file = withTimeoutOrNull(FETCH_MS) { cache.ensure(voice, clip) } ?: return false
        cache.used(file)
        return suspendCancellableCoroutine { cont ->
            finish(false)
            waiting = cont
            cont.invokeOnCancellation { release() }
            val mp = MediaPlayer()
            player = mp
            attempt {
                mp.setAudioAttributes(MeditationService.ATTRIBUTES)
                mp.setDataSource(file.path)
                mp.setOnPreparedListener { if (player === it) it.start() }
                mp.setOnCompletionListener { if (player === it) finish(true) }
                mp.setOnErrorListener { p, _, _ ->
                    if (player === p) {
                        cache.forget(file)
                        finish(false)
                    }
                    true
                }
                mp.prepareAsync()
            }.onFailure {
                cache.forget(file)
                finish(false)
            }
        }
    }

    private fun finish(done: Boolean) {
        val cont = waiting
        waiting = null
        release()
        if (cont != null && cont.isActive) cont.resume(done)
    }

    private fun release() {
        val mp = player ?: return
        player = null
        attempt { mp.reset() }
        attempt { mp.release() }
    }

    override fun stop() = finish(false)

    private companion object {
        const val FETCH_MS = 6_000L
    }
}

/**
 * The phone's own offline voice, only for a step whose recording can't play: opened the first time
 * it's needed (or ahead, with [open], when some recordings couldn't be fetched).
 */
class FallbackVoice(private val context: Context) : Speaker {
    private var voice: DeviceVoice? = null
    private var tried = false
    private var stops = 0

    suspend fun open() {
        if (tried) return
        tried = true
        voice = withTimeoutOrNull(OPEN_MS) { DeviceVoice.open(context) }
    }

    override suspend fun say(text: String): Boolean {
        val before = stops
        open()
        // Stopped (paused, say) while the voice was opening: nothing more to read.
        if (stops != before) return false
        return voice?.say(text) ?: false
    }

    override fun stop() {
        stops++
        voice?.stop()
    }

    fun close() {
        voice?.close()
        voice = null
    }

    private companion object {
        const val OPEN_MS = 8_000L
    }
}

/**
 * The background sound, on its own quiet track: drawn a little at a time on a thread of its own
 * from [BackgroundMix], which does the fading. Silent, the track pauses and nothing is drawn.
 */
class BackgroundSoundPlayer {
    private val mix = BackgroundMix()
    private var thread: Thread? = null

    @Volatile
    private var running = false

    /** [sound] at [level] (or silent, for a pause), faded there over [fadeSeconds]. */
    fun want(sound: BackgroundSound, level: Double, fadeSeconds: Double) {
        mix.want(sound, level, fadeSeconds)
        if (sound != BackgroundSound.OFF && level > 0) begin()
    }

    var ducked: Boolean
        get() = mix.ducked
        set(value) {
            mix.ducked = value
        }

    /** Fades it out over [seconds] and lets it go once it's quiet. */
    suspend fun fadeOut(seconds: Double) {
        mix.want(BackgroundSound.OFF, 0.0, seconds)
        withTimeoutOrNull(((seconds + 1) * 1000).toLong()) { while (thread != null && !mix.silent) delay(50) }
        close()
    }

    private fun begin() {
        if (thread != null) return
        running = true
        thread = Thread({ pump() }, "meditation-sound").apply {
            isDaemon = true
            start()
        }
    }

    private fun pump() {
        attempt { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
        val rate = MeditationSounds.RATE
        val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(CHUNK * 2)
        val track = attempt {
            AudioTrack.Builder()
                .setAudioAttributes(MeditationService.ATTRIBUTES)
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(min * 2)
                .build()
        }.onFailure { Log.w("Meditation", "Couldn't play the background sound", it) }.getOrNull()
        if (track == null) {
            running = false
            return
        }
        val chunk = ShortArray(CHUNK)
        var started = false
        attempt {
            while (running) {
                if (mix.silent) {
                    if (started) {
                        attempt { track.pause() }
                        attempt { track.flush() }
                        started = false
                    }
                    Thread.sleep(40)
                    continue
                }
                mix.render(chunk)
                if (!started) {
                    attempt { track.play() }
                    started = true
                }
                if (track.write(chunk, 0, chunk.size) < 0) break
            }
        }
        attempt { track.stop() }
        track.release()
    }

    fun close() {
        running = false
        val t = thread ?: return
        thread = null
        attempt { t.join(500) }
    }

    private companion object {
        /** About 46 ms at a time. */
        const val CHUNK = 1024
    }
}
