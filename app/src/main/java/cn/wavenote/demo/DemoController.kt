package cn.wavenote.demo

import android.content.Context
import android.os.Handler
import android.os.Looper
import cn.wavenote.sdk.*
import java.security.MessageDigest
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64

class DemoIdentityProvider(context: Context) : WaveNoteIdentityProvider {
    companion object {
        // DEV ONLY. This reference key may only be used with development firmware.
        // Production signing must happen in the cloud; never ship a production private key in an APK.
        private val demoR202CloudPrivateKeyPkcs8B64 = BuildConfig.DEMO_R202_CLOUD_PRIVATE_KEY_PKCS8_B64.takeIf(String::isNotBlank)

    }
    private val prefs = context.getSharedPreferences("demo.ownership", Context.MODE_PRIVATE)
    private val userKeyPairs = mutableMapOf<String, java.security.KeyPair>()
    private val store = DemoOwnershipStore({ prefs.all.mapNotNull { (key, value) -> (value as? String)?.let { key to it } }.toMap() },
        { values -> prefs.edit().clear().also { edit -> values.forEach { (key, value) -> edit.putString(key, value) } }.apply() })
    private fun hash(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
    fun isBound(sn: String) = store.owner(hash(sn)) == hash("demo-user")
    override fun checkOwnership(serialNumber: String, userIdentifier: String, completion: WaveNoteCompletion<WaveNoteOwnership>) {
        val owner = store.owner(hash(serialNumber))
        completion.complete(when (owner) { null -> WaveNoteOwnership.UNBOUND; hash(userIdentifier) -> WaveNoteOwnership.CURRENT_USER; else -> WaveNoteOwnership.ANOTHER_USER }, null)
    }
    override fun bind(serialNumber: String, userIdentifier: String, completion: WaveNoteControlCompletion) {
        completion.complete(if (store.bind(hash(serialNumber), hash(userIdentifier))) null else WaveNoteError(WaveNoteErrorCode.DEVICE_BOUND_TO_ANOTHER_USER, "bind"))
    }
    override fun unbind(serialNumber: String, userIdentifier: String, completion: WaveNoteControlCompletion) {
        completion.complete(if (store.unbind(hash(serialNumber), hash(userIdentifier))) null else WaveNoteError(WaveNoteErrorCode.CLOUD_UNBIND_FAILED, "unbind"))
    }
    override fun fetchDeviceSignature(serialNumber: String, userIdentifier: String, completion: WaveNoteCompletion<WaveNoteDeviceSignature>) {
        // DEVELOPMENT ONLY: production apps must request this fresh signature from their cloud service.
        // Never embed a production cloud private key in an APK or write key material to logs.
        try {
            val factory = KeyFactory.getInstance("RSA")

            val privateKey = factory.generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(demoR202CloudPrivateKeyPkcs8B64)))
            val signature = Signature.getInstance("SHA256withRSA").apply { initSign(privateKey); update(serialNumber.toByteArray(Charsets.US_ASCII)) }.sign()
            completion.complete(WaveNoteDeviceSignature(Base64.getEncoder().encodeToString(signature)), null)
        } catch (_: Exception) { completion.complete(null, WaveNoteError(WaveNoteErrorCode.IDENTITY_PROVIDER_UNAVAILABLE, "demoR202DeviceSignature")) }
    }
    override fun fetchUserKeyPair(userIdentifier: String, completion: WaveNoteCompletion<WaveNoteUserKeyPair>) {
        // This Demo keeps development material in memory only. Production Providers need per-user secure storage.
        try {
            val pair = synchronized(userKeyPairs) { userKeyPairs.getOrPut(hash(userIdentifier)) {
                val public = BuildConfig.DEMO_R202_USER_PUBLIC_KEY_B64.takeIf(String::isNotBlank)
                val private = BuildConfig.DEMO_R202_USER_PRIVATE_KEY_PKCS8_B64.takeIf(String::isNotBlank)
                if (public != null && private != null) {
                    val factory = KeyFactory.getInstance("RSA")
                    java.security.KeyPair(factory.generatePublic(java.security.spec.X509EncodedKeySpec(Base64.getDecoder().decode(public))),
                        factory.generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(private))))
                } else java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            } }
            completion.complete(WaveNoteUserKeyPair(Base64.getEncoder().encodeToString(pair.public.encoded), Base64.getEncoder().encodeToString(pair.private.encoded)), null)
        } catch (_: Exception) { completion.complete(null, WaveNoteError(WaveNoteErrorCode.IDENTITY_PROVIDER_UNAVAILABLE, "demoR202UserKeyPair")) }
    }
}

