/*
 * Copyright (c) 2026 Banjarmadu. All rights reserved.
 */

package com.dbx.poc

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.view.Gravity
import android.view.KeyEvent
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.log10
import kotlin.math.pow
import rikka.shizuku.Shizuku

class MainActivity : Activity() {

    private lateinit var tv: TextView
    private lateinit var tvState: TextView
    private lateinit var tvStat: TextView
    private lateinit var spMic: Spinner
    private lateinit var spApp: Spinner
    private lateinit var sbInt: SeekBar
    private lateinit var sbMic: SeekBar
    private lateinit var tvInt: TextView
    private lateinit var tvMic: TextView
    private lateinit var cbLim: CheckBox
    private lateinit var cbMic: CheckBox
    private lateinit var cbAll: CheckBox
    private lateinit var spCap: Spinner
    private lateinit var spMicSrc: Spinner
    private lateinit var spMon: Spinner
    private lateinit var cbMon: CheckBox
    private lateinit var sbMon: SeekBar
    private lateinit var tvMon: TextView
    @Volatile private var outerOn = false
    @Volatile private var micActive = false
    private lateinit var prefs: SharedPreferences

    // lampu: 0 in1 masuk, 1 in1 setelah volume, 2 in2 masuk, 3 in2 setelah volume,
    //        4 master L, 5 master R, 6 tekanan limiter
    private lateinit var lamps: Array<LedLamp>
    private lateinit var lampTv: Array<TextView>
    private val hold = FloatArray(7) { -100f }

    private val reqCode = 100
    @Volatile private var remote: IBinder? = null
    @Volatile private var pending: Int? = null
    @Volatile private var binding = false
    @Volatile private var inflight = false
    @Volatile private var onScreen = false

    private val ui = Handler(Looper.getMainLooper())
    private val cmdExec = Executors.newSingleThreadExecutor()
    private val pollExec = Executors.newSingleThreadExecutor()

    // (label, id perangkat)  id 0 = mic default
    private var opsi: List<Pair<String, Int>> = emptyList()

    // (label, id perangkat keluaran)  id 0 = default sistem
    private var opsiOut: List<Pair<String, Int>> = emptyList()

    // (label, nama paket)  paket null = tidak ada aplikasi siaran
    private var appOpsi: List<Pair<String, String?>> = emptyList()

    // dikirim ke service saat code 2: idMic, vol internal %, vol mic %, uid siaran, limiter
    // + micAktif, semuaJenisSuara, caraTangkap (0 policy, 1 submix), sumberMic (0 aplikasi, 1 proses Shizuku)
    // + monitorAktif, idKeluaran, volMonitor %
    @Volatile private var cfg = intArrayOf(0, 100, 100, -1, 1, 1, 1, 0, 0, 0, 0, 100)

