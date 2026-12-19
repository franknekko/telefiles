package app.telefiles

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaController
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionToken
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Audio ids for the player: "a:<fileId>:<size>:<mime>" (the title travels in the metadata). */
object AudioIds {
    fun of(r: StreamRef) = "a:${r.fileId}:${r.size}:${r.mime}"
    fun parse(id: String?, title: String = ""): StreamRef? {
        val p = id?.split(":", limit = 4) ?: return null
        if (p.size < 4 || p[0] != "a") return null
        return StreamRef(p[1].toIntOrNull() ?: return null, p[2].toLongOrNull() ?: 0L, p[3], false, title)
    }
    fun item(r: StreamRef, art: ByteArray? = null, subtitle: String? = null, completion: Double? = null): MediaItem = MediaItem.Builder().setMediaId(of(r))
        .setMediaMetadata(MediaMetadata.Builder().setTitle(r.title).setSubtitle(subtitle)
            // the car draws a bar under the entry: 0 = not heard, 1 = partly, 2 = heard (and how far)
            .setExtras(Bundle().apply { if (completion != null) { putInt("android.media.extra.PLAYBACK_STATUS", if (completion >= 1.0) 2 else if (completion > 0) 1 else 0); putDouble("androidx.media.MediaItem.Extras.COMPLETION_PERCENTAGE", completion.coerceIn(0.0, 1.0)) } }).setIsBrowsable(false).setIsPlayable(true).setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
            .apply { if (art != null) setArtworkData(art, MediaMetadata.PICTURE_TYPE_FRONT_COVER) }.build()).build()
}

