/*
 * Copyright (c) 2026 Banjarmadu. All rights reserved.
 */

package com.dbx.poc

import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecord
import android.media.AudioTrack
import android.os.Binder
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.os.Build
import android.os.Parcel
import android.os.Process
import java.io.File
import java.io.RandomAccessFile
import java.lang.reflect.InvocationTargetException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.IntBinaryOperator
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max

private const val CEIL = 29000f // langit-langit limiter (sekitar -1 dBFS)
private const val ATT = 0.6f // kecepatan limiter menekan (per sampel)

/** Satu thread rekam: membaca terus dan menaruh ke penyangga. Tidak pernah menahan mixer. */
private class CaptureThread(
    private val nama: String,
    private val rec: AudioRecord,
    private val ring: ShortRing,
    private val chunk: Int,
    private val gagal: AtomicInteger,
    private val buang: AtomicInteger,
    private val blocks: AtomicInteger,
    private val zero: AtomicInteger,
    private val onMati: (String) -> Unit
) : Cap {
    @Volatile private var alive = true
    private val buf = ShortArray(chunk)
    private val th = Thread({ loop() }, "cap-$nama")

    override fun start() = th.start()

    private fun loop() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        var bad = 0
        while (alive) {
            var off = 0
            while (alive && off < chunk) {
                val r = rec.read(buf, off, chunk - off)
                if (r > 0) {
                    off += r
                    bad = 0
                } else if (r == 0) {
                    Thread.sleep(2)
                } else {
                    gagal.incrementAndGet()
                    bad++
                    if (r == AudioRecord.ERROR_DEAD_OBJECT || bad > 100) {
                        onMati("$nama mati (kode $r)")
                        return
                    }
                    Thread.sleep(10)
                }
            }
            if (alive && off >= chunk) {
                blocks.incrementAndGet()
                var nz = false
                for (i in 0 until chunk) {
                    if (buf[i].toInt() != 0) {
                        nz = true
                        break
                    }
                }
                if (!nz) zero.incrementAndGet()
                if (!ring.writeAll(buf, chunk)) buang.incrementAndGet()
            }
        }
    }

    override fun stopAndRelease() {
        alive = false
        runCatching { rec.stop() }
        runCatching { th.join(1500) }
        runCatching { rec.release() }
    }
}

private interface Cap {
    fun start()
    fun stopAndRelease()
}

/**
 * "Satpam berakal" cara DbxComp untuk REMOTE_SUBMIX: perekam internal dibuka ulang HANYA bila
 * (a) perekam mati, atau (b) ada kejadian pemutar (play / pause / ganti video) lalu hening
 * berlanjut >= 700 ms sementara ada pemutar aktif. Selain itu kabel dibiarkan, tidak diputus-sambung.
 */
private class SubmixCapture(
    first: AudioRecord,
    private val bukaUlang: () -> AudioRecord,
    private val ring: ShortRing,
    private val chunk: Int,
    private val gagal: AtomicInteger,
    private val buang: AtomicInteger,
    private val blocks: AtomicInteger,
    private val zero: AtomicInteger,
    private val sambung: AtomicInteger,
    private val kejadian: AtomicLong,
    private val pemutarAktif: () -> Boolean,
    private val info: (String) -> Unit
) : Cap {
    @Volatile private var alive = true
    @Volatile private var rec: AudioRecord = first
    private val buf = ShortArray(chunk)
    private val th = Thread({ loop() }, "cap-satpam")

    override fun start() = th.start()

    private fun reopen(alasan: String): Boolean {
        val lama = rec
        runCatching { lama.stop() }
        runCatching { lama.release() }
        return try {
            rec = bukaUlang()
            sambung.incrementAndGet()
            info("satpam: perekam internal dibuka ulang ($alasan)")
            true
        } catch (e: Throwable) {
            info("satpam: buka ulang gagal ($alasan): $e")
            false
        }
    }

    private fun loop() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        var bad = 0
        var zeroRun = 0
        var terakhir = SystemClock.elapsedRealtime()
        var kejadianTerlihat = kejadian.get()
        var rusak = false
        while (alive) {
            if (rusak) {
                Thread.sleep(1000)
                if (!alive) break
                rusak = !reopen("setelah gagal")
                terakhir = SystemClock.elapsedRealtime()
                continue
            }
            val r0 = rec
            var off = 0
            var mati = false
            while (alive && off < chunk) {
                val r = r0.read(buf, off, chunk - off)
                if (r > 0) {
                    off += r
                    bad = 0
                } else if (r == 0) {
                    Thread.sleep(2)
                } else {
                    gagal.incrementAndGet()
                    bad++
                    if (r == AudioRecord.ERROR_DEAD_OBJECT || bad > 50) {
                        mati = true
                        break
                    }
                    Thread.sleep(10)
                }
            }
            if (!alive) break
            if (mati) {
                bad = 0
                zeroRun = 0
                rusak = !reopen("perekam mati")
                terakhir = SystemClock.elapsedRealtime()
                continue
            }
            if (off >= chunk) {
                blocks.incrementAndGet()
                var nz = false
                for (i in 0 until chunk) {
                    if (buf[i].toInt() != 0) {
                        nz = true
                        break
                    }
                }
                if (nz) {
                    zeroRun = 0
                } else {
                    zeroRun++
                    zero.incrementAndGet()
                }
                if (!ring.writeAll(buf, chunk)) buang.incrementAndGet()
                val now = SystemClock.elapsedRealtime()
                if (zeroRun >= 70 && kejadian.get() != kejadianTerlihat &&
                    pemutarAktif() && now - terakhir > 2000
                ) {
                    kejadianTerlihat = kejadian.get()
                    zeroRun = 0
                    terakhir = now
                    rusak = !reopen("hening setelah kejadian pemutar")
                }
            }
        }
    }

    override fun stopAndRelease() {
        alive = false
        runCatching { rec.stop() }
        runCatching { th.join(2500) }
        runCatching { rec.release() }
    }
}

/** Pengamat pemutar (play/pause/ganti video) untuk satpam. */
private class PlaybackWatch(private val am: AudioManager) {
    val kejadian = AtomicLong()
    @Volatile var aktif = 0
    private val ht = HandlerThread("pb-watch").also { it.start() }
    private val cb = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) {
            aktif = hitung(configs)
            kejadian.incrementAndGet()
        }
    }

    private fun hitung(l: List<AudioPlaybackConfiguration>): Int {
        var n = 0
        for (c in l) {
            // 2 = PLAYER_STATE_STARTED; bila tidak terbaca, anggap aktif
            val st = runCatching { c.javaClass.getMethod("getPlayerState").invoke(c) as Int }.getOrDefault(2)
            if (st == 2) n++
        }
        return n
    }

    fun mulai() {
        am.registerAudioPlaybackCallback(cb, Handler(ht.looper))
        aktif = hitung(am.activePlaybackConfigurations)
    }

    fun berhenti() {
        runCatching { am.unregisterAudioPlaybackCallback(cb) }
        runCatching { ht.quitSafely() }
    }
}

