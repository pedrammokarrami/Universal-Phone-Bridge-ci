package app.tether.client

import app.tether.client.calls.PlayoutBuffer
import app.tether.client.link.CentralSession
import app.tether.client.link.Pipe
import app.tether.client.link.SessionListener
import app.tether.core.AudioFrame
import app.tether.core.CentralHandshake
import app.tether.core.Kind
import app.tether.core.Message
import app.tether.core.P256
import app.tether.core.PeripheralHandshake
import app.tether.core.Proto
import app.tether.core.Record
import app.tether.core.SecureSession
import app.tether.core.SessionException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.KeyPair
import java.util.Properties
import java.util.Random
import kotlin.math.abs
import kotlin.math.sin

/**
 * Audio transport of the remote client (protocol/PROTOCOL.md §5, protocol/REMOTE.md §6.4): sealed audio records,
 * authentication and replay protection, ordering and loss handling, jitter buffering, and recovery after a reconnect.
 *
 * Everything runs on the JVM with the real handshake, the real AES-256-GCM records and the real playout buffer;
 * nothing is a mock of the audio path. The measurements are written to `build/audio-metrics/` for the report.
 * What a device adds is the radio, the real call and audible quality — those stay BLOCKED (docs/device-matrix.md).
 */
class RemoteAudioTransportTest {
    private val metrics = Properties()

    private fun record(key: String, value: Any) { metrics.setProperty(key, value.toString()) }

    private fun saveMetrics() {
        val f = File("build/audio-metrics/remote-audio-metrics.properties")
        f.parentFile.mkdirs()
        f.outputStream().use { metrics.store(it, "Remote audio transport measurements (JVM, in-memory transport)") }
    }

    private fun payload(seed: Int, size: Int = 80): ByteArray = ByteArray(size) { i -> ((seed * 31 + i * 7) and 0xff).toByte() }

    /** A real client ↔ phone handshake (resume), giving both sealed sessions. */
    private fun pair(): Pair<SecureSession, SecureSession> {
        val phoneKey = P256.generate()
        val clientKey = P256.generate()
        val phone = PeripheralHandshake(phoneKey.private)
        val client = CentralHandshake(clientKey, P256.encode(phoneKey.public), token = null)
        val hello = client.hello()
        val ack = phone.receiveHello(hello, { true }, token = null)
        val (c2p, finC) = client.receive(ack)
        val (p2c, finP) = phone.receiveFinish(finC)
        assertNotNull(finP)
        return c2p to p2c
    }

