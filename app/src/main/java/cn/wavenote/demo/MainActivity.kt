package cn.wavenote.demo

import android.annotation.SuppressLint
import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.*
import cn.wavenote.sdk.WaveNoteConnectionState
import cn.wavenote.sdk.WaveNoteSetting

/** 独立二进制 SDK 演示：只通过公共 API 进行连接与设置。 */
// Demo 固定中文界面；Android 13+ 使用上方注册的原生返回回调。
@SuppressLint("SetTextI18n")
class MainActivity : Activity() {
    companion object { private const val REQUEST_EXPORT_DENOISED = 3; private const val REQUEST_OTA_FILE = 4 }
    private lateinit var model: DemoController
    private var page = "home"
    private var localDownloads = emptyList<cn.wavenote.sdk.WaveNoteLocalAudio>()
    private var localDownloadsStatus = ""
    private var localDownloadsRequest = 0
    private var draft = ""
    private var infoTitle = ""
    private var infoText = ""
    private var dialog: AlertDialog? = null
    private var exportingDiagnostics = false
    private data class RetainedOta(val model: DemoController, val orientation: Int?)
    private var retainingModel = false
    private var orientationBeforeOta: Int? = null
    private val accent = Color.rgb(23, 108, 131)
    private val ink = Color.rgb(28, 37, 46)
    private val muted = Color.rgb(90, 103, 115)
    private lateinit var body: LinearLayout
    private lateinit var scroll: ScrollView
    private var lastPage = ""
    private var renderedScanning = false
    private var nearbyList: LinearLayout? = null
    private val nearbyRows = linkedMapOf<String, Pair<TextView, TextView>>()
    private var nearbyPlaceholder: TextView? = null
    private var playbackTime: TextView? = null
    private var playbackProgress: ProgressBar? = null
    private var playerElapsed: TextView? = null
    private var playerDuration: TextView? = null
    private var playerProgress: SeekBar? = null
    private var exportProgress: ProgressBar? = null
    private var playerSource: String? = null
    private var playerFileName = ""
    private data class RowViews(val title: TextView, val value: TextView?)
    private data class AudioFileViews(val detail: TextView, val progress: ProgressBar?)
    private val transferRenderPolicy = DemoFileTransferRenderPolicy()
    private var renderedTransferRows = emptyList<Pair<String, String?>>()
    private var transferSyncRow: RowViews? = null
    private var transferFastRow: RowViews? = null
    private val transferFileRows = mutableMapOf<String, AudioFileViews>()
    private fun updatePlaybackProgress() {
        playbackTime?.text = model.player.timeText
        playbackProgress?.progress = (model.player.fraction * 1000).toInt()
        playbackProgress?.contentDescription = "播放进度 ${model.player.timeText}"
        playerElapsed?.text = DemoRecordingClock.text(model.player.position / 1_000)
        playerDuration?.text = DemoRecordingClock.text(model.player.duration / 1_000)
        playerProgress?.let { if (!it.isPressed) it.progress = (model.player.fraction * 1000).toInt() }
        exportProgress?.progress = (model.player.exportProgress * 1000).toInt()
    }
    private val timer = android.os.Handler(android.os.Looper.getMainLooper())
    // 广播及传输回调会密集到达，合并刷新，避免为每个回调重建整页并挤占触摸处理。
    private val renderGate = DemoRefreshGate(
        schedule = { callback -> timer.postDelayed(callback, 250) },
        refresh = { if (!isFinishing && !isDestroyed) render() }
    )
    private fun requestRender() { renderGate.request() }
    private val tick = object : Runnable { override fun run() { if (page == "recording") render(); timer.postDelayed(this, 1000) } }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val retained = lastNonConfigurationInstance as? RetainedOta
        model = retained?.model ?: DemoController(applicationContext)
        orientationBeforeOta = retained?.orientation
        if (retained != null) page = "ota"
        model.player.progressChanged = { updatePlaybackProgress() }
        model.changed = {
            updateOtaOrientation()
            if (!model.flow.ready && page != "home" && page != "ota" && page != "localDownloads") { page = "home"; playerSource = null; model.player.stop(); dialog?.dismiss(); dialog = null }
            requestRender()
        }
        updateOtaOrientation()
        if (Build.VERSION.SDK_INT >= 33) onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT) { back() }
        render()
    }
    override fun onStart() { super.onStart(); timer.postDelayed(tick, 1000) }
    override fun onStop() { timer.removeCallbacks(tick); model.player.stop(); super.onStop() }
    override fun onRetainNonConfigurationInstance(): Any? {
        if (!model.firmware.hasSession) return null
        retainingModel = true
        return RetainedOta(model, orientationBeforeOta)
    }
    override fun onDestroy() {
        renderGate.close(); timer.removeCallbacksAndMessages(null)
        model.changed = null; model.player.progressChanged = null
        if (!retainingModel) model.dispose()
        super.onDestroy()
    }
    private fun updateOtaOrientation() {
        if (model.firmware.flow.active) {
            if (orientationBeforeOta == null) {
                orientationBeforeOta = requestedOrientation
                requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LOCKED
            }
        } else orientationBeforeOta?.let { orientationBeforeOta = null; requestedOrientation = it }
    }
    @SuppressLint("GestureBackNavigation")
    @Deprecated("Compatibility with Android 10–12") override fun onBackPressed() { back() }
    private fun back() {
        if (model.firmware.flow.protectsExit && (page == "home" || page == "ota")) {
            dialog?.dismiss()
            dialog = AlertDialog.Builder(this).setTitle("固件升级正在进行")
                .setMessage(if (page == "ota") "返回首页不会取消升级，请保持应用在前台。" else "退出应用会中断升级，请等待升级结束或在升级页面请求取消。")
                .setNegativeButton("继续查看") { _, _ -> page = "ota"; render() }
                .setPositiveButton("留在首页") { _, _ -> page = "home"; render() }.show()
            return
        }
        when (page) { "home" -> finish(); "settings", "recording", "player", "ota", "localDownloads" -> { if (page == "player") { model.player.stop(); playerSource = null }; page = "home"; render() }; else -> { page = "settings"; render() } }
    }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun label(text: String, size: Float = 16f, color: Int = ink): TextView = TextView(this).apply {
        this.text = text; textSize = size; setTextColor(color); setPadding(dp(20), dp(12), dp(20), dp(12))
    }
    private fun section(text: String) { body.addView(label(text, 13f, accent).apply { typeface = Typeface.DEFAULT_BOLD; setPadding(dp(20), dp(26), dp(20), dp(8)) }) }
    private fun note(text: String) { body.addView(label(text, 13f, muted)) }
    private fun row(title: String, value: String = "", enabled: Boolean = true, destructive: Boolean = false, action: (() -> Unit)? = null): RowViews {
        val item = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.WHITE); minimumHeight = dp(58) }
        val titleView = label(title, 16f, if (destructive) Color.rgb(169, 38, 47) else ink)
        item.addView(titleView)
        val valueView = if (value.isNotEmpty()) label(value, 14f, muted).apply { setPadding(dp(20), 0, dp(20), dp(14)) }.also(item::addView) else null
        item.isEnabled = enabled; item.alpha = if (enabled) 1f else 0.55f
        if (action != null) { item.isClickable = true; item.setOnClickListener { if (enabled) action() } }
        body.addView(item); body.addView(View(this).apply { setBackgroundColor(Color.rgb(232, 236, 239)) }, LinearLayout.LayoutParams(-1, dp(1)))
        return RowViews(titleView, valueView)
    }
    private fun navigate(value: String) { if (model.flow.ready) { page = value; render() } }
    private fun render() {
        if (isFinishing || isDestroyed) return
        // 扫描中保留视图实例和触摸目标，仅更新发现项，避免重建页面打断滚动/点击。
        if (page == "home" && lastPage == "home" && model.isScanning && renderedScanning && nearbyList != null) {
            updateNearbyDevices(); return
        }
        if (page == "home" && lastPage == "home" && model.flow.ready && model.library.busy &&
            !transferRenderPolicy.needsRebuild(renderedTransferRows, transferRows())) {
            updateFileTransfer(); return
        }
        renderedScanning = page == "home" && model.isScanning
        nearbyList = null; nearbyRows.clear(); nearbyPlaceholder = null
        transferSyncRow = null; transferFastRow = null; transferFileRows.clear()
        val oldScroll = if (::scroll.isInitialized && lastPage == page) scroll.scrollY else 0
        lastPage = page
        playbackTime = null; playbackProgress = null; playerElapsed = null; playerDuration = null; playerProgress = null; exportProgress = null
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.rgb(242, 244, 246)) }
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = if (Build.VERSION.SDK_INT >= 30) insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime()) else null
            if (bars != null) v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            else { @Suppress("DEPRECATION") v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom) }
            insets
        }
        val nav = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setBackgroundColor(Color.WHITE) }
        if (page != "home") nav.addView(Button(this).apply { text = "返回"; setOnClickListener { back() } })
        val title = when (page) { "home" -> if (model.flow.ready) model.sdk.connectedDevice?.serialNumber ?: "WaveNote" else "WaveNote"; "localDownloads" -> "本地下载"; "recording" -> "当前录音"; "player" -> "播放器"; "settings" -> "设备设置"; "ota" -> "蓝牙固件升级"; "mic" -> "麦克风增益"; "vcs" -> "振动传感器增益"; "power" -> "自动关机"; else -> infoTitle }
        nav.addView(label(title, if (page == "home" && model.flow.ready) 14f else 20f).apply {
            typeface = if (page == "home" && model.flow.ready) Typeface.MONOSPACE else Typeface.DEFAULT_BOLD
            if (page == "home" && model.flow.ready) { setTextColor(accent); contentDescription = "已连接设备，点击设置：$title"; setOnClickListener { navigate("settings"); model.refresh(includePower = false) } }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        if (page == "home") nav.addView(Button(this).apply {
            text = if (exportingDiagnostics) "正在导出…" else "导出日志"
            contentDescription = "导出日志"; isEnabled = !exportingDiagnostics
            setOnClickListener { exportDiagnostics(this) }
        })
        root.addView(nav)
        scroll = ScrollView(this).apply { isFillViewport = true }
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(body); root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f)); setContentView(root)
        when (page) { "home" -> home(); "localDownloads" -> localDownloadsPage(); "recording" -> recording(); "player" -> player(); "settings" -> settings(); "ota" -> ota(); "mic", "vcs" -> gain(); "power" -> power(); else -> note(infoText) }
        scroll.post { scroll.scrollTo(0, oldScroll) }; root.requestApplyInsets()
    }
    private fun home() {
        if (model.firmware.hasSession) {
            row("蓝牙固件升级", model.firmware.flow.title) { page = "ota"; render() }
        }
        section("连接设备")
        row(if (model.isScanning) "正在扫描…" else "开始扫描", enabled = !model.isScanning && !model.flow.busy && !model.flow.ready) { requestScan() }
        row(model.bluetooth) { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
        note(model.status)
        note("演示身份：本地模拟。绑定仅在本机保存，两端不共享。")
        row("本地下载") { page = "localDownloads"; refreshLocalDownloads() }
        if (model.flow.ready) {
            recordingControls()
            audioLibrary()
        }
        if (!model.flow.showsNearby) return
        section("附近设备")
        nearbyList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; body.addView(this) }
        updateNearbyDevices()
    }
    private fun refreshLocalDownloads() {
        val request = ++localDownloadsRequest
        localDownloads = emptyList(); localDownloadsStatus = "正在读取…"; render()
        model.sdk.files.listLocalAudio { items, error ->
            if (page != "localDownloads" || request != localDownloadsRequest) return@listLocalAudio
            localDownloads = items.orEmpty()
            localDownloadsStatus = error?.let { "读取失败 · ${it.code} · ${it.operation}" }
                ?: if (localDownloads.isEmpty()) "暂无已下载录音" else ""
            render()
        }
    }

    private fun localDownloadsPage() {
        row("刷新", localDownloadsStatus) { refreshLocalDownloads() }
        localDownloads.forEach { audio ->
            val mode = if (audio.mode == cn.wavenote.sdk.WaveNoteRecordMode.NOTE) "Note" else "Call"
            val size = android.text.format.Formatter.formatFileSize(this, audio.oggBytes)
            val duration = DemoRecordingClock.text(audio.durationMilliseconds / 1000)
            val completed = java.text.DateFormat.getDateTimeInstance().format(java.util.Date(audio.completedMilliseconds))
            row(audio.fileName, "${audio.serialNumber} · $mode · $size · $duration\n$completed · 点按删除") {
                confirm("删除本地音频", "仅删除本机音频及断点。") {
                    model.sdk.files.deleteLocalAudio(audio.serialNumber, audio.mode, audio.fileName) { error ->
                        if (page == "localDownloads") {
                            if (error == null) refreshLocalDownloads()
                            else { localDownloadsStatus = "删除失败 · ${error.code} · ${error.operation}"; render() }
                        }
                    }
                }
            }
        }
    }

    private fun exportDiagnostics(button: Button) {
        if (exportingDiagnostics) return
        exportingDiagnostics = true; button.isEnabled = false; button.text = "正在导出…"
        val activity = java.lang.ref.WeakReference(this)
        val exportButton = java.lang.ref.WeakReference(button)
        model.sdk.exportDiagnostics { file, error ->
            val screen = activity.get()
            if (screen != null && !screen.isFinishing && !screen.isDestroyed) {
                screen.exportingDiagnostics = false
                exportButton.get()?.let { it.isEnabled = true; it.text = "导出日志" }
                if (file != null && error == null) {
                    try {
                        val uri = DiagnosticsShareProvider.uri(screen, file)
                        val intent = Intent(Intent.ACTION_SEND).apply {
                            type = "application/octet-stream"
                            putExtra(Intent.EXTRA_STREAM, uri)
                            clipData = android.content.ClipData.newRawUri("WaveNote 诊断日志", uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        screen.startActivity(Intent.createChooser(intent, "导出日志"))
                    } catch (_: Exception) {
                        Toast.makeText(screen, "无法打开系统分享，请稍后重试。", Toast.LENGTH_LONG).show()
                    }
                } else Toast.makeText(screen, "导出日志失败，请确认已配置 SDK 并开启生产诊断后重试。", Toast.LENGTH_LONG).show()
            }
        }
    }
    private fun updateNearbyDevices() {
        val list = nearbyList ?: return
        if (model.devices.isEmpty()) {
            if (nearbyPlaceholder == null) {
                nearbyPlaceholder = label("扫描后，附近的 Note 设备会显示在这里。", 13f, muted)
                list.addView(nearbyPlaceholder)
            }
            return
        }
        nearbyPlaceholder?.let { list.removeView(it) }; nearbyPlaceholder = null
        model.devices.forEach { device ->
            val labels = nearbyRows.getOrPut(device.serialNumber) {
                val item = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.WHITE) }
                val title = label(device.serialNumber)
                val detail = label("", 14f, muted).apply { setPadding(dp(20), 0, dp(20), dp(14)) }
                item.addView(title); item.addView(detail)
                item.setOnClickListener {
                    // 读取最新广播快照，避免行复用后选中旧的扫描对象。
                    if (!model.flow.busy && !model.flow.ready) model.devices.firstOrNull { it.serialNumber == device.serialNumber }?.let(model::select)
                }
                list.addView(item)
                list.addView(View(this).apply { setBackgroundColor(Color.rgb(232, 236, 239)) }, LinearLayout.LayoutParams(-1, dp(1)))
                title to detail
            }
            val text = "${device.name ?: "Note"} · ${device.rssi} dBm · ${if (model.identity.isBound(device.serialNumber)) "已绑定" else "未绑定"}"
            if (labels.second.text.toString() != text) labels.second.text = text
        }
    }
    private fun recordingControls() {
        section("录音控制")
        val state = model.sdk.recording.snapshot.state
        val canStart = !model.flow.busy && !model.library.busy && state == cn.wavenote.sdk.WaveNoteRecordingState.STOPPED
        val canStop = !model.flow.busy && !model.library.busy && (state == cn.wavenote.sdk.WaveNoteRecordingState.RECORDING || state == cn.wavenote.sdk.WaveNoteRecordingState.PAUSED)
        row("开始录音", "设备空闲时开始录音", enabled = canStart) { model.startRecording() }
        row("停止录音", "结束正在进行或已暂停的录音", enabled = canStop, destructive = true) { model.stopRecording() }
    }
    private fun audioLibrary() {
        if (model.library.isRecording) {
            section("当前录音")
            row(if (model.library.recording.state == 3) "录音已暂停" else "正在录音", "点击查看当前文件名和录音时长 · 文件同步已暂停") { navigate("recording") }
            return
        }
        section("录音文件")
        transferSyncRow = row(if (model.library.busy) "停止同步" else "重新同步文件", "${model.library.syncCountText}\n${model.library.message}", enabled = model.library.busy || !model.flow.busy) {
            if (model.library.busy) model.library.stop() else model.syncFiles()
        }
        transferFastRow = row(model.fastTransferTitle, model.fastTransferDetail, enabled = model.fastTransferActive || model.flow.ready) { requestFastTransfer() }
        model.library.rows.forEach(::audioFileRow)
        renderedTransferRows = transferRows()
        if (model.player.message.isNotEmpty()) note(model.player.message)
        note("音频仅保存在本机。长按已完成文件可删除本地音频。下载中停止同步会保留断点；若设备未确认停止，蓝牙可能断开，需重新连接。")
    }
    /** 已完成文件从列表进入独立播放器，避免播放状态挤占同步列表。 */
    private fun audioFileRow(item: DemoAudioRow) {
        val path = item.localPath
        val percent = if (item.file.size > 0) (item.received.toDouble() / item.file.size * 100).toInt() else 0
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.WHITE); setPadding(dp(20), dp(14), dp(20), dp(14))
            minimumHeight = dp(74)
        }
        if (path != null && !model.library.busy) {
            container.setOnLongClickListener {
                confirm("删除本地音频", "仅删除本机已下载的音频，不会删除设备文件。") {
                    model.library.deleteLocalAudio(item.file) { error ->
                        if (error != null) { model.status = error; render() }
                    }
                }
                true
            }
        }
        val details = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        details.addView(label(item.file.name).apply { setPadding(0, 0, 0, dp(4)) })
        val detail = label(audioFileDetail(item), 13f, muted).apply { setPadding(0, 0, 0, 0) }
        details.addView(detail)
        container.addView(details, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(12) })
        val accessory = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER }
        container.addView(accessory, LinearLayout.LayoutParams(dp(if (path != null) 64 else 80), -2))
        if (path != null) {
            accessory.addView(Button(this, null, android.R.attr.borderlessButtonStyle).apply {
                text = "播放"
                textSize = 16f; isAllCaps = false; minWidth = 0; minimumWidth = 0
                minHeight = dp(48); minimumHeight = dp(48); setPadding(0, 0, 0, 0)
                setTextColor(android.content.res.ColorStateList(
                    arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()), intArrayOf(muted, accent)))
                isEnabled = !model.library.busy
                contentDescription = "$text ${item.file.name}"
                setOnClickListener { openPlayer(path, item.file.name) }
            }, LinearLayout.LayoutParams(-1, -2))
        } else {
            val progress = audioProgressBar().apply {
                progress = percent * 10; contentDescription = "下载进度 $percent% ${item.file.name}"
            }
            accessory.addView(progress, LinearLayout.LayoutParams(-1, dp(4)))
            transferFileRows[item.file.key] = AudioFileViews(detail, progress)
        }
        body.addView(container)
        body.addView(View(this).apply { setBackgroundColor(Color.rgb(232, 236, 239)) }, LinearLayout.LayoutParams(-1, dp(1)))
    }
    private fun transferRows() = model.library.rows.map { it.file.key to it.localPath }
    private fun audioFileDetail(item: DemoAudioRow): String {
        val percent = if (item.file.size > 0) (item.received.toDouble() / item.file.size * 100).toInt() else 0
        return "${if (item.file.mode == 1) "Note" else "Call"} · ${item.status} · $percent%${item.speedText}${item.durationText}\n${android.text.format.Formatter.formatFileSize(this, item.received)} / ${android.text.format.Formatter.formatFileSize(this, item.file.size)}"
    }
    /** 传输只替换会变动的文本和进度；文件增删或完成后才重建行。 */
    private fun updateFileTransfer() {
        transferSyncRow?.apply {
            title.text = "停止同步"
            value?.text = "${model.library.syncCountText}\n${model.library.message}"
        }
        transferFastRow?.apply { title.text = model.fastTransferTitle; value?.text = model.fastTransferDetail }
        model.library.rows.forEach { item ->
            transferFileRows[item.file.key]?.let { views ->
                val percent = if (item.file.size > 0) (item.received.toDouble() / item.file.size * 100).toInt() else 0
                views.detail.text = audioFileDetail(item)
                views.progress?.apply { progress = percent * 10; contentDescription = "下载进度 $percent% ${item.file.name}" }
            }
        }
    }
    private fun openPlayer(source: String, fileName: String) {
        playerSource = source
        playerFileName = fileName
        page = "player"
        model.player.load(source)
        render()
    }
    private fun audioProgressBar() = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
        max = 1000
        progressTintList = android.content.res.ColorStateList.valueOf(accent)
        progressBackgroundTintList = android.content.res.ColorStateList.valueOf(Color.rgb(225, 229, 234))
    }
    private fun player() {
        val source = playerSource
        if (source == null) { page = "home"; render(); return }
        if (model.player.path != source) model.player.load(source)
        section(playerFileName)
        note("实时播放可选择降噪等级；导出会在后台生成降噪 WAV，原始录音不会被修改。")
        val seek = SeekBar(this).apply {
            max = 1000
            progress = (model.player.fraction * 1000).toInt()
            contentDescription = "播放进度 ${model.player.timeText}"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {}
                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) { model.player.seek(model.player.duration * (bar?.progress ?: 0) / 1000) }
            })
        }
        playerProgress = seek
        body.addView(seek, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(20), dp(16), dp(20), 0) })
        val times = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        playerElapsed = label(DemoRecordingClock.text(model.player.position / 1_000), 14f, muted).apply { typeface = Typeface.MONOSPACE }
        playerDuration = label(DemoRecordingClock.text(model.player.duration / 1_000), 14f, muted).apply { typeface = Typeface.MONOSPACE; gravity = Gravity.END }
        times.addView(playerElapsed, LinearLayout.LayoutParams(0, -2, 1f)); times.addView(playerDuration, LinearLayout.LayoutParams(0, -2, 1f)); body.addView(times)
        val controls = LinearLayout(this).apply { gravity = Gravity.CENTER }
        controls.addView(Button(this).apply { text = "后退 15 秒"; isEnabled = !model.player.preparing; setOnClickListener { model.player.skip(-15) } })
        controls.addView(Button(this).apply { text = if (model.player.playing) "暂停" else "播放"; isEnabled = !model.player.preparing && !model.player.exporting; setOnClickListener { model.player.toggle() } })
        controls.addView(Button(this).apply { text = "前进 15 秒"; isEnabled = !model.player.preparing; setOnClickListener { model.player.skip(15) } })
        body.addView(controls)
        section("降噪等级")
        val levels = listOf("关闭" to cn.wavenote.audio.player.NoiseSuppressionLevel.OFF, "轻度" to cn.wavenote.audio.player.NoiseSuppressionLevel.LIGHT, "均衡" to cn.wavenote.audio.player.NoiseSuppressionLevel.BALANCED, "强力" to cn.wavenote.audio.player.NoiseSuppressionLevel.STRONG)
        val choices = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL; gravity = Gravity.CENTER }
        levels.forEach { (title, level) -> choices.addView(RadioButton(this).apply { text = title; isChecked = model.player.noiseLevel == level; isEnabled = !model.player.exporting; setOnClickListener { model.player.setNoiseSuppressionLevel(level) } }) }
        body.addView(choices)
        val export = Button(this).apply {
            text = if (model.player.exporting) "正在导出降噪音频…" else "导出降噪 WAV"
            isEnabled = !model.player.preparing && !model.player.exporting && model.player.noiseLevel != cn.wavenote.audio.player.NoiseSuppressionLevel.OFF
            setOnClickListener { createDenoisedDocument() }
        }
        body.addView(export, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(20), dp(12), dp(20), 0) })
        exportProgress = audioProgressBar().apply { progress = (model.player.exportProgress * 1000).toInt(); visibility = if (model.player.exporting) View.VISIBLE else View.GONE }
        body.addView(exportProgress, LinearLayout.LayoutParams(-1, dp(4)).apply { setMargins(dp(20), dp(4), dp(20), 0) })
        note(model.player.message)
    }
    private fun createDenoisedDocument() {
        val name = java.io.File(playerFileName).nameWithoutExtension.ifBlank { "recording" } + "-denoised.wav"
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "audio/wav"
            putExtra(Intent.EXTRA_TITLE, name)
        }, REQUEST_EXPORT_DENOISED)
    }
    private fun recording() {
        section("当前录音")
        val value = model.library.recording
        row("状态", when (value.state) { 2 -> "正在录音"; 3 -> "录音已暂停"; 1 -> "录音已停止"; else -> "未知" })
        row("文件名称", value.name ?: "未知")
        row(if (model.recordingClock.estimated) "录音时长（估算）" else "本次连接已观察时长", if (model.library.isRecording) DemoRecordingClock.text(model.recordingClock.seconds()) else "—")
        note("设备没有提供总时长字段。文件名含有效 Unix 秒时间戳时据此估算，并扣除本次连接观察到的暂停；连接前的暂停无法还原。无法解析时仅累计本次观察时长。停止录音后自动同步文件。")
    }
    private fun requestScan() {
        val permissions = if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT) else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        val missing = permissions.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1) else model.scan()
    }
    private fun requestFastTransfer() {
        if (model.fastTransferActive) { model.toggleFastTransfer(); return }
        val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES else Manifest.permission.ACCESS_FINE_LOCATION
        if (checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) model.toggleFastTransfer()
        else requestPermissions(arrayOf(permission), 2)
    }
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1) {
            if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) { model.status = "权限已授予，请点击开始扫描。" }
            else model.status = "蓝牙权限未授予，请点击蓝牙状态前往系统设置，允许权限后重试。"
            render()
        } else if (requestCode == 2) {
            if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) model.toggleFastTransfer()
            else { model.status = "Wi-Fi 快传权限未授予，请前往系统设置允许后重试。"; render() }
        }
    }
    @Deprecated("Activity result API compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_OTA_FILE && resultCode == RESULT_OK) {
            data?.data?.let(::importOtaFile)
        }
        if (requestCode == REQUEST_EXPORT_DENOISED && resultCode == RESULT_OK) {
            data?.data?.let(model.player::exportDenoised)
        }
    }
    private fun info(title: String, text: String) { infoTitle = title; infoText = text; navigate("info") }
    private fun settings() {
        val s = model.snapshot; val idle = !model.flow.busy
        section("通用")
        row("刷新设备状态", enabled = idle) { model.refresh() }; note(model.status)
        row("设备名称", s?.deviceName ?: model.sdk.connectedDevice?.name ?: "未知")
        row("SN", model.sdk.connectedDevice?.serialNumber ?: "未知")
        val mode = when (model.mode) { 1 -> "Note 模式"; 2 -> "Call 模式"; else -> "未知" }
        row("模式", mode) { info("录音模式", "当前：$mode\n\nNote 模式用于现场录音；Call 模式用于通话录音。请使用设备物理开关切换，页面随设备状态更新。") }
        val charging = when (s?.charging) { 1 -> "充电中"; 0 -> "未充电"; else -> "未知" }
        val battery = s?.batteryLevel?.let { "$it%" } ?: "未知"
        row("电量", "$battery · $charging") { info("电量", "电量：$battery\n充电状态：$charging\n\n电量较低时请及时充电。") }
        body.addView(LinearLayout(this).apply {
            setBackgroundColor(Color.WHITE)
            setPadding(dp(20), 0, dp(20), dp(8))
            for ((title, setting) in listOf("获取充电状态" to WaveNoteSetting.CHARGING, "获取电量" to WaveNoteSetting.BATTERY)) {
                addView(Button(context).apply {
                    text = title
                    isEnabled = model.flow.ready && idle
                    setOnClickListener { model.readSettings(listOf(setting)) }
                }, LinearLayout.LayoutParams(0, -2, 1f))
            }
        })
        val disk = if (s?.storageUsed != null && s.storageTotal != null && s.storageTotal!! > 0) "${s.storageUsed} / ${s.storageTotal}（${(s.storageUsed!!.toDouble() / s.storageTotal!! * 100).toInt()}%）" else "未知"
        row("存储", disk) { info("设备存储", "已用 / 总量：$disk\n\n容量保留设备原始单位。此页面仅查看使用情况，不清空设备内容。") }
        row("固件版本", s?.firmwareVersion ?: "未知")
        row("蓝牙固件升级", "本地固件") { navigate("ota") }
        row("自动关机", DemoFlow.minutes(s?.autoPowerOffMinutes), enabled = idle) { navigate("power") }
        section("隐私与安全")
        body.addView(Switch(this).apply {
            text = "USB 访问 · ${DemoValues.usb(s?.usbEnabled)}"
            setPadding(dp(20), dp(16), dp(20), dp(16)); isChecked = s?.usbEnabled == 1; isEnabled = idle && DemoValues.canSetUSB(s?.usbEnabled)
            setOnCheckedChangeListener { _, checked -> model.control { model.sdk.deviceSettings.setUSBEnabled(checked, it) } }
        })
        note("开启后允许通过 USB 访问设备内容。此状态不表示线缆是否连接。")
        section("高级录音设置")
        row("麦克风增益", s?.microphoneGain?.toString() ?: "未知", enabled = idle) { draft = s?.microphoneGain?.toString() ?: ""; navigate("mic") }
        row("振动传感器增益", s?.vibrationGain?.toString() ?: "未知", enabled = idle) { draft = s?.vibrationGain?.toString() ?: ""; navigate("vcs") }
        note("原始整数 0–255，数值不代表分贝或百分比。")
        row("录音文件时长", "1–5 小时 · 达到时长后自动新建文件", enabled = idle) { chooseRecordingDuration() }
        section("调试")
        body.addView(Switch(this).apply {
            text = "设备文件 Log · ${when (s?.deviceLog) { 0 -> "关闭"; 1 -> "打开"; else -> "未知" }}"
            setPadding(dp(20), dp(16), dp(20), dp(16)); isChecked = s?.deviceLog == 1; isEnabled = idle && s?.deviceLog != null
            setOnCheckedChangeListener { _, checked -> model.control { model.sdk.maintenance.setDeviceLogEnabled(checked, it) } }
        })
        note("查询 110 获取设备状态；开关发送 222 并回读确认。与 SDK 控制台日志独立。")
        section("连接管理")
        row("断开连接", enabled = idle, destructive = true) { model.disconnect() }
        row("解绑设备", enabled = idle, destructive = true) { confirm("解绑设备", "仅解除本机演示账户归属，不清空设备内容。") { model.unbind() } }
        row("解绑设备并清空内容", enabled = idle, destructive = true) { confirm("解绑设备并清空内容", "R202 将解除本机演示账户归属并永久清空设备内容，此操作不可恢复；其他设备仅解绑。") { model.unbind(eraseDeviceFiles = true) } }
        note("演示身份：本地模拟")
    }
    private fun ota() {
        val session = model.firmware
        section("本地蓝牙固件")
        row(if (session.importing) "正在导入固件…" else "选择固件文件", enabled = session.canChoose) {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                type = "*/*"; addCategory(Intent.CATEGORY_OPENABLE)
            }, REQUEST_OTA_FILE)
        }
        note(session.file?.let { "固件：${session.originalName}\n大小：${android.text.format.Formatter.formatFileSize(this, session.fileBytes)}（${session.fileBytes} 字节）" } ?: "尚未选择固件")
        if (session.importMessage.isNotEmpty()) note(session.importMessage)
        note(session.deviceText())
        row("开始升级", enabled = session.canStart) {
            val ticket = session.flow.generation
            val serial = model.sdk.connectedDevice?.serialNumber ?: return@row
            confirm("升级蓝牙固件", "${session.currentDeviceText()}\n\n固件：${session.originalName}\n大小：${android.text.format.Formatter.formatFileSize(this, session.fileBytes)}\n\n确认固件适用于此设备，并在升级期间保持设备供电。") {
                session.start(ticket, serial)
            }
        }
        section("升级状态")
        note(session.flow.title + " · " + session.flow.percent + "%")
        body.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; progress = session.flow.percent; setPadding(dp(20), 0, dp(20), 0)
        })
        note(session.message)
        row(if (session.flow.cancelPending) "等待取消结果…" else "请求取消升级", enabled = session.canCancel) { session.cancel() }
        note("升级期间请保持设备供电并将应用留在前台。设备可能重启、重新连接；99% 时仍须等待升级结果。")
    }
    private fun importOtaFile(uri: Uri) {
        model.firmware.importFile(uri)
    }
    private fun gain() {
        section("原始增益值")
        note("请输入 0–255 整数，点击保存后等待设备回读确认。")
        val input = EditText(this).apply { inputType = InputType.TYPE_CLASS_NUMBER; setSingleLine(); textSize = 28f; typeface = Typeface.MONOSPACE; hint = "0–255"; setText(draft); isEnabled = !model.flow.busy }
        body.addView(input, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(20), dp(16), dp(20), dp(16)) })
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { draft = s.toString() }
            override fun afterTextChanged(s: Editable?) {}
        })
        val steps = LinearLayout(this)
        for ((label, delta) in listOf("−1" to -1, "+1" to 1)) steps.addView(Button(this).apply {
            text = label; isEnabled = !model.flow.busy
            setOnClickListener { input.setText(((DemoFlow.gain(draft) ?: 0) + delta).coerceIn(0, 255).toString()) }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        body.addView(steps)
        row("保存", enabled = !model.flow.busy) {
            val value = DemoFlow.gain(draft)
            if (value == null) { model.status = "请输入 0–255 范围内的整数。"; render() }
            else { val microphone = page == "mic"; model.control { if (microphone) model.sdk.deviceSettings.setMicrophoneGain(value, it) else model.sdk.deviceSettings.setVibrationGain(value, it) } }
        }
        note(model.status)
    }
    private fun power() {
        section("空闲等待时间")
        note("当前：${DemoFlow.minutes(model.snapshot?.autoPowerOffMinutes)}")
        listOf(1, 15, 30, 60, 300, 0).forEach { value ->
            row(DemoFlow.minutes(value), if (model.snapshot?.autoPowerOffMinutes == value) "已选择" else "", enabled = !model.flow.busy) { model.control { model.sdk.deviceSettings.setAutoPowerOff(value, it) } }
        }
        note(model.status)
        row("立即关机", enabled = !model.flow.busy, destructive = true) { confirm("立即关机？", "将中断设备连接。若只有断连通知，结果仍可能未确认。") { model.control(shutdown = true) { model.sdk.maintenance.shutdown(it) } } }
    }
    private fun chooseRecordingDuration() {
        val hours = (1..5).toList()
        val choices = hours.map { if (it == 5) "5 小时（设备默认）" else "$it 小时" }.toTypedArray()
        dialog = AlertDialog.Builder(this)
            .setTitle("录音文件时长")
            .setItems(choices) { _, item ->
                val selected = hours[item]
                model.control(confirmation = "录音文件时长已设为 $selected 小时") {
                    model.sdk.deviceSettings.setMaximumRecordingDuration(selected, it)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }
    private fun confirm(title: String, text: String, action: () -> Unit) {
        dialog = AlertDialog.Builder(this).setTitle(title).setMessage(text).setNegativeButton("取消", null).setPositiveButton("确认") { _, _ -> if (model.flow.ready && !model.flow.busy) action() }.show()
    }
}
