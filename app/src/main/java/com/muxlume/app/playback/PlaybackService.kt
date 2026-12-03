package com.muxlume.app.playback

import android.app.PendingIntent
import android.content.Intent
import android.database.sqlite.SQLiteException
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures.immediateFuture
import com.google.common.util.concurrent.ListenableFuture
import com.muxlume.app.MainActivity
import com.muxlume.app.MuxlumeApp
import com.muxlume.app.R
import com.muxlume.app.core.net.HttpPolicy
import com.muxlume.app.data.db.HistoryEntity
import com.muxlume.app.data.db.ItemEntity
import com.muxlume.app.data.db.ItemKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.Locale

/**
 * Owns the player. The UI talks to it through a MediaController, which also gives system media
 * controls, the media notification, Bluetooth buttons and background audio for free.
 */
@OptIn(UnstableApi::class) // DataSourceBitmapLoader and media source wiring
class PlaybackService : MediaSessionService() {

    private val container get() = (application as MuxlumeApp).container
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var streamRequests: StreamRequests
    private var session: MediaSession? = null
    private val headersByMediaId = HashMap<String, Map<String, String>>()
    private val policyByMediaId = HashMap<String, HttpPolicy>()
    private val hlsRetried = HashSet<String>()
    private var retries = 0
    private var retryJob: Job? = null
    private var switchJob: Job? = null
    private var serverJob: Job? = null
    private val failoverTried = HashSet<String>()
    private var failoverAttempts = 0
    private val finder by lazy { AlternativeFinder(container.db) }
    private lateinit var exoPlayer: ExoPlayer
    private lateinit var baseTrackParameters: TrackSelectionParameters
    private var languages: Pair<String?, String?> = null to null
    private var subtitlesOff = false

