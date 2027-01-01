package com.shihab.diplay.tv

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDeviceInfo
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlaySession
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.CarPlayMediaEngine
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.compat.systemServiceCompat
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.media.CarPlayTouchMapper
import com.shilapi.xcertplay.media.CarPlayVideoLayout
import com.shilapi.xcertplay.orchestration.CarPlayController
import com.shilapi.xcertplay.orchestration.CarPlayRuntimeConfig
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.orchestration.MfiTarget
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import com.shilapi.xcertplay.transport.UsbDeviceId
import java.net.Inet4Address
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale

/**
 * Pure Android View TV host for DiPlay on Android 4.4.2 (API 19+).
 *
 * Uses classic Views + SurfaceView (no Compose / Media3 / WorkManager) and routes
 * TV remote D-pad keys to CarPlay's rotary knob HID interface, while also accepting
 * USB mouse clicks as normalized CarPlay touch input.
 */
class TvCarPlayActivity : Activity(), SurfaceHolder.Callback {

    private lateinit var identity: AirPlayIdentity
    private lateinit var pairingStore: PairingStore
    private lateinit var settings: TvSettings
    private lateinit var mfiStatus: MfiStatus

    private lateinit var surfaceView: SurfaceView
    private lateinit var overlayRoot: LinearLayout
    private lateinit var statusBanner: TextView
    private lateinit var envSummary: TextView
    private lateinit var mfiSummary: TextView
    private lateinit var returnToCarPlayButton: Button
    private lateinit var startStopButton: Button
    private lateinit var hotspotModeButton: Button
    private lateinit var ssidInput: EditText
    private lateinit var passwordInput: EditText
    private lateinit var wifiCredentialsBox: LinearLayout
    private lateinit var bluetoothButton: Button
    private lateinit var mfiModeButton: Button
    private lateinit var remoteMfiBox: LinearLayout
    private lateinit var remoteUrlInput: EditText
    private lateinit var rescanMfiButton: Button
    private lateinit var videoPresetButton: Button
    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView

    private var surface: Surface? = null
    private var mediaSink: AndroidMediaSink? = null
    private var flushSink: H264IdleFlushSink? = null
    private var mediaEngine: CarPlayMediaEngine? = null
    private var controller: CarPlayController? = null
    private var sessionActive = false
    private var videoFrameRendered = false
    private var returningFromBackground = false
    private var activeCanvasWidth = 1280
    private var activeCanvasHeight = 720
    private val refreshPictureRetry = Runnable {
        if (sessionActive && surface != null && overlayRoot.visibility != View.VISIBLE) {
            mediaSink?.refreshPicture(MAIN_SCREEN_TYPE)
        }
    }
    private val logLock = Any()
    private val logLines = ArrayDeque<String>(MAX_LOG_LINES)
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)
    @Volatile private var logRefreshScheduled = false
    private val flushLogRunnable = Runnable {
        logRefreshScheduled = false
        if (overlayRoot.visibility != View.VISIBLE) return@Runnable
        val snapshot = synchronized(logLock) { logLines.joinToString("\n") }
        logView.text = snapshot
        logScroll.fullScroll(View.FOCUS_DOWN)
    }
    private var bondReceiverRegistered = false
    private val bondReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return
            @Suppress("DEPRECATION")
            val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
            val state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)
            if (state == BluetoothDevice.BOND_BONDED) {
                val label = device?.let(::bluetoothDeviceName) ?: device?.address ?: "新设备"
                appendLog("蓝牙配对成功: $label")
                refreshUi()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        identity = TvStorage.loadOrCreateIdentity(this)
        pairingStore = TvStorage.loadPairingStore(this)
        settings = TvStorage.loadSettings(this)
        if (settings.wifiSsid.isBlank()) {
            val detectedSsid = currentWifiSsid().orEmpty()
            if (detectedSsid.isNotBlank()) {
                settings = settings.copy(wifiSsid = detectedSsid)
                TvStorage.saveSettings(this, settings)
            }
        }
        mfiStatus = TvMfiBootstrap.inspectAndSync(this)

        buildUi()
        registerReceiver(bondReceiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED))
        bondReceiverRegistered = true
        refreshUi()
        appendLog("DiPlay TV 已启动 · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ${Build.MODEL}")
        appendLog("设备 ID=${TvStorage.deviceId(identity)} · 本机 IP=${currentIpv4() ?: "未连接"}")
        appendLog(mfiStatus.summary)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (sessionActive) {
            hideOverlayForCarPlay()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
        if (sessionActive && returningFromBackground) {
            returningFromBackground = false
            hideOverlayForCarPlay()
        } else if (sessionActive && overlayRoot.visibility != View.VISIBLE && surface != null) {
            requestVideoRefresh()
        }
    }

    override fun onPause() {
        persistInputFields()
        super.onPause()
    }

    override fun onStop() {
        if (sessionActive) {
            returningFromBackground = true
        }
        super.onStop()
    }

    override fun onDestroy() {
        if (::surfaceView.isInitialized) {
            surfaceView.removeCallbacks(refreshPictureRetry)
        }
        if (bondReceiverRegistered) {
            runCatching { unregisterReceiver(bondReceiver) }
            bondReceiverRegistered = false
        }
        stopCarPlay("界面已退出")
        super.onDestroy()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surface = holder.surface
        mediaSink?.setSurface(MAIN_SCREEN_TYPE, holder.surface)
        if (sessionActive) {
            requestVideoRefresh()
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        surface = holder.surface
        mediaSink?.setSurface(MAIN_SCREEN_TYPE, holder.surface)
        if (sessionActive) {
            requestVideoRefresh()
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceView.removeCallbacks(refreshPictureRetry)
        val previous = surface
        surface = null
        if (previous != null) {
            mediaSink?.clearSurface(MAIN_SCREEN_TYPE, previous)
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_MENU && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            toggleOverlay()
            return true
        }
        if (overlayRoot.visibility == View.VISIBLE && sessionActive && event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                hideOverlayForCarPlay()
            }
            return true
        }
        if (overlayRoot.visibility != View.VISIBLE && sessionActive) {
            if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_DOWN && event.isLongPress) {
                showOverlay()
                return true
            }
            if (TvRemoteInput.dispatch(event, controller)) {
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun buildUi() {
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        surfaceView = SurfaceView(this).apply {
            holder.addCallback(this@TvCarPlayActivity)
            setOnTouchListener { view, event ->
                if (event.actionMasked == MotionEvent.ACTION_UP) view.performClick()
                handleSurfaceTouch(view, event)
            }
        }
        root.addView(
            surfaceView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )

        overlayRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xEE101622.toInt())
            setPadding(dp(24), dp(18), dp(24), dp(18))
        }

        // Top header bar
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            text = "DiPlay TV · Android 4.4 CarPlay"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            typeface = Typeface.DEFAULT_BOLD
        }
        statusBanner = TextView(this).apply {
            text = "待机"
            setTextColor(0xFF93C5FD.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(dp(16), 0, 0, 0)
        }
        header.addView(title)
        header.addView(statusBanner)
        overlayRoot.addView(header)

        envSummary = TextView(this).apply {
            setTextColor(0xFFCBD5E1.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(4), 0, dp(4))
        }
        overlayRoot.addView(envSummary)

        mfiSummary = TextView(this).apply {
            setTextColor(0xFFFDE68A.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, 0, 0, dp(10))
        }
        overlayRoot.addView(mfiSummary)

        // Two-column body: left controls, right guide + logs
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }

        val leftScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.05f)
            isFillViewport = true
        }
        val leftCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, dp(16), dp(8))
        }

        returnToCarPlayButton = tvButton("返回 CarPlay 投屏画面", primary = true) {
            hideOverlayForCarPlay()
        }.apply {
            visibility = View.GONE
        }
        leftCol.addView(returnToCarPlayButton)

        startStopButton = tvButton("启动无线 CarPlay", primary = true) {
            if (controller != null) stopCarPlay("用户手动停止") else startCarPlay()
        }
        leftCol.addView(startStopButton)

        hotspotModeButton = tvButton("") {
            val next = if (settings.hotspotMode == WirelessHotspotMode.EXISTING_WIFI) {
                WirelessHotspotMode.WIFI_P2P
            } else {
                WirelessHotspotMode.EXISTING_WIFI
            }
            updateSettings(settings.copy(hotspotMode = next))
        }
        leftCol.addView(hotspotModeButton)

        wifiCredentialsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        leftCol.addView(wifiCredentialsBox)

        wifiCredentialsBox.addView(fieldLabel("当前 Wi-Fi 名称 (SSID)"))
        ssidInput = tvEditText(settings.wifiSsid, "例如: HomeWiFi", password = false) { value ->
            settings = settings.copy(wifiSsid = value.trim())
            TvStorage.saveSettings(this, settings)
        }
        wifiCredentialsBox.addView(ssidInput)

        wifiCredentialsBox.addView(fieldLabel("当前 Wi-Fi 密码（仅需输入一次，自动记住）"))
        passwordInput = tvEditText(settings.wifiPassword, "输入路由器 Wi-Fi 密码", password = true) { value ->
            settings = settings.copy(wifiPassword = value)
            TvStorage.saveSettings(this, settings)
        }
        wifiCredentialsBox.addView(passwordInput)

        bluetoothButton = tvButton("") { showBluetoothPicker() }
        leftCol.addView(bluetoothButton)

        val btSettingsButton = tvButton("开启蓝牙可发现（供 iPhone 搜索配对）") {
            startBluetoothDiscoverable()
        }
        leftCol.addView(btSettingsButton)

        mfiModeButton = tvButton("") {
            val next = when (settings.mfiTarget) {
                MfiTarget.LOCAL -> MfiTarget.REMOTE
                MfiTarget.REMOTE -> MfiTarget.USB_CH341
                else -> MfiTarget.LOCAL
            }
            updateSettings(settings.copy(mfiTarget = next))
        }
        leftCol.addView(mfiModeButton)

        remoteMfiBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        remoteMfiBox.addView(fieldLabel("远程 MFi 服务地址 (http://局域网IP:端口 或 https://...)"))
        remoteUrlInput = tvEditText(settings.remoteMfiUrl, "http://192.168.1.x:8080", password = false) { value ->
            settings = settings.copy(remoteMfiUrl = value.trim())
            TvStorage.saveSettings(this, settings)
        }
        remoteMfiBox.addView(remoteUrlInput)
        leftCol.addView(remoteMfiBox)

        rescanMfiButton = tvButton("重新检测本地 MFi 证书 (/sdcard/diplay-mfi)") {
            mfiStatus = TvMfiBootstrap.inspectAndSync(this)
            appendLog(mfiStatus.summary)
            refreshUi()
        }
        leftCol.addView(rescanMfiButton)

        videoPresetButton = tvButton("") {
            updateSettings(settings.copy(videoPreset = settings.videoPreset.next()))
        }
        leftCol.addView(videoPresetButton)

        leftScroll.addView(leftCol)
        body.addView(leftScroll)

        // Right column: instructions + live log
        val rightCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = panelBackground()
        }

        val guideTitle = TextView(this).apply {
            text = "使用说明（电视菜单键可随时唤出/隐藏本面板）"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val guideText = TextView(this).apply {
            text = "1. 电视与 iPhone 连接同一 Wi-Fi，并在系统蓝牙中将 iPhone 与本电视配对。\n" +
                "2. 在左侧填入该 Wi-Fi 的 WPA2 密码（iPhone 要求带密码网络）。\n" +
                "3. 点击「启动无线 CarPlay」等待 iPhone 自动接入。\n" +
                "4. 进入画面后，遥控器方向键/确认/返回控制 CarPlay 焦点，USB 鼠标可直接点击。"
            setTextColor(0xFF94A3B8.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(4), 0, dp(10))
        }
        rightCol.addView(guideTitle)
        rightCol.addView(guideText)

        val logHeader = TextView(this).apply {
            text = "实时运行日志"
            setTextColor(0xFF93C5FD.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(4))
        }
        rightCol.addView(logHeader)

        logScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            isFocusable = false
        }
        logView = TextView(this).apply {
            setTextColor(0xFFE2E8F0.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
        }
        logScroll.addView(logView)
        rightCol.addView(logScroll)

        body.addView(rightCol)
        overlayRoot.addView(body)
        root.addView(
            overlayRoot,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        setContentView(root)
        startStopButton.requestFocus()
    }

    private fun refreshUi() {
        val ssid = currentWifiSsid() ?: "未读取"
        val ip = currentIpv4() ?: "未连接"
        val btAdapter = bluetoothAdapter()
        val btText = when {
            btAdapter == null -> "无蓝牙适配器"
            !btAdapter.isEnabled -> "蓝牙已关闭"
            else -> "蓝牙已开启 (已配对 ${bondedBluetoothDevices(btAdapter).size} 台)"
        }
        envSummary.text = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})  |  Wi-Fi: $ssid ($ip)  |  $btText"
        mfiSummary.text = "MFi 状态: ${mfiStatus.summary}"
        mfiSummary.setTextColor(if (mfiStatus.ready || settings.mfiTarget != MfiTarget.LOCAL) 0xFF86EFAC.toInt() else 0xFFFDE68A.toInt())

        val running = controller != null
        returnToCarPlayButton.visibility = if (sessionActive) View.VISIBLE else View.GONE
        startStopButton.text = if (running) "停止 CarPlay" else "启动无线 CarPlay"
        hotspotModeButton.text = "无线通道: " + if (settings.hotspotMode == WirelessHotspotMode.EXISTING_WIFI) {
            "同局域网 Wi-Fi（推荐）"
        } else {
            "Wi-Fi Direct (p2p0)"
        }
        wifiCredentialsBox.visibility =
            if (settings.hotspotMode == WirelessHotspotMode.EXISTING_WIFI) View.VISIBLE else View.GONE

        bluetoothButton.text = "目标 iPhone: ${settings.bluetoothName}" +
            (settings.bluetoothAddress?.let { " ($it)" } ?: "")

        mfiModeButton.text = "MFi 认证方式: " + when (settings.mfiTarget) {
            MfiTarget.LOCAL -> "本地离线证书"
            MfiTarget.REMOTE -> "远程 MFi 服务"
            MfiTarget.USB_CH341 -> "USB CH341 硬件模块"
            MfiTarget.I2C -> "Linux I2C"
        }
        remoteMfiBox.visibility = if (settings.mfiTarget == MfiTarget.REMOTE) View.VISIBLE else View.GONE
        rescanMfiButton.visibility =
            if (settings.mfiTarget == MfiTarget.LOCAL && !mfiStatus.ready) View.VISIBLE else View.GONE
        videoPresetButton.text = "视频参数: ${settings.videoPreset.label}"
    }

    private fun updateSettings(updated: TvSettings) {
        settings = updated
        TvStorage.saveSettings(this, settings)
        refreshUi()
    }

    private fun persistInputFields(): TvSettings {
        val updated = settings.copy(
            wifiSsid = ssidInput.text?.toString()?.trim().orEmpty(),
            wifiPassword = passwordInput.text?.toString().orEmpty(),
            remoteMfiUrl = remoteUrlInput.text?.toString()?.trim().orEmpty(),
        )
        settings = updated
        TvStorage.saveSettings(this, updated)
        return updated
    }

    private fun startCarPlay() {
        val current = persistInputFields()
        if (current.mfiTarget == MfiTarget.LOCAL) {
            mfiStatus = TvMfiBootstrap.inspectAndSync(this)
            refreshUi()
            if (!mfiStatus.ready) {
                setStatus("缺少本地 MFi 证书")
                appendLog("无法启动：${mfiStatus.summary}")
                return
            }
        }
        if (current.mfiTarget == MfiTarget.REMOTE && current.remoteMfiUrl.isBlank()) {
            setStatus("请填写远程 MFi 地址")
            appendLog("无法启动：远程 MFi 服务地址不能为空")
            return
        }
        if (current.hotspotMode == WirelessHotspotMode.EXISTING_WIFI) {
            if (current.wifiSsid.isBlank()) {
                setStatus("请填写 Wi-Fi 名称")
                appendLog("无法启动：同局域网模式需要填写 Wi-Fi SSID")
                return
            }
            if (current.wifiPassword.length !in 8..63) {
                setStatus("请填写 8~63 位 Wi-Fi 密码")
                appendLog("无法启动：iPhone 无线 CarPlay 要求 8~63 位 WPA2 密码")
                return
            }
        }

        stopCarPlay(null)

        val preset = current.videoPreset
        activeCanvasWidth = preset.width
        activeCanvasHeight = preset.height
        videoFrameRendered = false
        sessionActive = false

        val deviceId = TvStorage.deviceId(identity)
        val btMac = localBluetoothAddress() ?: deviceId

        val sink = AndroidMediaSink(
            surface = surface,
            videoWidth = preset.width,
            videoHeight = preset.height,
            context = applicationContext,
            audioFocusEnabled = true,
            mainVideoFrameRate = preset.fps,
            // Dedicated display-priority output thread releases each decoded frame immediately.
            vendorLowLatencyDecoder = true,
            onAudioDiagnostic = { line ->
                if (!isHighFrequencyLog(line)) appendLog(line)
            },
            onScreenFirstFrame = { _, _ ->
                runOnUiThread {
                    videoFrameRendered = true
                    setStatus("CarPlay 投屏中（按菜单键显示控制面板）")
                    appendLog("视频首帧已渲染！")
                    overlayRoot.visibility = View.GONE
                }
            },
        )
        surface?.let { sink.setSurface(MAIN_SCREEN_TYPE, it) }

        val idleFlusher = H264IdleFlushSink(sink, MAIN_SCREEN_TYPE)
        val engine = CarPlayMediaEngine(
            sink = idleFlusher,
            microphoneEnabled = false,
        )

        val airPlayConfig = AirPlayConfig(
            deviceName = "DiPlay TV",
            deviceId = deviceId,
            btMac = btMac,
            sourceVersion = "950.7.1",
            main = AirPlayDisplayConfig(
                widthPixels = preset.width,
                heightPixels = preset.height,
                widthPhysicalMm = 280,
                heightPhysicalMm = 158,
                fps = preset.fps,
                // 3 = rotary knob / focus primary input for non-touch TVs
                primaryInputDevice = 3,
            ),
            hevc = false,
            // Wireless CarPlay on iOS 27 validates audioFormats as a whole and keeps all audio
            // (including music and prompts) on the iPhone if audioInputFormats / Opus input are
            // omitted. Keep CarPlayMediaEngine(microphoneEnabled = false) so TV never opens mic.
            microphone = true,
            microphoneOpus = true,
            manufacturer = "DiPlay",
            model = "DiPlayTV",
            oemLabel = "TV",
        )

        val runtimeConfig = try {
            CarPlayRuntimeConfig(
                mfiTarget = current.mfiTarget,
                ch341Devices = if (current.mfiTarget == MfiTarget.USB_CH341) {
                    listOf(UsbDeviceId(0x1a86, 0x5512))
                } else {
                    emptyList()
                },
                remoteMfiServer = current.remoteMfiUrl.takeIf { current.mfiTarget == MfiTarget.REMOTE && it.isNotBlank() },
                remoteMfiToken = current.remoteMfiToken.takeIf { it.isNotBlank() },
                identification = Iap2IdentificationConfig(
                    name = "DiPlay TV",
                    modelIdentifier = "DiPlayTV",
                    manufacturer = "DiPlay",
                    serialNumber = "DIPLAYTV-${deviceId.replace(":", "")}",
                    firmwareVersion = "0.2.23",
                    hardwareVersion = "1.0",
                    carPlayUsbInterfaceNumber = 3,
                ),
                label = "DiPlay TV",
                hostName = "diplay-tv",
                transport = CarPlayTransport.WIRELESS,
                wirelessHotspotMode = current.hotspotMode,
                wirelessBluetoothDeviceAddress = current.bluetoothAddress,
                existingWifiSsid = current.wifiSsid,
                existingWifiPassphrase = current.wifiPassword,
            )
        } catch (error: Exception) {
            sink.close()
            setStatus("配置无效")
            appendLog("配置校验失败: ${error.message}")
            return
        }

        val listener = object : AirPlaySessionListener {
            override val wantsTrace: Boolean get() = false

            override fun onSessionActive(session: AirPlaySession) {
                runOnUiThread {
                    sessionActive = true
                    setStatus("CarPlay 会话已建立，等待视频帧...")
                    appendLog("AirPlay 会话已连接")
                    refreshUi()
                }
            }

            override fun onSessionEnded(session: AirPlaySession) {
                runOnUiThread {
                    sessionActive = false
                    videoFrameRendered = false
                    returningFromBackground = false
                    showOverlay()
                    setStatus("CarPlay 会话已结束")
                    appendLog("AirPlay 会话已断开")
                    refreshUi()
                }
            }

            override fun onVideoFrameRendered(session: AirPlaySession) {
                runOnUiThread {
                    if (!videoFrameRendered) {
                        videoFrameRendered = true
                        setStatus("CarPlay 投屏中（按菜单键显示控制面板）")
                        overlayRoot.visibility = View.GONE
                    }
                }
            }

            override fun onDeviceInfo(session: AirPlaySession, info: AirPlayDeviceInfo) {
                runOnUiThread { appendLog("已连接 iPhone: ${info.name} (${info.model})") }
            }

            override fun onHostUiRequested(session: AirPlaySession) {
                // CarPlayController already launches the TV home screen; keep overlay hidden so
                // reopening DiPlay returns straight to the active CarPlay projection.
                appendLog("已切回电视主界面（CarPlay 后台保活，重新打开本应用即可回到投屏）")
            }

            override fun onCommand(session: AirPlaySession, type: String, params: Map<String, Any?>) {
                Log.d(TAG, "AirPlay command type=$type params=$params")
            }

            override fun onTransportError(message: String) {
                runOnUiThread { appendLog("传输错误: $message") }
            }

            override fun onDebugLog(message: String) {
                if (!isHighFrequencyLog(message)) {
                    appendLog(message)
                }
            }
        }

        mediaSink = sink
        flushSink = idleFlusher
        mediaEngine = engine
        val nextController = CarPlayController(
            context = applicationContext,
            config = runtimeConfig,
            airPlayConfig = airPlayConfig,
            identity = identity,
            pairings = pairingStore,
            listener = listener,
            media = engine,
            reportStatus = ::onCarPlayStatus,
        )
        controller = nextController
        setStatus("正在启动无线 CarPlay...")
        appendLog("开始启动无线 CarPlay: mode=${current.hotspotMode}, mfi=${current.mfiTarget}, video=${preset.width}x${preset.height}@${preset.fps}")
        nextController.start()
        refreshUi()
    }

    private fun stopCarPlay(reason: String?) {
        val activeController = controller
        controller = null
        sessionActive = false
        videoFrameRendered = false
        returningFromBackground = false
        if (::surfaceView.isInitialized) {
            surfaceView.removeCallbacks(refreshPictureRetry)
        }
        runCatching { activeController?.close() }
        runCatching { flushSink?.close() }
        runCatching { mediaSink?.close() }
        flushSink = null
        mediaSink = null
        mediaEngine = null
        if (reason != null) {
            showOverlay()
            setStatus("已停止 ($reason)")
            appendLog("已停止 CarPlay: $reason")
            refreshUi()
        }
    }

    private fun onCarPlayStatus(status: CarPlayStatus) {
        val text = when (status) {
            CarPlayStatus.DiscoveringMfi -> "正在检测 MFi 认证..."
            CarPlayStatus.WaitingForMfi -> "等待 MFi 模块接入..."
            CarPlayStatus.RequestingMfiPermission -> "请求 USB MFi 权限..."
            CarPlayStatus.MfiReady -> "MFi 认证就绪"
            CarPlayStatus.StartingHotspot -> "正在准备无线网络..."
            is CarPlayStatus.HotspotReady ->
                "网络就绪: ${status.ssid} (${status.address}, ${status.backend})"
            CarPlayStatus.WaitingForPairedIphone -> "等待已配对的 iPhone 连接蓝牙..."
            CarPlayStatus.ConnectingBluetooth -> "正在通过蓝牙发起 CarPlay 握手..."
            CarPlayStatus.RunningWireless -> "无线 CarPlay 通道已启动，等待 iPhone 接入..."
            CarPlayStatus.WirelessActive -> "无线 CarPlay 运行中"
            CarPlayStatus.WirelessActiveFallback -> "无线 CarPlay 运行中（兼容回退模式）"
            CarPlayStatus.ControlEnded -> "控制通道已结束"
            is CarPlayStatus.Failed -> "失败: ${status.message}"
            else -> status.javaClass.simpleName
        }
        setStatus(text)
        appendLog("状态 -> $text")
        if (status is CarPlayStatus.Failed) {
            showOverlay()
        }
    }

    private fun handleSurfaceTouch(view: View, event: MotionEvent): Boolean {
        val active = controller ?: return false
        if (!sessionActive || overlayRoot.visibility == View.VISIBLE) return false
        val layout = CarPlayVideoLayout.fit(activeCanvasWidth, activeCanvasHeight, view.width, view.height)
        val contacts = CarPlayTouchMapper.contacts(event, layout)
        if (contacts.isNotEmpty()) {
            active.sendTouch(contacts)
        }
        return true
    }

    private fun showBluetoothPicker() {
        val adapter = bluetoothAdapter()
        if (adapter == null) {
            appendLog("本机未检测到可用蓝牙适配器")
            return
        }
        val bonded = bondedBluetoothDevices(adapter)

        val labels = mutableListOf("自动发现已配对 iPhone")
        val devices = mutableListOf<BluetoothDevice?>(null)
        for (device in bonded) {
            labels.add("${bluetoothDeviceName(device) ?: "未命名设备"} (${device.address})")
            devices.add(device)
        }
        val pickerIndex = labels.size
        labels.add("＋ 扫描附近蓝牙设备并配对")
        val settingsIndex = labels.size
        labels.add("⚙ 打开电视系统设置")

        AlertDialog.Builder(this)
            .setTitle("选择目标 iPhone（需先完成蓝牙配对）")
            .setItems(labels.toTypedArray()) { _, which ->
                when (which) {
                    pickerIndex -> openBluetoothDevicePicker()
                    settingsIndex -> openSystemSettings()
                    else -> {
                        val chosen = devices[which]
                        updateSettings(
                            settings.copy(
                                bluetoothAddress = chosen?.address,
                                bluetoothName = chosen?.let(::bluetoothDeviceName)?.takeIf { it.isNotBlank() }
                                    ?: chosen?.address
                                    ?: "自动发现已配对 iPhone",
                            ),
                        )
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    @SuppressLint("MissingPermission")
    private fun startBluetoothDiscoverable() {
        val btName = runCatching { bluetoothAdapter()?.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: Build.MODEL
        val intent = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).apply {
            putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300)
        }
        runCatching {
            startActivity(intent)
            appendLog("已请求开启蓝牙可发现 (300秒)：请打开 iPhone 设置 → 蓝牙，搜索并配对「$btName」")
        }.onFailure { error ->
            appendLog("开启蓝牙可发现失败 (${error.message})，尝试打开蓝牙设备选择器...")
            openBluetoothDevicePicker()
        }
    }

    private fun openBluetoothDevicePicker() {
        val candidates = listOf(
            Intent("android.bluetooth.devicepicker.action.LAUNCH").apply {
                putExtra("android.bluetooth.devicepicker.extra.NEED_AUTH", true)
                putExtra("android.bluetooth.devicepicker.extra.FILTER_TYPE", 0)
            },
            Intent(Settings.ACTION_BLUETOOTH_SETTINGS),
            Intent(Settings.ACTION_SETTINGS),
        )
        for (candidate in candidates) {
            if (runCatching { startActivity(candidate) }.isSuccess) {
                appendLog("已打开系统蓝牙/配对页面 (${candidate.action})")
                return
            }
        }
        appendLog("此电视 ROM 未提供系统蓝牙设置页，请使用遥控器蓝牙配对或开启可发现后从 iPhone 端连接")
    }

    private fun openSystemSettings() {
        val candidates = listOf(
            Intent(Settings.ACTION_BLUETOOTH_SETTINGS),
            Intent(Settings.ACTION_SETTINGS),
        )
        for (candidate in candidates) {
            if (runCatching { startActivity(candidate) }.isSuccess) return
        }
        appendLog("无法打开电视系统设置")
    }

    @SuppressLint("MissingPermission")
    private fun bondedBluetoothDevices(adapter: BluetoothAdapter): List<BluetoothDevice> = try {
        adapter.bondedDevices?.sortedBy { bluetoothDeviceName(it) ?: it.address }.orEmpty()
    } catch (_: SecurityException) {
        emptyList()
    }

    @SuppressLint("MissingPermission")
    private fun bluetoothDeviceName(device: BluetoothDevice): String? = try {
        device.name
    } catch (_: SecurityException) {
        null
    }

    private fun toggleOverlay() {
        if (overlayRoot.visibility == View.VISIBLE && sessionActive) {
            hideOverlayForCarPlay()
        } else {
            showOverlay()
        }
    }

    private fun hideOverlayForCarPlay() {
        overlayRoot.visibility = View.GONE
        if (surface != null) {
            requestVideoRefresh()
        }
    }

    private fun requestVideoRefresh() {
        val sink = mediaSink ?: return
        sink.refreshPicture(MAIN_SCREEN_TYPE)
        surfaceView.removeCallbacks(refreshPictureRetry)
        surfaceView.postDelayed(refreshPictureRetry, 350L)
    }

    private fun showOverlay() {
        overlayRoot.visibility = View.VISIBLE
        flushLogToViewNow()
        if (sessionActive) {
            returnToCarPlayButton.requestFocus()
        } else {
            startStopButton.requestFocus()
        }
    }

    private fun setStatus(message: String) {
        statusBanner.text = message
    }

    private fun isHighFrequencyLog(message: String): Boolean =
        message.startsWith("TRACE ") ||
            message.startsWith("IAP2 RX ") ||
            message.startsWith("iap2 rx=") ||
            message.startsWith("  [") ||
            message.startsWith("  raw-body=") ||
            message.startsWith("iAP tunnel iap2 rx=") ||
            message.startsWith("Receive: ") ||
            message.startsWith("Video: video stats") ||
            message.startsWith("audio stats ") ||
            message.startsWith("Audio: decoder stats") ||
            message.startsWith("airplay command type=modesChanged") ||
            message.startsWith("AirPlay command type=modesChanged")

    private fun appendLog(message: String) {
        val line = synchronized(logLock) {
            val formatted = "[${timeFormat.format(Date())}] $message"
            if (logLines.size >= MAX_LOG_LINES) logLines.removeFirst()
            logLines.addLast(formatted)
            formatted
        }
        Log.d(TAG, line)
        if (!::overlayRoot.isInitialized || overlayRoot.visibility != View.VISIBLE) return
        if (!logRefreshScheduled) {
            logRefreshScheduled = true
            logView.postDelayed(flushLogRunnable, LOG_REFRESH_DEBOUNCE_MS)
        }
    }

    private fun flushLogToViewNow() {
        if (!::logView.isInitialized) return
        logView.removeCallbacks(flushLogRunnable)
        logRefreshScheduled = false
        val snapshot = synchronized(logLock) { logLines.joinToString("\n") }
        logView.text = snapshot
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun bluetoothAdapter(): BluetoothAdapter? =
        runCatching {
            applicationContext.systemServiceCompat(Context.BLUETOOTH_SERVICE, BluetoothManager::class.java)?.adapter
        }.getOrNull() ?: runCatching { BluetoothAdapter.getDefaultAdapter() }.getOrNull()

    @SuppressLint("MissingPermission", "HardwareIds")
    private fun localBluetoothAddress(): String? {
        val adapterAddr = try {
            bluetoothAdapter()?.address
        } catch (_: SecurityException) {
            null
        }
        val settingAddr = runCatching {
            Settings.Secure.getString(contentResolver, "bluetooth_address")
        }.getOrNull()
        return listOfNotNull(adapterAddr, settingAddr).firstOrNull {
            Regex("(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}").matches(it) &&
                !it.startsWith("02:00:00:00:00:") && it != "00:00:00:00:00:00"
        }
    }

    @Suppress("DEPRECATION")
    private fun currentWifiSsid(): String? {
        val wifi = applicationContext.systemServiceCompat(Context.WIFI_SERVICE, WifiManager::class.java)
        val raw = runCatching { wifi?.connectionInfo?.ssid }.getOrNull() ?: return null
        return raw.removeSurrounding("\"").takeUnless { it.isBlank() || it == "<unknown ssid>" }
    }

    private fun currentIpv4(): String? = runCatching {
        Collections.list(NetworkInterface.getNetworkInterfaces())
            .filter { it.isUp && !it.isLoopback }
            .flatMap { Collections.list(it.inetAddresses) }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?.hostAddress
    }.getOrNull()

    private fun tvButton(label: String, primary: Boolean = false, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            isFocusable = true
            isFocusableInTouchMode = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (primary) 16f else 14f)
            typeface = if (primary) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = focusableDrawable(
                normal = if (primary) 0xFF1D4ED8.toInt() else 0xFF1E293B.toInt(),
                focused = if (primary) 0xFF2563EB.toInt() else 0xFF334155.toInt(),
                borderFocused = 0xFF60A5FA.toInt(),
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(8)
            }
            setOnClickListener { onClick() }
        }

    private fun tvEditText(
        initial: String,
        hintText: String,
        password: Boolean,
        onChanged: (String) -> Unit,
    ): EditText =
        EditText(this).apply {
            setText(initial)
            hint = hintText
            setTextColor(Color.WHITE)
            setHintTextColor(0xFF64748B.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            isSingleLine = true
            inputType = if (password) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            }
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = focusableDrawable(
                normal = 0xFF0F172A.toInt(),
                focused = 0xFF1E293B.toInt(),
                borderFocused = 0xFF38BDF8.toInt(),
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(8)
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    onChanged(s?.toString().orEmpty())
                }
            })
        }

    private fun fieldLabel(textValue: String): TextView = TextView(this).apply {
        text = textValue
        setTextColor(0xFF94A3B8.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setPadding(dp(2), dp(2), 0, dp(3))
    }

    private fun focusableDrawable(normal: Int, focused: Int, borderFocused: Int): StateListDrawable {
        val focusedShape = GradientDrawable().apply {
            setColor(focused)
            cornerRadius = dp(6).toFloat()
            setStroke(dp(2), borderFocused)
        }
        val normalShape = GradientDrawable().apply {
            setColor(normal)
            cornerRadius = dp(6).toFloat()
            setStroke(dp(1), 0xFF334155.toInt())
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focusedShape)
            addState(intArrayOf(android.R.attr.state_pressed), focusedShape)
            addState(intArrayOf(), normalShape)
        }
    }

    private fun panelBackground(): GradientDrawable = GradientDrawable().apply {
        setColor(0xFF0B1120.toInt())
        cornerRadius = dp(8).toFloat()
        setStroke(dp(1), 0xFF1E293B.toInt())
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private companion object {
        private const val TAG = "DiPlayTV"
        private const val MAIN_SCREEN_TYPE = 110
        private const val MAX_LOG_LINES = 60
        private const val LOG_REFRESH_DEBOUNCE_MS = 250L
    }
}