/**
 * The one audio player of the app. It lives in a service, so it keeps playing with the screen locked (controls on the
 * lock screen and in the notification) and it is what Android Auto shows: there the folders can be browsed and audio files played.
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaLibraryService() {
    private var session: MediaLibrarySession? = null
    private lateinit var player: ExoPlayer
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var enhancer: android.media.audiofx.LoudnessEnhancer? = null
    private var currentFid = 0

    override fun onCreate() {
        super.onCreate()
        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(ProgressiveMediaSource.Factory(DataSource.Factory { TdDataSource() }))
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
            .setHandleAudioBecomingNoisy(true)
            .build()
        player.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) { onItem(mediaItem, reason) }
            override fun onIsPlayingChanged(isPlaying: Boolean) { if (isPlaying && currentFid != 0) Repo.claimSound(currentFid); if (!isPlaying) savePos() }
            override fun onPlaybackParametersChanged(p: androidx.media3.common.PlaybackParameters) { updateLayout() }
            override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) { updateLayout() }
            override fun onPlaybackStateChanged(state: Int) { if (state == Player.STATE_READY) updateLayout()
 if (state == Player.STATE_ENDED && currentFid != 0) { val f = currentFid; val d = player.duration; scope.launch { Waves.savePos(f, 0L, ended = true, length = d.coerceAtLeast(0L)) } } }
        })
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        // the session (car, steering wheel, headphones, lock screen) sees a player whose "next / previous" depend on the piece:
        // a long one (podcast, mix) jumps 30 s forward / 10 s back, a song goes to the next / previous file
        session = MediaLibrarySession.Builder(this, SkipPlayer(player), Callback()).setSessionActivity(open).build()
        // where you are is remembered every 10 s while playing (and on pause), so you can go on later, also on another device
        scope.launch { while (true) { kotlinx.coroutines.delay(10_000); if (player.isPlaying) savePos() } }
        // the place in the current piece, kept every second: when the next piece starts, the player already reports the new one
        scope.launch { while (true) { kotlinx.coroutines.delay(1_000); if (currentFid != 0 && player.duration > 0) { curPos = player.currentPosition; curDur = player.duration } } }
    }

    private var curPos = 0L; private var curDur = 0L
    private fun savePos() {
        val f = currentFid; if (f == 0) return
        val p = player.currentPosition; val d = player.duration
        scope.launch { Waves.savePos(f, p, ended = d > 0 && p > d - minOf(60_000L, d / 10), length = d.coerceAtLeast(0L)) }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!player.playWhenReady || player.mediaItemCount == 0) stopSelf()
    }

    override fun onDestroy() {
        if (currentFid != 0) Repo.stopStream(currentFid)
        runCatching { enhancer?.release() }
        session?.run { player.release(); release() }
        session = null
        scope.cancel()
        super.onDestroy()
    }

    /** A new piece: its download starts, its loudness is set to -14 LUFS, the app's player shows it. */
    private fun onItem(item: MediaItem?, reason: Int = Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) {
        val r = AudioIds.parse(item?.mediaId, item?.mediaMetadata?.title?.toString() ?: "") ?: return
        if (currentFid != 0 && currentFid != r.fileId) {
            // the previous piece: played to its end (the queue went on by itself) = heard; otherwise where it was left
            val f = currentFid; val p = curPos; val d = curDur
            val auto = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
            scope.launch { Waves.savePos(f, if (auto) d else p, ended = auto || (d > 0 && p > d - minOf(60_000L, d / 10)), length = d) }
            Repo.stopStream(currentFid)
        }
        curPos = 0L; curDur = 0L
        currentFid = r.fileId
        Repo.prefetchStream(r.fileId)
        if (Repo.audioNow?.fileId != r.fileId) Repo.audioNow = r
        scope.launch { applyLoudness(Waves.loudFor(r.fileId)) }
        // go on where you stopped last time (this device or another one)
        scope.launch { val at = Waves.posFor(r.fileId); if (at > 5_000 && currentFid == r.fileId && player.currentPosition < 3_000) player.seekTo(at) }
    }

    private fun applyLoudness(l: Double?) {
        val gainDb = if (l == null) 0.0 else (-14.0 - l).coerceIn(-24.0, 12.0)
        if (gainDb <= 0) { player.volume = Math.pow(10.0, gainDb / 20).toFloat(); runCatching { enhancer?.enabled = false } }
        else {
            player.volume = 1f
            runCatching {
                val e = enhancer ?: android.media.audiofx.LoudnessEnhancer(player.audioSessionId).also { enhancer = it }
                e.setTargetGain((gainDb * 100).toInt()); e.enabled = true
            }
        }
    }

    // ---- browsing (Android Auto): folders like in the app, and the audio files in them
    private fun folderItem(f: Folder): MediaItem = MediaItem.Builder().setMediaId("f:${f.id}")
        .setMediaMetadata(MediaMetadata.Builder().setTitle(if (f.isSaved) tr("Meine Dateien") else f.title).setIsBrowsable(true).setIsPlayable(false)
            .setArtworkData(folderArt(f), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED).build()).build()

    // ---- pictures for the car: folders in their colour (like in the app), audio with its cover or picture
    private val artCache = android.util.LruCache<String, ByteArray>(300)
    private fun png(b: android.graphics.Bitmap): ByteArray = java.io.ByteArrayOutputStream().also { b.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    private fun folderArt(f: Folder): ByteArray = artCache.get("f${f.id}:${Repo.folderColorIdx[f.id]}") ?: run {
        val n = 256; val b = android.graphics.Bitmap.createBitmap(n, n, android.graphics.Bitmap.Config.ARGB_8888); val c = android.graphics.Canvas(b)
        val col = if (f.isSaved) 0xFF8AB4F8.toInt() else { val k = folderColor(f.id); android.graphics.Color.argb(255, (k.red * 255).toInt(), (k.green * 255).toInt(), (k.blue * 255).toInt()) }
        val dark = android.graphics.Color.rgb((android.graphics.Color.red(col) * 0.72f).toInt(), (android.graphics.Color.green(col) * 0.72f).toInt(), (android.graphics.Color.blue(col) * 0.72f).toInt())
        val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        p.color = dark; c.drawRoundRect(36f, 58f, 128f, 110f, 16f, 16f, p)                 // the tab at the back
        p.color = dark; c.drawRoundRect(36f, 78f, 220f, 206f, 20f, 20f, p)
        p.shader = android.graphics.LinearGradient(0f, 92f, 0f, 206f, android.graphics.Color.rgb(minOf(255, android.graphics.Color.red(col) + 25), minOf(255, android.graphics.Color.green(col) + 25), minOf(255, android.graphics.Color.blue(col) + 25)), col, android.graphics.Shader.TileMode.CLAMP)
        c.drawRoundRect(36f, 92f, 220f, 206f, 20f, 20f, p)                                // the front
        if (f.isSaved) { p.shader = null; p.color = android.graphics.Color.WHITE; val path = android.graphics.Path().apply { moveTo(112f, 118f); lineTo(144f, 118f); lineTo(144f, 180f); lineTo(128f, 166f); lineTo(112f, 180f); close() }; c.drawPath(path, p) }
        png(b).also { artCache.put("f${f.id}:${Repo.folderColorIdx[f.id]}", it) }
    }
    private fun noteArt(): ByteArray = artCache.get("note") ?: run {
        val n = 256; val b = android.graphics.Bitmap.createBitmap(n, n, android.graphics.Bitmap.Config.ARGB_8888); val c = android.graphics.Canvas(b)
        val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        p.shader = android.graphics.LinearGradient(0f, 0f, 0f, n.toFloat(), 0xFF4A2E73.toInt(), 0xFF2A1A45.toInt(), android.graphics.Shader.TileMode.CLAMP)
        c.drawRoundRect(0f, 0f, n.toFloat(), n.toFloat(), 48f, 48f, p)
        p.shader = null; p.color = 0xFFD7B8FF.toInt(); p.textSize = 150f; p.textAlign = android.graphics.Paint.Align.CENTER
        c.drawText("♪", n / 2f, n / 2f + 52f, p)
        png(b).also { artCache.put("note", it) }
    }
    /** The audio's own picture (album cover, or the picture sent with it); otherwise a note. */
    private suspend fun itemArt(it: Item): ByteArray {
        artCache.get("i${it.id}")?.let { a -> return a }
        val bmp = it.thumbFileId?.let { fid -> Repo.thumbPath(fid)?.let { p -> Repo.decodeCapped(p) } } ?: Repo.miniThumb(it)
        val out = if (bmp == null) noteArt() else {
            val s = minOf(bmp.width, bmp.height)
            val sq = android.graphics.Bitmap.createBitmap(bmp, (bmp.width - s) / 2, (bmp.height - s) / 2, s, s)
            java.io.ByteArrayOutputStream().also { o -> android.graphics.Bitmap.createScaledBitmap(sq, 256, 256, true).compress(android.graphics.Bitmap.CompressFormat.JPEG, 88, o) }.toByteArray()
        }
        artCache.put("i${it.id}", out); return out
    }

    private val carQueues = java.util.concurrent.ConcurrentHashMap<String, List<MediaItem>>()
    private fun withUri(m: MediaItem): MediaItem { val r = AudioIds.parse(m.mediaId) ?: return m; return m.buildUpon().setUri("td://file/${r.fileId}?size=${r.size}").setMimeType(r.mime).build() }

    private suspend fun children(parent: String): List<MediaItem> {
        // the car can start the app cold: the folders are only there when Telegram has logged in and loaded them – wait for that (an empty list
        // made Telefiles look empty or missing in Android Auto)
        var waited = 0
        while ((Repo.folders.isEmpty() || Repo.savedFolder() == null) && waited < 40) { kotlinx.coroutines.delay(500); waited++ }
        val saved = Repo.savedFolder()
        val id = if (parent == "root") saved?.id else parent.removePrefix("f:").toLongOrNull()
        if (id == null) return emptyList()
        val subs = if (saved != null && id == saved.id) Repo.visibleChildren(id) + Repo.visibleChildren(null).filter { it.id != Repo.trashChatId() && !it.isSaved && it.id != id && Repo.visibleChildren(id).none { c -> c.id == it.id } }
            else Repo.visibleChildren(id)
        val its = ArrayList<Item>()
        var from = 0L
        for (page in 0 until 4) {
            val r = TdClient.call(req("@type" to "getChatHistory", "chat_id" to id, "from_message_id" to from, "offset" to 0, "limit" to 100, "only_local" to false))
            val ms = r.a("messages"); if (ms.isEmpty()) break
            for (m in ms) {
                val it = Repo.makeItem(id, listOf(m))
                if (!Waves.isAudio(it) || it.mainFileId == null) continue
                its += it
            }
            from = ms.last().i("id")
        }
        // the same order as in the app (podcast folders: what you are listening to first, the heard ones at the end)
        val ordered = if (Repo.sortOf(id, its).first == "listen") Repo.listenOrder(its) else its
        // the pictures of the first 40 are fetched now (so the list opens quickly in the car); further down the note, or what is known already
        val audio = ordered.mapIndexed { idx, it ->
            // under the title: how far you are, like in the app
            val l = Repo.mediaListen(it)
            val len = (l?.len?.takeIf { x -> x > 0 } ?: Repo.mediaLength(it))
            fun t(ms: Long): String { val m = ms / 60_000; return if (m >= 60) "${m / 60} h ${"%02d".format(m % 60)} min" else "${maxOf(m, 1)} min" }
            val heardDone = (l?.done ?: 0L) > 0L
            val sub = when {
                heardDone -> tr("Gehört") + if (len > 0) " · " + t(len) else ""
                l != null && l.started && l.pos > 0 && len > 0 -> tr("Gehört {0} · noch {1} von {2}", t(l.pos), t((len - l.pos).coerceAtLeast(0)), t(len))
                len > 0 -> t(len)
                else -> null
            }
            val comp = when { heardDone -> 1.0; l != null && l.started && l.pos > 0 && len > 0 -> (l.pos.toDouble() / len).coerceIn(0.01, 0.99); else -> 0.0 }
            AudioIds.item(StreamRef(it.mainFileId!!, it.size, it.mime ?: "audio/mpeg", false, it.title), if (idx < 40) runCatching { itemArt(it) }.getOrNull() else (artCache.get("i${it.id}") ?: noteArt()), sub, comp)
        }
        val heard = ordered.filter { (Repo.listenOf(it)?.done ?: 0L) > 0L }.map { AudioIds.item(StreamRef(it.mainFileId!!, it.size, it.mime ?: "audio/mpeg", false, it.title)).mediaId }.toSet()
        // tapping one piece in the car plays on through the folder: its queue is the rest of the list (without the heard ones)
        audio.forEach { a -> carQueues[a.mediaId] = audio.filter { it.mediaId == a.mediaId || it.mediaId !in heard } }
        return subs.map { folderItem(it) } + audio
    }

    /** "Next" and "previous" (buttons on the steering wheel, in the car, on headphones): within a long piece they jump, otherwise they change the file. */
    private class SkipPlayer(p: Player) : androidx.media3.common.ForwardingPlayer(p) {
        private fun long() = duration > 4 * 60_000L      // the same limit as the player in the app
        private fun jump(ms: Long) { val d = duration.takeIf { it > 0 } ?: Long.MAX_VALUE; seekTo((currentPosition + ms).coerceIn(0L, d)) }
        private val skips = intArrayOf(Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
        override fun seekToNext() { if (long()) jump(30_000) else super.seekToNext() }
        override fun seekToNextMediaItem() { if (long()) jump(30_000) else super.seekToNextMediaItem() }
        override fun seekToPrevious() { if (long()) jump(-10_000) else super.seekToPrevious() }
        override fun seekToPreviousMediaItem() { if (long()) jump(-10_000) else super.seekToPreviousMediaItem() }
        // a long piece (podcast, mix): no "next / previous" for the car and the lock screen – there our own buttons ↺10 / ↻30 / speed
        // are shown instead (like in Pocket Casts); headphone and steering wheel buttons still jump (see onMediaButtonEvent)
        override fun getAvailableCommands(): Player.Commands = if (long()) super.getAvailableCommands().buildUpon().removeAll(*skips).build() else super.getAvailableCommands()
        override fun isCommandAvailable(command: Int): Boolean = if (long() && command in skips) false else super.isCommandAvailable(command)
    }

    private val cmdBack = androidx.media3.session.SessionCommand("telefiles.back10", Bundle.EMPTY)
    private val cmdFwd = androidx.media3.session.SessionCommand("telefiles.fwd30", Bundle.EMPTY)
    private val cmdSpeed = androidx.media3.session.SessionCommand("telefiles.speed", Bundle.EMPTY)
    private fun speedIcon(v: Float) = when {
        v < 0.9f -> R.drawable.ic_speed_075; v < 1.1f -> R.drawable.ic_speed_1; v < 1.4f -> R.drawable.ic_speed_125
        v < 1.6f -> R.drawable.ic_speed_15; v < 1.9f -> R.drawable.ic_speed_175; else -> R.drawable.ic_speed_2
    }
    /** In the car: 1× → 1,5× → 2× → 1× (whatever else was set in the app goes on to the next of these). */
    private fun carNext(v: Float) = when { v < 1.4f -> 1.5f; v < 1.9f -> 2f; else -> 1f }
    private fun speedLabel(v: Float) = (if (v % 1f == 0f) v.toInt().toString() else v.toString().replace('.', ',')) + "×"
    /** The buttons beside play / pause: for long pieces ↺10, ↻30 and the speed; for songs only the speed (next / previous stay). */
    private fun updateLayout() {
        val long = player.duration > 4 * 60_000L
        val back = androidx.media3.session.CommandButton.Builder().setDisplayName(tr("10 s zurück")).setIconResId(R.drawable.ic_replay_10).setSessionCommand(cmdBack).build()
        val fwd = androidx.media3.session.CommandButton.Builder().setDisplayName(tr("30 s vor")).setIconResId(R.drawable.ic_forward_30).setSessionCommand(cmdFwd).build()
        val speed = androidx.media3.session.CommandButton.Builder().setDisplayName(tr("Tempo ") + speedLabel(player.playbackParameters.speed)).setIconResId(speedIcon(player.playbackParameters.speed)).setSessionCommand(cmdSpeed).build()
        session?.setCustomLayout(if (long) ImmutableList.of(back, fwd, speed) else ImmutableList.of(speed))
    }

    private inner class Callback : MediaLibrarySession.Callback {
        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
            if (controller.packageName != packageName) Repo.dlLog("Auto/Medien: ${controller.packageName} verbunden (Telegram ${Repo.conn}, Ordner geladen: ${Repo.folders.isNotEmpty()})")
            val cmds = MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS.buildUpon().add(cmdBack).add(cmdFwd).add(cmdSpeed).build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session).setAvailableSessionCommands(cmds).build()
        }
        // headphones and steering wheel: "next / previous" jump 30 s forward / 10 s back in long pieces
        override fun onMediaButtonEvent(session: MediaSession, controllerInfo: MediaSession.ControllerInfo, intent: Intent): Boolean {
            val ev = intent.getParcelableExtra<android.view.KeyEvent>(Intent.EXTRA_KEY_EVENT) ?: return false
            if (ev.action != android.view.KeyEvent.ACTION_DOWN || player.duration <= 4 * 60_000L) return false
            val d = player.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
            return when (ev.keyCode) {
                android.view.KeyEvent.KEYCODE_MEDIA_NEXT, android.view.KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { player.seekTo((player.currentPosition + 30_000).coerceAtMost(d)); true }
                android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS, android.view.KeyEvent.KEYCODE_MEDIA_REWIND -> { player.seekTo((player.currentPosition - 10_000).coerceAtLeast(0L)); true }
                else -> false
            }
        }
        override fun onCustomCommand(session: MediaSession, controller: MediaSession.ControllerInfo, customCommand: androidx.media3.session.SessionCommand, args: Bundle): ListenableFuture<androidx.media3.session.SessionResult> {
            val d = player.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
            when (customCommand.customAction) {
                cmdBack.customAction -> player.seekTo((player.currentPosition - 10_000).coerceAtLeast(0L))
                cmdFwd.customAction -> player.seekTo((player.currentPosition + 30_000).coerceAtMost(d))
                cmdSpeed.customAction -> { val n = carNext(player.playbackParameters.speed); Podcast.speed = n; player.setPlaybackSpeed(n); updateLayout() }
            }
            return Futures.immediateFuture(androidx.media3.session.SessionResult(androidx.media3.session.SessionResult.RESULT_SUCCESS))
        }

        override fun onGetLibraryRoot(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, params: LibraryParams?): ListenableFuture<LibraryResult<MediaItem>> =
            Futures.immediateFuture(LibraryResult.ofItem(MediaItem.Builder().setMediaId("root")
                .setMediaMetadata(MediaMetadata.Builder().setTitle("Telefiles").setIsBrowsable(true).setIsPlayable(false).setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED).build()).build(),
                // in the car: folders as a grid of pictures, audio files as a list with their pictures
                LibraryParams.Builder().setExtras(Bundle().apply {
                    putInt("android.media.browse.CONTENT_STYLE_BROWSABLE_HINT", 2)
                    putInt("android.media.browse.CONTENT_STYLE_PLAYABLE_HINT", 1)
                    putBoolean("android.media.browse.CONTENT_STYLE_SUPPORTED", true)
                }).build()))

        override fun onGetChildren(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, parentId: String, page: Int, pageSize: Int, params: LibraryParams?): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val f = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
            scope.launch {
                val t0 = System.currentTimeMillis()
                val all = runCatching { children(parentId) }.onFailure { Repo.dlLog("Auto/Medien: Fehler in „$parentId“: ${it.message}") }.getOrDefault(emptyList())
                if (browser.packageName != packageName) Repo.dlLog("Auto/Medien: ${browser.packageName} fragt „$parentId“ – ${all.size} Einträge nach ${(System.currentTimeMillis() - t0) / 1000.0} s")
                val from = (page * pageSize).coerceAtMost(all.size)
                f.set(LibraryResult.ofItemList(ImmutableList.copyOf(all.subList(from, minOf(all.size, from + pageSize))), params))
            }
            return f
        }

        /** One piece chosen in the car (or on another device): the rest of its folder follows as the queue. The app sends its own queue. */
        override fun onSetMediaItems(mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>, startIndex: Int, startPositionMs: Long): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val one = mediaItems.singleOrNull()
            val q = if (one != null && controller.packageName != packageName) carQueues[one.mediaId] else null
            return if (q != null) Futures.immediateFuture(MediaSession.MediaItemsWithStartPosition(q.map { withUri(it) }, q.indexOfFirst { it.mediaId == one!!.mediaId }.coerceAtLeast(0), C.TIME_UNSET))
            else Futures.immediateFuture(MediaSession.MediaItemsWithStartPosition(mediaItems.map { withUri(it) }, startIndex, startPositionMs))
        }

        /** Items coming from the app or from Android Auto get their address (td://file/…) here. */
        override fun onAddMediaItems(mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>): ListenableFuture<MutableList<MediaItem>> =
            Futures.immediateFuture(mediaItems.map { m ->
                val r = AudioIds.parse(m.mediaId) ?: return@map m
                m.buildUpon().setUri("td://file/${r.fileId}?size=${r.size}").setMimeType(r.mime).build()
            }.toMutableList())
    }
}