class DemoController(context: Context) : WaveNoteSDKDelegate, WaveNoteDeviceSettingsDelegate, WaveNoteRecordingDelegate, WaveNoteFilesDelegate, WaveNoteWiFiDelegate {
    val sdk = WaveNoteSDK.getInstance(context)
    val identity = DemoIdentityProvider(context)
    val flow = DemoFlow()
    val library = DemoAudioLibrary()
    val recordingClock = DemoRecordingClock()
    val player = DemoNativePlayer(context.applicationContext)
    private var libraryToken: Int? = null
    private var audioSession = 0
    private var scheduledSync = 0
    private var progressFile: DemoAudioFile? = null
    // 单调时钟：仅统计 FINISHING 到 completion，包含收尾和索引提交，不含传输。
    private var oggStartedAt: Long? = null
    private var progressID: java.util.UUID? = null
    private var progressCallback: ((Long) -> Unit)? = null
    private var syncTransport = WaveNoteTransferTransport.BLUETOOTH
    private var syncSerialNumber: String? = null
    private var wifiWorkflow = false
    private var pendingFastTransferStart = false
    private val wifiFallback = DemoWiFiFallback()
    private var wifiOpenOperation: WaveNoteOperation? = null
    private var wifiResult = ""
    val fastTransferActive get() = wifiWorkflow
    val fastTransferTitle get() = if (wifiWorkflow) "关闭 Wi-Fi 快传" else "使用 Wi-Fi 快传"
    val fastTransferDetail get() = when (sdk.wifi.snapshot.state) {
        WaveNoteWiFiState.ENABLING -> "正在让设备开启热点…"
        WaveNoteWiFiState.JOINING -> "正在加入设备热点…"
        WaveNoteWiFiState.CONNECTING -> "正在连接快速传输通道…"
        WaveNoteWiFiState.READY -> "Wi-Fi 快传已就绪"
        WaveNoteWiFiState.CLOSING -> "正在关闭 Wi-Fi 快传…"
        WaveNoteWiFiState.RESTORING_BLUETOOTH -> "正在恢复蓝牙连接…"
        WaveNoteWiFiState.FAILED -> if (sdk.wifi.snapshot.error?.let { DemoValues.isOptionalWiFiFallback(it.code, it.operation) } == true)
            "未选择 Wi-Fi，等待设备关闭热点并恢复蓝牙" else "Wi-Fi 快传失败"
        else -> "可在文件同步过程中切换，未完成文件会从断点继续"
    }
    var changed: (() -> Unit)? = null
    val firmware = DemoBluetoothFirmware(context, sdk) { changed?.invoke() }
    var devices = emptyList<WaveNoteDiscoveredDevice>(); private set
    var snapshot: WaveNoteSettingsSnapshot? = null; private set
    var mode: Int? = null; private set
    var status = "点击开始扫描，选择身边的 Note 设备。"
    var bluetooth = "正在检查蓝牙状态"; private set
    private val handler = Handler(Looper.getMainLooper())
    private var scanGeneration = 0
    private var scanning = false
    val isScanning: Boolean get() = scanning
    private var unbindCompleted = false
    init {
        sdk.delegate = this; sdk.deviceSettings.delegate = this; sdk.recording.delegate = this; sdk.files.delegate = this; sdk.wifi.delegate = this
        configureLibrary()
        android.util.Log.i("WaveNoteDemo", "SDK version=${WaveNoteSDK.SDK_VERSION}")
        // Demo 在 Debug / Release 均默认输出 SDK 脱敏日志到 Logcat。
        sdk.openLog(true)
        sdk.setProductionDiagnosticsEnabled(true)
        sdk.configure(WaveNoteSDKConfiguration("demo-user", enableAutoReconnect = true, identityProvider = identity, enableLiveAudio = true))
    }
    fun dispose() { changed = null; firmware.dispose(); resetAudio(); player.dispose(); sdk.files.delegate = null; sdk.wifi.delegate = null; handler.removeCallbacksAndMessages(null); sdk.disconnectDevice(); sdk.delegate = null; sdk.deviceSettings.delegate = null; sdk.recording.delegate = null }
    fun scan() {
        if (scanning || flow.busy || flow.ready) return
        // startScanning 会重新读取系统权限与蓝牙状态，不能用上次 UNAUTHORIZED 快照阻止重试。
        flow.invalidate(); scanGeneration++; val token = scanGeneration
        devices = emptyList(); scanning = true; status = "正在扫描…"; changed?.invoke(); sdk.startScanning()
        handler.postDelayed({
            if (scanGeneration == token && scanning) {
                scanning = false; status = if (devices.isEmpty()) "未发现设备，请靠近设备后重新扫描。" else "扫描完成，请选择设备。"; changed?.invoke()
            }
        }, 8200)
    }
    fun select(device: WaveNoteDiscoveredDevice) {
        if (System.currentTimeMillis() - device.lastSeenMillis > 30000) { status = "扫描结果已过期，请重新扫描后选择设备。"; changed?.invoke(); return }
        val (token, route) = flow.select(identity.isBound(device.serialNumber), true) ?: return
        scanning = false; scanGeneration++
        status = if (route == DemoFlow.Route.BIND) "正在绑定…" else "正在连接…"; changed?.invoke()
        if (route == DemoFlow.Route.CONNECT) { sdk.connect(device); return }
        sdk.bind(device) { _, error ->
            if (flow.accepts(token)) {
                if (flow.bound(token, error == null)) { status = "绑定完成，正在连接…"; changed?.invoke(); sdk.connect(device) }
                else { status = error?.let(::errorText) ?: "绑定未完成"; changed?.invoke() }
            }
        }
    }
    fun refresh(includePower: Boolean = true) {
        val items = buildList {
            add(WaveNoteSetting.HARDWARE)
            if (includePower) {
                add(WaveNoteSetting.BATTERY)
                add(WaveNoteSetting.CHARGING)
            }
            addAll(listOf(WaveNoteSetting.STORAGE, WaveNoteSetting.RECORDING, WaveNoteSetting.MICROPHONE_GAIN,
                WaveNoteSetting.VIBRATION_GAIN, WaveNoteSetting.AUTO_POWER_OFF, WaveNoteSetting.DEVICE_LOG))
        }
        readSettings(items)
    }

