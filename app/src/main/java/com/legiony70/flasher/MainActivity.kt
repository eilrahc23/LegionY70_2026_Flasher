package com.legiony70.flasher

import android.Manifest
import android.app.PendingIntent
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.view.WindowManager
import android.provider.Settings
import android.text.method.ScrollingMovementMethod
import android.widget.ArrayAdapter
import android.view.View
import android.widget.CheckBox
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {

    companion object {
        private const val ACTION_USB_PERMISSION = "com.legiony70.flasher.USB_PERMISSION"
    }

    private lateinit var usbManager: UsbManager
    private lateinit var fastboot: FastbootUsbEngine

    private lateinit var tvUsbStatus: TextView
    private lateinit var tvXmlInfo: TextView
    private lateinit var tvProgress: TextView
    private lateinit var tvConsole: TextView
    private lateinit var consoleScrollView: ScrollView
    private lateinit var progressBar: ProgressBar
    private lateinit var spCarrier: Spinner
    private lateinit var spFlashMode: Spinner
    private lateinit var btnStartFlash: Button
    private lateinit var btnCancelTask: Button
    private lateinit var cbSkipMd5: CheckBox
    private lateinit var cbRootAfterFlash: CheckBox
    private lateinit var layoutRootOptions: View
    private lateinit var spRootPartition: Spinner
    private lateinit var btnPickRootImg: Button
    private lateinit var btnPatchInitBoot: Button
    private lateinit var btnFlashInitBoot: Button
    private lateinit var tvRootImgPath: TextView
    private var selectedRootImageFile: File? = null
    private var selectedRootStockUri: Uri? = null
    private val pickRootImageLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            selectedRootStockUri = uri
        val copiedUriImg = File(cacheDir, "picked_stock_init_boot.img")
        try {
            contentResolver.openInputStream(uri)?.use { inp ->
                copiedUriImg.outputStream().use { out -> inp.copyTo(out) }
            }
            if (copiedUriImg.exists() && copiedUriImg.length() > 0L) {
                selectedRootImageFile = copiedUriImg
                appendLog("[ROOT] Cached picked image (${copiedUriImg.length()} bytes) -> ${copiedUriImg.absolutePath}")
            }
        } catch (e: Exception) {
            appendLog("[ROOT] URI copy warning: ${e.message}")
        }
            try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
            uiScope.launch {
                val copied = withContext(Dispatchers.IO) {
                    try {
                        val outFile = File(cacheDir, "post_flash_root.img")
                        contentResolver.openInputStream(uri)?.use { inp -> outFile.outputStream().use { out -> inp.copyTo(out) } }
                        if (outFile.exists() && outFile.length() > 0L) outFile else null
                    } catch (_: Exception) { null }
                }
                if (copied != null) { selectedRootImageFile = copied; tvRootImgPath.text = "Root Image: ${copied.name} (${copied.length() / 1024} KB)"; appendLog("[ROOT] Selected root image: ${copied.absolutePath}") }
                else { appendLog("[ROOT] Failed to read selected .img file.") }
            }
        }
    }

    private var firmwareTreeUri: Uri? = null
    private var localFirmwareDir: File? = null
    private var parsedXml: ParsedFlashXml? = null
    private var activeLogFile: File? = null
    private val cancelDownloadFlag = AtomicBoolean(false)
    private var wakeLock: PowerManager.WakeLock? = null
    private var activeTaskTitle: String? = null
    private var lastNotifUpdateMs: Long = 0L

    private val notifPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ -> }
    private val uiScope = CoroutineScope(Dispatchers.Main + Job())

    private val folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            loadSafFirmwareFolder(uri)
        }
    }

    private val zipPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            extractPickedZip(uri)
        }
    }

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == ACTION_USB_PERMISSION) {
                val dev = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                }
                val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                if (granted && dev != null) {
                    connectDevice(dev)
                } else {
                    appendLog("[WARNING] USB Permission denied by user.")
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val rootView = findViewById<android.view.View>(R.id.rootContainer)
        ViewCompat.setOnApplyWindowInsetsListener(rootView) { v, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(sysBars.left, sysBars.top, sysBars.right, sysBars.bottom)
            insets
        }

        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        fastboot = FastbootUsbEngine(usbManager)

        tvUsbStatus = findViewById(R.id.tvUsbStatus)
        tvXmlInfo = findViewById(R.id.tvXmlInfo)
        tvProgress = findViewById(R.id.tvProgress)
        tvConsole = findViewById(R.id.tvConsole)
        consoleScrollView = findViewById(R.id.consoleScrollView)
        progressBar = findViewById(R.id.progressBar)
        spCarrier = findViewById(R.id.spCarrier)
        spFlashMode = findViewById(R.id.spFlashMode)
        btnStartFlash = findViewById(R.id.btnStartFlash)
        btnCancelTask = findViewById(R.id.btnCancelTask)

        val carriers = listOf(
            "Do Not Change (Default)",
            "retcn (China Retail)",
            "retail (Global Retail)",
            "reteu (Europe)",
            "retin (India)",
            "teleu (Europe Telecom)"
        )
        spCarrier.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, carriers)

        cbSkipMd5 = findViewById(R.id.cbSkipMd5)
        cbRootAfterFlash = findViewById(R.id.cbRootAfterFlash)
        layoutRootOptions = findViewById(R.id.layoutRootOptions)
        spRootPartition = findViewById(R.id.spRootPartition)
        btnPickRootImg = findViewById(R.id.btnPickRootImg)
        btnPatchInitBoot = findViewById(R.id.btnPatchInitBoot)
        btnFlashInitBoot = findViewById(R.id.btnFlashInitBoot)
        tvRootImgPath = findViewById(R.id.tvRootImgPath)

        spFlashMode.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("Flash All (Locked - Full Stock Partitions)"))
        spFlashMode.setSelection(0)
        spFlashMode.isEnabled = false

        spRootPartition.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("init_boot (Android 13+/17 Only)"))
        spRootPartition.isEnabled = false
        spRootPartition.setSelection(0)

        cbSkipMd5.setOnCheckedChangeListener { _, checked ->
            if (checked) {
                appendLog("[MD5] Skip MD5 Check enabled for this session (opt-in).")
            } else {
                appendLog("[MD5] MD5 checksum verification enabled.")
            }
        }

        cbRootAfterFlash.setOnCheckedChangeListener { _, checked ->
            layoutRootOptions.visibility = if (checked) View.VISIBLE else View.GONE
            tvRootImgPath.visibility = if (checked) View.VISIBLE else View.GONE
            appendLog(
                if (checked) "[ROOT] Post-flash root enabled (init_boot only). Select or auto-detect init_boot.img, then Patch or Start Flash."
                else "[ROOT] Post-flash root disabled."
            )
        }

        btnFlashInitBoot.setOnClickListener {
            flashSavedInitBootOnly()
        }

        btnPatchInitBoot.setOnLongClickListener {
            flashSavedInitBootOnly()
            true
        }

        btnPatchInitBoot.setOnClickListener {
        uiScope.launch {
            btnPatchInitBoot.isEnabled = false
            try {
                val rootDir = localFirmwareDir ?: FirmwareDownloadAndZipManager.getFirmwareDir(this@MainActivity)
                val sourceFile: File? = withContext(Dispatchers.IO) {
                    val existing = selectedRootImageFile
                    if (existing != null && existing.exists() && existing.length() > 0L) {
                        existing
                    } else {
                        val direct = File(rootDir, "init_boot.img")
                        if (direct.exists() && direct.length() > 0L) {
                            direct
                        } else {
                            val entry = openFirmwareEntry("init_boot.img")
                            if (entry != null) {
                                val outStock = File(cacheDir, "auto_stock_init_boot.img")
                                entry.first.use { inp -> outStock.outputStream().use { out -> inp.copyTo(out) } }
                                if (outStock.exists() && outStock.length() > 0L) outStock else null
                            } else null
                        }
                    }
                }
                if (sourceFile == null) {
                    appendLog("[ROOT] No init_boot.img found. Select init_boot.img or load firmware first.")
                    return@launch
                }
                appendLog("[ROOT] Patching ${sourceFile.name} (init_boot) with libmagiskboot.so...")
                val res = withContext(Dispatchers.IO) {
                    RootPatcher.patchBootImage(
                        context = this@MainActivity,
                        stockImageUri = Uri.fromFile(sourceFile),
                        targetPartition = RootPatcher.TargetPartition.INIT_BOOT,
                        onLog = { msg -> runOnUiThread { appendLog(msg) } }
                    )
                }
                val outFile = res.outputImg
                if (res.success && outFile != null && outFile.exists()) {
                    val publicDir = File(
                        android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS),
                        "LegionY70_Toolkit"
                    ).apply { mkdirs() }
                    val publicPatched = File(publicDir, "patched_init_boot.img")
                    withContext(Dispatchers.IO) {
                        try {
                            if (outFile.exists() && outFile.length() > 0L) {
                                if (outFile.canonicalPath != publicPatched.canonicalPath) {
                                    outFile.copyTo(publicPatched, overwrite = true)
                                }
                            } else {
                                appendLog("[ROOT] Warning: patched output missing before copy (${outFile.absolutePath})")
                            }
                        } catch (e: Exception) {
                            appendLog("[ROOT] Warning copying patched file: ${e.message}")
                        }
                    }
                    val activePatched = if (publicPatched.exists() && publicPatched.length() > 0L) publicPatched else outFile
                    selectedRootImageFile = activePatched
                    selectedRootStockUri = Uri.fromFile(activePatched)
                    tvRootImgPath.text = "Patched Ready: ${activePatched.name} (${activePatched.length() / 1024} KB)"
                    appendLog("[ROOT] Patch complete -> ${activePatched.absolutePath}")

                    android.app.AlertDialog.Builder(this@MainActivity)
                        .setTitle("Patched init_boot Ready")
                        .setMessage("Saved to: ${activePatched.absolutePath}\n\nChoose next action:")
                        .setPositiveButton("Flash init_boot Only") { _, _ ->
                            uiScope.launch {
                                ensureFastbootdForInitBoot()
                                  appendLog("[ROOT] Flashing ${activePatched.name} directly to init_boot...")
                                val resp = withContext(Dispatchers.IO) {
                                    activePatched.inputStream().use { stream ->
                                        fastboot.flashStream("init_boot", stream, activePatched.length()) { sent, total ->
                                            if (total > 0L) {
                                                val pct = ((sent * 100L) / total).toInt().coerceIn(0, 100)
                                                runOnUiThread { setProgressUi(pct, "Flashing init_boot ($pct%)") }
                                            }
                                        }
                                    }
                                }
                                val ok = resp.success
                                if (ok) {
                                    appendLog("[ROOT] init_boot flashed successfully. Sending reboot...")
                                    withContext(Dispatchers.IO) { fastboot.sendCommand("reboot", 15000) }
                                    appendLog("[ROOT] Standalone init_boot flash complete.")
                                } else {
                                    appendLog("[ROOT] Failed to flash ${activePatched.name} to init_boot (status=${resp.status}, detail=${resp.payload}, info=${resp.infoLines}).")
                                }
                            }
                        }
                        .setNeutralButton("Patch Only (Do Not Flash)") { _, _ ->
                            cbRootAfterFlash.isChecked = false
                            appendLog("[ROOT] Patch-only mode: File kept at ${activePatched.absolutePath} without flashing or queuing.")
                        }
                        .setNegativeButton("Queue for Whole Firmware Flash") { _, _ ->
                            cbRootAfterFlash.isChecked = true
                            appendLog("[ROOT] Queued ${activePatched.name} for Post-Flash Root during START FLASHING FIRMWARE.")
                        }
                        .show()
                } else {
                    appendLog("[ROOT] Patch failed: ${res.logText.lineSequence().lastOrNull { it.isNotBlank() } ?: "Unknown error"}")
                }
            } finally {
                btnPatchInitBoot.isEnabled = true
            }
        }
    }
    btnPickRootImg.setOnClickListener {
            val scanDirs = listOfNotNull(
                localFirmwareDir,
                FirmwareDownloadAndZipManager.getFirmwareDir(this@MainActivity),
                android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS)
            ).distinct()
            val foundImgs = scanDirs.flatMap { dir ->
                dir.walkTopDown().maxDepth(5).filter {
                    it.isFile &&
                    it.extension.equals("img", ignoreCase = true) &&
                    it.name.contains("init_boot", ignoreCase = true)
                }.toList()
            }.distinctBy { it.absolutePath }.sortedBy { it.name }
            if (foundImgs.isNotEmpty()) {
                val labels = (foundImgs.map { "${it.name} (${it.parentFile?.name ?: ""})" } + "Browse with System Picker...").toTypedArray()
                android.app.AlertDialog.Builder(this@MainActivity)
                    .setTitle("Select init_boot Image")
                    .setItems(labels) { _, which ->
                        if (which == foundImgs.size) {
                            pickRootImageLauncher.launch(arrayOf("*/*"))
                        } else {
                            val chosen = foundImgs[which]
                            selectedRootStockUri = Uri.fromFile(chosen)
                            selectedRootImageFile = chosen
                            tvRootImgPath.text = "Selected: ${chosen.name}"
                            appendLog("[ROOT] Selected image: ${chosen.absolutePath}")
                        }
                    }
                    .show()
            } else {
                pickRootImageLauncher.launch(arrayOf("*/*"))
            }
        }

        val filter = IntentFilter(ACTION_USB_PERMISSION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(usbReceiver, filter)
        }

        findViewById<Button>(R.id.btnConnectUsb).setOnClickListener { requestFastbootUsb() }
        findViewById<Button>(R.id.btnPickFirmwareDir).setOnClickListener { folderPicker.launch(null) }
        findViewById<Button>(R.id.btnPickZip).setOnClickListener { ensurePublicDownloadAccess { zipPicker.launch(arrayOf("application/zip", "*/*")) } }
        findViewById<Button>(R.id.btnDownloadFirmware).setOnClickListener { showLolinetDownloaderDialog() }
        findViewById<Button>(R.id.btnApplyCarrier).setOnClickListener { applyCarrierOnly() }
        btnStartFlash.setOnClickListener { startFirmwareFlash() }
        findViewById<Button>(R.id.btnCheckDevice).setOnClickListener { checkDeviceInfo() }
        findViewById<Button>(R.id.btnFixFb).setOnClickListener { runSimpleFastboot("oem fb_mode_clear", "Fix Fastboot Stuck") }
        findViewById<Button>(R.id.btnRebootBl).setOnClickListener { runSimpleFastboot("reboot-bootloader", "Reboot Bootloader") }
        findViewById<Button>(R.id.btnRebootSys).setOnClickListener { runSimpleFastboot("reboot", "Reboot System") }
        findViewById<Button>(R.id.btnUnlockData).setOnClickListener { copyUnlockData() }
        findViewById<Button>(R.id.btnUnlockBl).setOnClickListener { promptUnlockBootloader() }
        findViewById<Button>(R.id.btnMotoUnlockPortal).setOnClickListener { openMotorolaUnlockPortal() }
        findViewById<Button>(R.id.btnRelockBl).setOnClickListener { runSafeRelockCheck() }
        findViewById<Button>(R.id.btnClearLog).setOnClickListener {
            tvConsole.text = ""
            setProgressUi(0, "Status: Idle")
        }
        btnCancelTask.setOnClickListener {
            cancelDownloadFlag.set(true)
            appendLog("[CANCEL] Cancelling active task...")
        }
        findViewById<Button>(R.id.btnOpenToolkitFolder).setOnClickListener { openToolkitFolder() }
        findViewById<Button>(R.id.btnCheckUpdates).setOnClickListener { checkForAppUpdates() }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        appendLog("Legion Y70 (2026) Android Fastboot Toolkit Ready.")
        appendLog("Storage: /Download/LegionY70_Toolkit/ (FIRMWARE & Logs)")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
            appendLog("[ACTION REQUIRED] I-ON ang 'All files access' para ma-save lahat sa Download/LegionY70_Toolkit.")
            ensurePublicDownloadAccess {}
        }
    }

    override fun onDestroy() {
        try { uiScope.coroutineContext.cancelChildren() } catch (_: Exception) {}
        super.onDestroy()
        cancelDownloadFlag.set(true)
        setKeepAwake(false)
        try { unregisterReceiver(usbReceiver) } catch (_: Exception) {}
        fastboot.close()
    }

    private fun setKeepAwake(active: Boolean, taskTitle: String = "Legion Y70 Flasher") {
        runOnUiThread {
            if (active) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
        try {
            if (active) {
                activeTaskTitle = taskTitle
                lastNotifUpdateMs = 0L
                TaskForegroundService.start(this, taskTitle, "Starting...", 0)
                if (wakeLock == null) {
                    val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LegionY70Flasher::ActiveTaskLock")
                }
                if (wakeLock?.isHeld == false) {
                    wakeLock?.acquire(60 * 60 * 1000L)
                }
            } else {
                activeTaskTitle = null
                TaskForegroundService.stop(this)
                if (wakeLock?.isHeld == true) {
                    wakeLock?.release()
                }
            }
        } catch (_: Exception) {}
    }


    private fun flashSavedInitBootOnly() {
        uiScope.launch {
            val savedFile = selectedRootImageFile?.takeIf { it.exists() && it.length() > 0L }
                ?: File(
                    android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS),
                    "LegionY70_Toolkit/patched_init_boot.img"
                ).takeIf { it.exists() && it.length() > 0L }

            if (savedFile == null) {
                appendLog("[ROOT] No saved patched_init_boot.img found. Patch init_boot first.")
                return@launch
            }

            selectedRootImageFile = savedFile
            selectedRootStockUri = Uri.fromFile(savedFile)
            appendLog("[ROOT] Direct standalone flash ready: ${savedFile.name} (${savedFile.length()} bytes)")
            setProgressUi(10, "Flashing ${savedFile.name} to init_boot...")
            ensureFastbootdForInitBoot()

            val ok = withContext(Dispatchers.IO) {
                savedFile.inputStream().use { stream ->
                    val r = fastboot.flashStream("init_boot", stream, savedFile.length()) { sent, total ->
                        if (total > 0L) {
                            val pct = ((sent * 100L) / total).toInt().coerceIn(0, 100)
                            runOnUiThread { setProgressUi(pct, "Flashing init_boot ($pct%)") }
                        }
                    }
                    runOnUiThread {
                        appendLog("[ROOT] init_boot -> success=${r.success}, detail=$r")
                    }
                    r.success
                }
            }

            if (ok) {
                appendLog("[ROOT] Patched init_boot flashed. Rebooting device...")
                withContext(Dispatchers.IO) { fastboot.sendCommand("reboot", 15000) }
                setProgressUi(100, "init_boot flash complete")
                appendLog("[ROOT] Standalone init_boot flash complete.")
            } else {
                appendLog("[ROOT] Failed to flash ${savedFile.name} to init_boot.")
                setProgressUi(0, "init_boot flash failed")
            }
        }
    }

    private fun appendLog(msg: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val line = "[$ts] $msg"
        runOnUiThread {
            val child = consoleScrollView.getChildAt(0)
            val wasAtBottom = child == null ||
                (child.bottom - (consoleScrollView.height + consoleScrollView.scrollY)) <= 80
            tvConsole.append("$line\n")
            if (wasAtBottom) {
                consoleScrollView.post {
                    consoleScrollView.fullScroll(android.view.View.FOCUS_DOWN)
                }
            }
        }
        activeLogFile?.let { f ->
            try { f.appendText("$line\n") } catch (_: Exception) {}
        }
    }

    private fun setProgressUi(pct: Int, label: String) {
        val clamped = pct.coerceIn(0, 100)
        runOnUiThread {
            progressBar.progress = clamped
            tvProgress.text = "$label ($clamped%)"
        }
        val title = activeTaskTitle
        if (title != null) {
            val now = System.currentTimeMillis()
            if (now - lastNotifUpdateMs >= 400 || clamped == 100) {
                lastNotifUpdateMs = now
                try {
                    TaskForegroundService.update(this, title, "$label ($clamped%)", clamped)
                } catch (_: Exception) {}
            }
        }
    }

    // -------------------------------------------------------------------------
    // BUILT-IN LOLINET DIRECT DOWNLOADER + .ZIP EXTRACTOR
    // -------------------------------------------------------------------------
    private fun ensurePublicDownloadAccess(onReady: () -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
            AlertDialog.Builder(this)
                .setTitle("Allow Access to Download Folder")
                .setMessage(
                    "Lahat ng Firmware, Extracted ROMs, Flash Logs, at ARB History ay naka-save sa public Download/LegionY70_Toolkit/ folder (hindi sa Android/data).\n\nI-ON ang 'Allow access to manage all files' para sa Legion Y70 Flasher."
                )
                .setPositiveButton("Open Settings") { _, _ ->
                    try {
                        val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                            data = Uri.parse("package:$packageName")
                        }
                        startActivity(intent)
                    } catch (_: Exception) {
                        startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }
        onReady()
    }

    private fun showLolinetDownloaderDialog() {
        ensurePublicDownloadAccess { openLolinetChannelPicker() }
    }

    private fun openLolinetChannelPicker() {
        val channels = arrayOf(
            "Global - ALL Channels (RETAIL, RETEU, RETIN, TELEU)",
            "China - RETCN (A16 / A17 CN)",
            "Global - TELEU (OTA-Ready)",
            "Global - RETAIL",
            "Global - RETEU",
            "Global - RETIN"
        )
        AlertDialog.Builder(this)
            .setTitle("Select Official lolinet Channel")
            .setItems(channels) { _, which ->
                fetchAndShowBuilds(which, channels[which])
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun fetchAndShowBuilds(channelIdx: Int, channelLabel: String) {
        uiScope.launch {
            appendLog("Fetching live builds from lolinet ($channelLabel)...")
            setProgressUi(10, "Scanning lolinet mirror...")
            val builds = withContext(Dispatchers.IO) {
                FirmwareDownloadAndZipManager.fetchChannelBuilds(this@MainActivity, channelIdx)
            }
            setProgressUi(0, "Status: Idle")
            if (builds.isEmpty()) {
                appendLog("[ERROR] Walang nakitang .zip build (offline o timeout).")
                return@launch
            }
            val labels = builds.map { it.display }.toTypedArray()
            AlertDialog.Builder(this@MainActivity)
                .setTitle("Select Firmware to Download (${builds.size})")
                .setItems(labels) { _, idx ->
                    startDirectDownload(builds[idx])
                }
                .setNegativeButton("Close", null)
                .show()
        }
    }

    private fun startDirectDownload(item: MirrorBuildItem) {
        val fwDir = FirmwareDownloadAndZipManager.getFirmwareDir(this)
        val destZip = File(fwDir, item.fileName)

        if (destZip.exists()) {
            AlertDialog.Builder(this)
                .setTitle("Firmware Already Downloaded")
                .setMessage("Nasa local FIRMWARE folder na ito:\n${destZip.name}\n\nGusto mo bang i-extract na lang ito?")
                .setPositiveButton("Extract Now") { _, _ -> extractLocalZipFile(destZip) }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }

        cancelDownloadFlag.set(false)
        btnCancelTask.isEnabled = true
        appendLog("Downloading ${item.fileName} from lolinet...")
        setKeepAwake(true, "Downloading Firmware")
        uiScope.launch {
            val ok = try {
                withContext(Dispatchers.IO) {
                    FirmwareDownloadAndZipManager.downloadFile(item.url, destZip, cancelDownloadFlag) { done, total, pct ->
                        val mbDone = String.format(Locale.US, "%.1f", done / 1048576.0)
                        val mbTot = if (total > 0) String.format(Locale.US, "%.1f", total / 1048576.0) else "?"
                        setProgressUi(pct, "Downloading: $mbDone / $mbTot MB")
                    }
                }
            } finally {
                setKeepAwake(false)
            }
            btnCancelTask.isEnabled = false
            if (ok && destZip.exists()) {
                setProgressUi(100, "Download Complete!")
                appendLog("[OKAY] Saved firmware ZIP: ${destZip.absolutePath}")
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("Download Complete")
                    .setMessage("Tapos na ang download! I-extract na ba ang ${destZip.name} at i-auto-load ang flashfile.xml?")
                    .setPositiveButton("Extract & Load") { _, _ -> extractLocalZipFile(destZip) }
                    .setNegativeButton("Later", null)
                    .show()
            } else {
                setProgressUi(0, "Download Cancelled / Failed")
                appendLog("[WARN] Download cancelled or failed.")
            }
        }
    }

    private fun extractLocalZipFile(zipFile: File) {
        val outDir = File(zipFile.parentFile, zipFile.nameWithoutExtension)
        cancelDownloadFlag.set(false)
        btnCancelTask.isEnabled = true
        setKeepAwake(true, "Extracting Firmware .ZIP")
        uiScope.launch {
            appendLog("Extracting ${zipFile.name} to ${outDir.name}...")
            setProgressUi(1, "Extracting .ZIP...")
            val xmlFile = try {
                withContext(Dispatchers.IO) {
                    FirmwareDownloadAndZipManager.extractZipFileFast(zipFile, outDir, cancelDownloadFlag) { name, pct ->
                        setProgressUi(pct, "Fast Extracting: $name")
                    }
                }
            } finally {
                btnCancelTask.isEnabled = false
                setKeepAwake(false)
            }
            if (cancelDownloadFlag.get()) {
                setProgressUi(0, "Extraction Cancelled")
                appendLog("[CANCEL] ZIP extraction cancelled. Partial files removed.")
                return@launch
            }
            setProgressUi(100, "Extraction Complete!")
            if (xmlFile != null && xmlFile.exists()) {
                loadLocalFirmwareFolder(xmlFile.parentFile!!)
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("Delete Compressed .ZIP?")
                    .setMessage("Naka-load na ang flashfile.xml! Gusto mo bang i-DELETE ang ${zipFile.name} para makatipid sa storage?")
                    .setPositiveButton("Delete .ZIP") { _, _ ->
                        if (zipFile.delete()) appendLog("[CLEANUP] Deleted ${zipFile.name}")
                    }
                    .setNegativeButton("Keep .ZIP", null)
                    .show()
            } else {
                appendLog("[WARN] Extracted to ${outDir.absolutePath}, pero walang nakitang flashfile.xml.")
            }
        }
    }

    private fun extractPickedZip(uri: Uri) {
        val fwDir = FirmwareDownloadAndZipManager.getFirmwareDir(this)
        val outDir = File(fwDir, "Extracted_${System.currentTimeMillis()}")
        cancelDownloadFlag.set(false)
        btnCancelTask.isEnabled = true
        setKeepAwake(true, "Extracting Firmware .ZIP")
        uiScope.launch {
            appendLog("Extracting selected .ZIP archive...")
            setProgressUi(1, "Extracting .ZIP...")
            val xmlFile = try {
                withContext(Dispatchers.IO) {
                    val zipSize = DocumentFile.fromSingleUri(this@MainActivity, uri)?.length() ?: -1L
                    contentResolver.openInputStream(uri)?.use { stream ->
                        FirmwareDownloadAndZipManager.extractZipStream(stream, zipSize, outDir, cancelDownloadFlag) { name, pct ->
                            setProgressUi(pct, "Extracting: $name")
                        }
                    }
                }
            } finally {
                btnCancelTask.isEnabled = false
                setKeepAwake(false)
            }
            if (cancelDownloadFlag.get()) {
                setProgressUi(0, "Extraction Cancelled")
                appendLog("[CANCEL] ZIP extraction cancelled. Partial files removed.")
                return@launch
            }
            setProgressUi(100, "Extraction Complete!")
            if (xmlFile != null && xmlFile.exists()) {
                loadLocalFirmwareFolder(xmlFile.parentFile!!)
            } else {
                appendLog("[WARN] Extracted, pero walang nakitang flashfile.xml sa loob ng .ZIP.")
            }
        }
    }

    // -------------------------------------------------------------------------
    // FIRMWARE LOADER (BOTH LOCAL FILE & SAF FOLDER)
    // -------------------------------------------------------------------------
    private fun loadLocalFirmwareFolder(dir: File) {
        val xmlFile = File(dir, "flashfile.xml")
        if (!xmlFile.exists()) {
            appendLog("[ERROR] Walang flashfile.xml sa ${dir.absolutePath}")
            return
        }
        try {
            FileInputStream(xmlFile).use { stream ->
                val parsed = ArbAndLogManager.parseFlashXml(stream)
                if (parsed.model !in listOf("avr", "avr_cn", "avr_g")) {
                    tvXmlInfo.text = "[BLOCKED] Unsupported model: ${parsed.model}"
                    appendLog("[BLOCKED] Invalid phone_model '${parsed.model}' in XML.")
                    return
                }
                localFirmwareDir = dir
                firmwareTreeUri = null
                parsedXml = parsed
                tvXmlInfo.text = "[LOCAL] Model: ${parsed.model} | CID: ${parsed.cidValue} | Ver: ${parsed.softwareVersion}"
                appendLog("[OKAY] Auto-loaded Verified XML: ${parsed.model} | ${parsed.softwareVersion} (${parsed.steps.size} steps)")
            }
        } catch (e: Exception) {
            appendLog("[ERROR] Failed to parse flashfile.xml: ${e.message}")
        }
    }

    private fun loadSafFirmwareFolder(treeUri: Uri) {
        val root = DocumentFile.fromTreeUri(this, treeUri)
        val xmlDoc = root?.findFile("flashfile.xml")
        if (xmlDoc == null) {
            appendLog("[ERROR] Walang nakitang flashfile.xml sa napiling folder!")
            return
        }
        try {
            contentResolver.openInputStream(xmlDoc.uri)?.use { stream ->
                val parsed = ArbAndLogManager.parseFlashXml(stream)
                if (parsed.model !in listOf("avr", "avr_cn", "avr_g")) {
                    tvXmlInfo.text = "[BLOCKED] Unsupported model: ${parsed.model}"
                    appendLog("[BLOCKED] Invalid phone_model '${parsed.model}' in XML.")
                    return
                }
                firmwareTreeUri = treeUri
                localFirmwareDir = null
                parsedXml = parsed
                tvXmlInfo.text = "Model: ${parsed.model} | CID: ${parsed.cidValue} | Ver: ${parsed.softwareVersion}"
                appendLog("[OKAY] Loaded Verified XML: ${parsed.model} | ${parsed.softwareVersion} (${parsed.steps.size} steps)")
            }
        } catch (e: Exception) {
            appendLog("[ERROR] Failed to parse flashfile.xml: ${e.message}")
        }
    }

    private fun openFirmwareEntry(filename: String): Pair<InputStream, Long>? {
        localFirmwareDir?.let { dir ->
            val f = File(dir, filename)
            if (f.exists()) return Pair(FileInputStream(f), f.length())
            return null
        }
        firmwareTreeUri?.let { uri ->
            val doc = DocumentFile.fromTreeUri(this, uri)?.findFile(filename) ?: return null
            val stream = contentResolver.openInputStream(doc.uri) ?: return null
            return Pair(stream, doc.length())
        }
        return null
    }

    // -------------------------------------------------------------------------
    // USB & FASTBOOT CONTROLS
    // -------------------------------------------------------------------------
    private fun requestFastbootUsb() {
        val dev = fastboot.findFastbootDevice()
        if (dev == null) {
            tvUsbStatus.text = "USB Status: No Fastboot device found!"
            appendLog("[ERROR] Walang naka-detect na Fastboot device sa OTG. Siguraduhing nasa Fastboot screen ang Legion Y70.")
            return
        }
        if (usbManager.hasPermission(dev)) {
            connectDevice(dev)
        } else {
            val pi = PendingIntent.getBroadcast(this, 0, Intent(ACTION_USB_PERMISSION), PendingIntent.FLAG_MUTABLE)
            usbManager.requestPermission(dev, pi)
        }
    }

    private fun connectDevice(dev: UsbDevice) {
        if (fastboot.open(dev)) {
            tvUsbStatus.text = "USB Status: CONNECTED (${dev.productName ?: "Fastboot Device"})"
            appendLog("[OKAY] Connected to Fastboot USB: ${dev.deviceName}")
        } else {
            tvUsbStatus.text = "USB Status: Failed to claim Fastboot interface"
            appendLog("[ERROR] Failed to open Fastboot USB interface.")
        }
    }

    private fun ensureConnected(): Boolean {
        if (!fastboot.isConnected) {
            appendLog("[ERROR] Walang naka-konektang Fastboot USB device. Pindutin muna ang 'Connect Fastboot USB Device'.")
            return false
        }
        return true
    }

    private fun extractVar(output: String, key: String): String {
        val m = Regex("(?m)${Regex.escape(key)}:\\s*(.+)").find(output)
        return m?.groupValues?.get(1)?.trim() ?: "UNKNOWN"
    }

    private fun extractJoinedVar(output: String, prefix: String): String {
        val parts = Regex("${Regex.escape(prefix)}\\[\\d+\\]:\\s*(.+)").findAll(output)
            .map { it.groupValues[1].trim() }
            .toList()
        return if (parts.isNotEmpty()) parts.joinToString("") else extractVar(output, prefix)
    }

    private fun runSimpleFastboot(cmd: String, label: String) {
        if (!ensureConnected()) return
        uiScope.launch {
            appendLog("Running $label ($cmd)...")
            val res = withContext(Dispatchers.IO) { fastboot.sendCommand(cmd) }
            appendLog(if (res.success) "[OKAY] ${res.fullOutput}" else "[FAILED] ${res.fullOutput}")
        }
    }


    private suspend fun ensureFastbootdForInitBoot(): Boolean {
        val check = withContext(Dispatchers.IO) { fastboot.sendCommand("getvar:is-userspace", 5000) }
        val raw = "${check.payload}\n${check.infoLines.joinToString("\n")}\n${check.fullOutput}"
        val isUserspace = Regex("(?im)is-userspace:\\s*yes").containsMatchIn(raw) ||
            raw.trim().equals("yes", ignoreCase = true)
        if (isUserspace) {
            appendLog("[ROOT] Already in fastbootd (is-userspace: yes).")
            return true
        }

        appendLog("[ROOT] Not in fastbootd yet (is-userspace=$raw). Sending reboot-fastboot...")
        val rb = withContext(Dispatchers.IO) { fastboot.sendCommand("reboot-fastboot", 10000) }
        appendLog("[ROOT] reboot-fastboot -> success=${rb.success}, detail=${rb.fullOutput}")

        for (attempt in 1..15) {
            delay(1000L)
            val dev = usbManager.deviceList.values.firstOrNull { d ->
                (0 until d.interfaceCount).any { idx ->
                    val intf = d.getInterface(idx)
                    intf.interfaceClass == 0xFF && intf.interfaceSubclass == 0x42
                }
            } ?: usbManager.deviceList.values.firstOrNull()

            if (dev != null) {
                var connected = false
                withContext(Dispatchers.Main) {
                    if (usbManager.hasPermission(dev)) {
                        connectDevice(dev)
                        connected = fastboot.isConnected
                    } else {
                        val pi = PendingIntent.getBroadcast(
                            this@MainActivity,
                            0,
                            Intent(ACTION_USB_PERMISSION),
                            PendingIntent.FLAG_MUTABLE
                        )
                        usbManager.requestPermission(dev, pi)
                    }
                }
                if (connected) {
                    val verify = withContext(Dispatchers.IO) {
                        fastboot.sendCommand("getvar:is-userspace", 5000)
                    }
                    val vRaw = "${verify.payload}\n${verify.infoLines.joinToString("\n")}\n${verify.fullOutput}"
                    if (Regex("(?im)is-userspace:\\s*yes").containsMatchIn(vRaw)) {
                        appendLog("[ROOT] Reconnected in fastbootd (attempt $attempt).")
                        return true
                    }
                }
            }
        }

        appendLog("[ROOT] Warning: fastbootd reconnect not confirmed after reboot-fastboot. Attempting init_boot flash anyway...")
        return true
    }

    private fun checkDeviceInfo() {
        if (!ensureConnected()) return
        uiScope.launch {
            appendLog("=== CHECKING DEVICE / BL INFO ===")
            val res = withContext(Dispatchers.IO) { fastboot.getvarAll() }
            if (!res.success) {
                appendLog("[ERROR] ${res.fullOutput}")
                return@launch
            }
            val out = res.fullOutput
            val serial = extractVar(out, "serialno")
            val product = extractVar(out, "product")
            val cid = extractVar(out, "cid")
            val carrier = extractVar(out, "ro.carrier")
            val secState = extractVar(out, "securestate")
            val bl = extractJoinedVar(out, "version-bootloader")
            val fp = extractJoinedVar(out, "ro.build.fingerprint")
            val arb = ArbAndLogManager.getBuildArbInfo(fp)
            val isLocked = secState.contains("flashing_locked", ignoreCase = true)

            appendLog("Serial     : $serial")
            appendLog("Product    : $product | CID: $cid | Carrier: $carrier")
            appendLog("State      : $secState")
            appendLog("Bootloader : $bl")
            appendLog("DetectedARB: ${arb.label}")

            if (arb.index >= 0) {
                ArbAndLogManager.updateDeviceArbHistory(this@MainActivity, serial, arb.index, arb.label, isLocked, fp)
            }
        }
    }

    private fun copyUnlockData() {
        if (!ensureConnected()) return
        uiScope.launch {
            appendLog("Fetching bootloader unlock data...")
            val res = withContext(Dispatchers.IO) { fastboot.sendCommand("oem get_unlock_data") }
            if (!res.success) {
                appendLog("[ERROR] ${res.fullOutput}")
                return@launch
            }
            val clean = res.infoLines
                .map { it.replace(Regex("(?i)unlock\\s*data:?"), "").replace(Regex("\\s+"), "") }
                .filter { it.isNotBlank() && Regex("^[0-9A-Fa-f#]+$").matches(it) }
                .joinToString("")
                .ifBlank {
                    res.infoLines.joinToString("") {
                        it.replace(Regex("(?i)unlock\\s*data:?"), "").replace(Regex("\\s+"), "")
                    }
                }
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("UnlockData", clean))
            appendLog("[OKAY] Clean Unlock Data copied to clipboard: $clean")
        }
    }

    private fun startInAppApkUpdate(apkUrl: String, tagName: String) {
        ensurePublicDownloadAccess {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
                AlertDialog.Builder(this)
                    .setTitle("Allow Unknown App Installs")
                    .setMessage("I-ON muna ang 'Allow from this source' para sa Legion Y70 Flasher upang ma-install ang update nang direkta sa loob ng app.")
                    .setPositiveButton("Open Settings") { _, _ ->
                        try {
                            val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                                data = Uri.parse("package:$packageName")
                            }
                            startActivity(intent)
                        } catch (_: Exception) {
                            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES))
                        }
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
                return@ensurePublicDownloadAccess
            }

            val fwDir = FirmwareDownloadAndZipManager.getFirmwareDir(this)
            val destApk = File(fwDir, "Legion_Y70_Flasher_Update.apk")
            cancelDownloadFlag.set(false)
            btnCancelTask.isEnabled = true
            appendLog("[UPDATE] Downloading APK in-app ($tagName)...")
            setKeepAwake(true, "Downloading App Update")

            uiScope.launch {
                val ok = try {
                    withContext(Dispatchers.IO) {
                        FirmwareDownloadAndZipManager.downloadFile(apkUrl, destApk, cancelDownloadFlag) { done, total, pct ->
                            val mbDone = String.format(Locale.US, "%.1f", done / 1048576.0)
                            val mbTot = if (total > 0) String.format(Locale.US, "%.1f", total / 1048576.0) else "?"
                            setProgressUi(pct, "Updating App: $mbDone / $mbTot MB")
                        }
                    }
                } finally {
                    btnCancelTask.isEnabled = false
                    setKeepAwake(false)
                }

                if (ok && destApk.exists()) {
                    setProgressUi(100, "Update Ready to Install!")
                    appendLog("[UPDATE] Downloaded to ${destApk.absolutePath}. Launching installer...")
                    installApkDirectly(destApk)
                } else {
                    setProgressUi(0, "Update Cancelled / Failed")
                    appendLog("[UPDATE] Auto-update cancelled or download failed.")
                }
            }
        }
    }

    private fun installApkDirectly(apkFile: File) {
        try {
            val contentUri = FileProvider.getUriForFile(this, "$packageName.fileprovider", apkFile)
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(installIntent)
        } catch (e: Exception) {
            appendLog("[ERROR] Failed to launch APK installer: ${e.message}")
        }
    }

    private fun isNewerVersion(latest: String, current: String): Boolean {
        val lParts = latest.removePrefix("v").removePrefix("V").split(".").map { it.toIntOrNull() ?: 0 }
        val cParts = current.removePrefix("v").removePrefix("V").split(".").map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(lParts.size, cParts.size)
        for (i in 0 until maxLen) {
            val l = if (i < lParts.size) lParts[i] else 0
            val c = if (i < cParts.size) cParts[i] else 0
            if (l > c) return true
            if (l < c) return false
        }
        return false
    }

    private fun checkForAppUpdates() {
        val currentVer = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "2.9.2"
        } catch (_: Exception) { "2.9.2" }

        uiScope.launch {
            appendLog("[UPDATE] Checking GitHub Releases (current: v$currentVer)...")
            setProgressUi(20, "Checking GitHub Releases...")
            val result = withContext(Dispatchers.IO) {
                try {
                    val apiUrl = "https://api.github.com/repos/eilrahc23/LegionY70_2026_Flasher/releases/latest"
                    val conn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 10000
                        readTimeout = 10000
                        setRequestProperty("Accept", "application/vnd.github+json")
                        setRequestProperty("User-Agent", "LegionY70Flasher-Android")
                    }
                    if (conn.responseCode !in 200..299) {
                        return@withContext Pair<String, JSONObject?>("HTTP ${conn.responseCode} (Siguraduhing may published Release at naka-Public ang repo)", null)
                    }
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    Pair("OK", JSONObject(body))
                } catch (e: Exception) {
                    Pair("Error: ${e.message}", null)
                }
            }
            setProgressUi(0, "Status: Idle")

            val json = result.second
            if (json == null) {
                appendLog("[UPDATE] Failed: ${result.first}")
                return@launch
            }

            val latestTag = json.optString("tag_name", "").trim()
            val htmlUrl = json.optString("html_url", "https://github.com/eilrahc23/LegionY70_2026_Flasher/releases")
            val notes = json.optString("body", "").trim().take(400)
            var apkUrl = htmlUrl
            val assets = json.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.getJSONObject(i)
                    val name = asset.optString("name", "")
                    if (name.endsWith(".apk", ignoreCase = true)) {
                        apkUrl = asset.optString("browser_download_url", htmlUrl)
                        break
                    }
                }
            }

            if (latestTag.isNotBlank() && isNewerVersion(latestTag, currentVer)) {
                appendLog("[UPDATE] New version available: $latestTag (installed: v$currentVer)")
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("Update Available: $latestTag")
                    .setMessage("May bagong version na available!\n\nInstalled: v$currentVer\nLatest: $latestTag\n\n$notes")
                    .setPositiveButton("Auto-Update Now") { _, _ ->
                        startInAppApkUpdate(apkUrl, latestTag)
                    }
                    .setNegativeButton("Later", null)
                    .show()
            } else {
                appendLog("[UPDATE] Up to date! Installed: v$currentVer | Latest Release: $latestTag")
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("App is Up to Date")
                    .setMessage("Nasa pinakabagong version ka na (v$currentVer).")
                    .setPositiveButton("OK", null)
                    .show()
            }
        }
    }

    private fun openToolkitFolder() {
        ensurePublicDownloadAccess {
            val dir = FirmwareDownloadAndZipManager.getToolkitRootDir()
            try {
                val docUri = Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADownload%2FLegionY70_Toolkit")
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(docUri, "vnd.android.document/directory")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(intent)
                appendLog("[FOLDER] Opening ${dir.absolutePath}")
            } catch (_: Exception) {
                try {
                    val fallback = Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(fallback)
                    appendLog("[FOLDER] Opened Downloads folder (go to LegionY70_Toolkit).")
                } catch (e: Exception) {
                    appendLog("[ERROR] Cannot open file manager: ${e.message}")
                }
            }
        }
    }

    private fun openMotorolaUnlockPortal() {
        val url = "https://motorola-global-portal.custhelp.com/app/standalone/bootloader/unlock-your-device-a"
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            appendLog("[WEB] Opening Motorola Bootloader Unlock Portal...")
        } catch (e: Exception) {
            appendLog("[ERROR] Cannot open browser: ${e.message}")
        }
    }

    private fun promptUnlockBootloader() {
        if (!ensureConnected()) return
        val input = EditText(this).apply { hint = "Paste Bootloader Unlock Key" }
        AlertDialog.Builder(this)
            .setTitle("Unlock Bootloader (Wipes Data)")
            .setMessage("WARNING: Unlocking wipes all userdata. Siguraduhing naka-ON ang OEM Unlocking.")
            .setView(input)
            .setPositiveButton("UNLOCK") { _, _ ->
                val key = input.text.toString().replace(Regex("\\s+"), "")
                if (key.isNotBlank()) runSimpleFastboot("oem unlock $key", "Unlock Bootloader")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun applyCarrierOnly() {
        if (!ensureConnected()) return
        val choice = spCarrier.selectedItem.toString()
        val m = Regex("^(retcn|retail|reteu|retin|teleu)\\b").find(choice)
        if (m == null) {
            appendLog("[WARNING] Pumili muna ng specific carrier (retcn/retail/reteu/retin/teleu).")
            return
        }
        val carrier = m.groupValues[1]
        runSimpleFastboot("oem config carrier $carrier", "Apply Carrier -> $carrier")
    }

    private fun runSafeRelockCheck() {
        if (!ensureConnected()) return
        uiScope.launch {
            appendLog("=== RUNNING BOOTLOADER RELOCK READINESS CHECK ===")
            val res = withContext(Dispatchers.IO) { fastboot.getvarAll() }
            if (!res.success) {
                appendLog("[ERROR] ${res.fullOutput}")
                return@launch
            }

            val allVars = res.fullOutput
            val secState = extractVar(allVars, "securestate")
            if (secState.contains("flashing_locked", ignoreCase = true)) {
                appendLog("[INFO] Bootloader is ALREADY LOCKED.")
                return@launch
            }

            val serial = extractVar(allVars, "serialno")
            val cid = extractVar(allVars, "cid")
            val channel = extractVar(allVars, "ro.carrier")
            val verity = extractVar(allVars, "verity-state")
            val currentBL = extractJoinedVar(allVars, "version-bootloader")
            val fingerprint = extractJoinedVar(allVars, "ro.build.fingerprint")

            val issues = mutableListOf<String>()
            val warnings = mutableListOf<String>()

            if (fingerprint == "UNKNOWN" || !fingerprint.contains("user/release-keys")) {
                issues.add("[FAIL] Unofficial build o hindi mabasa ang fingerprint ($fingerprint).")
            }

            val blHash = Regex("-([a-fA-F0-9]{5,8})$").find(currentBL)?.groupValues?.get(1) ?: ""
            if (blHash.isBlank() || !fingerprint.contains(blHash, ignoreCase = true)) {
                issues.add("[FAIL] Bootloader/OS Hash Mismatch (BL Hash '$blHash' hindi tugma sa fingerprint).")
            }

            if (!verity.contains("enforcing", ignoreCase = true)) {
                issues.add("[FAIL] Verity state ay '$verity' (dapat 'enforcing').")
            }

            val osArb = ArbAndLogManager.getBuildArbInfo(fingerprint)
            val blArb = ArbAndLogManager.getBuildArbInfo(currentBL)
            val arbRec = ArbAndLogManager.getDeviceArbRecord(this@MainActivity, serial)

            if (osArb.index >= 0) {
                ArbAndLogManager.updateDeviceArbHistory(this@MainActivity, serial, osArb.index, osArb.label, false, fingerprint)
            }

            if (blArb.index >= 0 && osArb.index in 0 until blArb.index) {
                issues.add("[FAIL] ARB Mismatch: Mas mababa ang OS (${osArb.label}) kaysa sa Bootloader (${blArb.label}). BAWAL I-RELOCK!")
            } else if (arbRec != null && arbRec.maxLockedArb > osArb.index) {
                issues.add("[FAIL] Recorded Locked ARB History: Nag-lock na dati ang unit na ito sa ${arbRec.maxLockedLabel}. BAWAL I-RELOCK sa ${osArb.label}!")
            } else if (osArb.index in 0..4) {
                warnings.add("[ARB WARNING] Nasa ${osArb.label} ka (mas mababa sa A17 / ARB 5). Safe lang mag-relock kung HINDI pa nakapag-A17 nang NAKA-LOCK ang bootloader (hal. nag-A17 via OTA habang naka-lock ang BL, o nag-flash ng A17 tapos nag-relock ng BL). Kung nakapag-A17 ka man dati pero hindi nag-relock (nanatiling UNLOCKED), HINDI tumaas ang ARB index.")
            }

            if (issues.isNotEmpty()) {
                issues.forEach { appendLog(it) }
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("HINDI PA SAFE MAG-RELOCK")
                    .setMessage(issues.joinToString("\n\n") + "\n\nMananatiling UNLOCKED ang bootloader para iwas bootloop.")
                    .setPositiveButton("OK", null)
                    .show()
                return@launch
            }

            val summary = buildString {
                append("Serial: $serial\n")
                append("OS ARB: ${osArb.label} | BL ARB: ${blArb.label}\n")
                append("CID: $cid | Channel: $channel | Verity: $verity\n\n")
                if (warnings.isNotEmpty()) append(warnings.joinToString("\n")).append("\n\n")
                append("Mag-fa-factory reset ang phone kapag ni-relock. Ituloy?")
            }

            AlertDialog.Builder(this@MainActivity)
                .setTitle("Relock Readiness Check - READY")
                .setMessage(summary)
                .setPositiveButton("YES - RELOCK") { _, _ ->
                    if (osArb.index in 0..4) {
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle("FINAL ARB RPMB CONFIRMATION")
                            .setMessage(
                                "Tataas lang ang ARB index kapag NAKA-LOCK ang bootloader noong nag-A17 (OTA habang locked, o nag-flash ng A17 tapos nag-relock ng BL).\n\n" +
                                "Kung hindi ka nag-relock habang naka-A17, HINDI tumaas ang ARB index at safe pa ring mag-relock sa ${osArb.label}.\n\n" +
                                "Sigurado ka bang HINDI pa nag-boot nang NAKA-LOCK sa A17 ang unit na ito?"
                            )
                            .setPositiveButton("YES - SAFE TO LOCK") { _, _ ->
                                executeFlashingLock(serial, osArb, fingerprint)
                            }
                            .setNegativeButton("CANCEL", null)
                            .show()
                    } else {
                        executeFlashingLock(serial, osArb, fingerprint)
                    }
                }
                .setNegativeButton("STAY UNLOCKED", null)
                .show()
        }
    }

    private fun executeFlashingLock(serial: String, osArb: ArbInfo, fingerprint: String) {
        uiScope.launch {
            appendLog("[ACTION] Sending 'flashing lock'...")
            val res = withContext(Dispatchers.IO) { fastboot.sendCommand("flashing lock", 60000) }
            if (res.success) {
                if (osArb.index >= 0) {
                    ArbAndLogManager.updateDeviceArbHistory(this@MainActivity, serial, osArb.index, osArb.label, true, fingerprint)
                }
                appendLog("[OKAY] Confirm 'Lock the bootloader' on your phone screen.")
            } else {
                appendLog("[ERROR] ${res.fullOutput}")
            }
        }
    }

    private fun startFirmwareFlash() {
        if (!ensureConnected()) return
        val xml = parsedXml
        if (xml == null || (localFirmwareDir == null && firmwareTreeUri == null)) {
            appendLog("[WARNING] Pumili muna ng extracted firmware folder o mag-extract ng .ZIP ROM.")
            return
        }

        setKeepAwake(true, "Flashing Legion Y70 Firmware")
        uiScope.launch {
            btnStartFlash.isEnabled = false
            try {
                appendLog("=== DETECTING DEVICE FOR FLASH MODE ===")
                val varRes = withContext(Dispatchers.IO) { fastboot.getvarAll() }
                if (!varRes.success) {
                    appendLog("[ERROR] ${varRes.fullOutput}")
                    return@launch
                }

                val allVars = varRes.fullOutput
                val devProduct = extractVar(allVars, "product")
                if (devProduct != "UNKNOWN" && !devProduct.startsWith("avr")) {
                    appendLog("[BLOCKED] Connected device '$devProduct' is NOT Legion Y70 (avr)!")
                    return@launch
                }

                val devSerial = extractVar(allVars, "serialno")
                val devCid = extractVar(allVars, "cid")
                val devCarrier = extractVar(allVars, "ro.carrier")
                val secState = extractVar(allVars, "securestate")
                val isLocked = secState.contains("flashing_locked", ignoreCase = true)
                val devFp = extractJoinedVar(allVars, "ro.build.fingerprint")

                val isCnHw = devCid == "0x000B"
                val isCnXml = xml.model == "avr_cn" || xml.cidValue == "0x000B" || xml.softwareVersion.contains("retcn", true)
                val isCrossFlash = (isCnHw && !isCnXml) || (!isCnHw && devCid != "UNKNOWN" && isCnXml)

                if (isCrossFlash && isLocked) {
                    appendLog("[BLOCKED] Cannot cross-flash while bootloader is LOCKED!")
                    return@launch
                }

                val useFullStock = true
                val skipMd5 = cbSkipMd5.isChecked
                val rootEnabled = cbRootAfterFlash.isChecked
                val rootTarget = RootTargetPartition.INIT_BOOT
                val carrierChoice = spCarrier.selectedItem.toString()
                val targetCarrier = Regex("^(retcn|retail|reteu|retin|teleu)\\b").find(carrierChoice)?.groupValues?.get(1)
                val fromMeta = ArbAndLogManager.getRomVersionMeta(devFp, devCid, devCarrier)
                val toMeta = ArbAndLogManager.getRomVersionMeta(xml.softwareVersion, xml.model, targetCarrier ?: "")
                val actionType = ArbAndLogManager.getTransitionType(fromMeta, toMeta)
                activeLogFile = ArbAndLogManager.createFlashLogFile(this@MainActivity, actionType, fromMeta.tag, toMeta.tag)
                appendLog("Flash Log Created: ${activeLogFile?.absolutePath}")
                appendLog("[MODE] Locked to Flash All (${FlashMode.FLASH_ALL.label}).")
                appendLog("[WARN] ${LegionFlashPlanner.ROLLBACK_BOOTLOADER_WARNING}")
                val preArb = ArbAndLogManager.getBuildArbInfo(devFp)
                if (preArb.index >= 0) { ArbAndLogManager.updateDeviceArbHistory(this@MainActivity, devSerial, preArb.index, preArb.label, isLocked, devFp) }
                val flashSteps = xml.steps.filter { step -> step.operation == "flash" && useFullStock }.toMutableList()
                val flashSequence = xml.steps.toMutableList()
                if (rootEnabled) {
                    val partName = rootTarget.baseName
                    val patchTarget = if (rootTarget == RootTargetPartition.BOOT) {
                        RootPatcher.TargetPartition.BOOT
                    } else {
                        RootPatcher.TargetPartition.INIT_BOOT
                    }
                    val rootDir = localFirmwareDir ?: FirmwareDownloadAndZipManager.getFirmwareDir(this@MainActivity)
                    val autoStockUri: Uri? = selectedRootStockUri ?: withContext(Dispatchers.IO) {
                        val candidateFile = File(rootDir, "${partName}.img")
                        if (candidateFile.exists() && candidateFile.length() > 0L) {
                            Uri.fromFile(candidateFile)
                        } else {
                            val entry = openFirmwareEntry("${partName}.img")
                            if (entry != null) {
                                val extractedStock = File(cacheDir, "auto_stock_${partName}.img")
                                entry.first.use { inp -> extractedStock.outputStream().use { out -> inp.copyTo(out) } }
                                if (extractedStock.exists() && extractedStock.length() > 0L) Uri.fromFile(extractedStock) else null
                            } else null
                        }
                    }
                    val stockUri = autoStockUri
                    val chosenRootImg: File? = if (stockUri != null) {
                        appendLog("[ROOT] Patching selected stock '$partName' image in-app via libmagiskboot...")
                        val patchRes = withContext(Dispatchers.IO) {
                            RootPatcher.patchBootImage(
                                context = this@MainActivity,
                                stockImageUri = stockUri,
                                targetPartition = patchTarget,
                                onLog = { line -> runOnUiThread { appendLog("[ROOT] $line") } }
                            )
                        }
                        val outImg = patchRes.outputImg
                        if (!patchRes.success || outImg == null || !outImg.exists() || outImg.length() == 0L) {
                            appendLog("[BLOCKED] In-app root patching failed for '$partName'.")
                            return@launch
                        }
                        val stagedFile = withContext(Dispatchers.IO) {
                            rootDir.mkdirs()
                            val dest = File(rootDir, "patched_${partName}.img")
                            outImg.copyTo(dest, overwrite = true)
                            dest
                        }
                        selectedRootImageFile = stagedFile
                        stagedFile
                    } else {
                        selectedRootImageFile ?: listOf(
                            "patched_${partName}.img",
                            "${partName}_patched.img",
                            "magisk_${partName}.img",
                            "kernelsu_${partName}.img"
                        ).map { File(rootDir, it) }.firstOrNull { it.exists() && it.length() > 0L }
                    }

                    if (chosenRootImg != null && chosenRootImg.exists()) {
                        val templateStep = xml.steps.firstOrNull { it.operation == "flash" } ?: xml.steps.first()
                        val rootStep = templateStep.copy(
                            operation = "flash",
                            partition = partName,
                            filename = chosenRootImg.name,
                            md5 = ""
                        )
                        flashSteps += rootStep
                        val rebootIdx = flashSequence.indexOfFirst { it.operation != "flash" }
                        if (rebootIdx >= 0) {
                            flashSequence.add(rebootIdx, rootStep)
                        } else {
                            flashSequence.add(rootStep)
                        }
                        appendLog("[ROOT] Queued post-flash root on '$partName' using ${chosenRootImg.absolutePath}")
                    } else {
                        appendLog("[ROOT] Enabled for '$partName', but no stock/patched .img selected/found yet; skipping root flash step.")
                    }
                }
                if (skipMd5) {
                    appendLog("[MD5] Skip MD5 Check is ENABLED (opt-in). Bypassing MD5 checksum verification.")
                    setProgressUi(20, "MD5 Skipped (Opt-in)")
                } else {
                    appendLog("=== VERIFYING MD5 INTEGRITY ===")
                    setProgressUi(5, "Verifying MD5...")
                    for ((idx, step) in flashSteps.withIndex()) {
                        if (step.partition in listOf(RootTargetPartition.INIT_BOOT.baseName, RootTargetPartition.BOOT.baseName) && step.md5.isBlank()) { continue }
                        if (step.md5.isBlank()) { appendLog("[BLOCKED] No MD5 hash in XML for ${step.filename}"); return@launch }
                        val actualMd5 = withContext(Dispatchers.IO) { val entry = openFirmwareEntry(step.filename) ?: return@withContext null; entry.first.use { ArbAndLogManager.computeMd5(it) } }
                        if (actualMd5 == null) { appendLog("[BLOCKED] Missing file: ${step.filename}"); return@launch }
                        if (!actualMd5.equals(step.md5, ignoreCase = true)) { appendLog("[BLOCKED] MD5 MISMATCH on ${step.filename}! Expected ${step.md5}, got $actualMd5"); return@launch }
                        setProgressUi(5 + ((idx + 1) * 15 / maxOf(1, flashSteps.size)), "MD5 OK (${idx + 1}/${flashSteps.size})")
                    }
                    appendLog("[PASS] All ${flashSteps.size} files passed MD5 check!")
                }

                // Flashing Loop
                if (rootEnabled && selectedRootImageFile != null && selectedRootImageFile!!.exists()) {
                    val partName = rootTarget.baseName
                    val rootImgFile = selectedRootImageFile!!
                    val alreadyQueued = flashSequence.any { it.operation == "flash" && it.partition == partName && it.filename == rootImgFile.name }
                    if (!alreadyQueued) {
                        val templateStep = flashSequence.firstOrNull { it.operation == "flash" } ?: flashSequence.first()
                        val rootStep = templateStep.copy(
                            operation = "flash",
                            partition = partName,
                            filename = rootImgFile.name,
                            md5 = ""
                        )
                        val rebootIdx = flashSequence.indexOfFirst { it.operation != "flash" }
                        if (rebootIdx >= 0) flashSequence.add(rebootIdx, rootStep) else flashSequence.add(rootStep)
                    }
                }
                appendLog("=== STARTING FLASH (FullStock=$useFullStock) ===")
                val total = maxOf(1, flashSequence.size)
                for ((i, step) in flashSequence.withIndex()) {
                    val pct = 20 + ((i + 1) * 75 / total)
                    setProgressUi(pct, "Flashing ${i + 1}/$total: ${step.partition}")

                    val isBoot = step.partition in listOf("partition", "bootloader") || step.filename in listOf("gpt.bin", "bootloader.img")
                    if (!useFullStock && isBoot) {
                        appendLog("[AUTO-SKIPPED] ${step.operation} ${step.partition} (${step.filename})")
                        continue
                    }

                    when (step.operation) {
                        "flash" -> {
                            appendLog("Flashing ${step.partition} (${step.filename})...")
                            val res = withContext(Dispatchers.IO) {
                                val entry = openFirmwareEntry(step.filename)
                                    ?: return@withContext FastbootResponse(false, "FAIL", "Cannot open ${step.filename}", emptyList())
                                entry.first.use { stream ->
                                    fastboot.flashStream(step.partition, stream, entry.second)
                                }
                            }
                            if (res.success) appendLog("[OKAY] ${step.partition} (${step.filename})")
                            else appendLog("[FAILED] ${step.partition} -> ${res.fullOutput}")
                        }
                        "erase" -> {
                            appendLog("Erasing ${step.partition}...")
                            val res = withContext(Dispatchers.IO) { fastboot.sendCommand("erase:${step.partition}", 60000) }
                            appendLog(if (res.success) "[OKAY] Erased ${step.partition}" else "[FAILED] ${res.fullOutput}")
                        }
                        "oem" -> {
                            appendLog("OEM: ${step.varCmd}")
                            withContext(Dispatchers.IO) { fastboot.sendCommand("oem ${step.varCmd}", 30000) }
                        }
                    }
                }

                if (rootEnabled) {
                val partName = rootTarget.baseName
                val autoImg = if (selectedRootImageFile == null) {
                    val rootDir = localFirmwareDir ?: FirmwareDownloadAndZipManager.getFirmwareDir(this@MainActivity)
                    listOf("patched_${partName}.img", "${partName}_patched.img", "magisk_${partName}.img", "kernelsu_${partName}.img")
                        .map { File(rootDir, it) }
                        .firstOrNull { it.exists() && it.length() > 0L }
                } else null
                val chosenRootImg = selectedRootImageFile ?: autoImg
                if (chosenRootImg != null && chosenRootImg.exists()) {
                    appendLog("[ROOT] Flashing post-flash root image (${chosenRootImg.name}) to '$partName'...")
                    val rootRes = withContext(Dispatchers.IO) {
                        chosenRootImg.inputStream().use { stream ->
                            fastboot.flashStream(partName, stream, chosenRootImg.length())
                        }
                    }
                    if (rootRes.success) appendLog("[OKAY] Post-flash root flashed to '$partName'.")
                    else appendLog("[FAILED] Post-flash root on '$partName' -> ${rootRes.fullOutput}")
                }
            }

            if (targetCarrier != null) {
                    setProgressUi(97, "Applying carrier ($targetCarrier)...")
                    val carRes = withContext(Dispatchers.IO) { fastboot.sendCommand("oem config carrier $targetCarrier") }
                    appendLog(if (carRes.success) "[OKAY] Carrier set to $targetCarrier" else "[WARN] ${carRes.fullOutput}")
                }

                setProgressUi(100, "Flash Complete!")
                appendLog("=== FLASHING COMPLETED! ===")
            } finally {
                setKeepAwake(false)
                activeLogFile = null
                btnStartFlash.isEnabled = true
            }
        }
    }
}
