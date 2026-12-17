package dev.sunshinemobile

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Process
import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusEncoder
import io.github.jaredmdobson.concentus.OpusSignal
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketAddress

/*
 * Owns UDP 48000. Learns the client's address from its ping packets, then captures the
 * phone's playback audio (AudioPlaybackCapture, API 29+), encodes it as stereo Opus and sends
 * it as RTP (payload type 97), one Opus frame per packet. No encryption, no FEC.
 * Apps that forbid audio capture (allowAudioPlaybackCapture=false) are silent.
 */
class AudioSender(private val bindPort: Int, private val ctx: Context) : UdpProbe(bindPort, "audio") {
    @Volatile private var active = false
    private var udp: DatagramSocket? = null
    @Volatile private var client: SocketAddress? = null
    @Volatile var projection: MediaProjection? = null
    @Volatile private var captureRun = false
    @Volatile private var resetSeq = false
    private var capture: Thread? = null
    private var pings = 0

    override fun start() {
        active = true
        Thread({
            try {
                val s = DatagramSocket(null).apply { reuseAddress = true; bind(InetSocketAddress(bindPort)) }
                udp = s
                SessionLog.add("AUDIO socket bound on $bindPort")
                val buf = ByteArray(2048)
                while (active) {
                    val p = DatagramPacket(buf, buf.size)
                    s.receive(p)
                    pings++
                    val from = p.socketAddress
                    if (client != from) {
                        client = from
                        resetSeq = true
                        SessionLog.add("AUDIO client is ${p.address.hostAddress}:${p.port}")
                        ensureCapture()
                    }
                    if (pings <= 3) {
                        SessionLog.add("UDP audio ping #$pings len=${p.length} " +
                            Crypto.hex(buf.copyOf(minOf(p.length, 24))))
                    }
                }
            } catch (e: Exception) {
                if (active) SessionLog.add("AUDIO error: $e")
            }
        }, "audio-udp").start()
    }

    override fun stop() {
        active = false
        captureRun = false
        client = null
        try { udp?.close() } catch (_: Exception) {}
    }

    @Synchronized
    private fun ensureCapture() {
        if (!AppSettings.bool(ctx, AppSettings.AUDIO_ON, true)) {
            SessionLog.add("AUDIO disabled in settings")
            return
        }
        if (capture?.isAlive == true) return
        val mp = projection
        if (mp == null) { SessionLog.add("AUDIO no screen-capture permission yet"); return }
        captureRun = true
        capture = Thread({ captureLoop(mp) }, "audio-capture").also { it.start() }
    }

    /*
     * Audio encryption, set up once per launch session and reused for every packet (no allocations).
     * Moonlight (PC and Android) always asks for encrypted audio (featureFlags 0x20) and silently
     * drops plaintext packets: AES-128-CBC + PKCS7, key = rikey,
     * IV = big-endian (rikeyid + RTP seq) in the first 4 bytes, rest zero.
     * CBC is done by hand on top of one reused AES/ECB cipher.
     */
    private var encSession: LaunchSession? = null
    private var ecb: javax.crypto.Cipher? = null
    private var rikeyId = 0
    private val chain = ByteArray(16)
    private val block = ByteArray(16)

    /* Returns true if packets for the current session must be encrypted. */
    private fun prepareCipher(): Boolean {
        val s = StreamSession.current ?: return false
        if (s !== encSession) {
            encSession = s
            val flags = s.announce["x-nv-general.featureFlags"]?.trim()?.toLongOrNull() ?: 0L
            ecb = if ((flags and 0x20L) != 0L)
                javax.crypto.Cipher.getInstance("AES/ECB/NoPadding").apply {
                    init(javax.crypto.Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(s.rikey, "AES"))
                } else null
            rikeyId = s.rikeyId
            SessionLog.add("AUDIO encryption ${if (ecb != null) "on" else "off"} (featureFlags=$flags)")
        }
        return ecb != null
    }

    /* Encrypts src[0, len) into dst at off with PKCS7 padding. Returns the encrypted length. */
    private fun encryptInto(seq: Int, src: ByteArray, len: Int, dst: ByteArray, off: Int): Int {
        val c = ecb!!
        val total = (len / 16 + 1) * 16
        val pad = (total - len).toByte()
        java.util.Arrays.fill(chain, 0)
        val v = rikeyId + seq
        chain[0] = (v shr 24).toByte(); chain[1] = (v shr 16).toByte(); chain[2] = (v shr 8).toByte(); chain[3] = v.toByte()
        var i = 0
        while (i < total) {
            for (j in 0 until 16) {
                val k = i + j
                val b = if (k < len) src[k] else pad
                block[j] = (b.toInt() xor chain[j].toInt()).toByte()
            }
            c.update(block, 0, 16, chain, 0)
            System.arraycopy(chain, 0, dst, off + i, 16)
            i += 16
        }
        return total
    }