/**
 * Monitor: master (setelah limiter) diputar ke headset/speaker lewat AudioTrack sendiri,
 * dengan jam sendiri (penyangga + pemangkas penumpukan), supaya tidak pernah menahan mixer.
 */
private class MonitorOut(
    private val track: AudioTrack,
    val ring: ShortRing,
    private val need: Int,
    private val under: AtomicInteger,
    private val drop: AtomicInteger
) {
    @Volatile private var alive = true
    @Volatile var vol = 1f
    private val th = Thread({ loop() }, "monitor")

    fun start() {
        track.play()
        th.start()
    }

    private fun loop() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        val buf = ShortArray(need)
        val fd = Feeder(ring, need)
        while (alive) {
            if (fd.pull(buf, under, drop)) {
                val g = vol
                if (g != 1f) for (i in 0 until need) buf[i] = clip16(buf[i] * g)
                if (track.write(buf, 0, need) < 0) break
            } else {
                Thread.sleep(2)
            }
        }
    }

    fun stopAndRelease() {
        alive = false
        runCatching { th.join(800) }
        runCatching { track.stop() }
        runCatching { track.release() }
    }
}

/** Out rekam untuk siaran: master setelah limiter ditulis jadi WAV 16-bit stereo 48 kHz. */
private class SiarRecorder(val file: File) {
    val ring = ShortRing(SR * 2 * 2)
    val drop = AtomicInteger()
    @Volatile var frames = 0L
    @Volatile private var alive = true
    @Volatile private var galat: String? = null
    private val raf = RandomAccessFile(file, "rw")
    private val th = Thread({ loop() }, "siar-rec")

    init {
        raf.setLength(0)
        raf.write(ByteArray(44))
    }

    fun start() = th.start()

    fun push(b: ShortArray, n: Int) {
        if (!ring.writeAll(b, n)) drop.incrementAndGet()
    }

    private fun loop() {
        val tmp = ShortArray(4800)
        val bytes = ByteArray(4800 * 2)
        try {
            while (true) {
                val n = ring.read(tmp, tmp.size)
                if (n > 0) {
                    for (i in 0 until n) {
                        val v = tmp[i].toInt()
                        bytes[2 * i] = (v and 0xFF).toByte()
                        bytes[2 * i + 1] = (v shr 8).toByte()
                    }
                    raf.write(bytes, 0, n * 2)
                    frames += n / 2
                } else if (!alive) {
                    break
                } else {
                    Thread.sleep(20)
                }
            }
        } catch (e: Throwable) {
            galat = e.toString()
        }
    }

    fun stop(): String {
        alive = false
        runCatching { th.join(3000) }
        val data = frames * 4
        return try {
            val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            h.put("RIFF".toByteArray())
            h.putInt((36 + data).toInt())
            h.put("WAVE".toByteArray())
            h.put("fmt ".toByteArray())
            h.putInt(16)
            h.putShort(1.toShort())
            h.putShort(2.toShort())
            h.putInt(SR)
            h.putInt(SR * 4)
            h.putShort(4.toShort())
            h.putShort(16.toShort())
            h.put("data".toByteArray())
            h.putInt(data.toInt())
            raf.seek(0)
            raf.write(h.array())
            raf.close()
            "Rekam siar selesai: ${frames / SR} detik, blok terbuang ${drop.get()}" +
                (galat?.let { ", galat tulis: $it" } ?: "") + "\nFile: ${file.absolutePath}"
        } catch (e: Throwable) {
            "Rekam siar: gagal menutup file: $e"
        }
    }
}

/** Mengambil satu blok dari penyangga dengan bantalan kecil (jitter) dan pemangkas penumpukan. */
private class Feeder(private val ring: ShortRing, private val need: Int) {
    private var primed = false

    fun pull(dst: ShortArray, kosong: AtomicInteger, buang: AtomicInteger): Boolean {
        var av = ring.available()
        if (!primed) {
            if (av >= need * 2) primed = true else return false
        }
        if (av >= need * 4) {
            // numpuk (jam beda/drift): buang yang lama, sisakan 2 blok
            val d = (av / need - 2) * need
            ring.drop(d)
            buang.incrementAndGet()
            av -= d
        }
        if (av >= need) {
            ring.read(dst, need)
            return true
        }
        // kosong sungguhan
        primed = false
        kosong.incrementAndGet()
        return false
    }
}

/**
 * Berjalan di proses Shizuku (root / shell), BUKAN di proses app.
 * code 1 = cek
 * code 2 = mulai MASTER; data = 8 int: idMic (0 = default), volInternal %, volMic %,
 *          uidSiaran (-1 = tidak ada), limiter (0/1), micAktif (0/1), semuaJenisSuara (0/1),
 *          caraTangkap (0 = policy, 1 = REMOTE_SUBMIX seperti DbxComp),
 *          sumberMic (0 = dikirim dari aplikasi lewat code 8, 1 = dibuka di proses ini)
 * code 8 = (satu arah) satu blok mic 10 ms dari aplikasi: byte-array 16-bit mono little-endian
 *          MASTER = Input 1 (audio internal, tanpa suara aplikasi siaran) + Input 2 (mic), dikirim ke jalur mic
 * code 3 = stop
 * code 4 = ubah saat berjalan; data = 3 int: volInternal %, volMic %, limiter
 * code 5 = baca status & lampu (ringan, dipanggil berkali-kali per detik)
 * code 6 = diagnosa: pemutar aktif, perekam aktif, potongan dumpsys audio
 * code 7 = tes mic tanpa mix; data = 1 int: idMic
 * code 9 = mulai rekam OUT SIAR (WAV); code 10 = berhenti rekam
 *   code 2 menerima 3 int tambahan: monitorAktif (0/1), idPerangkatKeluaran (0 = default), volMonitor %
 *   code 4 menerima int ke-4 (opsional): volMonitor %
 */
class ProbeService(private val ctx: Context?) : Binder() {

    constructor() : this(null)

    private val cmdLock = Any()
    private val tearLock = Any()