    private val permListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == reqCode) {
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    say("Izin Shizuku diberikan.")
                    bind()
                } else {
                    say("Izin Shizuku ditolak.")
                }
            }
        }

    private val receivedListener = Shizuku.OnBinderReceivedListener { autoConnect() }

    private val deadListener = Shizuku.OnBinderDeadListener {
        remote = null
        binding = false
        say("Shizuku berhenti. Hidupkan lagi lalu buka ulang app ini.")
    }

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            binding = false
            if (binder == null || !binder.pingBinder()) {
                say("Binder tidak valid.")
                return
            }
            remote = binder
            val p = pending
            pending = null
            if (p != null) panggil(p)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            remote = null
            binding = false
            say("Service terputus.")
        }

        override fun onBindingDied(name: ComponentName?) {
            remote = null
            binding = false
            say("Service mati. Tekan salah satu tombol untuk menyambung lagi.")
        }
    }

    private fun namaTipe(t: Int): String = when (t) {
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "mic HP"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "USB"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB headset"
        AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB aksesori"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "headset kabel"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "bluetooth"
        else -> "tipe $t"
    }

    private fun muatOpsi(posMic: Int) {
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        val l = mutableListOf(Pair("Default (sistem memilih)", 0))
        // bukan mikrofon sungguhan: tidak ditampilkan supaya tidak salah pilih
        val bukanMic = setOf(
            AudioDeviceInfo.TYPE_FM_TUNER, AudioDeviceInfo.TYPE_TV_TUNER,
            AudioDeviceInfo.TYPE_TELEPHONY, AudioDeviceInfo.TYPE_BUS,
            AudioDeviceInfo.TYPE_REMOTE_SUBMIX
        )
        for (d in am.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
            if (d.type in bukanMic) continue
            l.add(Pair("${d.productName} [${namaTipe(d.type)}] #${d.id}", d.id))
        }
        opsi = l
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, l.map { it.first })
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spMic.adapter = adapter
        spMic.setSelection(posMic.coerceIn(0, l.size - 1))
    }

    private fun namaTipeOut(t: Int): String = when (t) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "speaker HP"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "earpiece"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "headphone kabel"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "headset kabel"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "bluetooth A2DP"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "bluetooth SCO"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "USB"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB headset"
        else -> "tipe $t"
    }

    private fun muatOut(pos: Int) {
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        val l = mutableListOf(Pair("Default (sistem memilih; headset bila terpasang)", 0))
        val bukan = setOf(
            AudioDeviceInfo.TYPE_TELEPHONY, AudioDeviceInfo.TYPE_BUS,
            AudioDeviceInfo.TYPE_REMOTE_SUBMIX, AudioDeviceInfo.TYPE_FM
        )
        for (d in am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (d.type in bukan) continue
            l.add(Pair("${d.productName} [${namaTipeOut(d.type)}] #${d.id}", d.id))
        }
        opsiOut = l
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, l.map { it.first })
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spMon.adapter = adapter
        spMon.setSelection(pos.coerceIn(0, l.size - 1))
    }

    private fun pctKeDb(p: Int): Float =
        if (p <= 0) -90f else (20f * log10(p / 100f)).coerceAtMost(0f)

    private fun dbKePct(db: Float): Int =
        if (db <= -89f) 0 else (100f * 10f.pow(db / 20f)).toInt().coerceIn(0, 100)

    private fun muatApp(pilihPkg: String?) {
        val pm = packageManager
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val daftar = pm.queryIntentActivities(i, 0)
            .map { Pair(it.loadLabel(pm).toString(), it.activityInfo.packageName) }
            .filter { it.second != packageName }
            .distinctBy { it.second }
            .sortedBy { it.first.lowercase() }
        val l = mutableListOf<Pair<String, String?>>(Pair("Tidak ada (master ke semua aplikasi)", null))
        l.addAll(daftar)
        appOpsi = l
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, l.map { it.first })
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spApp.adapter = adapter
        val pos = l.indexOfFirst { it.second == pilihPkg }
        spApp.setSelection(if (pos >= 0) pos else 0)
    }

    private fun pasangVolume(sb: SeekBar, tvLabel: TextView, nama: String, awal: Int) {
        sb.max = 200
        sb.progress = awal
        tvLabel.text = "$nama: $awal%"
        sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, progress: Int, fromUser: Boolean) {
                tvLabel.text = "$nama: $progress%"
                kirimLive()
            }

            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
    }

    private fun versiApp(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    } catch (e: Throwable) {
        "?"
    }

    @Suppress("DEPRECATION")
    private fun kodeVersi(): Int = try {
        val pi = packageManager.getPackageInfo(packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode.toInt() else pi.versionCode
    } catch (e: Throwable) {
        1
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("dbx", Context.MODE_PRIVATE)

        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
        }
        fun tombol(teks: String, aksi: () -> Unit) = Button(this).apply {
            text = teks
            setOnClickListener { aksi() }
        }
        fun label(teks: String, tebal: Boolean = false) = TextView(this).apply {
            text = teks
            if (tebal) setTypeface(typeface, Typeface.BOLD)
        }

        lamps = Array(7) { LedLamp(this) }
        lampTv = Array(7) {
            TextView(this).apply {
                textSize = 11f
                gravity = Gravity.CENTER
                text = "—"
            }
        }

        fun baris(vararg item: Pair<Int, String>): LinearLayout {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for ((idx, cap) in item) {
                val box = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                }
                box.addView(lamps[idx])
                box.addView(lampTv[idx])
                box.addView(TextView(this).apply {
                    text = cap
                    textSize = 11f
                    gravity = Gravity.CENTER
                })
                row.addView(box, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
            return row
        }

        spMic = Spinner(this)
        spApp = Spinner(this)
        sbInt = SeekBar(this)
        sbMic = SeekBar(this)
        tvInt = TextView(this)
        tvMic = TextView(this)
        cbLim = CheckBox(this).apply {
            text = "Limiter master (cegah suara pecah)"
            isChecked = prefs.getBoolean("lim", true)
            setOnCheckedChangeListener { _, _ -> kirimLive() }
        }
        cbMic = CheckBox(this).apply {
            text = "Input 2 (mic) aktif  (matikan untuk uji)"
            isChecked = prefs.getBoolean("mic", true)
        }
        cbAll = CheckBox(this).apply {
            text = "Tangkap SEMUA jenis suara (bukan hanya musik/game)"
            isChecked = prefs.getBoolean("all", true)
        }
        spCap = Spinner(this)
        val capAdapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_item,
            listOf(
                "Cara tangkap: Policy (bisa kecualikan aplikasi siaran)",
                "Cara tangkap: Submix (hampir semua aplikasi, cara DbxComp)"
            )
        )
        capAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spCap.adapter = capAdapter
        spCap.setSelection(prefs.getInt("cap", 0).coerceIn(0, 1))
        spMicSrc = Spinner(this)
        val msAdapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_item,
            listOf(
                "Sumber mic: diambil di aplikasi (disarankan)",
                "Sumber mic: dibuka di proses Shizuku (lama, biasanya senyap)"
            )
        )
        msAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spMicSrc.adapter = msAdapter
        spMicSrc.setSelection(prefs.getInt("msrc", 0).coerceIn(0, 1))
        spMon = Spinner(this)
        cbMon = CheckBox(this).apply {
            text = "Monitor aktif: dengar master di headset (hanya mode Policy)"
            isChecked = prefs.getBoolean("mon", false)
        }
        sbMon = SeekBar(this)
        tvMon = TextView(this)
        muatOpsi(0)
        muatOut(0)
        muatApp(prefs.getString("bc", null))
        pasangVolume(sbInt, tvInt, "Volume internal", prefs.getInt("vi", 100))
        pasangVolume(sbMic, tvMic, "Volume mic", prefs.getInt("vm", 100))
        sbMon.max = 200
        sbMon.progress = prefs.getInt("vmon", 100)
        tvMon.text = "Volume monitor: ${sbMon.progress}%"
        sbMon.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, progress: Int, fromUser: Boolean) {
                tvMon.text = "Volume monitor: $progress%"
                OuterVolume.sync(pctKeDb(progress))
                kirimLive()
            }

            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })

        tvState = TextView(this).apply {
            setTypeface(typeface, Typeface.BOLD)
            text = "○ BERHENTI"
        }
        tvStat = TextView(this).apply { textSize = 11f }
        tv = TextView(this).apply {
            setTextIsSelectable(true)
            textSize = 13f
            text = "Pastikan Shizuku berjalan, atur volume tiap input, lalu mulai."
        }

        root.addView(label("DBX PoC v${versiApp()}  © 2026 Banjarmadu"))
        root.addView(tvState)

        root.addView(label("Input 1: Audio internal (stereo, dari aplikasi yang diputar)", true))
        root.addView(spCap)
        root.addView(cbAll)
        root.addView(baris(Pair(0, "masuk"), Pair(1, "setelah volume")))
        root.addView(tvInt)
        root.addView(sbInt)

        root.addView(label("Input 2: Mic", true))
        root.addView(cbMic)
        root.addView(spMicSrc)
        root.addView(spMic)
        root.addView(baris(Pair(2, "masuk"), Pair(3, "setelah volume")))
        root.addView(tvMic)
        root.addView(sbMic)

        root.addView(label("Aplikasi siaran (broadcast)", true))
        root.addView(spApp)
        root.addView(label("Suara aplikasi ini dicegah masuk ke master, tetapi ia tetap menerima master lewat jalur mic."))

        root.addView(label("Monitor (dengar master di headset)", true))
        root.addView(cbMon)
        root.addView(spMon)
        root.addView(tvMon)
        root.addView(sbMon)
        root.addView(label("Tombol volume HP mengatur volume monitor saja (volume luar), bukan volume sistem."))

        root.addView(label("MASTER (stereo L/R)", true))
        root.addView(cbLim)
        root.addView(baris(Pair(4, "master L"), Pair(5, "master R"), Pair(6, "limiter menekan (dB)")))

        root.addView(tombol("Segarkan daftar input & aplikasi") {
            muatOpsi(spMic.selectedItemPosition)
            muatOut(spMon.selectedItemPosition)
            muatApp(appOpsi.getOrNull(spApp.selectedItemPosition)?.second)
            say("Daftar diperbarui (${opsi.size - 1} perangkat input, ${appOpsi.size - 1} aplikasi).")
        })
        root.addView(tombol("Tahap 1: cek") { minta(1) })
        root.addView(tombol("Tahap 2: mulai mix") { mulai() })
        root.addView(tombol("Stop") { minta(3) })
        root.addView(tombol("Rekam OUT SIAR (WAV): MULAI") { minta(9) })
        root.addView(tombol("Rekam OUT SIAR (WAV): BERHENTI") { minta(10) })
        root.addView(tombol("Diagnosa: pemutar & perekam aktif") { minta(6) })
        root.addView(tombol("Tes mic (tekan Stop dulu)") { tesMic() })
        root.addView(tvStat)
        root.addView(tv)

        val sv = ScrollView(this)
        sv.addView(root)
        setContentView(sv)

        Shizuku.addRequestPermissionResultListener(permListener)
        Shizuku.addBinderReceivedListenerSticky(receivedListener)
        Shizuku.addBinderDeadListener(deadListener)
        tampilLampu(false, IntArray(7))
    }

    override fun onResume() {
        super.onResume()
        onScreen = true
        autoConnect()
        ui.post(pollTask)
    }

    override fun onPause() {
        onScreen = false
        ui.removeCallbacks(pollTask)
        prefs.edit()
            .putInt("vi", sbInt.progress)
            .putInt("vm", sbMic.progress)
            .putBoolean("lim", cbLim.isChecked)
            .putBoolean("mic", cbMic.isChecked)
            .putBoolean("all", cbAll.isChecked)
            .putInt("cap", spCap.selectedItemPosition)
            .putInt("msrc", spMicSrc.selectedItemPosition)
            .putBoolean("mon", cbMon.isChecked)
            .putInt("vmon", sbMon.progress)
            .putString("bc", appOpsi.getOrNull(spApp.selectedItemPosition)?.second)
            .apply()
        super.onPause()
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(permListener)
        Shizuku.removeBinderReceivedListener(receivedListener)
        Shizuku.removeBinderDeadListener(deadListener)
        // service di proses Shizuku (daemon) sengaja dibiarkan jalan; mix tetap hidup sampai Stop
        OuterVolume.stop()
        cmdExec.shutdown()
        pollExec.shutdown()
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (outerOn && keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            OuterVolume.adjust(1)
            return true
        }
        if (outerOn && keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            OuterVolume.adjust(-1)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun say(s: String) {
        runOnUiThread { tv.text = s }
    }

    private fun autoConnect() {
        try {
            if (Shizuku.pingBinder() &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED &&
                remote == null && !binding
            ) bind()
        } catch (e: Throwable) {
            // Shizuku belum siap
        }
    }

    // ------------------------------------------------------------ lampu & status

    private val pollTask = object : Runnable {
        override fun run() {
            if (!onScreen) return
            val b = remote
            if (b != null && !inflight) {
                inflight = true
                pollExec.execute {
                    try {
                        ambilStatus(b)
                    } finally {
                        inflight = false
                    }
                }
            }
            ui.postDelayed(this, 40)
        }
    }

    private fun ambilStatus(b: IBinder) {
        val d = Parcel.obtain()
        val r = Parcel.obtain()
        try {
            b.transact(5, d, r, 0)
            r.readException()
            val running = r.readInt() != 0
            val lv = IntArray(7) { r.readInt() } // 6 puncak + gain limiter terendah (x1000)
            // underrun, int kosong, mic kosong, dibuang, gagal int, gagal mic, buffer track,
            // blok internal, nol internal, blok mic, nol mic
            val st = IntArray(17) { r.readInt() }
            val msg = r.readString() ?: ""
            runOnUiThread {
                tampilLampu(running, lv)
                tampilStatus(running, st, msg)
            }
        } catch (e: Throwable) {
            // service belum siap / terputus; ditangani listener
        } finally {
            d.recycle()
            r.recycle()
        }
    }

    private fun tampilLampu(running: Boolean, lv: IntArray) {
        for (i in 0 until 6) {
            val nv = if (running) peakToDb(lv[i]) else -100f
            hold[i] = if (nv >= hold[i]) nv else maxOf(nv, hold[i] - 1.2f) // turun pelan ~30 dB/detik
            lamps[i].set(ledColorPeak(hold[i]), ledGlowPeak(hold[i]))
            lampTv[i].text = if (hold[i] <= -90f) "—" else String.format(Locale.US, "%.1f dB", hold[i])
        }
        val g = lv[6].coerceIn(1, 1000) / 1000f
        val gr = if (running) -20f * log10(g) else 0f
        hold[6] = if (gr >= hold[6]) gr else maxOf(gr, hold[6] - 0.25f)
        if (hold[6] < 0f) hold[6] = 0f
        lamps[6].set(ledColorGr(hold[6]), (hold[6] / 6f).coerceIn(0f, 1f))
        lampTv[6].text = if (hold[6] < 0.05f) "0.0" else String.format(Locale.US, "%.1f", hold[6])
    }

    private fun stopMicService() {
        micActive = false
        runOnUiThread { stopService(Intent(this, MicService::class.java)) }
    }

    private fun tampilStatus(running: Boolean, st: IntArray, msg: String) {
        if (!running && micActive) stopMicService()
        tvState.text = (if (running) "● BERJALAN" else "○ BERHENTI") +
            (if (msg.isNotBlank()) "  ·  $msg" else "")
        val ms = if (st[6] > 0) st[6] * 1000 / SR else 0
        tvStat.text = "underrun track: ${st[0]}  ·  internal putus: ${st[1]}  ·  mic putus: ${st[2]}" +
            "  ·  dibuang: ${st[3]}  ·  read gagal: ${st[4]}/${st[5]}  ·  buffer track: $ms ms" +
            "\nmic: blok ${st[9]} (nol-murni ${st[10]})  ·  internal: blok ${st[7]} (nol-murni ${st[8]})" +
            "\nsatpam: sambung ulang ${st[14]}x  ·  " +
            (if (st[15] == 1) "monitor: aktif (kosong ${st[16]})" else "monitor: mati") +
            (if (st[11] == 1) "  ·  ● REKAM SIAR ${st[12]} dtk (terbuang ${st[13]})" else "") +
            (if (MicService.info.isNotEmpty()) "\nmic aplikasi: ${MicService.info}" else "")
    }

    // ------------------------------------------------------------ perintah

    private fun bangunCfg(): Boolean {
        val m = opsi.getOrNull(spMic.selectedItemPosition)
        if (m == null) {
            say("Pilihan belum siap.")
            return false
        }
        var uid = -1
        val pkg = appOpsi.getOrNull(spApp.selectedItemPosition)?.second
        if (pkg != null) {
            uid = try {
                packageManager.getApplicationInfo(pkg, 0).uid
            } catch (e: Throwable) {
                say("Aplikasi siaran tidak ditemukan: $pkg")
                return false
            }
        }
        cfg = intArrayOf(
            m.second, sbInt.progress, sbMic.progress, uid,
            if (cbLim.isChecked) 1 else 0,
            if (cbMic.isChecked) 1 else 0,
            if (cbAll.isChecked) 1 else 0,
            spCap.selectedItemPosition,
            spMicSrc.selectedItemPosition,
            if (cbMon.isChecked) 1 else 0,
            opsiOut.getOrNull(spMon.selectedItemPosition)?.second ?: 0,
            sbMon.progress
        )
        return true
    }

    private fun mulai() {
        if (!bangunCfg()) return
        val c = cfg
        if (c[5] != 0 && c[8] == 0 &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 200)
            say("Izinkan mikrofon untuk DBX PoC, lalu tekan Mulai lagi.")
            return
        }
        minta(2)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 200) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                say("Izin mikrofon diberikan. Tekan Mulai lagi.")
            } else {
                say("Izin mikrofon ditolak. Tanpa izin ini mic tidak bisa dipakai.")
            }
        }
    }

    private fun tesMic() {
        if (bangunCfg()) minta(7)
    }

    /** Ubah volume / limiter saat mix berjalan (tanpa menimpa teks status). */
    private fun kirimLive() {
        val b = remote ?: return
        val vi = sbInt.progress
        val vm = sbMic.progress
        val lim = if (cbLim.isChecked) 1 else 0
        val vmon = sbMon.progress
        pollExec.execute {
            val d = Parcel.obtain()
            val r = Parcel.obtain()
            try {
                d.writeInt(vi)
                d.writeInt(vm)
                d.writeInt(lim)
                d.writeInt(vmon)
                b.transact(4, d, r, 0)
            } catch (e: Throwable) {
                // abaikan: service mungkin belum jalan
            } finally {
                d.recycle()
                r.recycle()
            }
        }
    }

    private fun minta(code: Int) {
        if (!Shizuku.pingBinder()) {
            say("Shizuku belum berjalan. Buka app Shizuku dan start dulu.")
            return
        }
        pending = code
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            say("Meminta izin Shizuku...")
            Shizuku.requestPermission(reqCode)
            return
        }
        if (remote != null) {
            val p = pending
            pending = null
            if (p != null) panggil(p)
        } else {
            bind()
        }
    }

    private fun panggil(code: Int) {
        val b = remote ?: return
        say("Menjalankan...")
        val c = cfg
        cmdExec.execute {
            val d = Parcel.obtain()
            val r = Parcel.obtain()
            try {
                if (code == 2) for (v in c) d.writeInt(v)
                if (code == 7) d.writeInt(c[0])
                b.transact(code, d, r, 0)
                r.readException()
                val hasil = r.readString() ?: "(kosong)"
                say(hasil)
                if (code == 2 && c[5] != 0 && c[8] == 0 && hasil.contains("MASTER stereo berjalan")) {
                    MicService.target = b
                    MicService.info = ""
                    val i = Intent(this, MicService::class.java).putExtra(MicService.EXTRA_DEVICE, c[0])
                    micActive = true
                    runOnUiThread { startForegroundService(i) }
                }
                if (code == 2 && hasil.contains("OK     5a. monitor")) {
                    outerOn = true
                    runOnUiThread {
                        OuterVolume.onChanged = { db -> sbMon.progress = dbKePct(db) }
                        OuterVolume.start(applicationContext, pctKeDb(sbMon.progress))
                    }
                }
                if (code == 3) {
                    stopMicService()
                    outerOn = false
                    runOnUiThread { OuterVolume.stop() }
                }
            } catch (e: Throwable) {
                say("Error transact: $e")
            } finally {
                d.recycle()
                r.recycle()
            }
        }
    }

    private fun bind() {
        if (binding) return
        binding = true
        say("Menyambung ke service di proses Shizuku...")
        // daemon: mix tetap jalan walau app ini ditutup/dimatikan sistem; versi ikut versionCode
        val args = Shizuku.UserServiceArgs(
            ComponentName(packageName, ProbeService::class.java.name)
        )
            .daemon(true)
            .processNameSuffix("probe")
            .debuggable(false)
            .version(kodeVersi())
        try {
            Shizuku.bindUserService(args, conn)
        } catch (e: Throwable) {
            binding = false
            say("Gagal bind: $e")
        }
    }
}
