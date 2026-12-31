package com.shilapi.xcertplay

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.RemoteControlClient
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import androidx.annotation.RequiresApi
import com.shilapi.xcertplay.airplay.CarPlayMediaButton
import com.shilapi.xcertplay.instrument.XingruiClusterMediaFormatter
import com.shilapi.xcertplay.instrument.XingruiInstrumentBridge
import com.shilapi.xcertplay.media.CarPlayNowPlaying
import com.shilapi.xcertplay.orchestration.CarPlayController
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * The wheel, with equivalent API 19 and API 21+ backends.
 *
 * What counts as a wheel key is the driver's table in [SteeringWheelKeyMappings] and nothing else --
 * this head unit's wheel also carries the car's own keys, and a press DiPlay has no answer for has to
 * reach the head unit.
 */
internal object CarPlayMediaKeys {
    private const val TAG = "DiPlay-MediaKeys"
    private val LYRIC_CREDIT_PREFIXES = arrayOf(
        "词：", "词:", "作词：", "作词:",
        "曲：", "曲:", "作曲：", "作曲:",
        "编曲：", "编曲:",
        "制作：", "制作:", "制作人：", "制作人:",
        "监制：", "监制:", "混音：", "混音:", "出品：", "出品:",
        // 日文
        "作詞：", "作詞:", "編曲：", "編曲:", "唄：", "唄:",
        // 英文
        "Lyrics:", "Lyricist:", "Composer:", "Arranger:", "Producer:",
        // 韩文
        "작사:", "작곡:", "편곡:",
    )
    private val mainHandler = Handler(Looper.getMainLooper())
    private val backend: Backend by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) Api21Backend() else LegacyBackend()
    }

    fun attach(context: Context, controller: CarPlayController) = backend.attach(context, controller)

    fun detach(expected: CarPlayController?) {
        backend.detach(expected)
        audioFocusTarget = null
    }

    /**
     * Releases the media-button claim now, whatever controller the backend happens to hold.
     *
     * The identity check in [detach] exists so a superseded controller cannot tear down the live
     * one. At the end of the app there is nothing left to protect: a backend that still holds a
     * controller for any reason must not keep the media session alive after the driver has closed
     * DiPlay, or the wheel stays answered for by an app that is gone.
     */
    fun releaseClaim() {
        backend.release()
        audioFocusTarget = null
    }

    fun onMediaAudioChanged(active: Boolean) = mainHandler.post { backend.update(active) }

    fun onClusterMetadataEnabledChanged(enabled: Boolean) = mainHandler.post {
        backend.onClusterMetadataEnabledChanged(enabled)
    }

    fun setClusterFlySuppressMedia(suppress: Boolean) = mainHandler.post {
        backend.setClusterFlySuppressMedia(suppress)
    }

    /**
     * Whether a CarPlay session is live, as the system's media-button routing sees it.
     *
     * On API 21+ the system hands a media key straight to the media-button session. A session left
     * active after the picture is gone therefore keeps the wheel, and declining the event in the
     * callback is not a promise that it reaches the head unit's own player. Taking the session down
     * while nothing is being served is what actually hands the wheel back.
     *
     * setActive(false) is not enough on this 5.1 stack: the media-button receiver stays the
     * fallback, and the car's player loses the wheel at the next Bluetooth track change. Going not
     * live releases the session and disables that receiver.
     */
    fun onSessionLiveChanged(live: Boolean) = mainHandler.post {
        backend.onSessionLiveChanged(live)
    }

    /** The controller's answer, read at the moment a press arrives. A missing controller holds nothing. */
    internal fun wheelHeld(): Boolean = backend.wheelHeld()

    /**
     * Give the wheel back when this process is not serving CarPlay.
     *
     * Safe to call from a press we declined. A live session is left alone: an unbound key must not
     * tear down the claim the next bound key still needs.
     */
    internal fun releaseMediaButtonTarget(context: Context) {
        if (backend.wheelHeld()) return
        backend.dropWheelTarget()
        // Cold start from a press: the backend has never been attached, so it has no context of
        // its own with which to unregister. The registration still has to go.
        HeadUnitMediaButtons.release(context)
    }

    /** Receives the same focus callbacks as the media-button session. Cleared by [detach]. */
    fun bindAudioFocusTarget(target: ((Int) -> Unit)?) {
        audioFocusTarget = target
    }

    fun onIphonePlaying(playing: Boolean) {
        if (playing) mainHandler.post { backend.regainFocus() }
    }

    internal fun dispatch(event: KeyEvent): Boolean = backend.dispatch(event)

    internal fun metadataChanged(previous: CarPlayNowPlaying?, next: CarPlayNowPlaying?): Boolean {
        if (previous === next) return false
        if (previous == null) return next != null
        if (next == null) return true
        return previous.title != next.title ||
            previous.artist != next.artist ||
            previous.album != next.album ||
            previous.sourceApp != next.sourceApp ||
            previous.durationMillis != next.durationMillis ||
            previous.artworkTransferId != next.artworkTransferId
    }

    internal fun decodeArtwork(bytes: ByteArray, maxDim: Int = 384): Bitmap? {
        if (bytes.isEmpty()) return null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val width = bounds.outWidth
            val height = bounds.outHeight
            if (width <= 0 || height <= 0) return null
            var sampleSize = 1
            var w = width
            var h = height
            while (w > maxDim || h > maxDim) {
                w /= 2
                h /= 2
                sampleSize *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (t: Throwable) {
            DiagLog.w(TAG, "decode artwork failed: size=${bytes.size}", t)
            null
        }
    }

    internal fun buildMediaMetadata(nowPlaying: CarPlayNowPlaying, artwork: Bitmap?): MediaMetadata? {
        val hasContent = nowPlaying.title != null || nowPlaying.artist != null || nowPlaying.album != null || artwork != null
        if (!hasContent) return null
        val builder = MediaMetadata.Builder()
        nowPlaying.title?.let {
            builder.putString(MediaMetadata.METADATA_KEY_TITLE, it)
            builder.putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, it)
        }
        nowPlaying.artist?.let {
            builder.putString(MediaMetadata.METADATA_KEY_ARTIST, it)
            builder.putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, it)
        }
        nowPlaying.album?.let {
            builder.putString(MediaMetadata.METADATA_KEY_ALBUM, it)
            builder.putString(MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION, it)
        }
        nowPlaying.durationMillis?.let { duration ->
            if (duration > 0) {
                builder.putLong(MediaMetadata.METADATA_KEY_DURATION, duration)
            }
        }
        if (artwork != null && !artwork.isRecycled) {
            builder.putBitmap(MediaMetadata.METADATA_KEY_ART, artwork)
            builder.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, artwork)
            builder.putBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON, artwork)
        }
        return builder.build()
    }

    internal data class FilteredTrack(
        val info: CarPlayNowPlaying,
        val isLyric: Boolean,
        val genuineTitle: String?,
        val genuineArtist: String?,
        val genuineAlbum: String?,
        val durationMillis: Long?,
        val clusterLine1: String?,
        val clusterLine2: String?,
    )

    internal fun filterLyricMetadata(
        info: CarPlayNowPlaying,
        lastGenuineTitle: String?,
        lastGenuineArtist: String?,
        lastGenuineAlbum: String?,
        lastDurationMillis: Long?,
    ): FilteredTrack {
        val rawTitle = info.title
        val rawArtist = info.artist
        val rawAlbum = info.album
        val rawDuration = info.durationMillis

        // 上一首带中文翻译括号（"日文 (中文)"）时，歌词包常常只带 " - 日文" 那一截。
        // 比对两侧都先过清洗：raw 里的 ～／・／全角空格会被 cleanClusterText 改写，
        // 拿清洗过的名字去比 raw 歌名永远对不上。
        val cleanTitle = normalize(rawTitle)
        val cleanArtist = normalize(rawArtist)
        val cleanGenuineTitle = normalize(lastGenuineTitle)
        val translatedBaseTitle = cleanGenuineTitle
            ?.let { XingruiClusterMediaFormatter.stripTranslationSuffix(it) }
            ?.takeIf { it != cleanGenuineTitle }

        // 1. 还没有上一首真歌名：这包就是第一首，放行。
        if (lastGenuineTitle.isNullOrBlank()) {
            val genTitle = if (!rawTitle.isNullOrBlank()) rawTitle else null
            val genArtist = if (!rawArtist.isNullOrBlank()) rawArtist else null
            val genAlbum = if (!rawAlbum.isNullOrBlank()) rawAlbum else null
            val genDuration = if (rawDuration != null && rawDuration > 0) rawDuration else null
            return FilteredTrack(
                info = info,
                isLyric = false,
                genuineTitle = genTitle,
                genuineArtist = genArtist,
                genuineAlbum = genAlbum,
                durationMillis = genDuration,
                clusterLine1 = clusterText(rawTitle),
                clusterLine2 = clusterText(rawArtist),
            )
        }

        // 2. 命中下面三种之一：当成歌词。歌名、歌手、专辑、时长都保持上一首，不更新。
        //    进度是 0、进度为空、总时长变了，也不能放行。
        //    - 歌手等于上一首真歌名。
        //    - 歌名以 " - " 加上一首真歌名结尾。不要用 contains。
        //    - 歌名以制作信息前缀开头（中英文冒号均兼容）
        // 先试 raw 的完整歌名（保留 " - 七里香" 这种前导空格的原文），再试去翻译后缀的版本，
        // 最后才在清洗后的文本上比——日文歌名里 ～／・ 在 raw 与 clean 两个域里长得不一样。
        val suffixMatch: Pair<String, String>? = when {
            lastGenuineTitle != null && rawTitle != null &&
                rawTitle.endsWith(" - $lastGenuineTitle") ->
                rawTitle to " - $lastGenuineTitle"
            translatedBaseTitle != null && rawTitle != null &&
                rawTitle.endsWith(" - $translatedBaseTitle") ->
                rawTitle to " - $translatedBaseTitle"
            cleanTitle != null && cleanGenuineTitle != null &&
                cleanTitle.endsWith(" - $cleanGenuineTitle") ->
                cleanTitle to " - $cleanGenuineTitle"
            cleanTitle != null && translatedBaseTitle != null &&
                cleanTitle.endsWith(" - $translatedBaseTitle") ->
                cleanTitle to " - $translatedBaseTitle"
            else -> null
        }
        val isLyricSwap = rawArtist == lastGenuineTitle ||
            (translatedBaseTitle != null &&
                (rawArtist == translatedBaseTitle || cleanArtist == translatedBaseTitle)) ||
            (cleanGenuineTitle != null && cleanArtist == cleanGenuineTitle)
        val isLyricSuffix = suffixMatch != null
        val isLyricCredit = !rawTitle.isNullOrBlank() &&
            LYRIC_CREDIT_PREFIXES.any { rawTitle.startsWith(it) }

        val isLyric = isLyricSwap || isLyricSuffix || isLyricCredit

        return if (isLyric) {
            val effTitle = lastGenuineTitle
            val effArtist = lastGenuineArtist ?: (if (rawArtist != lastGenuineTitle) rawArtist else null)
            val effAlbum = lastGenuineAlbum ?: rawAlbum
            val rawLine1 = when {
                suffixMatch != null ->
                    suffixMatch.first.removeSuffix(suffixMatch.second).ifBlank { lastGenuineTitle }
                else -> rawTitle?.takeIf { it.isNotBlank() } ?: lastGenuineTitle
            }
            val line1 = clusterText(rawLine1) ?: clusterText(lastGenuineTitle)
            // 第二行在仪表上只有 31 字：先试 "歌手 - 歌名"，放不下就只留歌手。
            val artistText = clusterText(lastGenuineArtist)
            val titleText = clusterText(lastGenuineTitle)
            val combinedLine2 = joinNonBlank(artistText, titleText, " - ")
            val line2 = if (combinedLine2 != null &&
                combinedLine2.length > XingruiClusterMediaFormatter.MAX_CAN_TEXT_LENGTH
            ) {
                artistText ?: titleText
            } else {
                combinedLine2 ?: titleText
            }
            FilteredTrack(
                info = info.copy(title = effTitle, artist = effArtist, album = effAlbum),
                isLyric = true,
                genuineTitle = lastGenuineTitle,
                genuineArtist = lastGenuineArtist,
                genuineAlbum = lastGenuineAlbum,
                durationMillis = lastDurationMillis,
                clusterLine1 = line1,
                clusterLine2 = line2,
            )
        } else {
            // 3. 其余都是新歌，放行。包括《七里香》后面的《七里香 (Live)》、时长相同的下一首、进度停在中途、进度为空。
            val genTitle = if (!rawTitle.isNullOrBlank()) rawTitle else lastGenuineTitle
            val genArtist = if (!rawArtist.isNullOrBlank()) rawArtist else lastGenuineArtist
            val genAlbum = if (!rawAlbum.isNullOrBlank()) rawAlbum else lastGenuineAlbum
            val genDuration = if (rawDuration != null && rawDuration > 0) rawDuration else lastDurationMillis
            FilteredTrack(
                info = info,
                isLyric = false,
                genuineTitle = genTitle,
                genuineArtist = genArtist,
                genuineAlbum = genAlbum,
                durationMillis = genDuration,
                clusterLine1 = clusterText(rawTitle),
                clusterLine2 = clusterText(rawArtist),
            )
        }
    }

    private fun normalize(raw: String?): String? =
        raw?.let { XingruiClusterMediaFormatter.cleanClusterText(it) }?.takeIf { it.isNotBlank() }

    private fun clusterText(raw: String?): String? =
        if (raw.isNullOrBlank()) null else XingruiClusterMediaFormatter.optimizeCjkDisplay(raw)

    private fun joinNonBlank(first: String?, second: String?, separator: String): String? {
        val a = first?.trim().orEmpty()
        val b = second?.trim().orEmpty()
        return when {
            a.isNotEmpty() && b.isNotEmpty() -> "$a$separator$b"
            a.isNotEmpty() -> a
            b.isNotEmpty() -> b
            else -> null
        }
    }

    @Volatile private var lastKnownPosition: Long = 0L

    /**
     * 【架构与生态定位】
     * 本项目定位于“专注吉利星瑞原厂极致纯净，不考虑且不兼顾任何第三方桌面 Launcher（如嘟嘟桌面、Agama 等）或悬浮小部件”。
     * 吉利星瑞全液晶仪表盘直接由东软 IPKServer（XingruiInstrumentBridge）双向 IPC 直连驱动；
     * 彻底剔除 AOSP 标准广播（com.android.music.metachanged / playstatechanged），
     * 消除车机 system_server 广播总线的无谓轮询与频繁 IPC 唤醒开销。
     */
    @Deprecated("专注原厂极致纯净，彻底剔除第三方AOSP广播", level = DeprecationLevel.WARNING)
    internal fun broadcastMediaChange(
        context: Context,
        nowPlaying: CarPlayNowPlaying?,
        playing: Boolean,
        forcedPosition: Long? = null,
    ) {
        // No-op: 彻底剔除无用 AOSP 广播，全力保障原厂 IPKServer 通道纯净与高响应
    }

    internal fun resetBroadcastState() {
        lastKnownPosition = 0L
    }

    @Volatile private var audioFocusTarget: ((Int) -> Unit)? = null

    private interface Backend {
        fun attach(context: Context, controller: CarPlayController)
        fun detach(expected: CarPlayController?)
        fun update(active: Boolean)
        fun regainFocus()
        fun dispatch(event: KeyEvent): Boolean
        fun onClusterMetadataEnabledChanged(enabled: Boolean)
        fun setClusterFlySuppressMedia(suppress: Boolean)
        fun onSessionLiveChanged(live: Boolean)
        fun wheelHeld(): Boolean
        fun dropWheelTarget()
        fun release()
    }

    private abstract class FocusBackend : Backend {
        protected var context: Context? = null
        protected var controller: CarPlayController? = null
        private var focusHeld = false

        /** True while CarPlay is being served. Only a live session may take the wheel. */
        @Volatile protected var sessionLive = false

        override fun onSessionLiveChanged(live: Boolean) {
            sessionLive = live
        }

        override fun wheelHeld(): Boolean = controller?.hasLiveAirPlaySession() == true

        override fun dropWheelTarget() {
            context?.let { HeadUnitMediaButtons.release(it) }
        }
        private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
            Log.i(TAG, "audio focus change=$change")
            if (change == AudioManager.AUDIOFOCUS_LOSS) focusHeld = false
            audioFocusTarget?.invoke(change)
        }

        override fun onClusterMetadataEnabledChanged(enabled: Boolean) {}
        override fun setClusterFlySuppressMedia(suppress: Boolean) {}

        override fun attach(context: Context, controller: CarPlayController) {
            if (this.controller !== controller) release()
            this.context = context.applicationContext
            this.controller = controller
            controller.playbackListener = ::onPlaybackChanged
        }

        override fun detach(expected: CarPlayController?) {
            if (expected == null || controller !== expected) return
            expected.playbackListener = null
            expected.nowPlayingListener = null
            expected.artworkListener = null
            release()
        }

        override fun regainFocus() {
            if (focusHeld) return
            val audio = context?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            @Suppress("DEPRECATION")
            val result = audio.requestAudioFocus(
                focusListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN,
            )
            focusHeld = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }

        /**
         * The wheel decision, in the order the reference makes it.
         *
         * A code the driver has not bound is not answered for -- the press goes on to the head unit,
         * which is what keeps the car's own wheel keys working. Neither is a press on a head unit
         * with no session up: DiPlay being installed must not cost the driver their wheel.
         */
        override fun dispatch(event: KeyEvent): Boolean {
            val mappings = mappings()
            val live = controller?.hasLiveAirPlaySession() == true
            if (!CarPlayMediaKeyMapper.claims(event.keyCode, mappings, live)) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    val reason = if (CarPlayMediaKeyMapper.handles(event.keyCode, mappings)) {
                        "no live CarPlay session"
                    } else {
                        "unmapped"
                    }
                    DiagLog.i(TAG, "steering key $reason ${describe(event)} -- left to the head unit")
                }
                return false
            }
            CarPlayMediaKeyMapper.mediaIndex(event.keyCode, event.action, event.repeatCount, mappings)?.let(::send)
            return true
        }

        /** The driver's wheel table as stored. Read per press, as the reference does. */
        protected fun mappings(): SteeringWheelKeyMappings = context
            ?.let { AirPlayPersistence.loadSteeringWheelKeyMappings(it) }
            ?: SteeringWheelKeyMappings.DEFAULT

        protected fun send(index: Int) {
            val sent = controller?.sendMediaButton(index) ?: false
            DiagLog.i(TAG, "media key -> CarPlay $index sent=$sent")
        }

        /** Enough to name the key in a report: the number alone says nothing about which one it was. */
        protected fun describe(event: KeyEvent) = "keyCode=${event.keyCode} name=${KeyEvent.keyCodeToString(event.keyCode)}"

        override fun release() {
            dropWheelTarget()
            val audio = context?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            @Suppress("DEPRECATION")
            audio?.abandonAudioFocus(focusListener)
            focusHeld = false
            sessionLive = false
            controller = null
            context = null
        }

        protected open fun onPlaybackChanged(playing: Boolean) {
            if (playing) mainHandler.post { regainFocus() }
        }
    }

    @RequiresApi(Build.VERSION_CODES.LOLLIPOP)
    private class Api21Backend : FocusBackend() {
        private var session: MediaSession? = null
        private var sessionToken: Any? = null
        private var lastPublishedNowPlaying: CarPlayNowPlaying? = null
        private var instrumentBridge: XingruiInstrumentBridge? = null
        @Volatile private var clusterFlySuppressMedia: Boolean = false
        private data class ClusterLines(val line1: String?, val line2: String?)
        private var lastClusterLines: ClusterLines? = null
        private var lastLoggedRawLyricSignature: String? = null
        private var suppressedRawLyricLogs: Int = 0

        override fun onPlaybackChanged(playing: Boolean) {
            super.onPlaybackChanged(playing)
            mainHandler.post {
                val currentContext = context ?: return@post
                if (!sessionLive) {
                    dropWheelTarget()
                    return@post
                }
                if (!AirPlayPersistence.loadClusterMediaMetadataEnabled(currentContext)) return@post
                val currentSession = session ?: return@post
                val actions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                    PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SKIP_TO_NEXT or
                    PlaybackState.ACTION_SKIP_TO_PREVIOUS
                val pos = lastKnownPosition
                currentSession.setPlaybackState(
                    PlaybackState.Builder().setActions(actions).setState(
                        if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                        pos,
                        if (playing) 1f else 0f,
                    ).build(),
                )
                val lines = lastClusterLines ?: ClusterLines(
                    lastPublishedNowPlaying?.title,
                    lastPublishedNowPlaying?.artist,
                )
                if (!clusterFlySuppressMedia) {
                    instrumentBridge?.updateMedia(
                        lines.line1,
                        lines.line2,
                        lastPublishedNowPlaying?.album,
                        playing,
                        currentArtwork,
                    )
                }
            }
        }
        private var currentArtwork: Bitmap? = null
        private var lastGenuineTitle: String? = null
        private var lastGenuineArtist: String? = null
        private var lastGenuineAlbum: String? = null
        private var lastDurationMillis: Long? = null

        private val artworkWorker = Executors.newSingleThreadExecutor { r ->
            Thread(r, "DiPlay-ArtworkQueue").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 }
        }
        private val mainExecutor = Executor { command ->
            if (Looper.myLooper() == Looper.getMainLooper()) command.run() else mainHandler.post(command)
        }
        private val artworkQueue = NowPlayingArtworkQueue<Bitmap>(
            worker = artworkWorker,
            main = mainExecutor,
            decode = { bytes -> decodeArtwork(bytes) },
            publish = { owner, id, image -> onArtworkDecoded(owner, id, image) },
            discard = { image -> if (!image.isRecycled) image.recycle() },
        )

        override fun attach(context: Context, controller: CarPlayController) {
            super.attach(context, controller)
            sessionToken = artworkQueue.newSession()
            controller.nowPlayingListener = ::onNowPlaying
            controller.artworkListener = ::onArtworkReceived
            if (instrumentBridge == null) {
                instrumentBridge = XingruiInstrumentBridge(context)
            }
        }

        private fun ensureSession(currentContext: Context): MediaSession {
            session?.let { return it }
            // The component is manifest-disabled. Enable it before the session names it, or the
            // head unit cannot deliver a wheel press here while CarPlay is up.
            HeadUnitMediaButtons.claim(currentContext)
            val mediaButtonReceiver = PendingIntent.getBroadcast(
                currentContext,
                0,
                Intent(Intent.ACTION_MEDIA_BUTTON).setComponent(
                    ComponentName(currentContext, CarPlayMediaButtonReceiver::class.java),
                ),
                PendingIntent.FLAG_UPDATE_CURRENT,
            )
            return MediaSession(currentContext, "DiPlay CarPlay").apply {
                setFlags(
                    MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or
                        MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS,
                )
                setMediaButtonReceiver(mediaButtonReceiver)
                setCallback(
                    CarPlayMediaCallback(
                        // Qualified: inside MediaSession.apply, `controller` is the session's own
                        // MediaController property, not this backend's controller.
                        live = { this@Api21Backend.controller?.hasLiveAirPlaySession() == true },
                        mappings = { mappings() },
                    ) { index, _ -> send(index) },
                    mainHandler,
                )
                isActive = sessionLive
                session = this
            }
        }

        override fun update(active: Boolean) {
            val currentContext = context ?: return
            if (controller == null) return
            if (!sessionLive) {
                dropWheelTarget()
                return
            }
            val enabled = AirPlayPersistence.loadClusterMediaMetadataEnabled(currentContext)
            if (!enabled) {
                session?.let {
                    if (it.isActive) {
                        clearClusterMetadata()
                    }
                }
                return
            }
            val wasNull = session == null
            val currentSession = ensureSession(currentContext)
            // Audio state is not session liveness: a stream that stops while the picture is still up
            // must not take the session down, and a reconnect must not put it up.
            currentSession.isActive = sessionLive
            if (active) regainFocus()
            val actions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SKIP_TO_NEXT or
                PlaybackState.ACTION_SKIP_TO_PREVIOUS
            val pos = lastKnownPosition
            currentSession.setPlaybackState(
                PlaybackState.Builder().setActions(actions).setState(
                    if (active) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                    pos,
                    if (active) 1f else 0f,
                ).build(),
            )
            if (wasNull) {
                lastPublishedNowPlaying?.let { publishMetadata(it, currentArtwork) }
            }
        }

        private fun onNowPlaying(info: CarPlayNowPlaying) {
            applyNowPlaying(info)
        }

        private fun applyNowPlaying(info: CarPlayNowPlaying) {
            if (Looper.myLooper() != Looper.getMainLooper()) {
                mainHandler.post { applyNowPlaying(info) }
                return
            }
            val currentContext = context ?: return
            if (!AirPlayPersistence.loadClusterMediaMetadataEnabled(currentContext)) {
                if (lastPublishedNowPlaying != null || currentArtwork != null) {
                    clearClusterMetadata()
                }
                return
            }
            val filterResult = filterLyricMetadata(
                info,
                lastGenuineTitle,
                lastGenuineArtist,
                lastGenuineAlbum,
                lastDurationMillis,
            )
            lastGenuineTitle = filterResult.genuineTitle
            lastGenuineArtist = filterResult.genuineArtist
            lastGenuineAlbum = filterResult.genuineAlbum
            lastDurationMillis = filterResult.durationMillis
            val filteredInfo = filterResult.info
            val newLines = ClusterLines(filterResult.clusterLine1, filterResult.clusterLine2)
            val clusterChanged = newLines != lastClusterLines
            lastClusterLines = newLines
            val rawLyricLine =
                "cluster lyrics raw title=${info.title} artist=${info.artist} album=${info.album} " +
                    "lyric=${filterResult.isLyric} line1=${filterResult.clusterLine1} line2=${filterResult.clusterLine2}"
            // Log-layer deduplication only; cluster metadata and lyrics dispatch above stay untouched.
            if (rawLyricLine == lastLoggedRawLyricSignature) {
                suppressedRawLyricLogs++
            } else {
                val suffix = if (suppressedRawLyricLogs > 0) " (suppressed=$suppressedRawLyricLogs)" else ""
                suppressedRawLyricLogs = 0
                lastLoggedRawLyricSignature = rawLyricLine
                DiagLog.d(TAG, rawLyricLine + suffix)
            }

            val previous = lastPublishedNowPlaying
            val isTrackChanged = previous != null && (previous.title != filteredInfo.title || previous.artist != filteredInfo.artist)
            if (isTrackChanged) {
                // Reset position immediately when track changes, so late elapsed time won't bleed previous song's end position
                lastKnownPosition = filteredInfo.elapsedMillis?.takeIf { it >= 0 } ?: 0L
            } else {
                filteredInfo.elapsedMillis?.let { if (it >= 0) lastKnownPosition = it }
            }
            if (!metadataChanged(previous, filteredInfo)) {
                if (clusterChanged && !clusterFlySuppressMedia) {
                    instrumentBridge?.updateMedia(
                        newLines.line1,
                        newLines.line2,
                        filteredInfo.album,
                        filteredInfo.playing,
                        currentArtwork,
                    )
                }
                // Filter out 2Hz elapsed time or status ticks to protect system_server heap
                return
            }
            val previousArtworkId = previous?.artworkTransferId
            val newArtworkId = filteredInfo.artworkTransferId
            if (newArtworkId != previousArtworkId) {
                updateArtwork(null)
            }
            lastPublishedNowPlaying = filteredInfo
            publishMetadata(filteredInfo, currentArtwork)
        }

        private fun onArtworkReceived(transferId: Int, bytes: ByteArray) {
            val currentContext = context ?: return
            if (!AirPlayPersistence.loadClusterMediaMetadataEnabled(currentContext)) return
            val token = sessionToken ?: return
            artworkQueue.submit(token, transferId, bytes)
        }

        private fun onArtworkDecoded(owner: Any, id: Int, image: Bitmap?) {
            if (owner !== sessionToken) {
                image?.let { if (!it.isRecycled) it.recycle() }
                return
            }
            val current = lastPublishedNowPlaying
            if (current == null || current.artworkTransferId != id) {
                image?.let { if (!it.isRecycled) it.recycle() }
                return
            }
            updateArtwork(image)
            publishMetadata(current, currentArtwork)
        }

        private fun updateArtwork(bmp: Bitmap?) {
            currentArtwork = bmp
        }

        override fun setClusterFlySuppressMedia(suppress: Boolean) {
            if (clusterFlySuppressMedia == suppress) return
            clusterFlySuppressMedia = suppress
            if (suppress) {
                instrumentBridge?.hideMedia()
            } else {
                val currentContext = context ?: return
                if (!sessionLive || !AirPlayPersistence.loadClusterMediaMetadataEnabled(currentContext)) return
                val current = lastPublishedNowPlaying ?: return
                val lines = lastClusterLines ?: ClusterLines(current.title, current.artist)
                instrumentBridge?.updateMedia(
                    lines.line1,
                    lines.line2,
                    current.album,
                    current.playing,
                    currentArtwork,
                )
            }
        }

        override fun onClusterMetadataEnabledChanged(enabled: Boolean) {
            if (!enabled) {
                clearClusterMetadata()
            } else if (!sessionLive) {
                dropWheelTarget()
            } else {
                val currentContext = context ?: return
                if (!AirPlayPersistence.loadClusterMediaMetadataEnabled(currentContext)) return
                session?.isActive = sessionLive
                controller?.currentNowPlaying?.let { info ->
                    if (info.title != null || info.artist != null || info.album != null) {
                        applyNowPlaying(info)
                    }
                }
            }
        }

        override fun onSessionLiveChanged(live: Boolean) {
            super.onSessionLiveChanged(live)
            if (!live) {
                // Release, not setActive(false). An inactive session with a media-button receiver
                // is what this head unit falls back to when Bluetooth music changes track.
                dropWheelTarget()
                return
            }
            val currentContext = context ?: return
            HeadUnitMediaButtons.claim(currentContext)
            ensureSession(currentContext).isActive = true
        }

        private fun clearClusterMetadata() {
            artworkQueue.clear()
            updateArtwork(null)
            lastPublishedNowPlaying = null
            lastClusterLines = null
            lastKnownPosition = 0L
            session?.let { sess ->
                runCatching {
                    sess.setMetadata(null)
                    val actions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                        PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SKIP_TO_NEXT or
                        PlaybackState.ACTION_SKIP_TO_PREVIOUS
                    sess.setPlaybackState(
                        PlaybackState.Builder().setActions(actions).setState(
                            PlaybackState.STATE_STOPPED,
                            0L,
                            0f,
                        ).build(),
                    )
                    // What this setting clears is the metadata, not the session. While CarPlay is
                    // live the session still owns the media-button routing with nothing to show;
                    // taking it down here would hand the wheel back mid-session.
                    if (!sessionLive) sess.isActive = false
                }.onFailure { DiagLog.w(TAG, "failed to clear cluster metadata", it) }
            }
            resetBroadcastState()
            instrumentBridge?.clearMedia()
            if (!sessionLive) dropWheelTarget()
        }

        private fun publishMetadata(nowPlaying: CarPlayNowPlaying?, artwork: Bitmap?) {
            val currentContext = context ?: return
            if (!AirPlayPersistence.loadClusterMediaMetadataEnabled(currentContext)) {
                clearClusterMetadata()
                return
            }
            if (!sessionLive) {
                dropWheelTarget()
                return
            }
            val currentSession = session ?: return
            runCatching {
                val metadata = nowPlaying?.let { buildMediaMetadata(it, artwork) }
                currentSession.setMetadata(metadata)

                val isPlaying = nowPlaying?.playing ?: false
                val position = nowPlaying?.elapsedMillis?.takeIf { it >= 0 } ?: lastKnownPosition
                if (position > 0) lastKnownPosition = position
                val actions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                    PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SKIP_TO_NEXT or
                    PlaybackState.ACTION_SKIP_TO_PREVIOUS
                currentSession.setPlaybackState(
                    PlaybackState.Builder().setActions(actions).setState(
                        if (isPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                        position,
                        if (isPlaying) 1f else 0f,
                    ).build(),
                )

                val lines = lastClusterLines ?: ClusterLines(nowPlaying?.title, nowPlaying?.artist)
                if (!clusterFlySuppressMedia) {
                    instrumentBridge?.updateMedia(
                        lines.line1,
                        lines.line2,
                        nowPlaying?.album,
                        isPlaying,
                        artwork,
                    )
                }
                DiagLog.d(TAG, "cluster metadata published: title=${nowPlaying?.title} artist=${nowPlaying?.artist} hasArt=${artwork != null}")
            }.onFailure { e ->
                DiagLog.w(TAG, "failed to publish cluster metadata", e)
            }
        }


        override fun release() {
            sessionToken = null
            artworkQueue.clear()
            controller?.nowPlayingListener = null
            controller?.artworkListener = null
            lastPublishedNowPlaying = null
            lastClusterLines = null
            lastGenuineTitle = null
            lastGenuineArtist = null
            lastGenuineAlbum = null
            lastDurationMillis = null
            updateArtwork(null)
            instrumentBridge?.release()
            instrumentBridge = null
            super.release()
        }

        override fun dropWheelTarget() {
            val current = session
            session = null
            if (current != null) {
                runCatching {
                    current.setPlaybackState(
                        PlaybackState.Builder().setState(PlaybackState.STATE_STOPPED, 0L, 0f).build(),
                    )
                    current.setMetadata(null)
                    current.setMediaButtonReceiver(null)
                    current.isActive = false
                    current.release()
                }.onFailure { DiagLog.w(TAG, "failed to drop media session", it) }
            }
            super.dropWheelTarget()
        }
    }

    @Suppress("DEPRECATION")
    private class LegacyBackend : FocusBackend() {
        private var remote: RemoteControlClient? = null
        private var receiver: ComponentName? = null

        override fun onSessionLiveChanged(live: Boolean) {
            super.onSessionLiveChanged(live)
            if (!live) dropWheelTarget()
        }

        override fun update(active: Boolean) {
            val currentContext = context ?: return
            if (!sessionLive) {
                dropWheelTarget()
                return
            }
            val audio = currentContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (remote == null) {
                HeadUnitMediaButtons.claim(currentContext)
                receiver = ComponentName(currentContext, CarPlayMediaButtonReceiver::class.java)
                val intent = Intent(Intent.ACTION_MEDIA_BUTTON).setComponent(receiver)
                val pending = PendingIntent.getBroadcast(currentContext, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT)
                remote = RemoteControlClient(pending).apply {
                    setTransportControlFlags(
                        RemoteControlClient.FLAG_KEY_MEDIA_PLAY or RemoteControlClient.FLAG_KEY_MEDIA_PAUSE or
                            RemoteControlClient.FLAG_KEY_MEDIA_PLAY_PAUSE or RemoteControlClient.FLAG_KEY_MEDIA_NEXT or
                            RemoteControlClient.FLAG_KEY_MEDIA_PREVIOUS,
                    )
                }
                audio.registerMediaButtonEventReceiver(receiver)
                audio.registerRemoteControlClient(remote)
            }
            if (active) regainFocus()
            remote?.setPlaybackState(
                if (active) RemoteControlClient.PLAYSTATE_PLAYING else RemoteControlClient.PLAYSTATE_PAUSED,
            )
        }

        override fun dropWheelTarget() {
            val audio = context?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (audio != null) {
                remote?.let { audio.unregisterRemoteControlClient(it) }
                receiver?.let { audio.unregisterMediaButtonEventReceiver(it) }
            }
            remote = null
            receiver = null
            super.dropWheelTarget()
        }
    }
}