    /* Opus frame length in ms, as requested by the client in ANNOUNCE (default 5). */
    private fun packetMs(): Int {
        val v = StreamSession.current?.announce?.get("x-nv-aqos.packetDuration")?.trim()?.toIntOrNull() ?: 5
        return if (v == 5 || v == 10 || v == 20) v else 5
    }

    @SuppressLint("MissingPermission")
    private fun captureLoop(mp: MediaProjection) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) // below the video thread
        if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            SessionLog.add("AUDIO: microphone/record-audio permission not granted (allow it in app settings)")
            return
        }
        val ms = packetMs()
        val frame = 48 * ms              // samples per channel
        val shorts = frame * 2           // interleaved stereo
        var rec: AudioRecord? = null
        try {
            val cfg = AudioPlaybackCaptureConfiguration.Builder(mp)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(48000)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val minBuf = AudioRecord.getMinBufferSize(48000, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            rec = AudioRecord.Builder()
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(maxOf(minBuf, shorts * 2 * 4))
                .setAudioPlaybackCaptureConfig(cfg)
                .build()
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                SessionLog.add("AUDIO: AudioRecord failed to initialize")
                return
            }

            val enc = OpusEncoder(48000, 2, OpusApplication.OPUS_APPLICATION_RESTRICTED_LOWDELAY)
            enc.setBitrate(AppSettings.int(ctx, AppSettings.AUDIO_KBPS, 96) * 1000)
            enc.setSignalType(OpusSignal.OPUS_SIGNAL_MUSIC)
            enc.setComplexity(1) // pure-Java Opus: keep it light so it doesn't hold up video

            rec.startRecording()
            SessionLog.add("AUDIO capture started: ${ms}ms Opus frames, ${AppSettings.int(ctx, AppSettings.AUDIO_KBPS, 96)} kbps")

            val pcm = ShortArray(shorts)
            val opus = ByteArray(1275)
            val pkt = ByteArray(12 + 1275 + 16) // room for AES padding
            val dgram = DatagramPacket(pkt, pkt.size)
            val testTone = AppSettings.bool(ctx, AppSettings.AUDIO_TEST, false) // read once, not 200x per second
            var seq = 0
            var ts = 0
            var sent = 0L
            var phase = 0.0
            var peak = 0
            while (captureRun && active) {
                var got = 0
                while (got < shorts && captureRun) {
                    val n = rec.read(pcm, got, shorts - got)
                    if (n < 0) { SessionLog.add("AUDIO read error $n"); return }
                    got += n
                }
                if (!captureRun) break
                if (testTone) {
                    for (i in 0 until frame) {
                        val v = (Math.sin(phase) * 8000).toInt().toShort()
                        pcm[2 * i] = v; pcm[2 * i + 1] = v
                        phase += 2.0 * Math.PI * 440.0 / 48000.0
                        if (phase > 2.0 * Math.PI) phase -= 2.0 * Math.PI
                    }
                }
                for (x in pcm) { val a = if (x < 0) -x.toInt() else x.toInt(); if (a > peak) peak = a }
                val len = enc.encode(pcm, 0, frame, opus, 0, opus.size)
                if (len <= 0) continue
                val to = client ?: continue
                if (resetSeq) { resetSeq = false; seq = 0; ts = 0 }

                pkt[0] = 0x80.toByte()
                pkt[1] = 97
                pkt[2] = (seq shr 8).toByte(); pkt[3] = seq.toByte()
                pkt[4] = (ts shr 24).toByte(); pkt[5] = (ts shr 16).toByte()
                pkt[6] = (ts shr 8).toByte(); pkt[7] = ts.toByte()
                pkt[8] = 0; pkt[9] = 0; pkt[10] = 0; pkt[11] = 0
                val plen = if (prepareCipher()) encryptInto(seq, opus, len, pkt, 12)
                    else { System.arraycopy(opus, 0, pkt, 12, len); len }
                try {
                    dgram.setData(pkt, 0, 12 + plen)
                    dgram.socketAddress = to
                    udp?.send(dgram)
                } catch (e: Exception) {
                    SessionLog.add("AUDIO send error: $e")
                }
                seq = (seq + 1) and 0xFFFF
                ts += ms
                sent++
                if (sent == 1L || sent % 1000 == 0L) { SessionLog.add("AUDIO packets sent: $sent, loudest sample since last = $peak (0 = silence)"); peak = 0 }
            }
        } catch (e: Exception) {
            SessionLog.add("AUDIO capture error: $e")
        } finally {
            try { rec?.stop() } catch (_: Exception) {}
            try { rec?.release() } catch (_: Exception) {}
            SessionLog.add("AUDIO capture stopped")
        }
    }
}