    private var policy: Any? = null
    private var mix: Any? = null
    private var capMix: Any? = null
    private var track: AudioTrack? = null
    private var capInt: Cap? = null
    private var watch: PlaybackWatch? = null
    @Volatile private var mon: MonitorOut? = null
    @Volatile private var siar: SiarRecorder? = null
    @Volatile private var monVol = 1f
    private var capMic: CaptureThread? = null
    private var thread: Thread? = null
    @Volatile private var appMic: ShortRing? = null
    private val pushBuf = ShortArray(FRAMES)

    @Volatile private var playing = false
    @Volatile private var volInt = 1.0f
    @Volatile private var volMic = 1.0f
    @Volatile private var limOn = true
    @Volatile private var lastMsg = ""
    @Volatile private var trackBuf = 0

    // lampu: 0 in1 masuk, 1 in1 setelah volume, 2 in2 masuk, 3 in2 setelah volume, 4 master L, 5 master R
    private val lv = Array(6) { AtomicInteger(0) }
    private val grMin = AtomicInteger(1000) // gain limiter terendah (1000 = tidak menekan)

    private val cUnder = AtomicInteger()
    private val cIntEmpty = AtomicInteger()
    private val cMicEmpty = AtomicInteger()
    private val cReopen = AtomicInteger()
    private val cMonEmpty = AtomicInteger()
    private val cDrop = AtomicInteger()
    private val cFailInt = AtomicInteger()
    private val cFailMic = AtomicInteger()
    private val cBlkInt = AtomicInteger()
    private val cZeroInt = AtomicInteger()
    private val cBlkMic = AtomicInteger()
    private val cZeroMic = AtomicInteger()

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == 8) {
            pushMic(data)
            return true
        }
        if (code == 5) {
            reply?.writeNoException()
            writeStatus(reply)
            return true
        }
        if (code in 1..7 || code == 9 || code == 10) {
            // anggap pemanggil = proses Shizuku sendiri, bukan app (cek izin MODIFY_AUDIO_ROUTING)
            val token = Binder.clearCallingIdentity()
            val hasil = try {
                when (code) {
                    1 -> probe()
                    2 -> startMix(data)
                    4 -> setLive(data)
                    6 -> diagnose()
                    7 -> micTest(data)
                    9 -> mulaiSiar()
                    10 -> stopSiar()
                    else -> stopMix()
                }
            } catch (e: Throwable) {
                "error: $e"
            } finally {
                Binder.restoreCallingIdentity(token)
            }
            reply?.writeNoException()
            reply?.writeString(hasil)
            return true
        }
        return super.onTransact(code, data, reply, flags)
    }

    /** Satu blok mic dari aplikasi (satu arah, berurutan, dari satu pengirim). */
    private fun pushMic(data: Parcel) {
        val r = appMic ?: return
        val b = data.createByteArray() ?: return
        if (b.size != FRAMES * 2) return
        var nz = false
        for (i in 0 until FRAMES) {
            val v = ((b[2 * i + 1].toInt() shl 8) or (b[2 * i].toInt() and 0xFF)).toShort()
            pushBuf[i] = v
            if (v.toInt() != 0) nz = true
        }
        cBlkMic.incrementAndGet()
        if (!nz) cZeroMic.incrementAndGet()
        if (!r.writeAll(pushBuf, FRAMES)) cDrop.incrementAndGet()
    }

    private fun writeStatus(reply: Parcel?) {
        if (reply == null) return
        reply.writeInt(if (playing) 1 else 0)
        for (i in 0 until 6) reply.writeInt(lv[i].getAndSet(0))
        reply.writeInt(grMin.getAndSet(1000))
        reply.writeInt(cUnder.get())
        reply.writeInt(cIntEmpty.get())
        reply.writeInt(cMicEmpty.get())
        reply.writeInt(cDrop.get())
        reply.writeInt(cFailInt.get())
        reply.writeInt(cFailMic.get())
        reply.writeInt(trackBuf)
        reply.writeInt(cBlkInt.get())
        reply.writeInt(cZeroInt.get())
        reply.writeInt(cBlkMic.get())
        reply.writeInt(cZeroMic.get())
        val sr = siar
        reply.writeInt(if (sr != null) 1 else 0)
        reply.writeInt(((sr?.frames ?: 0L) / SR).toInt())
        reply.writeInt(sr?.drop?.get() ?: 0)
        reply.writeInt(cReopen.get())
        reply.writeInt(if (mon != null) 1 else 0)
        reply.writeInt(cMonEmpty.get())
        reply.writeString(lastMsg)
    }

    private fun sh(cmd: String): String {
        return try {
            val p = Runtime.getRuntime().exec(arrayOf("sh", "-c", cmd))
            val out = p.inputStream.bufferedReader().readText()
            val err = p.errorStream.bufferedReader().readText()
            p.waitFor()
            (out + err).trim().ifEmpty { "(kosong)" }
        } catch (e: Throwable) {
            "gagal: $e"
        }
    }

    private fun probe(): String {
        val sb = StringBuilder()
        sb.appendLine("uid proses = ${Process.myUid()}  (2000 = shell, 0 = root)")
        sb.appendLine("Android SDK = ${Build.VERSION.SDK_INT}")
        sb.appendLine("HP = ${Build.MANUFACTURER} ${Build.MODEL}")
        sb.appendLine("Context dari Shizuku = ${if (ctx != null) "ada" else "TIDAK ADA"}")
        sb.appendLine("Sedang berjalan = $playing")
        sb.appendLine()
        sb.appendLine("== id ==")
        sb.appendLine(sh("id"))
        return sb.toString()
    }

    private fun unwrap(e: Throwable): Throwable =
        (e as? InvocationTargetException)?.targetException ?: e

    private val stratNama = arrayOf(
        "identitas shell (cara DbxComp)",
        "Builder biasa",
        "Builder + context Shizuku",
        "konstruktor lama",
        "sumber MIC + identitas shell (khusus tes)"
    )

    private var shellCtx: Context? = null
    private var shellCtxTried = false

    /**
     * Context tiruan beridentitas com.android.shell (Android 12+). Proses shell yang merekam tanpa
     * identitas ini disenyapkan / ditolak sistem. Cara yang sama dipakai DbxComp (dan scrcpy).
     */
    private fun shellContext(): Context? {
        if (shellCtxTried) return shellCtx
        shellCtxTried = true
        shellCtx = try {
            val atClass = Class.forName("android.app.ActivityThread")
            val curF = atClass.getDeclaredField("sCurrentActivityThread")
            curF.isAccessible = true
            var sys: Context? = null
            val existing = curF.get(null)
            if (existing != null) {
                sys = runCatching {
                    atClass.getDeclaredMethod("getSystemContext").invoke(existing) as Context
                }.getOrNull()
            }
            if (sys == null) {
                val ctor = atClass.getDeclaredConstructor()
                ctor.isAccessible = true
                val at = ctor.newInstance()
                if (curF.get(null) == null) curF.set(null, at)
                sys = atClass.getDeclaredMethod("getSystemContext").invoke(at) as Context
            }
            val base: Context = sys!!
            object : ContextWrapper(base) {
                override fun getPackageName(): String = "com.android.shell"
                override fun getOpPackageName(): String = "com.android.shell"
                override fun getAttributionSource(): AttributionSource =
                    AttributionSource.Builder(Process.myUid()).setPackageName("com.android.shell").build()
                override fun getApplicationContext(): Context = this
            }
        } catch (e: Throwable) {
            null
        }
        return shellCtx
    }

    /**
     * Buka mic dengan salah satu strategi.
     * Sumber VOICE_PERFORMANCE (10) tidak ikut dialihkan aturan kita -> tidak ada umpan balik.
     * Di bawah Android 10 dipakai sumber 0, dan preset 0 TIDAK dimasukkan ke aturan.
     */
    private fun openMic(deviceId: Int, audio: AudioManager, strat: Int, log: StringBuilder): AudioRecord {
        val src = when {
            strat == 4 -> 1
            Build.VERSION.SDK_INT >= 29 -> 10
            else -> 0
        }
        val minBuf = AudioRecord.getMinBufferSize(
            SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val bytes = maxOf(minBuf, FRAMES * 2 * 2)
        val rec: AudioRecord = if (strat == 3) {
            AudioRecord(src, SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bytes)
        } else {
            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SR)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build()
            val b = AudioRecord.Builder()
                .setAudioSource(src)
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(bytes)
            if (strat == 0 || strat == 4) {
                if (Build.VERSION.SDK_INT < 31) {
                    if (strat == 0) throw IllegalStateException("identitas shell hanya untuk Android 12+")
                } else {
                    val cx = shellContext() ?: throw IllegalStateException("context shell tidak bisa dibuat")
                    b.setContext(cx)
                }
            } else if (strat == 2) {
                val cx = ctx ?: throw IllegalStateException("context Shizuku tidak tersedia")
                if (Build.VERSION.SDK_INT < 31) throw IllegalStateException("setContext butuh Android 12+")
                b.setContext(cx)
            }
            b.build()
        }
        try {
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                throw IllegalStateException("AudioRecord tidak terinisialisasi")
            }
            if (deviceId != 0) {
                val dev = audio.getDevices(AudioManager.GET_DEVICES_INPUTS)
                    .firstOrNull { it.id == deviceId }
                    ?: throw IllegalStateException("perangkat #$deviceId tidak ditemukan")
                val ok = rec.setPreferredDevice(dev)
                log.appendLine("       setPreferredDevice(${dev.productName}) = $ok")
            }
            rec.startRecording()
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IllegalStateException("startRecording tidak berjalan")
            }
        } catch (e: Throwable) {
            runCatching { rec.release() }
            throw e
        }
        return rec
    }

    /** Input 1 cara DbxComp: rekam REMOTE_SUBMIX (semua suara keluaran) dengan identitas shell. */
    private fun openSubmix(log: StringBuilder): AudioRecord {
        val minBuf = AudioRecord.getMinBufferSize(
            SR, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT
        )
        val bytes = maxOf(minBuf, SR / 10 * 4) // >= 100 ms
        val cx = if (Build.VERSION.SDK_INT >= 31) shellContext() else null
        val rec: AudioRecord = if (cx != null) {
            log.appendLine("       submix dengan identitas shell")
            AudioRecord.Builder()
                .setContext(cx)
                .setAudioSource(8) // REMOTE_SUBMIX
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SR)
                        .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                        .build()
                )
                .setBufferSizeInBytes(bytes)
                .build()
        } else {
            log.appendLine("       submix cara biasa (tanpa identitas shell)")
            AudioRecord(8, SR, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT, bytes)
        }
        try {
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                throw IllegalStateException("REMOTE_SUBMIX tidak siap (ditolak sistem)")
            }
            rec.startRecording()
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IllegalStateException("startRecording submix tidak berjalan")
            }
        } catch (e: Throwable) {
            runCatching { rec.release() }
            throw e
        }
        return rec
    }

    /** Baca +-300 ms untuk tahu apakah mic benar-benar mengalirkan suara (puncak, jumlah sampel, status silenced). */
    private fun measure(rec: AudioRecord): Triple<Int, Int, String> {
        val b = ShortArray(FRAMES)
        var peak = 0
        var n = 0
        val t0 = System.currentTimeMillis()
        for (k in 0 until 30) {
            val r = rec.read(b, 0, FRAMES)
            if (r <= 0) break
            n += r
            for (i in 0 until r) {
                val v = abs(b[i].toInt())
                if (v > peak) peak = v
            }
            if (System.currentTimeMillis() - t0 > 800) break
        }
        var sil = "?"
        if (Build.VERSION.SDK_INT >= 29) {
            sil = runCatching { rec.activeRecordingConfiguration?.isClientSilenced.toString() }
                .getOrDefault("?")
        }
        return Triple(peak, n, sil)
    }

    /** Coba beberapa cara membuka mic; pakai yang pertama yang benar-benar mengeluarkan suara. */
    private fun openMicBest(deviceId: Int, audio: AudioManager, log: StringBuilder): AudioRecord {
        var cadangan: AudioRecord? = null
        for (s in 0..3) {
            val rec = try {
                openMic(deviceId, audio, s, log)
            } catch (e: Throwable) {
                log.appendLine("       mic strategi $s (${stratNama[s]}) gagal: ${unwrap(e)}")
                continue
            }
            val (peak, n, sil) = measure(rec)
            log.appendLine("       mic strategi $s (${stratNama[s]}): dibaca=$n puncak=$peak silenced=$sil")
            if (n > 0 && peak > 0) {
                cadangan?.let { c ->
                    runCatching { c.stop() }
                    runCatching { c.release() }
                }
                log.appendLine("       -> dipakai strategi $s")
                return rec
            }
            if (cadangan == null) {
                cadangan = rec
            } else {
                runCatching { rec.stop() }
                runCatching { rec.release() }
            }
        }
        val c = cadangan ?: throw IllegalStateException("semua strategi membuka mic gagal")
        log.appendLine("       -> semua strategi senyap total; tetap memakai strategi pertama yang terbuka")
        return c
    }

    private fun clientUid(o: Any): Int =
        runCatching { o.javaClass.getMethod("getClientUid").invoke(o) as Int }.getOrDefault(-1)

    /** Daftar pemutar & perekam yang sedang aktif, supaya terlihat siapa yang lolos / siapa yang disenyapkan. */
    private fun diagnose(): String {
        val c = ctx ?: return "tidak ada context"
        val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val pm = c.packageManager
        fun pk(uid: Int): String =
            runCatching { pm.getPackagesForUid(uid)?.joinToString(",") }.getOrNull() ?: "?"
        val sb = StringBuilder()
        sb.appendLine("sedang berjalan = $playing")
        sb.appendLine()
        sb.appendLine("== PEMUTAR AKTIF (usage 1=MEDIA 14=GAME 0=UNKNOWN 2=VOIP) ==")
        val pl = am.activePlaybackConfigurations
        if (pl.isEmpty()) sb.appendLine("(tidak ada; putar sesuatu dulu lalu ulangi)")
        for (p in pl) {
            val a = p.audioAttributes
            val uid = clientUid(p)
            sb.appendLine("uid $uid (${pk(uid)}) usage=${a.usage} content=${a.contentType} flags=${a.flags}")
        }
        sb.appendLine()
        sb.appendLine("== PEREKAM AKTIF ==")
        val rc = am.activeRecordingConfigurations
        if (rc.isEmpty()) sb.appendLine("(tidak ada; mulai merekam di aplikasi siaran lalu ulangi)")
        for (r in rc) {
            val uid = clientUid(r)
            val sil = if (Build.VERSION.SDK_INT >= 29) r.isClientSilenced.toString() else "?"
            val dev = r.audioDevice
            sb.appendLine(
                "uid $uid (${pk(uid)}) sumber=${r.clientAudioSource} silenced=$sil " +
                    "perangkat=${dev?.type}/${dev?.productName}"
            )
        }
        sb.appendLine()
        sb.appendLine("== dumpsys audio (baris terkait mix/policy) ==")
        val baris = sh("dumpsys audio").lines()
            .filter { l ->
                val x = l.lowercase()
                "mix" in x || "dynamic" in x || "policy" in x
            }
            .take(40)
        if (baris.isEmpty()) sb.appendLine("(kosong)")
        for (l in baris) sb.appendLine(l.trim().take(160))
        return sb.toString()
    }

    /** Tes mic berbagai cara TANPA mix/policy: mengetahui apakah proses Shizuku boleh merekam sama sekali. */
    private fun micTest(data: Parcel): String = synchronized(cmdLock) {
        if (playing) return "Tes mic: tekan Stop dulu (tes dilakukan saat mix mati)."
        val c = ctx ?: return "tidak ada context"
        val audio = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val micId = if (data.dataAvail() >= 4) data.readInt() else 0
        val sb = StringBuilder("TES MIC (tanpa policy/mix). Bicara atau tepuk keras selama tes.\n")
        for (s in 0..4) {
            sb.append("S$s ${stratNama[s]}: ")
            try {
                val rec = openMic(micId, audio, s, sb)
                val (peak, n, sil) = measure(rec)
                sb.appendLine("dibaca=$n puncak=$peak silenced=$sil")
                runCatching { rec.stop() }
                runCatching { rec.release() }
            } catch (e: Throwable) {
                sb.appendLine("GAGAL ${unwrap(e)}")
            }
        }
        sb.appendLine("puncak 0 pada semua = senyap total (disenyapkan sistem / mic tertutup).")
        return sb.toString()
    }

    private fun setLive(data: Parcel): String {
        if (data.dataAvail() >= 8) {
            volInt = data.readInt().coerceIn(0, 400) / 100f
            volMic = data.readInt().coerceIn(0, 400) / 100f
        }
        if (data.dataAvail() >= 4) {
            limOn = data.readInt() != 0
        }
        if (data.dataAvail() >= 4) {
            monVol = data.readInt().coerceIn(0, 400) / 100f
            mon?.vol = monVol
        }
        return "ok"
    }

    private fun fail(msg: String) {
        lastMsg = msg
    }

    private fun startMix(data: Parcel): String = synchronized(cmdLock) {
        val log = StringBuilder()
        log.appendLine("uid=${Process.myUid()} sdk=${Build.VERSION.SDK_INT} ${Build.MANUFACTURER} ${Build.MODEL}")
        if (playing) return "Sudah berjalan. Tekan Stop dulu."

        // bersihkan sisa percobaan sebelumnya
        runCatching { thread?.join(500) }
        teardown()

        var micId = 0
        var pInt = 100
        var pMic = 100
        var bcUid = -1
        var pLim = 1
        var micOn = true
        var allUsage = true
        var capMode = 0
        var micMode = 0
        appMic = null
        if (data.dataAvail() >= 36) {
            micId = data.readInt()
            pInt = data.readInt()
            pMic = data.readInt()
            bcUid = data.readInt()
            pLim = data.readInt()
            micOn = data.readInt() != 0
            allUsage = data.readInt() != 0
            capMode = data.readInt()
            micMode = data.readInt()
        }
        var monOn = false
        var monId = 0
        if (data.dataAvail() >= 12) {
            monOn = data.readInt() != 0
            monId = data.readInt()
            monVol = data.readInt().coerceIn(0, 400) / 100f
        }
        volInt = pInt.coerceIn(0, 400) / 100f
        volMic = pMic.coerceIn(0, 400) / 100f
        limOn = pLim != 0
        lastMsg = ""
        for (a in lv) a.set(0)
        grMin.set(1000)
        cUnder.set(0); cIntEmpty.set(0); cMicEmpty.set(0)
        cDrop.set(0); cFailInt.set(0); cFailMic.set(0)
        cReopen.set(0); cMonEmpty.set(0)
        cBlkInt.set(0); cZeroInt.set(0); cBlkMic.set(0); cZeroMic.set(0)

        fun step(name: String, block: () -> Unit): Boolean {
            return try {
                block()
                log.appendLine("OK     $name")
                true
            } catch (e: Throwable) {
                log.appendLine("GAGAL  $name -> ${unwrap(e)}")
                false
            }
        }

        fun batal(): String {
            teardown()
            return log.toString()
        }

        val c = ctx
        if (c == null) {
            log.appendLine("GAGAL  context -> Shizuku tidak memberi Context ke service")
            return log.toString()
        }
        val audio = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager

        val ruleCls = Class.forName("android.media.audiopolicy.AudioMixingRule")
        val ruleBuilderCls = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
        val mixCls = Class.forName("android.media.audiopolicy.AudioMix")
        val mixBuilderCls = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
        val polCls = Class.forName("android.media.audiopolicy.AudioPolicy")
        val polBuilderCls = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
        val intT = Int::class.javaPrimitiveType

        var rule: Any? = null

        if (!step("1. aturan: alihkan rekaman MIC/CAMCORDER/dll ke master") {
                val setPreset = AudioAttributes.Builder::class.java.getMethod("setCapturePreset", intT)
                val rb = ruleBuilderCls.getConstructor().newInstance()
                val addRule = ruleBuilderCls.getMethod("addRule", AudioAttributes::class.java, intT)
                val capRule = ruleCls.getField("RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET").getInt(null)
                // preset 0 (DEFAULT) hanya aman bila mic kita sendiri memakai preset 10 (Android 10+)
                val presets = if (Build.VERSION.SDK_INT >= 29) intArrayOf(0, 1, 5, 6, 7, 9)
                else intArrayOf(1, 5, 6, 7, 9)
                val dipakai = StringBuilder()
                for (p in presets) {
                    try {
                        val b = AudioAttributes.Builder()
                        setPreset.invoke(b, p)
                        addRule.invoke(rb, b.build(), capRule)
                        dipakai.append(p).append(' ')
                    } catch (e: Throwable) {
                        log.appendLine("       preset $p ditolak: ${unwrap(e)}")
                    }
                }
                if (dipakai.isEmpty()) throw IllegalStateException("tidak ada preset yang diterima")
                log.appendLine("       preset dialihkan: $dipakai")
                rule = ruleBuilderCls.getMethod("build").invoke(rb)
            }) return batal()

        if (!step("2. mix loopback stereo 48 kHz (jalur masuk ke mic)") {
                val fmt = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SR)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                    .build()
                val mb = mixBuilderCls.getConstructor(ruleCls).newInstance(rule)
                mixBuilderCls.getMethod("setFormat", AudioFormat::class.java).invoke(mb, fmt)
                val loop = mixCls.getField("ROUTE_FLAG_LOOP_BACK").getInt(null)
                mixBuilderCls.getMethod("setRouteFlags", intT).invoke(mb, loop)
                mix = mixBuilderCls.getMethod("build").invoke(mb)
            }) return batal()

        val tanpaRender = monOn && capMode == 0 // monitor aktif: musik asli harus disenyapkan, hanya monitor yang terdengar
        fun bangunCap(usages: IntArray, excl: List<Int>) {
            val rb = ruleBuilderCls.getConstructor().newInstance()
            val addRule = ruleBuilderCls.getMethod("addRule", AudioAttributes::class.java, intT)
            val usageRule = ruleCls.getField("RULE_MATCH_ATTRIBUTE_USAGE").getInt(null)
            var n = 0
            for (u in usages) {
                try {
                    addRule.invoke(rb, AudioAttributes.Builder().setUsage(u).build(), usageRule)
                    n++
                } catch (e: Throwable) {
                    log.appendLine("       usage $u ditolak: ${unwrap(e)}")
                }
            }
            if (n == 0) throw IllegalStateException("tidak ada usage yang diterima")
            if (excl.isNotEmpty()) {
                val ex = ruleBuilderCls.getMethod("excludeMixRule", intT, Any::class.java)
                val uidRule = ruleCls.getField("RULE_MATCH_UID").getInt(null)
                for (u in excl) ex.invoke(rb, uidRule, Integer.valueOf(u))
            }
            val capRule = ruleBuilderCls.getMethod("build").invoke(rb)
            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SR)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build()
            val mb = mixBuilderCls.getConstructor(ruleCls).newInstance(capRule)
            mixBuilderCls.getMethod("setFormat", AudioFormat::class.java).invoke(mb, fmt)
            val render = runCatching { mixCls.getField("ROUTE_FLAG_LOOP_BACK_RENDER").getInt(null) }.getOrNull()
            val loopOnly = mixCls.getField("ROUTE_FLAG_LOOP_BACK").getInt(null)
            val flag = if (tanpaRender) loopOnly else (render ?: loopOnly)
            log.appendLine(
                "       flag rute = $flag " +
                    if (tanpaRender) "(LOOP_BACK: musik asli disenyapkan; yang terdengar hanya monitor)"
                    else if (render != null) "(LOOP_BACK_RENDER: tetap terdengar di speaker)"
                    else "(LOOP_BACK: speaker HP bisa senyap)"
            )
            mixBuilderCls.getMethod("setRouteFlags", intT).invoke(mb, flag)
            capMix = mixBuilderCls.getMethod("build").invoke(mb)
        }

        var okCap = capMode == 1 // mode Submix: tidak perlu mix tangkap
        var ownExcluded = false
        if (capMode == 0 && allUsage) {
            // uid proses ini ikut dikecualikan supaya nada suntikan kita sendiri tidak tertangkap lagi
            val ex = mutableListOf(Process.myUid())
            if (bcUid >= 0) ex.add(bcUid)
            okCap = step("2b. mix tangkap SEMUA jenis suara (uid dikecualikan: $ex)") {
                bangunCap(
                    intArrayOf(
                        AudioAttributes.USAGE_UNKNOWN,
                        AudioAttributes.USAGE_MEDIA,
                        AudioAttributes.USAGE_VOICE_COMMUNICATION,
                        AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE,
                        AudioAttributes.USAGE_GAME,
                        AudioAttributes.USAGE_ASSISTANT
                    ),
                    ex
                )
            }
        }
        if (okCap && capMode == 0) ownExcluded = true
        if (!okCap) {
            val exSendiri = mutableListOf(Process.myUid())
            if (bcUid >= 0) exSendiri.add(bcUid)
            okCap = step("2b. mix tangkap MEDIA + GAME (uid proses ini dikecualikan)") {
                bangunCap(intArrayOf(AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME), exSendiri)
            }
            if (okCap) ownExcluded = true
        }
        if (!okCap) {
            val ex = if (bcUid >= 0) listOf(bcUid) else emptyList()
            okCap = step(
                "2b. mix tangkap MEDIA + GAME" +
                    (if (bcUid >= 0) ", aplikasi siaran uid $bcUid dikecualikan" else "")
            ) {
                bangunCap(intArrayOf(AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME), ex)
            }
        }
        if (!okCap && bcUid >= 0) {
            // aplikasi siaran WAJIB tidak masuk master; kalau tidak bisa dikecualikan, jangan jalan
            log.appendLine("BERHENTI: aplikasi siaran tidak bisa dikecualikan, maka mix tidak dijalankan.")
            return batal()
        }

        if (!step("3. buat AudioPolicy") {
                val pb = polBuilderCls.getConstructor(Context::class.java).newInstance(c)
                val addMix = polBuilderCls.getMethod("addMix", mixCls)
                addMix.invoke(pb, mix)
                if (capMix != null) addMix.invoke(pb, capMix)
                policy = polBuilderCls.getMethod("build").invoke(pb)
            }) return batal()

        if (!step("4. registerAudioPolicy (butuh MODIFY_AUDIO_ROUTING)") {
                val reg = AudioManager::class.java.getMethod("registerAudioPolicy", polCls)
                val rc = reg.invoke(audio, policy) as Int
                log.appendLine("       hasil register = $rc (0 = sukses)")
                if (rc != 0) throw IllegalStateException("register gagal, kode $rc")
            }) {
            policy = null // belum terdaftar, tidak perlu unregister
            return batal()
        }

        if (!step("5. buat AudioTrack sumber (suntik ke mic)") {
                val t = polCls.getMethod("createAudioTrackSource", mixCls).invoke(policy, mix) as? AudioTrack
                    ?: throw IllegalStateException("createAudioTrackSource mengembalikan null")
                val minFrames = AudioTrack.getMinBufferSize(
                    SR, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT
                ) / 4
                val sebelum = t.bufferSizeInFrames
                val target = maxOf(FRAMES * 2, minFrames)
                if (sebelum > target) runCatching { t.setBufferSizeInFrames(target) }
                track = t
                t.play()
                trackBuf = t.bufferSizeInFrames
                log.appendLine(
                    "       buffer track: $sebelum -> $trackBuf frame (${trackBuf * 1000 / SR} ms)"
                )
            }) return batal()

        if (monOn) {
            if (capMode != 0) {
                log.appendLine("--     Monitor DIMATIKAN: mode Submix menangkap semua suara keluaran, monitor akan terdengar balik (berdengung). Pakai mode Policy untuk monitor.")
            } else if (!ownExcluded) {
                log.appendLine("--     Monitor DIMATIKAN: proses ini tidak bisa dikecualikan dari tangkapan, monitor akan berumpan balik.")
            } else {
                step("5a. monitor (master setelah limiter) ke headset/speaker") {
                    val minB = AudioTrack.getMinBufferSize(
                        SR, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT
                    )
                    val mt = AudioTrack.Builder()
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                .build()
                        )
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(SR)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                                .build()
                        )
                        .setBufferSizeInBytes(maxOf(minB, FRAMES * 4 * 3))
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                        .build()
                    if (monId != 0) {
                        val dev = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.id == monId }
                        if (dev == null) {
                            mt.release()
                            throw IllegalStateException("perangkat keluaran #$monId tidak ditemukan")
                        }
                        log.appendLine("       setPreferredDevice(${dev.productName}) = ${mt.setPreferredDevice(dev)}")
                    }
                    val m = MonitorOut(mt, ShortRing(FRAMES * 2 * 8), FRAMES * 2, cMonEmpty, cDrop)
                    m.vol = monVol
                    mon = m
                    log.appendLine("       buffer monitor: ${mt.bufferSizeInFrames} frame")
                }
            }
        }

        var ringI: ShortRing? = null
        if (capMix != null) {
            step("5b. sink rekam audio internal (Input 1)") {
                val rec = polCls.getMethod("createAudioRecordSink", mixCls).invoke(policy, capMix) as? AudioRecord
                    ?: throw IllegalStateException("createAudioRecordSink mengembalikan null")
                try {
                    rec.startRecording()
                    if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                        throw IllegalStateException("startRecording sink tidak berjalan")
                    }
                } catch (e: Throwable) {
                    runCatching { rec.release() }
                    throw e
                }
                log.appendLine("       buffer sink: ${rec.bufferSizeInFrames} frame")
                val r = ShortRing(FRAMES * 2 * 8)
                ringI = r
                capInt = CaptureThread("internal", rec, r, FRAMES * 2, cFailInt, cDrop, cBlkInt, cZeroInt) { fail(it) }
            }
        }

        if (capMode == 1) {
            step("5b. rekam REMOTE_SUBMIX (Input 1: semua suara keluaran, cara DbxComp)") {
                val rec = openSubmix(log)
                log.appendLine("       buffer submix: ${rec.bufferSizeInFrames} frame")
                val r = ShortRing(FRAMES * 2 * 8)
                ringI = r
                val w = PlaybackWatch(audio)
                w.mulai()
                watch = w
                capInt = SubmixCapture(
                    rec, { openSubmix(StringBuilder()) }, r, FRAMES * 2,
                    cFailInt, cDrop, cBlkInt, cZeroInt, cReopen, w.kejadian, { w.aktif > 0 }
                ) { fail(it) }
                log.appendLine("       satpam berakal aktif: sambung ulang hanya bila ada kejadian pemutar lalu hening")
            }
            if (bcUid >= 0) {
                log.appendLine("PERHATIAN: mode Submix tidak bisa mengecualikan aplikasi siaran; suaranya bisa ikut masuk master.")
            }
        }

        // Input 2 (mic) dibuat setelah policy aktif; gagal = senyap, tidak membatalkan semuanya
        var ringM: ShortRing? = null
        if (!micOn) {
            log.appendLine("--     Input 2 (mic) DIMATIKAN (mode uji): master hanya berisi Input 1")
        } else if (micMode == 0) {
            val r = ShortRing(FRAMES * 8)
            ringM = r
            appMic = r
            log.appendLine("OK     Input 2 (mic): menunggu kiriman dari aplikasi (mic diambil di aplikasi ini)")
        } else {
            try {
                val rec = openMicBest(micId, audio, log)
                val r = ShortRing(FRAMES * 8)
                ringM = r
                capMic = CaptureThread("mic", rec, r, FRAMES, cFailMic, cDrop, cBlkMic, cZeroMic) { fail(it) }
                log.appendLine("OK     Input 2 (mic): ${if (micId == 0) "mic default" else "#$micId"}")
            } catch (e: Throwable) {
                log.appendLine("GAGAL  Input 2 (mic) -> ${unwrap(e)}  (diganti senyap)")
            }
        }

        val t = track!!
        val fi = ringI?.let { Feeder(it, FRAMES * 2) }
        val fm = ringM?.let { Feeder(it, FRAMES) }
        playing = true
        capInt?.start()
        capMic?.start()
        mon?.start()
        thread = Thread { mixLoop(t, fi, fm) }.also { it.start() }

        log.appendLine("OK     6. MASTER stereo berjalan: Input 1 internal ${pInt}% + Input 2 mic ${pMic}%" +
            if (limOn) ", limiter AKTIF" else ", limiter mati")
        if (bcUid >= 0 && capMode == 0) {
            log.appendLine("OK     Aplikasi siaran (uid $bcUid): suaranya TIDAK masuk master; aplikasi itu menerima master lewat jalur mic.")
        }
        log.appendLine()
        log.appendLine("Sekarang buka aplikasi siaran / perekam dan mulai. Tekan Stop setelah selesai.")
        return log.toString()
    }

    private fun mixLoop(t: AudioTrack, fi: Feeder?, fm: Feeder?) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        val ibuf = ShortArray(FRAMES * 2)
        val mbuf = ShortArray(FRAMES)
        val out = ShortArray(FRAMES * 2)
        val rel = (1.0 - exp(-1.0 / (0.2 * SR))).toFloat() // lepas ~200 ms
        val minOp = IntBinaryOperator { x, y -> if (x < y) x else y }
        val maxOp = IntBinaryOperator { x, y -> if (x > y) x else y }
        var gi = volInt
        var gm = volMic
        var lim = 1f
        var blk = 0
        var baseUr = 0
        try {
            while (playing) {
                if (fi == null || !fi.pull(ibuf, cIntEmpty, cDrop)) java.util.Arrays.fill(ibuf, 0.toShort())
                if (fm == null || !fm.pull(mbuf, cMicEmpty, cDrop)) java.util.Arrays.fill(mbuf, 0.toShort())

                val on = limOn
                val di = (volInt - gi) / FRAMES // volume berubah halus sepanjang blok
                val dm = (volMic - gm) / FRAMES
                var p1 = 0f; var p1g = 0f; var p2 = 0f; var p2g = 0f
                var pl = 0f; var pr = 0f; var gmin = 1f

                for (i in 0 until FRAMES) {
                    gi += di
                    gm += dm
                    val a = ibuf[2 * i].toFloat()
                    val b = ibuf[2 * i + 1].toFloat()
                    val m = mbuf[i].toFloat()
                    val ia = a * gi
                    val ib = b * gi
                    val mm = m * gm
                    p1 = max(p1, max(abs(a), abs(b)))
                    p1g = max(p1g, max(abs(ia), abs(ib)))
                    p2 = max(p2, abs(m))
                    p2g = max(p2g, abs(mm))
                    var l = ia + mm
                    var r = ib + mm
                    if (on) {
                        val pk = max(abs(l), abs(r))
                        val need = if (pk > CEIL) CEIL / pk else 1f
                        lim += (need - lim) * (if (need < lim) ATT else rel)
                        l *= lim
                        r *= lim
                    } else {
                        lim = 1f
                    }
                    if (lim < gmin) gmin = lim
                    pl = max(pl, abs(l))
                    pr = max(pr, abs(r))
                    out[2 * i] = clip16(l)
                    out[2 * i + 1] = clip16(r)
                }

                lv[0].accumulateAndGet(p1.toInt(), maxOp)
                lv[1].accumulateAndGet(p1g.toInt(), maxOp)
                lv[2].accumulateAndGet(p2.toInt(), maxOp)
                lv[3].accumulateAndGet(p2g.toInt(), maxOp)
                lv[4].accumulateAndGet(pl.toInt(), maxOp)
                lv[5].accumulateAndGet(pr.toInt(), maxOp)
                grMin.accumulateAndGet((gmin * 1000f).toInt(), minOp)

                val m0 = mon
                if (m0 != null && !m0.ring.writeAll(out, out.size)) cDrop.incrementAndGet()
                siar?.push(out, out.size)

                val w = t.write(out, 0, out.size)
                if (w < 0) {
                    fail("AudioTrack.write error $w")
                    break
                }
                blk++
                if (blk == 25) baseUr = t.underrunCount
                if (blk > 25) cUnder.set(t.underrunCount - baseUr)
            }
        } catch (e: Throwable) {
            fail("mixer berhenti: $e")
        } finally {
            playing = false
            // berhenti sendiri (error) -> lepas policy supaya mic aplikasi lain kembali normal
            teardown()
        }
    }

    private fun bukaFileSiar(): File {
        val nama = "siar-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".wav"
        for (d in listOf("/sdcard/Download/DbxPoc", "/data/local/tmp")) {
            val dir = File(d)
            if (dir.isDirectory || dir.mkdirs()) {
                val f = File(dir, nama)
                try {
                    if (f.createNewFile() || f.exists()) return f
                } catch (e: Throwable) {
                    // coba lokasi berikutnya
                }
            }
        }
        throw IllegalStateException("tidak bisa membuat file di /sdcard/Download/DbxPoc maupun /data/local/tmp")
    }

    private fun mulaiSiar(): String = synchronized(cmdLock) {
        if (!playing) return "Mix belum berjalan. Tekan Mulai mix dulu, lalu rekam."
        if (siar != null) return "Rekam siar sudah berjalan."
        return try {
            val f = bukaFileSiar()
            val s = SiarRecorder(f)
            s.start()
            siar = s
            "Rekam OUT SIAR dimulai (master setelah limiter, stereo 48 kHz 16-bit).\nFile: ${f.absolutePath}"
        } catch (e: Throwable) {
            "Rekam siar gagal: ${unwrap(e)}"
        }
    }

    private fun stopSiar(): String = synchronized(cmdLock) {
        val s = siar ?: return "Rekam siar tidak berjalan."
        siar = null
        return s.stop()
    }

    private fun unregister(am: AudioManager?) {
        val p = policy ?: return
        val polCls = Class.forName("android.media.audiopolicy.AudioPolicy")
        val a = am ?: ctx?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: throw IllegalStateException("tidak ada AudioManager")
        AudioManager::class.java.getMethod("unregisterAudioPolicy", polCls).invoke(a, p)
    }

    private fun teardown(): String = synchronized(tearLock) {
        val am = ctx?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        capInt?.stopAndRelease()
        capInt = null
        capMic?.stopAndRelease()
        capMic = null
        mon?.stopAndRelease()
        mon = null
        watch?.berhenti()
        watch = null
        val sr0 = siar
        siar = null
        sr0?.stop()
        runCatching { track?.stop() }
        runCatching { track?.release() }
        track = null
        var res = "tidak ada policy aktif."
        if (policy != null) {
            val r = runCatching { unregister(am) }
            res = if (r.isSuccess) "policy dilepas."
            else "unregister gagal: ${r.exceptionOrNull()?.let { unwrap(it) }}"
        }
        policy = null
        mix = null
        capMix = null
        appMic = null
        return res
    }

    private fun stopMix(): String = synchronized(cmdLock) {
        playing = false
        runCatching { thread?.join(3000) }
        val res = teardown()
        thread = null
        lastMsg = ""
        return "Berhenti, $res"
    }
}