    fun readSettings(items: List<WaveNoteSetting>) {
        val token = flow.beginSetting() ?: return
        status = "正在读取设备设置…"; changed?.invoke()
        DemoReadSequence.run<WaveNoteSetting, WaveNoteError>(items, { flow.accepts(token) && flow.ready }, { item, done ->
            sdk.deviceSettings.query(item) { value, error ->
                if (flow.accepts(token) && flow.ready) {
                    if (error != null) done(error)
                    else if (value == null) done(WaveNoteError(WaveNoteErrorCode.INVALID_DEVICE_RESPONSE, "query"))
                    else { snapshot = value; mode = sdk.recording.snapshot.mode; changed?.invoke(); done(null) }
                }
            }
        }, { error ->
            if (flow.finish(token)) { status = error?.let(::errorText) ?: "设备设置已更新"; changed?.invoke() }
        })
    }

    fun control(shutdown: Boolean = false, confirmation: String? = null, action: (WaveNoteControlCompletion) -> Unit) {
        val token = flow.beginSetting() ?: run { status = "设备忙碌，请等待当前操作完成。"; changed?.invoke(); return }
        status = when {
            shutdown -> "正在请求关机，等待设备确认…"
            confirmation != null -> "正在保存，等待设备确认…"
            else -> "正在保存，等待设备回读…"
        }
        changed?.invoke()
        action(WaveNoteControlCompletion { error ->
            if (flow.accepts(token) || (shutdown && !flow.ready && flow.generation == token + 1)) {
                flow.finish(token)
                status = error?.let(::errorText) ?: confirmation ?: if (shutdown) "设备已确认关机请求" else "已保存并确认设备状态"
                changed?.invoke()
            }
        })
    }
    /** 只允许空闲设备开始录音；最终状态以 recording delegate 为准。 */
    fun startRecording() = controlRecording(starting = true)
    /** 允许停止正在录音或已暂停的设备录音。 */
    fun stopRecording() = controlRecording(starting = false)
    private fun controlRecording(starting: Boolean) {
        if (!flow.ready) return
        if (library.busy) { status = "文件同步中，请等待同步完成后再操作录音。"; changed?.invoke(); return }
        val token = flow.beginSetting() ?: run { status = "设备忙碌，请等待当前操作完成。"; changed?.invoke(); return }
        val state = sdk.recording.snapshot.state
        val canControl = if (starting) state == WaveNoteRecordingState.STOPPED else state == WaveNoteRecordingState.RECORDING || state == WaveNoteRecordingState.PAUSED
        if (!canControl) { flow.finish(token); status = "录音状态未知，请稍后重试。"; changed?.invoke(); return }
        status = if (starting) "正在开启录音…" else "正在停止录音…"; changed?.invoke()
        val completion = WaveNoteControlCompletion { error ->
            if (flow.accepts(token) && flow.ready) {
                flow.finish(token)
                status = error?.let(::errorText) ?: if (starting) "录音已开启，文件同步已暂停。" else "录音已停止，准备同步文件。"
                changed?.invoke()
            }
        }
        if (starting) sdk.recording.start(completion) else sdk.recording.stop(completion)
    }
    fun disconnect() { if (firmware.flow.protectsExit) { status = "正在升级固件，请等待升级结束后再断开连接。"; changed?.invoke(); return }; if (!flow.busy) sdk.disconnectDevice() }
    fun toggleFastTransfer() {
        if (wifiWorkflow) {
            status = "正在停止 Wi-Fi 传输，随后恢复蓝牙…"
            if (library.busy) library.stop() else closeFastTransferAfterSync()
            changed?.invoke(); return
        }
        if (!flow.ready || sdk.recording.snapshot.state != WaveNoteRecordingState.STOPPED) {
            status = "请等待设备连接就绪且停止录音后再开启 Wi-Fi 快传。"; changed?.invoke(); return
        }
        if (library.busy) {
            pendingFastTransferStart = true; status = "正在保存当前下载断点，随后切换 Wi-Fi 快传…"
            library.stop(); changed?.invoke(); return
        }
        startSync(WaveNoteTransferTransport.WIFI)
    }
    fun unbind(eraseDeviceFiles: Boolean = false) {
        if (firmware.flow.protectsExit) { status = "正在升级固件，请等待升级结束后再解绑。"; changed?.invoke(); return }
        val token = flow.beginSetting() ?: return
        val clearsDeviceFiles = eraseDeviceFiles && sdk.connectedDevice?.serialNumber?.startsWith("R202") == true
        status = if (clearsDeviceFiles) "正在解绑并清空内容…" else "正在解绑…"; changed?.invoke()
        sdk.unbindCurrentDevice(eraseDeviceFiles) { error ->
            if (flow.accepts(token) || (!flow.ready && flow.generation == token + 1)) {
                flow.finish(token); status = error?.let(::errorText) ?: if (clearsDeviceFiles) "已解绑，设备内容已清空。" else "已解绑，设备内容保留。"; changed?.invoke()
            }
        }
    }
    override fun didUpdateBluetoothState(sdk: WaveNoteSDK, state: WaveNoteBluetoothState) {
        bluetooth = listOf("蓝牙状态未知", "蓝牙未授权 · 可前往系统设置", "此设备不支持蓝牙", "蓝牙已关闭", "蓝牙已开启", "蓝牙正在重置")[state.value]
        if (wifiFallback.pending && state in listOf(WaveNoteBluetoothState.UNAUTHORIZED, WaveNoteBluetoothState.UNSUPPORTED, WaveNoteBluetoothState.POWERED_OFF)) {
            failWiFiFallback()
        } else changed?.invoke()
    }
    override fun didUpdateDiscoveredDevices(sdk: WaveNoteSDK, devices: List<WaveNoteDiscoveredDevice>) { this.devices = devices; changed?.invoke() }
    override fun didChangeConnectionState(sdk: WaveNoteSDK, state: WaveNoteConnectionState, device: WaveNoteDevice?) {
        firmware.connectionChanged()
        if (state == WaveNoteConnectionState.DISCONNECTED && flow.selecting) return
        if (wifiWorkflow && state != WaveNoteConnectionState.READY) {
            if (wifiFallback.pending && state == WaveNoteConnectionState.FAILED) { failWiFiFallback(); return }
            status = if (state in listOf(WaveNoteConnectionState.CONNECTING, WaveNoteConnectionState.DISCOVERING_SERVICES, WaveNoteConnectionState.RECONNECTING))
                "Wi-Fi 已关闭，正在恢复蓝牙连接…" else fastTransferDetail
            changed?.invoke(); return
        }
        when (state) {
            WaveNoteConnectionState.READY -> {
                if (wifiFallback.pending) { resumeWiFiFallback(); return }
                if (wifiWorkflow && !library.busy && sdk.wifi.snapshot.state !in listOf(WaveNoteWiFiState.READY, WaveNoteWiFiState.CLOSING)) { finishFastTransferWorkflow(); return }
                if (!flow.ready) { flow.connected(); snapshot = null; mode = null; audioSession++; library.invalidate(); observeRecording(sdk.recording.snapshot); scheduleSync() }
                status = "已连接，点击顶部 SN 查看设备设置。"
            }
            WaveNoteConnectionState.DISCONNECTED, WaveNoteConnectionState.FAILED -> {
                resetAudio()
                if (state == WaveNoteConnectionState.FAILED) flow.invalidate() else flow.disconnected(); snapshot = null; mode = null
                status = if (unbindCompleted) "已解绑，设备内容保留。" else if (state == WaveNoteConnectionState.FAILED) "连接失败，请重新扫描。" else "已断开，请重新扫描连接。"
                unbindCompleted = false
            }
            else -> { if (flow.ready) { resetAudio(); flow.invalidate(); snapshot = null; mode = null }; if (state in listOf(WaveNoteConnectionState.CONNECTING, WaveNoteConnectionState.DISCOVERING_SERVICES)) status = "正在连接并同步设备状态…" }
        }
        changed?.invoke()
    }
    override fun didChangeUnbindingState(sdk: WaveNoteSDK, state: WaveNoteUnbindingState, device: WaveNoteDevice?) { if (state == WaveNoteUnbindingState.COMPLETED) unbindCompleted = true }
    override fun didReceiveError(sdk: WaveNoteSDK, error: WaveNoteError) {
        if (!flow.ready && flow.busy) flow.invalidate()
        scanning = false; scanGeneration++; status = errorText(error); changed?.invoke()
    }
    override fun didUpdate(settings: WaveNoteDeviceSettings, snapshot: WaveNoteSettingsSnapshot) { if (flow.ready) { this.snapshot = snapshot; changed?.invoke() } }
    override fun didUpdate(recording: WaveNoteRecording, snapshot: WaveNoteRecordingSnapshot) { if (flow.ready) { mode = snapshot.mode; observeRecording(snapshot); changed?.invoke() } }
    override fun didUpdate(wifi: WaveNoteWiFi, snapshot: WaveNoteWiFiSnapshot) {
        if (!wifiWorkflow) return
        status = when (snapshot.state) {
            WaveNoteWiFiState.READY -> "Wi-Fi 已连接，开始传输文件。"
            WaveNoteWiFiState.CLOSING -> "正在关闭 Wi-Fi 快传…"
            WaveNoteWiFiState.RESTORING_BLUETOOTH -> "Wi-Fi 已关闭，正在恢复蓝牙连接…"
            WaveNoteWiFiState.FAILED -> if (snapshot.error?.let { DemoValues.isOptionalWiFiFallback(it.code, it.operation) } == true)
                "未选择 Wi-Fi，等待设备关闭热点并恢复蓝牙…"
            else snapshot.error?.let(::errorText) ?: "Wi-Fi 快传失败，正在恢复蓝牙。"
            else -> fastTransferDetail
        }
        changed?.invoke()
    }
    private fun configureLibrary() {
        library.completedRow = { row -> android.util.Log.i("WaveNoteDemo", "[FileCompleted] ${row.logJSON}") }
        library.changed = { changed?.invoke() }; player.changed = { changed?.invoke() }
        library.finished = {
            when {
                pendingFastTransferStart -> {
                    pendingFastTransferStart = false; finishLibraryFlow(); startSync(WaveNoteTransferTransport.WIFI)
                }
                wifiWorkflow -> { wifiResult = library.message; closeFastTransferAfterSync() }
                else -> finishLibraryFlow()
            }
        }
        library.readRecording = { done -> sdk.recording.refresh { value, error -> done(value?.let { DemoRecordingValue(it.state.value, it.fileName, it.mode) }, error?.let(::errorText)) } }
        library.count = { mode, done -> sdk.files.count(if (mode == 1) WaveNoteRecordMode.NOTE else WaveNoteRecordMode.CALL) { value, error -> done(value, error?.let(::errorText)) } }
        library.page = { mode, index, done -> sdk.files.page(if (mode == 1) WaveNoteRecordMode.NOTE else WaveNoteRecordMode.CALL, index) { values, error ->
            done(values?.map { DemoAudioFile(it.name, it.size, it.mode.value) }, error?.let(::errorText))
        } }
        library.prepareDownloads = { done ->
            if (syncTransport != WaveNoteTransferTransport.WIFI) done(null)
            else {
                status = "文件列表已读取，正在开启 Wi-Fi 快传…"; changed?.invoke()
                wifiOpenOperation = sdk.wifi.startFastTransfer { error ->
                    wifiOpenOperation = null
                    if (error != null && DemoValues.isOptionalWiFiFallback(error.code, error.operation)) {
                        syncTransport = WaveNoteTransferTransport.BLUETOOTH
                        val fallbackToken = wifiFallback.begin(done)
                        handler.postDelayed({ failWiFiFallback(fallbackToken) }, DemoWiFiFallback.TIMEOUT_MILLIS)
                        status = "未选择 Wi-Fi，等待设备关闭热点并恢复蓝牙…"; changed?.invoke()
                        if (sdk.connectionState == WaveNoteConnectionState.READY) resumeWiFiFallback()
                    } else done(error?.let(::errorText))
                }
            }
        }
        library.download = { file, progress, done ->
            val sn = syncSerialNumber
            val session = audioSession
            library.phase(file, "检查断点")
            var cancelled = false
            var operation: WaveNoteOperation? = null
            if (sn == null) handler.post { done(null, null, "连接已失效") }
            else sdk.files.findLocalAudio(sn, if (file.mode == 1) WaveNoteRecordMode.NOTE else WaveNoteRecordMode.CALL, file.name) { cached, error ->
                if (audioSession == session) {
                    if (cancelled) done(null, null, "同步已取消")
                    else if (error != null) done(null, null, errorText(error))
                    else if (cached != null && cached.rawBytes == file.size) done(cached.file.path, cached.durationMilliseconds, null)
                    else {
                        operation = sdk.files.downloadToStorage(WaveNoteFile(file.name, file.size, if (file.mode == 1) WaveNoteRecordMode.NOTE else WaveNoteRecordMode.CALL), transport = syncTransport, resume = true, deleteSource = false) { audio, failure ->
                            if (audioSession == session) {
                                logOggDuration(if (failure == null && audio != null) "completed" else if (failure?.errorCode == WaveNoteErrorCode.OPERATION_CANCELLED) "cancelled" else "failed")
                                progressID = null; progressCallback = null; progressFile = null
                                if (failure != null) done(null, null, if (failure.operation == "downloadPositionMismatch") "downloadPositionMismatch" else if (failure.errorCode == WaveNoteErrorCode.OPERATION_CANCELLED) "同步已取消" else errorText(failure))
                                else if (audio != null) done(audio.file.path, audio.durationMilliseconds, null)
                                else done(null, null, "下载未交付文件")
                            }
                        }
                        progressID = operation?.identifier; progressCallback = progress; progressFile = file
                    }
                }
            }
            val cancel: () -> Unit = { cancelled = true; operation?.cancel() }
            cancel
        }
        library.deleteLocal = { file, done ->
            val sn = sdk.connectedDevice?.serialNumber
            if (sn == null) done("连接已失效")
            else sdk.files.deleteLocalAudio(sn, if (file.mode == 1) WaveNoteRecordMode.NOTE else WaveNoteRecordMode.CALL, file.name) { error ->
                done(error?.let(::errorText))
            }
        }
    }