    @Test fun audioFlowsBothWaysOverARealClientSessionAndRecoversAfterReconnect() {
        val phone = FakePhone()
        val key = P256.generate()
        phone.paired.add(P256.encode(key.public))
        var session: CentralSession? = null
        val heard = ArrayList<AudioFrame>()
        val ups = ArrayList<String>()
        val downs = ArrayList<String>()
        val wireRef = arrayOfNulls<Wire>(1)
        var bytesOut = 0L
        val countingPipe = object : Pipe {
            override val label = "memory"
            override val backlog: Int get() = wireRef[0]?.clientPipe?.backlog ?: 0
            override fun write(bytes: ByteArray) {
                bytesOut += bytes.size
                wireRef[0]?.clientPipe?.write(bytes)
            }
            override fun close() { wireRef[0]?.clientPipe?.close() }
        }
        val listener = object : SessionListener {
            override fun onUp(s: CentralSession) { ups.add("up") }
            override fun onMessage(s: CentralSession, m: Message) {}
            override fun onAudio(s: CentralSession, f: AudioFrame) { heard.add(f) }
            override fun onRejected(s: CentralSession, reason: Int) {}
            override fun onFailed(s: CentralSession, reason: String) { downs.add(reason) }
        }
        fun connect(): CentralSession {
            val w = Wire()
            wireRef[0] = w
            phone.attach(w)
            val s = CentralSession(key, P256.encode(phone.static.public), null, countingPipe, listener)
            w.client = s
            session = s
            s.start()
            w.pump()
            return s
        }

        // 1. Bidirectional audio: 200 Opus frames each way over real sealed records.
        connect()
        assertEquals(1, ups.size)
        val frames = 200
        val t0 = System.nanoTime()
        for (i in 0 until frames) {
            assertTrue("client audio $i refused", session!!.sendAudio(AudioFrame(AudioFrame.OPUS, i, payload(i))))
            // One frame at a time keeps the 4 KiB pipe backlog limit out of the measurement (drop-late is tested below).
            wireRef[0]!!.pump()
        }
        val loopNs = System.nanoTime() - t0
        for (i in 0 until frames) phone.sendAudio(AudioFrame(AudioFrame.OPUS, i, payload(i, 60)))
        wireRef[0]!!.pump()
        assertEquals("the phone must hear every frame", frames, phone.audioIn.size)
        for (i in 0 until frames) {
            assertEquals(i, phone.audioIn[i].seq)
            assertArrayEquals(payload(i), phone.audioIn[i].payload)
        }
        assertEquals("the client must hear every frame", frames, heard.size)
        for (i in 0 until frames) {
            assertEquals(i, heard[i].seq)
            assertArrayEquals(payload(i, 60), heard[i].payload)
        }
        record("opus.frames_each_way", frames)
        record("opus.client_to_phone_bytes", bytesOut)
        record("session.frame_roundtrip_us_mean", String.format(java.util.Locale.ROOT, "%.1f", loopNs / 1000.0 / frames))

        // Drop-late: more than 4 KiB queued on the pipe drops audio frames instead of growing the delay.
        val beforeDrop = phone.audioIn.size
        for (i in 0 until 80) session!!.sendAudio(AudioFrame(AudioFrame.OPUS, 1000 + i, payload(i)))
        wireRef[0]!!.pump()
        val dropped = 80 - (phone.audioIn.size - beforeDrop)
        assertTrue("audio above the 4 KiB backlog must be dropped, not queued forever", dropped > 0)
        record("droplate.dropped_of_80", dropped)

        // 2. Link lost and reconnect: the session fails, a new handshake (resume) starts and audio resumes.
        wireRef[0]!!.cut()
        assertFalse("the session must be down after the cut", session!!.isUp)
        assertEquals(1, downs.size)
        val heardBefore = heard.size
        val phoneBefore = phone.audioIn.size
        val r0 = System.nanoTime()
        connect()
        assertTrue("a new session must come up", session!!.isUp)
        assertEquals(2, ups.size)
        for (i in 0 until 10) {
            assertTrue(session!!.sendAudio(AudioFrame(AudioFrame.OPUS, 2000 + i, payload(i, 40))))
            wireRef[0]!!.pump()
        }
        assertEquals("client audio must reach the phone again", 10, phone.audioIn.size - phoneBefore)
        assertEquals(2009, phone.audioIn.last().seq)
        for (i in 0 until 10) phone.sendAudio(AudioFrame(AudioFrame.OPUS, 2100 + i, payload(i, 60)))
        wireRef[0]!!.pump()
        val recovered = heard.size - heardBefore
        val recoveryNs = System.nanoTime() - r0
        assertEquals("audio must resume after reconnect", 10, recovered)
        assertEquals(2109, heard.last().seq)
        assertArrayEquals(payload(9, 60), heard.last().payload)
        record("reconnect.recovery_ms", String.format(java.util.Locale.ROOT, "%.2f", recoveryNs / 1e6))
        record("reconnect.frames_after_reconnect", recovered)
        saveMetrics()
    }