/** The app's side of the player: a controller connected to [PlaybackService]. */
object AudioCtl {
    var controller by mutableStateOf<MediaController?>(null)
    private var connecting = false
    private var pending: Pair<StreamRef, List<StreamRef>>? = null

    fun connect(ctx: Context) {
        if (controller != null || connecting) return
        connecting = true
        val token = SessionToken(ctx, ComponentName(ctx, PlaybackService::class.java))
        val fut = MediaController.Builder(ctx, token).buildAsync()
        fut.addListener({
            connecting = false
            val c = runCatching { fut.get() }.getOrNull() ?: return@addListener
            controller = c
            pending?.let { (r, l) -> pending = null; play(r, l) }
        }, MoreExecutors.directExecutor())
    }

    /** Plays [r]; the list (same folder) becomes the queue, so "next / previous" works here, on the lock screen and in the car. */
    fun play(r: StreamRef, list: List<StreamRef> = emptyList()) {
        val c = controller ?: run { pending = r to list; connect(Repo.app); return }
        if (c.currentMediaItem?.mediaId == AudioIds.of(r)) { if (!c.isPlaying) c.play(); return }
        val queue = list.ifEmpty { listOf(r) }
        val start = queue.indexOfFirst { it.fileId == r.fileId }.takeIf { it >= 0 } ?: 0
        c.setMediaItems((if (start == queue.indexOfFirst { it.fileId == r.fileId }) queue else listOf(r)).map { AudioIds.item(it) }, if (queue.any { it.fileId == r.fileId }) start else 0, 0L)
        c.prepare(); c.play()
    }

    fun stop() { controller?.run { stop(); clearMediaItems() } }
}