@RequiresApi(Build.VERSION_CODES.LOLLIPOP)
internal class CarPlayMediaCallback(
    private val live: () -> Boolean,
    private val mappings: () -> SteeringWheelKeyMappings,
    private val send: (Int, Bundle?) -> Unit,
) : MediaSession.Callback() {
    // Transport commands belong to the same rule as a wheel press: a controller that still holds this
    // token can call them after the session is gone, and forwarding one would answer for a session
    // that is not there.
    override fun onPlay() { if (live()) send(CarPlayMediaButton.PLAY, null) }
    override fun onPause() { if (live()) send(CarPlayMediaButton.PAUSE, null) }
    override fun onSkipToNext() { if (live()) send(CarPlayMediaButton.NEXT, null) }
    override fun onSkipToPrevious() { if (live()) send(CarPlayMediaButton.PREVIOUS, null) }

    override fun onMediaButtonEvent(intent: Intent): Boolean {
        @Suppress("DEPRECATION")
        val event = intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT) ?: return false
        // The same table and the same liveness question as the broadcast path. A press the driver has
        // not bound, or one arriving while no CarPlay is being served, is declined here rather than
        // eaten, so the head unit's own handling of that key still happens.
        val table = mappings()
        if (!CarPlayMediaKeyMapper.claims(event.keyCode, table, live())) return false
        CarPlayMediaKeyMapper.mediaIndex(event.keyCode, event.action, event.repeatCount, table)?.let { send(it, null) }
        return true
    }
}

class CarPlayMediaButtonReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MEDIA_BUTTON) return
        @Suppress("DEPRECATION")
        val event = intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT) ?: return
        val wheelHeld = CarPlayMediaKeys.wheelHeld()
        val decision = WheelKeyDelivery.decide(
            claimed = CarPlayMediaKeys.dispatch(event),
            wheelHeld = wheelHeld,
            ordered = isOrderedBroadcast,
        )
        if (decision.abort) abortBroadcast()
        if (decision.releaseTarget) CarPlayMediaKeys.releaseMediaButtonTarget(context)
        if (decision.redispatch) HeadUnitMediaButtons.returnDeclinedKey(context, event)
    }
}
