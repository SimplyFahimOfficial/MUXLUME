package com.muxlume.app.playback

import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import androidx.media3.session.SessionToken
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.google.common.util.concurrent.ListenableFuture
import com.muxlume.app.MuxlumeApp
import com.muxlume.app.data.db.ItemEntity
import com.muxlume.app.data.db.ItemKind
import com.muxlume.app.data.db.SourceEntity
import com.muxlume.app.data.db.SourceType
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import okio.Buffer
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@UnstableApi
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class PlaybackRecoveryTest {
    private val app get() = ApplicationProvider.getApplicationContext<MuxlumeApp>()
    private val db get() = app.container.db
    private val server = MockWebServer()
    private val requests = CopyOnWriteArrayList<String>()
    private val service = Robolectric.buildService(PlaybackService::class.java)
    private lateinit var controller: MediaController
    private lateinit var primary: ItemEntity
    private lateinit var alternates: List<ItemEntity>
    private val playable = ConcurrentHashMap.newKeySet<String>()
    private val releaseManifest = CountDownLatch(1)
    @Volatile private var disconnectPrimary = false

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                requests += path
                if (path == "/blocked.m3u8") releaseManifest.await(15, TimeUnit.SECONDS)
                return when {
                    path in playable -> MockResponse.Builder().addHeader("Content-Type", "audio/wav").body(Buffer().write(wave())).build()
                    path == "/primary.wav" && disconnectPrimary -> MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                    else -> MockResponse.Builder().body("Unsupported stream body").build()
                }
            }
        }
        server.start()
        runBlocking {
            val home = source("Home")
            val away = source("Away")
            primary = channel(home, "primary", 0)
            alternates = (1..4).map { channel(away, "alt$it", it) } + channel(away, "unavailable", 5).copy(url = null)
            db.items().insertAll(listOf(primary) + alternates)
        }
        val playback = service.create().get()
        val component = ComponentName(app, PlaybackService::class.java)
        val binder = playback.onBind(Intent(MediaSessionService.SERVICE_INTERFACE))
        shadowOf(app).setComponentNameAndServiceForBindService(component, binder)
        val pending = MediaController.Builder(app, SessionToken(app, component)).buildAsync()
        await { pending.isDone }
        controller = pending.get()
        assertThat(controller.isCommandAvailable(Player.COMMAND_SET_MEDIA_ITEM)).isTrue()
    }

    @After
    fun tearDown() {
        releaseManifest.countDown()
        if (::controller.isInitialized) controller.release()
        service.destroy()
        server.close()
    }

    private suspend fun source(name: String) = db.sources().insert(
        SourceEntity(name = name, type = SourceType.M3U_URL, secret = "", label = name, allowHttp = true, createdAt = 0),
    )

    private fun channel(source: Long, key: String, position: Int) = ItemEntity(
        sourceId = source, kind = ItemKind.LIVE, stableKey = key, name = "Fixture News",
        groupTitle = "News", logo = null, url = server.url("/$key.wav").toString(), position = position,
    )

    private fun wave(): ByteArray {
        val sampleRate = 8_000
        val pcm = ByteArray(sampleRate * 2 * 10)
        return ByteBuffer.allocate(44 + pcm.size).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(sampleRate).putInt(sampleRate * 2)
            .putShort(2).putShort(16).put("data".toByteArray()).putInt(pcm.size).put(pcm).array()
    }

    private fun id(item: ItemEntity) = MediaIds.of(item.sourceId, item.stableKey)

    private fun select(item: ItemEntity) = controller.sendCustomCommand(SWITCH_SERVER, Bundle().apply {
        putString(MediaIds.EXTRA_PRIMARY, id(primary))
        putString(SERVER_ID, id(item))
    })

    private fun result(future: ListenableFuture<SessionResult>): Int {
        await { future.isDone }
        return future.get().resultCode
    }

    private fun play(startPaused: Boolean = false) {
        controller.setMediaItems(listOf(MediaIds.request(primary, ChannelList(ChannelList.Order.NAME, "News"))), 0, C.TIME_UNSET)
        controller.prepare()
        if (!startPaused) controller.play()
    }

    private fun setPrimaryUrl(url: String?) {
        db.openHelper.writableDatabase.execSQL(
            "UPDATE items SET url = ? WHERE sourceId = ? AND stableKey = ?",
            arrayOf<Any?>(url, primary.sourceId, primary.stableKey),
        )
    }

    private fun await(condition: () -> Boolean) {
        val until = System.nanoTime() + 15_000_000_000L
        while (!condition() && System.nanoTime() < until) {
            shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MILLISECONDS)
            Thread.sleep(10)
        }
        val state = if (::controller.isInitialized) {
            "${controller.playbackState}, playWhenReady=${controller.playWhenReady}, error=${controller.playerError?.errorCodeName}"
        } else "connecting"
        assertWithMessage("Playback state: %s, fixture requests: %s", state, requests).that(condition()).isTrue()
    }

    @Test
    fun `an unavailable alternate keeps the selected channel and a switch retains its identity`() {
        runBlocking { app.container.settings.setFailover(false) }
        play()
        await { controller.playerError != null }
        assertThat(result(select(alternates.last()))).isEqualTo(SessionError.ERROR_BAD_VALUE)
        assertThat(controller.currentMediaItem?.mediaId).isEqualTo(id(primary))
        assertThat(controller.playerError).isNotNull()

        val alternate = alternates.first()
        playable += "/alt1.wav"
        assertThat(result(select(alternate))).isEqualTo(SessionResult.RESULT_SUCCESS)
        await { controller.currentMediaItem?.mediaId == id(alternate) && controller.playbackState == Player.STATE_READY }
        assertThat(controller.currentMediaItem?.primaryId).isEqualTo(id(primary))
        assertThat(ChannelList.from(controller.currentMediaItem?.mediaMetadata?.extras, primary)).isEqualTo(ChannelList(ChannelList.Order.NAME, "News"))
        await { runBlocking { db.history().get(id(primary)) } != null }
        assertThat(runBlocking { db.history().get(id(alternate)) }).isNull()
    }

    @Test
    fun `the latest server wins and cancelling a pending switch leaves the current stream in place`() {
        runBlocking { app.container.settings.setFailover(false) }
        play()
        await { controller.playerError != null }
        select(alternates[0])
        assertThat(result(select(alternates[1]))).isEqualTo(SessionResult.RESULT_SUCCESS)
        await { controller.currentMediaItem?.mediaId == id(alternates[1]) }

        val pending = select(alternates[2])
        assertThat(pending.isDone).isFalse()
        result(controller.sendCustomCommand(CANCEL_SERVER_SWITCH, Bundle.EMPTY))
        assertThat(result(pending)).isEqualTo(SessionResult.RESULT_INFO_SKIPPED)
        assertThat(controller.currentMediaItem?.mediaId).isEqualTo(id(alternates[1]))
    }

    @Test
    fun `an unresolved initial selection keeps its identity and retries after the stream resolves`() {
        runBlocking { app.container.settings.setFailover(false) }
        setPrimaryUrl(null)
        play()
        await { controller.playerError != null && controller.currentMediaItem?.isUnavailable == true }
        assertThat(controller.currentMediaItem?.primaryId).isEqualTo(id(primary))
        assertThat(result(controller.sendCustomCommand(RETRY_STREAM, Bundle.EMPTY))).isEqualTo(SessionError.ERROR_BAD_VALUE)

        playable += "/primary.wav"
        setPrimaryUrl(primary.url)
        assertThat(result(controller.sendCustomCommand(RETRY_STREAM, Bundle.EMPTY))).isEqualTo(SessionResult.RESULT_SUCCESS)
        await { controller.playbackState == Player.STATE_READY && controller.currentMediaItem?.isUnavailable == false }
        assertThat(controller.currentMediaItem?.mediaId).isEqualTo(id(primary))
    }

    @Test
    fun `when the first playable server is an alternate history still records the chosen channel`() {
        runBlocking { app.container.settings.setFailover(false) }
        setPrimaryUrl(null)
        play()
        await { controller.playerError != null && controller.currentMediaItem?.isUnavailable == true }
        assertThat(runBlocking { db.history().get(id(primary)) }).isNull()

        val alternate = alternates.first()
        playable += "/alt1.wav"
        assertThat(result(select(alternate))).isEqualTo(SessionResult.RESULT_SUCCESS)
        await { controller.isPlaying && controller.currentMediaItem?.mediaId == id(alternate) }
        await { runBlocking { db.history().get(id(primary)) } != null }
        assertThat(runBlocking { db.history().get(id(alternate)) }).isNull()
    }

    @Test
    fun `container fallback still prepares while paused`() {
        runBlocking { app.container.settings.setFailover(false) }
        play(startPaused = true)
        await { requests.count { it == "/primary.wav" } >= 2 && controller.playerError != null }
        assertThat(controller.playWhenReady).isFalse()
    }

    @Test
    fun `an unavailable alternate leaves the scheduled network retry running`() {
        runBlocking { app.container.settings.setFailover(false) }
        disconnectPrimary = true
        play()
        await { controller.playerError?.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED }
        assertThat(result(select(alternates.last()))).isEqualTo(SessionError.ERROR_BAD_VALUE)
        playable += "/primary.wav"
        await { controller.isPlaying && controller.currentMediaItem?.mediaId == id(primary) }
    }

    @Test
    fun `automatic failover waits for a pending manual request and resumes after it fails`() {
        runBlocking { app.container.settings.setFailover(true) }
        playable += "/alt1.wav"
        setPrimaryUrl(server.url("/blocked.m3u8").toString())
        play()
        await { "/blocked.m3u8" in requests }

        // Hold the service's manual request while the real streaming error arrives.
        val manualRequest = Job()
        ReflectionHelpers.setField(service.get(), "serverJob", manualRequest)
        releaseManifest.countDown()
        await { controller.playerError != null }
        repeat(10) {
            shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
            Thread.sleep(20)
        }
        assertThat(requests).containsExactly("/blocked.m3u8")
        assertThat(controller.currentMediaItem?.mediaId).isEqualTo(id(primary))

        manualRequest.complete()
        await { controller.isPlaying && controller.currentMediaItem?.mediaId == id(alternates.first()) }
    }

    @Test
    fun `failover stops after three alternatives and an explicit retry can recover`() {
        runBlocking { app.container.settings.setFailover(true) }
        play()
        await { controller.currentMediaItem?.mediaId == id(alternates[2]) && controller.playerError != null }
        assertThat(requests.distinct()).containsExactly("/primary.wav", "/alt1.wav", "/alt2.wav", "/alt3.wav").inOrder()

        runBlocking { app.container.settings.setFailover(false) }
        result(select(primary))
        await { controller.currentMediaItem?.mediaId == id(primary) && controller.playerError != null }
        playable += "/primary.wav"
        assertThat(result(controller.sendCustomCommand(RETRY_STREAM, Bundle.EMPTY))).isEqualTo(SessionResult.RESULT_SUCCESS)
        await { controller.playbackState == Player.STATE_READY && controller.playerError == null }
    }
}