    @Test fun sealedAudioRecordsMeasuredWithLossReorderingDuplicatesAndReplayProtection() {
        // 3,000 frames = 60 s of Opus 16 kHz / 20 ms audio.
        val frames = 3000
        val payloadBytes = 80
        val (cSender, pReceiver) = pair()
        val sealed = ArrayList<Record>(frames)
        val t0 = System.nanoTime()
        for (i in 0 until frames) {
            sealed.add(cSender.seal(Proto.CH_AUDIO, AudioFrame(AudioFrame.OPUS, i, payload(i, payloadBytes)).encoded()))
        }
        // Open each record once with the lenient reader and measure the seal + open pipeline.
        var ok = 0
        for (r in sealed) {
            when (val o = pReceiver.openLenient(r)) {
                is SecureSession.Opened.Ok -> if (o.channel == Proto.CH_AUDIO && o.skipped == 0L) ok++
                else -> {}
            }
        }
        val cryptoNs = System.nanoTime() - t0
        assertEquals(frames, ok)
        val totalBytes = sealed.sumOf { it.encoded().size.toLong() }
        val seconds = frames * 0.020
        val meanRecord = totalBytes.toDouble() / frames
        record("sealed.frames", frames)
        record("sealed.frame_seconds", frames * 0.020)
        record("sealed.payload_bytes", payloadBytes)
        record("sealed.record_bytes_mean", String.format(java.util.Locale.ROOT, "%.1f", meanRecord))
        record("sealed.record_bytes_min", sealed.minOf { it.encoded().size })
        record("sealed.record_bytes_max", sealed.maxOf { it.encoded().size })
        record("sealed.bytes_total", totalBytes)
        record("sealed.kbps", String.format(java.util.Locale.ROOT, "%.1f", totalBytes * 8 / seconds / 1000))
        record("sealed.mb_per_hour", String.format(java.util.Locale.ROOT, "%.2f", totalBytes / seconds * 3600 / 1_000_000))
        record("sealed.seal_open_us_mean", String.format(java.util.Locale.ROOT, "%.2f", cryptoNs / 1000.0 / frames))

        // A lossy, duplicating, reordering network: 5 % loss, 2 % duplicates, 3 % swaps with the next record.
        val (s2, r2) = pair()
        val wire = ArrayList<Record>(frames)
        for (i in 0 until frames) wire.add(s2.seal(Proto.CH_AUDIO, AudioFrame(AudioFrame.OPUS, i, payload(i, payloadBytes)).encoded()))
        val rnd = Random(42L)
        val delivered = ArrayList<Record>(frames)
        var lost = 0
        var duplicated = 0
        var reordered = 0
        var reorderedEarlier = 0
        var i = 0
        while (i < frames) {
            val r = wire[i]
            if (rnd.nextDouble() < 0.05) { lost++; i++; continue }
            if (rnd.nextDouble() < 0.03 && i + 1 < frames) {
                val next = wire[i + 1]
                if (rnd.nextDouble() >= 0.05) {
                    delivered.add(next)
                    delivered.add(r)           // reordered: next arrives first, r becomes a duplicate
                    reorderedEarlier++
                } else {
                    lost++                     // the reordered next was lost: only r arrives, in order
                    delivered.add(r)
                }
                reordered++
                if (rnd.nextDouble() < 0.02) { delivered.add(r); duplicated++ }
                i += 2
                continue
            }
            delivered.add(r)
            if (rnd.nextDouble() < 0.02) { delivered.add(r); duplicated++ }
            i++
        }
        var got = 0
        var dupDropped = 0
        var skippedTotal = 0L
        var authFailed = 0
        var lastSeq = -1
        var interruptedGaps = 0
        var outOfOrder = 0
        for (r in delivered) {
            when (val o = r2.openLenient(r)) {
                is SecureSession.Opened.Ok -> {
                    if (o.channel != Proto.CH_AUDIO) continue
                    val f = AudioFrame.parse(o.payload) ?: continue
                    if (f.seq <= lastSeq) outOfOrder++ else if (lastSeq >= 0 && f.seq > lastSeq + 1) interruptedGaps++
                    lastSeq = f.seq
                    got++
                    skippedTotal += o.skipped
                }
                is SecureSession.Opened.Dropped -> when (o.why) {
                    "duplicate" -> dupDropped++
                    "auth failed" -> authFailed++
                }
            }
        }
        assertEquals("nothing unauthenticated may be accepted", 0, authFailed)
        assertTrue("duplicates must be dropped by the strict counter", dupDropped > 0)
        assertEquals(
            "every frame not lost and not dropped as a reordered duplicate arrives exactly once",
            frames - lost - reorderedEarlier, got,
        )
        assertEquals("injected duplicates + reordered earlier records are dropped as duplicates", duplicated + reorderedEarlier, dupDropped)
        assertEquals("received frames stay in order", 0, outOfOrder)
        assertTrue("the counter never moves backwards", lastSeq in 0 until frames)
        record("loss.offered", frames)
        record("loss.lost_on_wire", lost)
        record("loss.duplicates_on_wire", duplicated)
        record("loss.reordered_pairs", reordered)
        record("loss.reordered_earlier_dropped", reorderedEarlier)
        record("loss.duplicates_dropped", dupDropped)
        record("loss.frames_delivered", got)
        record("loss.skipped_records", skippedTotal)
        record("loss.interrupted_gaps", interruptedGaps)
        record("loss.auth_failures", authFailed)
        record("loss.last_seq", lastSeq)

        // Replay: the same sealed record never opens twice.
        val (s3, r3) = pair()
        val a = s3.seal(Proto.CH_AUDIO, AudioFrame(AudioFrame.OPUS, 1, payload(1, 10)).encoded())
        val b = s3.seal(Proto.CH_AUDIO, AudioFrame(AudioFrame.OPUS, 2, payload(2, 10)).encoded())
        assertTrue(r3.openLenient(a) is SecureSession.Opened.Ok)
        val replay = r3.openLenient(a)
        assertTrue(replay is SecureSession.Opened.Dropped && replay.why == "duplicate")
        assertTrue("replay must not consume the next record", r3.openLenient(b) is SecureSession.Opened.Ok)
        // Strict reader: a replayed record is a protocol error (the session stops, a new HELLO follows).
        val (s4, r4) = pair()
        val strictA = s4.seal(Proto.CH_AUDIO, AudioFrame(AudioFrame.OPUS, 1, payload(1, 10)).encoded())
        r4.open(strictA)
        var strictRejected = false
        try { r4.open(strictA) } catch (e: SessionException) { strictRejected = true }
        assertTrue("strict reader must reject a replay", strictRejected)
        // Tampering: one flipped byte fails authentication and changes nothing.
        val (s5, r5) = pair()
        val t = s5.seal(Proto.CH_AUDIO, AudioFrame(AudioFrame.OPUS, 7, payload(7, 20)).encoded())
        val next = s5.seal(Proto.CH_AUDIO, AudioFrame(AudioFrame.OPUS, 8, payload(8, 20)).encoded())
        val body = t.body.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 0xff).toByte() }
        val tampered = r5.openLenient(Record(Kind.SEALED, body))
        assertTrue(tampered is SecureSession.Opened.Dropped && tampered.why == "auth failed")
        assertTrue("a forged record must leave the counter untouched", r5.openLenient(next) is SecureSession.Opened.Ok)
        // Session isolation: a record from one session never opens in another (new handshake keys).
        val (oldS, _) = pair()
        val (_, newR) = pair()
        val oldRecord = oldS.seal(Proto.CH_AUDIO, AudioFrame(AudioFrame.OPUS, 0, payload(0, 10)).encoded())
        val oldInNew = newR.openLenient(oldRecord)
        assertTrue("an old session's record must not open in a new session", oldInNew is SecureSession.Opened.Dropped && oldInNew.why == "auth failed")
        // Direction isolation: a client→phone record is not a phone→client record.
        val (c6, p6) = pair()
        val c2p = c6.seal(Proto.CH_AUDIO, AudioFrame(AudioFrame.OPUS, 3, payload(3, 10)).encoded())
        val wrongDirection = c6.openLenient(c2p)
        assertTrue(wrongDirection is SecureSession.Opened.Dropped && wrongDirection.why == "auth failed")
        assertTrue(p6.openLenient(c2p) is SecureSession.Opened.Ok)
        val replayWhy = (replay as? SecureSession.Opened.Dropped)?.why ?: "unexpected"
        val tamperWhy = (tampered as? SecureSession.Opened.Dropped)?.why ?: "unexpected"
        val oldWhy = (oldInNew as? SecureSession.Opened.Dropped)?.why ?: "unexpected"
        val wrongWhy = (wrongDirection as? SecureSession.Opened.Dropped)?.why ?: "unexpected"
        record("security.replay_dropped", replayWhy)
        record("security.strict_replay_rejected", strictRejected)
        record("security.tamper_dropped", tamperWhy)
        record("security.old_session_in_new", oldWhy)
        record("security.wrong_direction", wrongWhy)
        saveMetrics()
    }

    @Test fun jitterBufferConcealsAGapAndRecoversWithCompletedAudio() {
        val rate = 16000
        val frame = 320           // 20 ms
        val b = PlayoutBuffer(rate)
        var clock = 1_000_000_000L
        fun pcm(k: Int) = ShortArray(frame) { (6000 * sin((it + k * frame) * 2 * Math.PI / 80)).toInt().toShort() }
        val rnd = Random(7L)
        val frames = 300            // 6 s of audio
        var pulledSamples = 0
        var concealedSamples = 0
        var underrunsSeen = 0
        var concealedPulls = 0
        var pulls = 0
        var primedAt = -1
        var gapStart = -1
        var gapEnd = -1
        var recoveredAt = -1
        val lostFrom = 100
        val lostTo = 110
        val jitterMs = DoubleArray(frames + 1)
        for (i in 0 until frames) jitterMs[i] = rnd.nextDouble() * 4.0   // 0..4 ms arrival jitter
        var nextFrame = 0
        var missing = 0
        var tick = 0
        // 6 s + 0.2 s: the playback thread pulls 10 ms every 10 ms; frames arrive every 20 ms (every 2 ticks).
        while (tick < (frames + 10) * 2) {
            if (tick % 2 == 0 && nextFrame < frames) {
                val i = nextFrame
                if (i in lostFrom until lostTo) {
                    missing++
                } else {
                    val at = clock + (jitterMs[i] * 1_000_000).toLong()
                    b.push(pcm(i), at = at, missing = missing)
                    missing = 0
                    if (i == lostTo && gapEnd < 0) gapEnd = tick
                }
                nextFrame++
            }
            val out = FloatArray(frame / 2)
            val real = b.pull(out, out.size)
            if (primedAt < 0) {
                if (real == out.size && tick > 10) primedAt = tick
            } else {
                pulledSamples += out.size
                concealedSamples += out.size - real
                if (real < out.size) {
                    concealedPulls++
                    if (gapStart < 0) gapStart = tick
                } else if (gapStart >= 0 && nextFrame > lostTo && recoveredAt < 0) {
                    recoveredAt = tick
                }
            }
            pulls++
            underrunsSeen = b.underruns
            clock += 10_000_000L     // 10 ms
            tick++
        }
        val measured = pulledSamples.coerceAtLeast(1)
        val ratio = concealedSamples.toDouble() / measured
        assertTrue("the 200 ms gap must be concealed, not silence", concealedSamples > 0)
        assertTrue("a 200 ms gap is a real underrun", underrunsSeen >= 1)
        assertTrue("audio must come back after the gap", recoveredAt > gapEnd && recoveredAt > 0)
        assertTrue("concealed audio stays a small part of the call", ratio < 0.25)
        assertTrue("buffered audio is bounded by the buffer's ceiling", b.buffered <= b.maxBacklog)
        record("jitter.frames", frames)
        record("jitter.seconds", frames * 0.020)
        record("jitter.arrival_jitter_max_ms", 4.0)
        record("jitter.gap_ms", (lostTo - lostFrom) * 20)
        record("jitter.concealed_samples", concealedSamples)
        record("jitter.pulled_samples_after_warmup", measured)
        record("jitter.concealed_ratio", String.format(java.util.Locale.ROOT, "%.4f", ratio))
        record("jitter.concealed_pulls", concealedPulls)
        record("jitter.underruns", underrunsSeen)
        record("jitter.mean_buffered_ms", String.format(java.util.Locale.ROOT, "%.1f", b.meanBuffered * 1000.0 / rate))
        record("jitter.recovery_ms", ((recoveredAt - gapEnd) * 10).coerceAtLeast(0))
        record("jitter.arrival_summary", b.arrivalSummary())
        // A fresh buffer after a reconnect starts from zero: no old audio is played into the new session.
        b.reset()
        assertEquals(0, b.buffered)
        assertTrue(b.pull(FloatArray(frame)) == 0)
        saveMetrics()
    }
}