    override fun onCreate() {
        super.onCreate()
        streamRequests = StreamRequests(container.http)
        // One small read at start-up; the load control cannot change once the player exists.
        val buffer = runBlocking { container.settings.current().buffer }
        val exo = ExoPlayer.Builder(this)
            .setLoadControl(DefaultLoadControl.Builder().setBufferDurationsMs(buffer.minMs, buffer.maxMs, buffer.startMs, buffer.resumeMs).build())
            .setMediaSourceFactory(ItemMediaSourceFactory(this, ::requestsFor))
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        exoPlayer = exo
        baseTrackParameters = exo.trackSelectionParameters
        exo.addListener(Recovery(exo))
        scope.launch {
            container.settings.settings.map { it.audioLanguage to it.subtitleLanguage }.distinctUntilChanged().collect { languages = it; applyLanguages(restore = true) }
        }
        val player = ChannelSwitcher(exo)
        session = MediaSession.Builder(this, player)
            .setCallback(Callback())
            // Notification artwork goes through the gated client with the HTTP setting of the item's source.
            .setBitmapLoader(
                ArtworkLoader(container.http, scope, container::allowsHttp) { DataSourceBitmapLoader.Builder(this).setDataSourceFactory(it).build() },
            )
            .setSessionActivity(
                PendingIntent.getActivity(
                    this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
            .build()
        scope.launch { savePositionsWhilePlaying(player) }
        PlaybackLockGuard(container.db, container.lock::unlockedNow, ::saveHistoryLater).watch(scope, container.lock.unlocked, player)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = session?.player
        scope.launch {
            if (player == null || !player.playWhenReady || !container.settings.current().backgroundPlayback) {
                player?.let { saveHistory(it) }
                pauseAllPlayersAndStopSelf()
            }
        }
    }

    override fun onDestroy() {
        val closing = session
        val player = closing?.player
        player?.let(::saveHistoryLater)
        session = null
        scope.cancel()
        closing?.release()
        player?.release()
        super.onDestroy()
    }

    private inner class Callback : MediaSession.Callback {
        override fun onConnectAsync(mediaSession: MediaSession, controller: MediaSession.ControllerInfo): ListenableFuture<MediaSession.ConnectionResult> {
            val result = MediaSession.ConnectionResult.AcceptedResultBuilder(mediaSession, controller)
            if (controller.uid == applicationInfo.uid) {
                result.setAvailablePlayerCommands(MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS)
                result.setAvailableSessionCommands(
                    MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon().add(SWITCH_SERVER).add(CANCEL_SERVER_SWITCH).add(RETRY_STREAM).build(),
                )
            }
            return immediateFuture(result.build())
        }

        override fun onCustomCommand(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            if (controller.uid != applicationInfo.uid) return immediateFuture(SessionResult(SessionError.ERROR_PERMISSION_DENIED))
            if (customCommand == CANCEL_SERVER_SWITCH) {
                serverJob?.cancel()
                return immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            if (customCommand != SWITCH_SERVER && customCommand != RETRY_STREAM) return super.onCustomCommand(mediaSession, controller, customCommand, args)
            serverJob?.cancel()
            switchJob?.cancel()
            return scope.future {
                serverJob = currentCoroutineContext()[Job]
                try {
                    val ok = if (customCommand == SWITCH_SERVER) switchServer(args) else retryStream()
                    SessionResult(if (ok) SessionResult.RESULT_SUCCESS else SessionError.ERROR_BAD_VALUE)
                } catch (_: SQLiteException) {
                    SessionResult(SessionError.ERROR_UNKNOWN)
                }
            }
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> = scope.future { mediaItems.mapNotNull { resolve(it) }.toMutableList() }

        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = scope.future {
            serverJob?.cancel()
            switchJob?.cancel()
            resetRecovery()
            val wanted = mediaItems.getOrNull(startIndex)?.mediaId
            val resolved = mediaItems.mapIndexedNotNull { index, item ->
                resolve(item) ?: item.takeIf { index == startIndex.coerceAtLeast(0) && controller.uid == applicationInfo.uid }?.unavailable()
            }
            val index = if (resolved.isEmpty()) C.INDEX_UNSET else resolved.indexOfFirst { it.mediaId == wanted }.coerceAtLeast(0)
            var position = startPositionMs
            val start = resolved.getOrNull(index)
            if (start != null && position == C.TIME_UNSET && MediaIds.kindOf(start) != ItemKind.LIVE) {
                container.db.history().get(start.mediaId)?.let { h ->
                    if (h.positionMs > 30_000 && (h.durationMs <= 0 || h.positionMs < h.durationMs * 0.95)) position = h.positionMs
                }
            }
            MediaSession.MediaItemsWithStartPosition(resolved, index, position)
        }
    }

    private suspend fun switchServer(args: Bundle): Boolean {
        val current = exoPlayer.currentMediaItem?.takeIf {
            it.primaryId == args.getString(MediaIds.EXTRA_PRIMARY) && MediaIds.kindOf(it) == ItemKind.LIVE
        } ?: return false
        val unlocked = container.lock.unlockedNow()
        val (primary, list) = container.db.chosenChannel(current, unlocked) ?: return false
        val target = resolveSelectedServer(args.getString(SERVER_ID), primary, list, unlocked)
        if (target == null || exoPlayer.currentMediaItem !== current) return false
        saveHistoryLater(exoPlayer)
        resetRecovery()
        exoPlayer.setMediaItem(target)
        exoPlayer.prepare()
        exoPlayer.play()
        return true
    }

    private suspend fun resolveSelectedServer(id: String?, primary: ItemEntity, list: ChannelList, unlocked: Boolean): MediaItem? {
        val (sourceId, key) = id?.let(MediaIds::parse) ?: return null
        val item = container.db.items().byKey(sourceId, key, unlocked)?.takeIf { it.kind == ItemKind.LIVE } ?: return null
        return resolve(serverRequest(item, primary, list))
    }

    private suspend fun retryStream(): Boolean {
        val current = exoPlayer.currentMediaItem ?: return false
        if (exoPlayer.playerError == null) return false
        val retry = current.buildUpon().setMediaMetadata(
            current.mediaMetadata.buildUpon().setExtras(Bundle(current.mediaMetadata.extras).apply { remove(EXTRA_UNAVAILABLE) }).build(),
        ).build()
        val resolved = resolve(retry) ?: return false
        if (exoPlayer.currentMediaItem !== current) return false
        resetRecovery()
        val index = exoPlayer.currentMediaItemIndex
        val position = exoPlayer.currentPosition
        exoPlayer.replaceMediaItem(index, resolved)
        if (MediaIds.kindOf(current) != ItemKind.LIVE) exoPlayer.seekTo(index, position)
        exoPlayer.prepare()
        exoPlayer.play()
        return true
    }

    /** An unresolved selection keeps its identity and fails locally so the player can offer Retry. */
    private fun MediaItem.unavailable(): MediaItem =
        buildUpon().setUri("data:,").setMimeType(MimeTypes.VIDEO_MP2T).setMediaMetadata(
            mediaMetadata.buildUpon().setExtras(Bundle(mediaMetadata.extras).apply { putBoolean(EXTRA_UNAVAILABLE, true) }).build(),
        ).build()

    private fun serverRequest(server: ItemEntity, primary: ItemEntity, list: ChannelList): MediaItem {
        val primaryId = MediaIds.of(primary.sourceId, primary.stableKey)
        val request = MediaIds.request(server, list, primaryId.takeUnless { it == MediaIds.of(server.sourceId, server.stableKey) })
        return request.buildUpon().setMediaMetadata(request.mediaMetadata.buildUpon().setTitle(primary.name).build()).build()
    }

    /**
     * Builds the playable item for an id from the UI, or null if the source or item is gone, or it is in a
     * locked group while locked. That also covers other controllers (Bluetooth, system UI): they get nothing to play.
     */
    private suspend fun resolve(request: MediaItem): MediaItem? {
        if (MediaIds.parseRecording(request.mediaId) != null) return resolveRecording(request)
        val (sourceId, key) = MediaIds.parse(request.mediaId) ?: return null
        val parent = request.mediaMetadata.extras?.getString(MediaIds.EXTRA_PARENT)
        val stream = container.streams.resolve(sourceId, key, parent, container.lock.unlockedNow()) ?: return null
        headersByMediaId[request.mediaId] = stream.headers
        policyByMediaId[request.mediaId] = stream.policy
        val path = stream.url.substringBefore('?').lowercase()
        return request.buildUpon()
            .setUri(stream.url.toUri())
            .setMimeType(if (path.endsWith(".m3u8")) MimeTypes.APPLICATION_M3U8 else if (path.endsWith(".mpd")) MimeTypes.APPLICATION_MPD else null)
            .build()
            .withArtworkSource(sourceId)
    }

    /** A finished recording plays from its file in the folder the user chose (no network, no headers). */
    private suspend fun resolveRecording(request: MediaItem): MediaItem? {
        val id = MediaIds.parseRecording(request.mediaId) ?: return null
        val recording = container.db.recordings().playable(id, container.lock.unlockedNow()) ?: return null
        headersByMediaId[request.mediaId] = emptyMap()
        policyByMediaId[request.mediaId] = HttpPolicy.HTTPS_ONLY
        return request.buildUpon().setUri(recording.fileUri!!.toUri()).setMimeType(MimeTypes.VIDEO_MP2T).build().withArtworkSource(recording.sourceId) // the channel's logo
    }

    /**
     * Puts the default audio and subtitle language on the player. At each new stream when a language is set (so a choice
     * made by hand for the previous stream does not carry over); on a settings change always, which also undoes a language
     * that went back to Automatic. With both Automatic and nothing applied before, the player is left as it always was.
     */
    private fun applyLanguages(restore: Boolean) {
        val (audio, subtitles) = languages
        if (!restore && TrackLanguages.isAutomatic(audio, subtitles)) return
        val device = Locale.getDefault().language
        exoPlayer.trackSelectionParameters =
            TrackLanguages.apply(exoPlayer.trackSelectionParameters, baseTrackParameters, TrackLanguages.Wanted(audio, subtitles, device, subtitlesOff))
        subtitlesOff = subtitles == TrackLanguages.OFF
    }

    /**
     * The request builder of [item]: its playlist's headers (User-Agent, Referer) and its source's HTTP setting, fixed for as long as the
     * item's media source lives. The setting is read again for each request, so allowing HTTP is withdrawn from a stream that is playing
     * when the user turns it off (unknown yet: the setting resolved for the item stands).
     */
    private fun requestsFor(item: MediaItem): OkHttpDataSource.Factory {
        val sourceId = MediaIds.parse(item.mediaId)?.first
        return streamRequests.factoryFor(headersByMediaId[item.mediaId].orEmpty(), policyByMediaId[item.mediaId] ?: HttpPolicy.HTTPS_ONLY) {
            sourceId == null || (container.httpSources.value?.contains(sourceId) ?: true)
        }
    }

    /**
     * Channel up/down for live TV (app buttons, remote keys, media notification, Bluetooth): the
     * neighbouring channel of the list it was picked from is looked up when asked for. Other items
     * (a season's episodes) use the normal queue.
     */
    private inner class ChannelSwitcher(private val exo: ExoPlayer) : ForwardingPlayer(exo) {
        override fun pause() {
            serverJob?.cancel()
            switchJob?.cancel()
            super.pause()
        }

        override fun getAvailableCommands(): Player.Commands = super.getAvailableCommands().buildUpon().apply { SEEK_COMMANDS.forEach(::add) }.build()
        override fun isCommandAvailable(command: Int): Boolean = command in SEEK_COMMANDS || super.isCommandAvailable(command)
        override fun seekToNext() { if (!switchChannel(forward = true)) super.seekToNext() }
        override fun seekToNextMediaItem() { if (!switchChannel(forward = true)) super.seekToNextMediaItem() }
        override fun seekToPrevious() { if (!switchChannel(forward = false)) super.seekToPrevious() }
        override fun seekToPreviousMediaItem() { if (!switchChannel(forward = false)) super.seekToPreviousMediaItem() }

        /** True when the current item is a live channel (the switch then happens asynchronously). */
        private fun switchChannel(forward: Boolean): Boolean {
            val current = exo.currentMediaItem ?: return false
            if (MediaIds.kindOf(current) != ItemKind.LIVE) return false
            // Up and down move from the channel the user chose, not from the server that happens to play it.
            serverJob?.cancel()
            switchJob?.cancel()
            resetRecovery()
            switchJob = scope.launch {
                val unlocked = container.lock.unlockedNow()
                val (item, list) = container.db.chosenChannel(current, unlocked) ?: return@launch
                val next = container.db.neighbour(item, list, forward, unlocked) ?: return@launch // end of the list
                val resolved = resolve(MediaIds.request(next, list)) ?: return@launch
                if (exo.currentMediaItem !== current) return@launch
                saveHistoryLater(exo)
                exo.setMediaItem(resolved)
                exo.prepare()
                exo.play()
            }
            return true
        }
    }

    /** Reconnects after network failures (2, 4, 8 s) and rejoins live streams that fell behind. */
    private inner class Recovery(val player: Player) : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            applyLanguages(restore = false)
            retries = 0
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) {
                retries = 0
                val item = player.currentMediaItem ?: return
                if (item.primaryId != item.mediaId) scope.launch { saveRecoveredChannel(player, item) }
            } else scope.launch { saveHistory(player) }
        }

        override fun onPlayerError(error: PlaybackException) {
            val failed = player.currentMediaItem ?: return
            retryJob?.cancel()
            // Media3 reports the error as it dispatches the transition to idle. Recover on the next main-loop turn.
            retryJob = scope.launch(Dispatchers.Main) {
                awaitManualRequest()
                if (player.currentMediaItem !== failed || player.playerError !== error) return@launch
                try {
                    recover(error, failed)
                } catch (_: SQLiteException) {
                    // If failover cannot read the catalog, leave the playback error available for manual recovery.
                }
            }
        }

        private suspend fun recover(error: PlaybackException, failed: MediaItem) {
            if (retryAsHls(error)) return
            if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW && retries < MAX_RETRIES) {
                retries++
                player.seekToDefaultPosition()
                player.prepare()
                return
            }
            // These format and position repairs can prepare a paused player without starting playback.
            if (!player.playWhenReady) return
            val network = error.errorCode in PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED..PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
                error.errorCode == PlaybackException.ERROR_CODE_TIMEOUT
            // A server tried by failover gets one retry, not three, so three servers do not take a minute.
            val budget = if (failed.primaryId != failed.mediaId) 1 else MAX_RETRIES
            if (network && retries < budget) {
                retries++
                delay(2_000L shl (retries - 1))
                awaitManualRequest()
                if (player.currentMediaItem === failed && player.playerError === error && player.playWhenReady) player.prepare()
                return
            }
            tryAnotherServer(failed, error)
        }
    }

