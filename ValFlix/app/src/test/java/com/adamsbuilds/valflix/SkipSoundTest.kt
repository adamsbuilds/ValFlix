package com.adamsbuilds.valflix

import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.PlaybackParameters
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider
import androidx.media3.exoplayer.audio.ForwardingAudioOutputProvider
import com.adamsbuilds.valflix.player.KeptOutputs
import com.adamsbuilds.valflix.player.SkipSound
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.time.Duration

/** Dolby going out untouched through a skip: the same output used again, and silence until the new spot is there. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = android.app.Application::class)
class SkipSoundTest {
    /** Plays a frame of 32 ms at a time, in real time, once its buffer has been full. */
    private class Out(val room: Int) : AudioOutput {
        val got = ArrayList<Byte>()
        var queued = 0; var full = false; var on = false; var flushes = 0; var released = false
        var us = 0L; var stale = 0L; var fail = false
        private val all = ArrayList<AudioOutput.Listener>()
        fun pass(ms: Long) { if (on && full) { val n = minOf(queued.toLong(), ms / 32).toInt(); queued -= n; us += n * 32_000L } }
        override fun play() { on = true }
        override fun pause() { on = false }
        override fun write(buffer: ByteBuffer, encodedAccessUnitCount: Int, presentationTimeUs: Long): Boolean {
            if (fail) throw AudioOutput.WriteException(-6, true)
            if (queued >= room) { full = true; return false }
            got += buffer.get(buffer.position()); buffer.position(buffer.limit()); queued++
            if (queued >= room) full = true
            return true
        }
        override fun flush() { flushes++; queued = 0; full = false; us = 0 }
        override fun stop() {}
        override fun release() { released = true; all.toList().forEach { it.onReleased() } }
        override fun setVolume(volume: Float) {}
        override fun isOffloadedPlayback() = false
        override fun getAudioSessionId() = 7
        override fun getSampleRate() = 48_000
        override fun getBufferSizeInFrames() = 1L
        override fun getPositionUs() = us + stale
        override fun getPlaybackParameters(): PlaybackParameters = PlaybackParameters.DEFAULT
        override fun isStalled() = false
        override fun addListener(listener: AudioOutput.Listener) { all += listener }
        override fun removeListener(listener: AudioOutput.Listener) { all -= listener }
        override fun setPlaybackParameters(playbackParams: PlaybackParameters) {}
        override fun setOffloadDelayPadding(delayInFrames: Int, paddingInFrames: Int) {}
        override fun setOffloadEndOfStream() {}
        override fun setPlayerId(playerId: androidx.media3.exoplayer.analytics.PlayerId) {}
        override fun attachAuxEffect(effectId: Int) {}
        override fun setAuxEffectSendLevel(level: Float) {}
        override fun setPreferredDevice(preferredDevice: AudioDeviceInfo?) {}
    }
    private class Heard : AudioOutput.Listener {
        var released = 0
        override fun onPositionAdvancing(playoutStartSystemTimeMs: Long) {}
        override fun onOffloadDataRequest() {}
        override fun onOffloadPresentationEnded() {}
        override fun onUnderrun() {}
        override fun onReleased() { released++ }
    }

    private val made = ArrayList<Out>()
    private val silent = 9.toByte()
    private val real = 1.toByte()
    private fun outputs(silence: Boolean) = KeptOutputs(object : ForwardingAudioOutputProvider(AudioTrackAudioOutputProvider.Builder(RuntimeEnvironment.getApplication()).build()) {
        override fun getAudioOutput(config: AudioOutputProvider.OutputConfig): AudioOutput = Out(12).also { made += it }
    }) { if (silence) ByteArray(64) { silent } else null }
    private fun config(encoding: Int = C.ENCODING_E_AC3, session: Int = 0) = AudioOutputProvider.OutputConfig.Builder()
        .setEncoding(encoding).setSampleRate(48_000).setChannelMask(AudioFormat.CHANNEL_OUT_5POINT1).setBufferSize(48 * 1024).setAudioSessionId(session).build()
    private fun pass(ms: Long) { var left = ms; while (left > 0) { val n = minOf(left, 32L); made.forEach { it.pass(n) }; shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(n)); left -= n } }
    private fun sound() = ByteBuffer.wrap(byteArrayOf(real))
    private fun AudioOutput.fill() { while (write(sound(), 1, 0)) Unit }
    /** As the player does it: paused, then let go. */
    private fun AudioOutput.skip() { pause(); release() }

    @Before fun fresh() { SkipSound.letGo = false; SkipSound.failed = false; SkipSound.changedAt = 0; pass(5_000) }

    @Test fun theSameOutputIsUsedAgain() {
        val p = outputs(false)
        val a = p.getAudioOutput(config()); val heard = Heard(); a.addListener(heard)
        a.play(); a.fill(); pass(320)
        assertTrue(a.positionUs > 0)
        a.skip(); pass(200)
        assertEquals("the player counts it as let go", 1, heard.released)
        // The player asks with the number its last output had.
        val b = p.getAudioOutput(config(session = 7))
        assertSame(a, b); assertEquals(1, made.size); assertFalse(made[0].released)
        assertEquals(0L, b.positionUs)
        b.play(); b.fill(); pass(320)
        assertEquals(320_000L, b.positionUs)
        assertFalse(silent in made[0].got)
        b.skip(); p.release()
        assertTrue(made[0].released)
    }

    @Test fun aNewOneWhenItHasToBe() {
        // Another kind of sound.
        var p = outputs(false)
        p.getAudioOutput(config()).skip(); p.getAudioOutput(config(C.ENCODING_DTS))
        assertEquals(2, made.size); assertTrue(made[0].released)
        // The screen changes its refresh rate: closed at once, not kept.
        made.clear(); p = outputs(true)
        val a = p.getAudioOutput(config()); a.play(); a.fill(); SkipSound.letGo = true; a.skip()
        assertTrue(made[0].released)
        // Something plugged in or out.
        SkipSound.letGo = false; made.clear(); p = outputs(false)
        val b = p.getAudioOutput(config()); pass(100); b.skip(); SkipSound.changedAt = android.os.SystemClock.elapsedRealtime(); p.getAudioOutput(config())
        assertEquals(2, made.size); assertTrue(made[0].released)
        // Nothing comes for it.
        SkipSound.changedAt = 0; made.clear(); p = outputs(false)
        p.getAudioOutput(config()).skip(); pass(3_100)
        assertTrue(made[0].released)
        // Ordinary sound is the player's own business.
        made.clear()
        assertSame(outputs(true).getAudioOutput(config(C.ENCODING_PCM_16BIT)), made[0])
    }

    @Test fun silenceUntilTheNewSpotIsThere() {
        val p = outputs(true)
        val a = p.getAudioOutput(config()); a.play(); a.fill(); pass(320)
        val out = made[0]
        out.got.clear()
        a.skip()
        pass(500)
        assertTrue("it plays on", out.on && out.us > 300_000)
        assertTrue("never dry", out.queued > 0)
        val b = p.getAudioOutput(config())
        // The sound of the new spot waits until the player starts.
        assertFalse(b.write(sound(), 1, 0)); assertFalse(real in out.got); assertEquals(0L, b.positionUs)
        pass(200)
        b.play(); b.fill()
        assertTrue(real in out.got)
        val ahead = out.got.indexOf(real) * 32_000L - out.us
        assertTrue("what's still silent is short: $ahead", ahead in 0..300_000)
        assertEquals("the picture waits for it", 0L, b.positionUs)
        repeat(20) { pass(32); b.fill() }
        assertEquals(out.us - out.got.indexOf(real) * 32_000L, b.positionUs)
        assertTrue(b.positionUs > 0)
    }

    @Test fun pausedMeansNoSilence() {
        val p = outputs(true)
        val a = p.getAudioOutput(config()); a.play(); a.fill(); a.pause(); pass(2_000); made[0].got.clear()
        a.release(); pass(300)
        assertTrue(made[0].got.isEmpty()); assertFalse(made[0].on)
        val b = p.getAudioOutput(config())
        assertTrue(b.write(sound(), 1, 0))
    }

    @Test fun pausedBeforeTheNewSpotIsThere() {
        val p = outputs(true)
        val a = p.getAudioOutput(config()); a.play(); a.fill(); a.skip(); pass(200)
        val b = p.getAudioOutput(config()); pass(6_500)
        assertFalse("the silence ends", made[0].on)
        assertTrue(b.write(sound(), 1, 0)); b.play(); assertTrue(made[0].on)
    }

    /** The counter goes on from before for a moment, then the player's own reckoning is a whole round out. */
    @Test fun aCounterThatIsWrongForAMomentDoesntMoveThePicture() {
        val p = outputs(false)
        val a = p.getAudioOutput(config()); a.play(); a.fill(); a.skip(); pass(64)
        val b = p.getAudioOutput(config()); b.play(); b.fill()
        made[0].stale = 120_000_000L; assertEquals(0L, b.positionUs)
        made[0].stale = (1L shl 32) * 1_000_000L / 48_000; pass(320)
        assertEquals(320_000L, b.positionUs)
        assertFalse(SkipSound.failed)
        // It stays wrong: given up, and new ones from then on.
        made[0].stale = 120_000_000L; b.positionUs; pass(1_600); b.positionUs
        assertTrue(runCatching { b.write(sound(), 1, 0) }.exceptionOrNull() is AudioOutput.WriteException)
        assertTrue(SkipSound.failed)
        b.skip(); assertTrue(made[0].released)
    }

    @Test fun anErrorAfterASkipMeansNewOnesFromThenOn() {
        val p = outputs(false)
        val a = p.getAudioOutput(config()); a.play(); a.fill(); a.skip()
        val b = p.getAudioOutput(config()); made[0].fail = true
        assertTrue(runCatching { b.write(sound(), 1, 0) }.exceptionOrNull() is AudioOutput.WriteException)
        b.skip(); assertTrue(made[0].released && SkipSound.failed)
        assertSame(p.getAudioOutput(config()), made[1])
    }

    @Test fun skipsHaveRoomBetweenThem() {
        assertEquals(650L, SkipSound.room(850)); assertEquals(0L, SkipSound.room(1_500)); assertEquals(0L, SkipSound.room(60_000))
    }

    /** The silent frames are what they say: whole ones, of the right kind. */
    @Test fun theSilentFramesAreWhole() {
        fun read(n: String) = java.io.File("src/main/assets/silence/$n.bin").readBytes()
        for (n in listOf("ddp51", "ddp20")) read(n).let { b ->
            assertEquals(0x0B, b[0].toInt()); assertEquals(0x77, b[1].toInt())
            assertEquals(b.size, (((b[2].toInt() and 7) shl 8 or (b[3].toInt() and 255)) + 1) * 2)
        }
        for (n in listOf("dd51", "dd20")) read(n).let { b -> assertEquals(0x0B, b[0].toInt()); assertEquals(0x77, b[1].toInt()); assertEquals(2560, b.size) }
    }
}