    fun syncFiles() = startSync(WaveNoteTransferTransport.BLUETOOTH)
    private fun startSync(transport: WaveNoteTransferTransport) {
        if (!flow.ready || library.isRecording || library.busy) return
        val serial = sdk.connectedDevice?.serialNumber ?: return
        val token = flow.beginSetting() ?: return
        syncTransport = transport; syncSerialNumber = serial; wifiWorkflow = transport == WaveNoteTransferTransport.WIFI
        scheduledSync++; libraryToken = token
        if (!library.start()) { flow.finish(token); libraryToken = null; syncSerialNumber = null; syncTransport = WaveNoteTransferTransport.BLUETOOTH; wifiWorkflow = false }
    }
    private fun finishLibraryFlow() {
        libraryToken?.let { flow.finish(it) }; libraryToken = null; syncSerialNumber = null; syncTransport = WaveNoteTransferTransport.BLUETOOTH; changed?.invoke()
    }
    private fun resumeWiFiFallback() {
        val resume = wifiFallback.take() ?: return
        wifiWorkflow = false; wifiOpenOperation = null; wifiResult = ""
        resume(null)
        status = "未选择 Wi-Fi，已恢复蓝牙并继续同步文件。"; changed?.invoke()
    }
    private fun failWiFiFallback(token: Int? = null) {
        val fail = wifiFallback.take(token) ?: return
        wifiWorkflow = false; wifiOpenOperation = null; wifiResult = ""
        fail(DemoWiFiFallback.TIMEOUT_ERROR)
        resetAudio(); flow.invalidate()
        status = DemoWiFiFallback.TIMEOUT_ERROR; changed?.invoke()
    }
    private fun closeFastTransferAfterSync() {
        when (sdk.wifi.snapshot.state) {
            WaveNoteWiFiState.READY -> sdk.wifi.stopFastTransfer { error -> if (error != null) { status = errorText(error); changed?.invoke() } }
            WaveNoteWiFiState.ENABLING, WaveNoteWiFiState.JOINING, WaveNoteWiFiState.CONNECTING -> { wifiOpenOperation?.cancel(); wifiOpenOperation = null }
            WaveNoteWiFiState.OFF -> if (sdk.connectionState == WaveNoteConnectionState.READY) finishFastTransferWorkflow()
            else -> {}
        }
    }
    private fun finishFastTransferWorkflow() {
        val result = wifiResult.ifEmpty { library.message }
        wifiFallback.cancel(); wifiWorkflow = false; wifiOpenOperation = null; wifiResult = ""; finishLibraryFlow()
        status = "$result；Wi-Fi 已关闭，蓝牙已恢复。"; changed?.invoke()
    }
    private fun scheduleSync() {
        scheduledSync++; val ticket = scheduledSync; val session = audioSession
        handler.postDelayed({
            if (flow.ready && audioSession == session && scheduledSync == ticket && !library.isRecording) {
                if (flow.busy) scheduleSync() else syncFiles()
            }
        }, 1500)
    }
    private fun observeRecording(value: WaveNoteRecordingSnapshot) {
        val wasRecording = library.isRecording
        val state = DemoRecordingValue(value.state.value, value.fileName, value.mode)
        recordingClock.update(state); library.observe(state)
        if (library.isRecording) { scheduledSync++; player.stop() }
        if (wasRecording && value.state == WaveNoteRecordingState.STOPPED) scheduleSync()
    }
    private fun logOggDuration(result: String) {
        val started = oggStartedAt ?: return
        oggStartedAt = null
        val elapsedMs = (android.os.SystemClock.elapsedRealtimeNanos() - started) / 1_000_000.0
        android.util.Log.i("WaveNoteDemo", "[OpusToOgg] operationID=$progressID result=$result elapsedMs=${String.format(java.util.Locale.ROOT, "%.1f", elapsedMs)} rawBytes=${progressFile?.size ?: 0} scope=finishingToCompletion")
    }
    private fun resetAudio() {
        logOggDuration("interrupted")
        audioSession++; scheduledSync++; libraryToken = null; progressID = null; progressCallback = null; syncSerialNumber = null; wifiFallback.cancel()
        library.invalidate(); recordingClock.update(DemoRecordingValue(0, null, null)); player.stop()
    }
    override fun didUpdate(files: WaveNoteFiles, progress: WaveNoteTransferProgress) {
        if (flow.ready && progress.operationID == progressID) {
            if (progress.state == WaveNoteOperationState.FINISHING && oggStartedAt == null) oggStartedAt = android.os.SystemClock.elapsedRealtimeNanos()
            progressFile?.let { file ->
                when (progress.state) {
                    WaveNoteOperationState.RUNNING -> if (library.rows.firstOrNull { it.file.key == file.key }?.status == "检查断点") library.phase(file, "正在同步")
                    WaveNoteOperationState.CHECKING_STORAGE -> library.phase(file, "检查断点")
                    WaveNoteOperationState.RESUMING -> library.phase(file, "继续下载")
                    WaveNoteOperationState.REPACKAGING -> library.phase(file, "重新封装")
                    else -> {}
                }
            }
            if (progress.state in listOf(WaveNoteOperationState.RUNNING, WaveNoteOperationState.FINISHING, WaveNoteOperationState.COMPLETED)) progressCallback?.invoke(progress.receivedBytes)
            if (progress.state == WaveNoteOperationState.FINISHING) library.converting(progress.convertedBytes, progress.totalBytes)
        }
    }
    companion object {
        fun errorText(error: WaveNoteError) = DemoValues.error(error.code, error.operation)
    }
}