    /**
     * Many providers serve HLS from links without ".m3u8", which then fail as an unknown container.
     * Retry such an item once as HLS before showing the error.
     */
    private fun Recovery.retryAsHls(error: PlaybackException): Boolean {
        if (error.errorCode != PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED) return false
        val item = player.currentMediaItem ?: return false
        if (item.localConfiguration?.mimeType != null || !hlsRetried.add(item.mediaId)) return false
        player.replaceMediaItem(player.currentMediaItemIndex, item.buildUpon().setMimeType(MimeTypes.APPLICATION_M3U8).build())
        player.prepare()
        return true
    }

    private fun resetRecovery() {
        retryJob?.cancel()
        hlsRetried.clear()
        retries = 0
        failoverTried.clear()
        failoverAttempts = 0
    }

    /** A successful manual request cancels recovery. If it fails, recovery can continue for the same item. */
    private suspend fun awaitManualRequest() {
        while (true) {
            val pending = serverJob?.takeIf { it.isActive } ?: return
            pending.join()
        }
    }

    /**
     * A live channel failed for good: switch to its next saved server, then to channels of the same name in other playlists
     * (never a merely similar one: that could be a different channel), at most [FailoverPlan.MAX_ATTEMPTS] per failure and never one
     * twice. Each server uses its own playlist's login and HTTP setting through [resolve]. Nothing is shown but the playlist's name.
     */
    private suspend fun tryAnotherServer(failed: MediaItem, error: PlaybackException) {
        if (MediaIds.kindOf(failed) != ItemKind.LIVE || !container.settings.current().failover) return
        val unlocked = container.lock.unlockedNow()
        val (primary, list) = container.db.chosenChannel(failed, unlocked) ?: return
        failoverTried += failed.primaryId
        failoverTried += failed.mediaId
        val saved = container.db.channelServers().forChannelNow(primary.sourceId, primary.stableKey, unlocked).map { it.item }
        val same = finder.find(primary, unlocked).filter { it.tier == ChannelNames.Tier.SAME }
        val (item, resolved) = nextResolvedServer(primary, list, saved + same.map { it.item }) ?: return
        val playlist = same.firstOrNull { it.item.id == item.id }?.sourceName ?: container.db.sources().get(item.sourceId)?.name.orEmpty()
        awaitManualRequest()
        if (exoPlayer.currentMediaItem === failed && exoPlayer.playerError === error && exoPlayer.playWhenReady) {
            failoverAttempts++
            saveHistoryLater(exoPlayer)
            val meta = resolved.mediaMetadata.buildUpon().setArtist(getString(R.string.player_trying_server, playlist)).build()
            exoPlayer.setMediaItem(resolved.buildUpon().setMediaMetadata(meta).build())
            exoPlayer.prepare()
        }
    }

