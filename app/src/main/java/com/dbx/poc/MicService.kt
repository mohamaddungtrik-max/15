/*
 * Copyright (c) 2026 Banjarmadu. All rights reserved.
 */

package com.dbx.poc

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import android.os.Process

/**
 * Mic diambil DI DALAM aplikasi (layanan foreground bertipe microphone), lalu dikirim ke mixer
 * di proses Shizuku (code 8, satu arah). Mic yang dibuka dari proses shell disenyapkan sistem;
 * mic milik aplikasi yang sedang tampil tidak (cara yang sama dengan DbxComp).
 */
class MicService : Service() {

    companion object {
        const val EXTRA_DEVICE = "dev"

        /** Binder service mixer di proses Shizuku; diisi MainActivity sebelum layanan ini dijalankan. */
        @Volatile var target: IBinder? = null

        @Volatile var info: String = ""
    }

    @Volatile private var run = false
    private var rec: AudioRecord? = null
    private var th: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        startFg()
        stopWork()
        val err = begin(intent.getIntExtra(EXTRA_DEVICE, 0))
        if (err != null) {
            info = err
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startFg() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("dbxpoc_mic", "Mic untuk soundcard virtual", NotificationManager.IMPORTANCE_LOW)
        )
        val n = Notification.Builder(this, "dbxpoc_mic")
            .setContentTitle("DBX PoC")
            .setContentText("Mic dikirim ke soundcard virtual")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(5, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(5, n)
        }
    }

    private fun begin(deviceId: Int): String? {
        val minBuf = AudioRecord.getMinBufferSize(
            SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        // VOICE_PERFORMANCE (10) tidak ikut dialihkan aturan policy kita -> tidak ada umpan balik.
        val src = if (Build.VERSION.SDK_INT >= 29) 10 else 0
        val r = try {
            AudioRecord.Builder()
                .setAudioSource(src)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SR)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf, FRAMES * 2 * 2))
                .build()
        } catch (e: Throwable) {
            return "Mic aplikasi gagal dibuat: $e"
        }
        try {
            if (r.state != AudioRecord.STATE_INITIALIZED) {
                r.release()
                return "Mic aplikasi tidak siap (izin mikrofon?)"
            }
            if (deviceId != 0) {
                val am = getSystemService(AudioManager::class.java)
                val dev = am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.id == deviceId }
                if (dev != null) r.setPreferredDevice(dev)
            }
            r.startRecording()
            if (r.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                r.release()
                return "Mic aplikasi: startRecording tidak berjalan"
            }
        } catch (e: Throwable) {
            runCatching { r.release() }
            return "Mic aplikasi gagal: $e"
        }
        rec = r
        run = true
        info = "mic aplikasi berjalan"
        th = Thread { loop(r) }.also { it.start() }
        return null
    }

    private fun loop(r: AudioRecord) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        val b = ShortArray(FRAMES)
        val bytes = ByteArray(FRAMES * 2)
        var bad = 0
        var fails = 0
        while (run) {
            var off = 0
            while (run && off < FRAMES) {
                val n = r.read(b, off, FRAMES - off)
                if (n > 0) {
                    off += n
                    bad = 0
                } else if (n == 0) {
                    Thread.sleep(2)
                } else {
                    bad++
                    if (bad > 100) {
                        info = "mic aplikasi mati (kode $n)"
                        run = false
                        break
                    }
                    Thread.sleep(10)
                }
            }
            if (!run || off < FRAMES) break
            for (i in 0 until FRAMES) {
                val v = b[i].toInt()
                bytes[2 * i] = (v and 0xFF).toByte()
                bytes[2 * i + 1] = (v shr 8).toByte()
            }
            val t = target
            if (t == null) {
                info = "mixer belum tersambung"
                continue
            }
            val d = Parcel.obtain()
            try {
                d.writeByteArray(bytes)
                t.transact(8, d, null, IBinder.FLAG_ONEWAY)
                fails = 0
            } catch (e: Throwable) {
                fails++
                if (fails > 50) {
                    info = "mixer tidak terjangkau, mic aplikasi berhenti"
                    run = false
                }
            } finally {
                d.recycle()
            }
        }
        runCatching { r.stop() }
    }

    private fun stopWork() {
        run = false
        runCatching { th?.join(1000) }
        runCatching { rec?.release() }
        rec = null
        th = null
    }

    override fun onDestroy() {
        stopWork()
        super.onDestroy()
    }
}