    private suspend fun nextResolvedServer(primary: ItemEntity, list: ChannelList, candidates: List<ItemEntity>): Pair<ItemEntity, MediaItem>? {
        val byId = candidates.associateBy { MediaIds.of(it.sourceId, it.stableKey) }
        val ids = byId.keys.toList()
        while (true) {
            val id = FailoverPlan.next(ids, failoverTried, failoverAttempts) ?: return null
            failoverTried += id
            val item = byId.getValue(id)
            val resolved = resolve(serverRequest(item, primary, list))
            if (resolved != null) return item to resolved
        }
    }

    private suspend fun savePositionsWhilePlaying(player: Player) {
        while (scope.isActive) {
            delay(10_000)
            if (player.isPlaying) saveHistory(player)
        }
    }

    private suspend fun saveHistory(player: Player) {
        entryFor(player)?.let { writeHistory(it) }
    }

    private fun saveHistoryLater(player: Player) {
        val entry = entryFor(player) ?: return
        container.appScope.launch(Dispatchers.IO) { writeHistory(entry) }
    }

    private suspend fun saveRecoveredChannel(player: Player, alternate: MediaItem) {
        try {
            val (primary, _) = container.db.chosenChannel(alternate, container.lock.unlockedNow()) ?: return
            entryFor(player, MediaIds.request(primary))?.let { writeHistory(it) }
        } catch (_: SQLiteException) {
            // Playback can continue when its history is unavailable.
        }
    }

    private suspend fun writeHistory(entry: HistoryEntity) {
        try {
            container.db.history().upsert(entry)
        } catch (_: SQLiteException) {
            // The source may have been deleted meanwhile (foreign key).
        }
    }

    private fun entryFor(player: Player, item: MediaItem? = player.currentMediaItem): HistoryEntity? {
        item ?: return null
        if (item.primaryId != item.mediaId || item.isUnavailable) return null
        val (sourceId, _) = MediaIds.parse(item.mediaId) ?: return null
        val kind = MediaIds.kindOf(item)
        val meta = item.mediaMetadata
        return HistoryEntity(
            mediaId = item.mediaId,
            sourceId = sourceId,
            kind = kind,
            title = meta.title?.toString().orEmpty(),
            subtitle = meta.artist?.toString(),
            artwork = meta.artworkUri?.toString(),
            positionMs = if (kind == ItemKind.LIVE) 0 else player.currentPosition,
            durationMs = if (kind == ItemKind.LIVE) 0 else player.duration.coerceAtLeast(0),
            updatedAt = System.currentTimeMillis(),
            parentKey = meta.extras?.getString(MediaIds.EXTRA_PARENT),
        )
    }

    private companion object {
        const val MAX_RETRIES = 3
        val SEEK_COMMANDS = intArrayOf(
            Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
        )
    }
}

internal val SWITCH_SERVER = SessionCommand("com.muxlume.app.SWITCH_SERVER", Bundle.EMPTY)
internal val CANCEL_SERVER_SWITCH = SessionCommand("com.muxlume.app.CANCEL_SERVER_SWITCH", Bundle.EMPTY)
internal val RETRY_STREAM = SessionCommand("com.muxlume.app.RETRY_STREAM", Bundle.EMPTY)
internal const val SERVER_ID = "serverId"
private const val EXTRA_UNAVAILABLE = "muxlume.unavailable"
internal val MediaItem.isUnavailable: Boolean get() = mediaMetadata.extras?.getBoolean(EXTRA_UNAVAILABLE) == true
