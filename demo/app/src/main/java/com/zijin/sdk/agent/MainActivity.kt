package com.zijin.sdk.agent

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.zijin.agent.Agent
import com.zijin.agent.AgentConfig
import com.zijin.agent.AgentListener
import com.zijin.sdk.agent.BuildConfig

import kotlin.concurrent.thread
import android.app.AlertDialog
import android.os.Build
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

private const val REQUEST_RECORD_AUDIO_PERMISSION = 200

class MainActivity : AppCompatActivity(), AgentListener {
    private val permissions: Array<String> = arrayOf(Manifest.permission.RECORD_AUDIO)
    private var hasRecordPermission = false

    private lateinit var agent: Agent
    private var audioRecord: AudioRecord? = null
    private var recordingThread: Thread? = null
    private var processingThread: Thread? = null
    private var stopRecordingThread: Thread? = null
    @Volatile private var isRecording: Boolean = false
    @Volatile private var isProcessingAudio: Boolean = false
    @Volatile private var isAppInForeground: Boolean = false
    @Volatile private var foregroundMicRecoveryInProgress: Boolean = false
    @Volatile private var foregroundMicRecoveryAttempted: Boolean = false
    private val audioChunkQueue = LinkedBlockingQueue<FloatArray>(64) // 64 * 40ms ~= 2.56s
    // 播放状态标志
    @Volatile private var isAudioPlaying = false
    // 播放后的静音计数
    private var postPlaybackMuteFrames = 0
    // 唤醒事件防抖时间戳
    private var lastWakeWordTime: Long = 0
    // 日志优化：使用 LinkedList 缓冲区，防止内存溢出
    private val logLines = java.util.LinkedList<String>()
    private val MAX_LOG_LINES = 100 // 仅保留最近 100 行，防止内存溢出
    private val authCodeValuePattern = "L(?:200[1-9]|201[01]|210[1-4]|2999)"
    private val authCodePattern = Regex("(?<![A-Za-z0-9])$authCodeValuePattern(?!\\d)")
    private val authLogPattern = Regex("(?:授权未通过|未授权)（($authCodeValuePattern)）。")
    // 提示音播放器
    private var mediaPlayer: MediaPlayer? = null

    /** 音频输入采样率。 */
    private val sampleRateInHz = 16000
    private val channelConfig = AudioFormat.CHANNEL_IN_MONO
    private val audioFormat = AudioFormat.ENCODING_PCM_16BIT

    /** 以 48k 采集并交由 SDK 重采样到 16k */
    private val use48kCaptureResampledTo16k = true
    /** 是否使用立体声采集；声道处理由混音开关决定 */
    private val useStereoLeftChannelOnly = true
    /** 立体声采集时是否将 L/R 混合为单声道 */
    private val useStereoMixDownMono = true
    /** 是否停用提示音播放。 */
    private val disablePromptAudioPlayback = false
    /** 是否停用播放期间的录音丢帧。 */
    private val disablePlaybackFrameDrop = true
    /** 电平统计状态更新开关。 */
    private val enableRealtimeDiagnosticLogs = false
    /** 采集采样率（48k 时由应用内重采样到 16k） */
    private val captureSampleRateInHz get() = if (use48kCaptureResampledTo16k) 48000 else 16000
    /** 采集声道配置 */
    private val captureChannelConfig get() = if (useStereoLeftChannelOnly) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
    /** 每 40ms 的单声道采集样本数。 */
    private val captureSamplesPer80ms get() = (captureSampleRateInHz * 0.04).toInt()
    /** 每 40ms 读取的 short 数（立体声时左右各 captureSamplesPer80ms，共 2 倍） */
    private val captureBufferSize get() = captureSamplesPer80ms * (if (useStereoLeftChannelOnly) 2 else 1)
    /** 录音缓冲目标时长，单位毫秒。 */
    private val audioRecordBufferMs = 800
    /** 保留的增益配置 */
    private val audioGain: Float by lazy {
        1.2f
    }

    /** 预加重参数及跨分块状态。 */
    private val preEmphasisAlpha = 0.97f
    private var lastPreEmphasisSample = 0f

    /** 当前使用的音频源 */
    private var currentAudioSource = MediaRecorder.AudioSource.MIC

    // 定义4种交互模式
    private enum class InteractionMode {
        SINGLE_TURN,    // 模式1：单轮
        ONE_SHOT,       // 模式2：长句
        CONTINUOUS,     // 模式3：连续
        WAKE_ONLY       // 模式4：纯唤醒
    }

    // 当前选择的模式
    private var currentInteractionMode: InteractionMode = InteractionMode.SINGLE_TURN

    private enum class UiState {
        IDLE,             // 1. 设置唤醒词
        MODE_SELECTION,   // 2. 选择模式
        INITIALIZING,     // 3. 初始化中
        LISTENING         // 4. 监听中
    }
    private var uiState = UiState.IDLE
    private var lastBackPressTime = 0L
    
    // 应用状态机
    private enum class AppState {
        WAITING_FOR_WAKEUP,    // 等待唤醒词
        WAITING_FOR_COMMAND,   // 等待命令词
        PROCESSING_COMMAND     // 正在处理命令
    }
    private var currentState: AppState = AppState.WAITING_FOR_WAKEUP
    
    // 命令词列表
    private val commandWords = listOf("打开设置", "开始录屏", "回到主页", "打开车窗", "关闭车窗", "打开音乐", "暂停音乐", "打开空调", "关闭空调")
    
    // 超时定时器
    private var commandTimeoutHandler: Handler? = null
    private var commandTimeoutRunnable: Runnable? = null
    private var countdownHandler: Handler? = null
    private var countdownRunnable: Runnable? = null
    private val COMMAND_TIMEOUT_MS = 15000L  // 15秒超时（延长超时时间）

    // UI Elements
    private lateinit var loadingLayout: ViewGroup
    private lateinit var loadingStatusText: TextView
    private lateinit var inputLayout: ViewGroup
    private lateinit var listeningLayout: ViewGroup
    private lateinit var wakeWordInput: EditText
    private lateinit var nextButton: Button
    private lateinit var statusIconView: ImageView
    private lateinit var changeWakeWordButton: Button
    private lateinit var reselectModeButton: Button
    private lateinit var listeningHintText: TextView
    private lateinit var commandStatusText: TextView  // 命令执行状态显示
    private lateinit var modeSelectionLayout: ViewGroup  // 模式选择布局
    private lateinit var logContent: TextView  // 日志内容（模式选择页面）
    private lateinit var logScrollView: android.widget.ScrollView  // 日志滚动视图（模式选择页面）
    private lateinit var listeningLogContent: TextView  // 日志内容（监听页面）
    private lateinit var listeningLogScrollView: android.widget.ScrollView  // 日志滚动视图（监听页面）
    private lateinit var statusSdk: TextView  // SDK状态显示
    private lateinit var statusLicense: TextView  // License状态显示
    private lateinit var wakeWordDisplay: TextView  // 唤醒词显示
    private lateinit var commandTagsLayout: android.widget.LinearLayout  // 命令词标签容器
    private lateinit var commandTagsContainer: android.widget.LinearLayout  // 命令词标签父容器
    private lateinit var helpOverlay: android.widget.FrameLayout  // 帮助浮层
    private lateinit var helpWakeWordHint: TextView  // 帮助中的唤醒词提示
    private lateinit var helpCommandWords: TextView  // 帮助中的命令词列表
    private var isLogExpanded = false  // 日志面板是否展开
    private var isUserScrollingLog = false  // 用户是否正在手动滚动日志（避免自动滚动打断）
    private var lastLogRenderTimeMs: Long = 0L  // 日志 UI 上次渲染时间，用于限频
    @Volatile private var isSdkInitializing = false
    private var initializedWakeWords: String? = null
    private var shouldResumeRecordingOnForeground = false
    private var foregroundResumeRetryScheduled = false
    // 音频文件路径常量
    private val AUDIO_WOZAI = "du.mp3"  // "我在"的音频文件
    private val AUDIO_HAODE = "du.mp3"  // "好的"的音频文件




    private fun readAsset(fileName: String): ByteArray {
        return try {
            assets.open(fileName).use { it.readBytes() }
        } catch (e: Exception) {
            throw e
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        

        
        setupUI()
        setupBackNavigation()

        // 检查初始权限状态
        val initialPermission = ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)

        checkPermissions()
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        return super.dispatchTouchEvent(ev)
    }

    private fun checkPermissions() {
        val currentPermission = ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)

        hasRecordPermission = currentPermission == PackageManager.PERMISSION_GRANTED

        // 强制检查权限状态
        if (currentPermission != PackageManager.PERMISSION_GRANTED) {

            // 检查是否应该显示权限说明
            if (ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.RECORD_AUDIO)) {
                // 显示权限说明对话框
                showPermissionRationaleDialog()
            } else {
                ActivityCompat.requestPermissions(this, permissions, REQUEST_RECORD_AUDIO_PERMISSION)
            }
        } else {
        }
    }

    private fun showPermissionRationaleDialog() {
        AlertDialog.Builder(this)
            .setTitle("需要录音权限")
            .setMessage("此应用需要录音权限来进行语音识别和校准。请在接下来的对话框中授予录音权限。")
            .setPositiveButton("确定") { _, _ ->
                ActivityCompat.requestPermissions(this, permissions, REQUEST_RECORD_AUDIO_PERMISSION)
            }
            .setNegativeButton("取消") { _, _ ->
                Toast.makeText(this, "没有录音权限，应用无法正常工作", Toast.LENGTH_LONG).show()
            }
            .setCancelable(false)
            .show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)

        if (requestCode == REQUEST_RECORD_AUDIO_PERMISSION && grantResults.isNotEmpty()) {
            val result = grantResults[0]

            if (result == PackageManager.PERMISSION_GRANTED) {
                hasRecordPermission = true
            } else {
                hasRecordPermission = false
                Toast.makeText(this, "录音权限未授予，功能无法使用", Toast.LENGTH_LONG).show()
            }
        } else {
        }

    }

    private fun setupUI() {
        loadingLayout = findViewById(R.id.loading_layout)
        loadingStatusText = findViewById(R.id.loading_status_text)
        inputLayout = findViewById(R.id.input_layout)
        listeningLayout = findViewById(R.id.listening_layout)
        wakeWordInput = findViewById(R.id.wake_word_input)
        nextButton = findViewById(R.id.next_button)
        statusIconView = findViewById(R.id.status_icon_view)
        changeWakeWordButton = findViewById(R.id.change_wake_word_button)
        reselectModeButton = findViewById(R.id.btn_reselect_mode)
        listeningHintText = findViewById(R.id.listening_hint_text)
        commandStatusText = findViewById(R.id.command_status_text)  // 初始化命令状态显示
        modeSelectionLayout = findViewById(R.id.mode_selection_layout)  // 初始化模式选择布局
        logContent = findViewById(R.id.log_content)  // 初始化日志内容（模式选择页面）
        logScrollView = findViewById(R.id.log_scroll_view)  // 初始化日志滚动视图（模式选择页面）
        listeningLogContent = findViewById(R.id.listening_log_content)  // 初始化日志内容（监听页面）
        listeningLogScrollView = findViewById(R.id.listening_log_scroll_view)  // 初始化日志滚动视图（监听页面）
        // 监听日志滚动：检测用户是否在手动滚动（避免自动滚动打断）
        listeningLogScrollView.viewTreeObserver.addOnScrollChangedListener {
            val scrollView = listeningLogScrollView
            val contentView = scrollView.getChildAt(0)
            if (contentView != null) {
                val maxScroll = contentView.height - scrollView.height
                val currentScroll = scrollView.scrollY
                // 如果距离底部超过 120px，才认为用户在查看历史并锁定滚动
                isUserScrollingLog = currentScroll < maxScroll - 120
            }
        }
        statusSdk = findViewById(R.id.status_sdk)  // 初始化SDK状态
        statusLicense = findViewById(R.id.status_license)  // 初始化License状态
        wakeWordDisplay = findViewById(R.id.wake_word_display)  // 初始化唤醒词显示
        commandTagsLayout = findViewById(R.id.command_tags_layout)  // 初始化命令词标签容器
        commandTagsContainer = findViewById(R.id.command_tags_container)  // 初始化命令词标签父容器
        helpOverlay = findViewById(R.id.help_overlay)  // 初始化帮助浮层
        helpWakeWordHint = findViewById(R.id.help_wake_word_hint)  // 初始化帮助中的唤醒词提示
        helpCommandWords = findViewById(R.id.help_command_words)  // 初始化帮助中的命令词列表

        // Next 按钮进入模式选择页。
        nextButton.setOnClickListener {
            hideSoftKeyboard()
            // 简单校验
            if (wakeWordInput.text.toString().trim().isEmpty()) {
                wakeWordInput.setText("小福小福") // 默认值
            }
            updateUiState(UiState.MODE_SELECTION)
        }

        // 模式选择按钮监听（现在使用LinearLayout作为卡片）
        findViewById<View>(R.id.btn_mode_single).setOnClickListener {
            startSdkWithMode(InteractionMode.SINGLE_TURN)
        }
        findViewById<View>(R.id.btn_mode_oneshot)?.setOnClickListener {
            startSdkWithMode(InteractionMode.ONE_SHOT)
        }
        findViewById<View>(R.id.btn_mode_continuous).setOnClickListener {
            startSdkWithMode(InteractionMode.CONTINUOUS)
        }
        findViewById<View>(R.id.btn_mode_wake_only).setOnClickListener {
            startSdkWithMode(InteractionMode.WAKE_ONLY)
        }
        findViewById<Button>(R.id.btn_back_to_setting).setOnClickListener {
            updateUiState(UiState.IDLE)
        }

        // 清空日志按钮监听（模式选择页面）
        findViewById<Button>(R.id.btn_clear_log).setOnClickListener {
            clearLog()
        }
        
        // 清空日志按钮监听（监听页面）
        findViewById<Button>(R.id.btn_clear_log_listening).setOnClickListener {
            clearLog()
        }

        // 日志面板展开/折叠按钮
        findViewById<Button>(R.id.btn_toggle_log_listening).setOnClickListener {
            toggleLogPanel()
        }

        // 帮助按钮监听
        findViewById<android.widget.ImageButton>(R.id.btn_help).setOnClickListener {
            showHelpOverlay()
        }

        // 关闭帮助浮层按钮
        findViewById<Button>(R.id.btn_close_help).setOnClickListener {
            hideHelpOverlay()
        }

        // 点击帮助浮层外部区域关闭（内部区域不会触发）
        helpOverlay.setOnClickListener { view ->
            if (view.id == R.id.help_overlay) {
                hideHelpOverlay()
            }
        }

        reselectModeButton.setOnClickListener {
            stopSdkAndGoToModeSelection()
        }

        changeWakeWordButton.setOnClickListener {
            resetToStart() // 回到最开始
        }
        
        // 设置唤醒词输入框的提示文本，显示默认唤醒词
        wakeWordInput.hint = "默认唤醒词小福小福"
        
        updateUiState(UiState.IDLE)
        
        // 初始化日志（同时初始化两个日志面板）
        val timestamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
        val initialLogText = "[$timestamp] 请选择上方交互模式开始使用\n[$timestamp] 许可证状态见顶部导航栏 (选择模式并初始化后更新)\n"
        
        if (::logContent.isInitialized) {
            logContent.text = initialLogText
        }
        
        if (::listeningLogContent.isInitialized) {
            listeningLogContent.text = initialLogText
        }
        
        // 初始化状态栏
        updateStatusBar(false)
        
        // 添加触摸监听器，点击空白区域收起软键盘
        val rootLayout = findViewById<ViewGroup>(R.id.root_layout)
        rootLayout?.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_DOWN) {
                val currentFocus = currentFocus
                if (currentFocus != null && currentFocus is EditText) {
                    currentFocus.clearFocus()
                    val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
                    imm.hideSoftInputFromWindow(currentFocus.windowToken, 0)
                }
            }
            false
        }

        // =============== 折叠日志内容，但保留标题栏 ===============

        val logPanel = findViewById<android.widget.LinearLayout>(R.id.listening_log_panel)
        val titleBar = logPanel.getChildAt(0) as? android.widget.LinearLayout
        val logTitleText = titleBar?.getChildAt(0) as? TextView
        val clearLogButton = findViewById<Button>(R.id.btn_clear_log_listening)
        val toggleButton = findViewById<Button>(R.id.btn_toggle_log_listening)

        // 1. 确保标题栏背景为灰色，且可见
        titleBar?.setBackgroundColor(0xFFE0E0E0.toInt())

        // 2. 确保 padding 正常 (12dp)
        val paddingDp = 12
        val paddingPx = (paddingDp * resources.displayMetrics.density).toInt()
        titleBar?.setPadding(paddingPx, paddingPx, paddingPx, paddingPx)

        // 3. 确保标题和清空按钮可见
        logTitleText?.visibility = View.VISIBLE
        clearLogButton?.visibility = View.VISIBLE

        // 4. 仅隐藏内容区域
        findViewById<View>(R.id.listening_log_scroll_view).visibility = View.GONE

        // 5. 按钮文字
        toggleButton.text = "展开"

        // 为日志文本添加底部留白，确保最后一行能完全显示
        val extraPadding = (24 * resources.displayMetrics.density).toInt()
        listeningLogContent.setPadding(
            listeningLogContent.paddingLeft,
            listeningLogContent.paddingTop,
            listeningLogContent.paddingRight,
            extraPadding
        )

        // ===================================================
    }

    // 添加软键盘管理方法
    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (::helpOverlay.isInitialized && helpOverlay.visibility == View.VISIBLE) {
                    hideHelpOverlay()
                    return
                }

                when (uiState) {
                    UiState.LISTENING -> {
                        if (isLogExpanded) {
                            toggleLogPanel()
                        } else {
                            stopSdkAndGoToModeSelection()
                        }
                    }
                    UiState.MODE_SELECTION -> {
                        hideSoftKeyboard()
                        transitionToView(modeSelectionLayout, inputLayout)
                        updateUiState(UiState.IDLE)
                    }
                    UiState.INITIALIZING -> {
                        if (isSdkInitializing) {
                            Toast.makeText(this@MainActivity, "正在启动语音引擎，请稍候...", Toast.LENGTH_SHORT).show()
                        } else {
                            updateUiState(UiState.MODE_SELECTION)
                        }
                    }
                    UiState.IDLE -> {
                        hideSoftKeyboard()
                        val now = System.currentTimeMillis()
                        if (now - lastBackPressTime < 2000L) {
                            finish()
                        } else {
                            lastBackPressTime = now
                            Toast.makeText(this@MainActivity, "再按一次返回键退出应用", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        })
    }

    private fun hideSoftKeyboard() {
        val currentFocus = currentFocus
        if (currentFocus != null) {
            currentFocus.clearFocus()
            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(currentFocus.windowToken, 0)
        }
    }

    /** 将授权状态转换为运行记录。 */
    private fun handleLog(message: String) {
        val productMessage = when (message) {
            "授权成功。" -> "授权成功。"
            "正在处理授权，请稍候…" -> "正在处理授权，请稍候…"
            else -> {
                val match = authLogPattern.matchEntire(message) ?: return
                "授权未通过（${match.groupValues[1]}）。"
            }
        }
        runOnUiThread {
            appendLog(productMessage)
        }
    }

    // 追加日志内容（带简单限频，避免过于频繁刷新导致卡顿）
    private fun appendLog(message: String, scrollToBottom: Boolean = true) {
        val timestamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())

        // 限制单条记录的显示长度。
        val safeMessage = if (message.length > 200) {
            message.take(200) + "…"
        } else {
            message
        }
        val logEntry = "[$timestamp] $safeMessage"

        runOnUiThread {
            logLines.add(logEntry)
            if (logLines.size > MAX_LOG_LINES) logLines.removeFirst()

            val now = System.currentTimeMillis()
            // 简单限频：最多每 200ms 刷新一次 UI，降低 TextView 重绘开销
            if (!BuildConfig.DEBUG && now - lastLogRenderTimeMs < 200) {
                return@runOnUiThread
            }
            lastLogRenderTimeMs = now

            val fullText = logLines.joinToString("\n")
            if (::listeningLogContent.isInitialized) {
                listeningLogContent.text = fullText
                if (scrollToBottom) {
                    listeningLogScrollView.post {
                        listeningLogScrollView.fullScroll(View.FOCUS_DOWN)
                    }
                }
            }
            if (::logContent.isInitialized && modeSelectionLayout.visibility == View.VISIBLE) {
                logContent.text = fullText
                if (scrollToBottom) {
                    logScrollView.post { logScrollView.fullScroll(View.FOCUS_DOWN) }
                }
            }
        }
    }

    // 清空日志（同时清空两个日志面板）
    private fun clearLog() {
        val timestamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
        val clearedText = "[$timestamp] 日志已清空\n"
        
        // 清空模式选择页面的日志
        if (::logContent.isInitialized) {
            logContent.text = clearedText
        }
        
        // 清空监听页面的日志
        if (::listeningLogContent.isInitialized) {
            listeningLogContent.text = clearedText
        }
    }

    /** 当前是否有可用网络（用于首次激活前预检查，避免无网时长时间阻塞）。兼容 API 21+。 */
    private fun isNetworkAvailable(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } else {
            @Suppress("DEPRECATION")
            (cm.activeNetworkInfo?.isConnected == true)
        }
    }

    /** 清理本地授权文件。 */
    private fun deleteLocalLicenseFile(): Boolean {
        val licenseFile = File(filesDir, "license.lic")
        return !licenseFile.exists() || licenseFile.delete()
    }

    /** 从异常消息中提取授权错误码，如 L2001。 */
    private fun extractAuthCode(message: String?): String? {
        if (message.isNullOrEmpty()) return null
        return authCodePattern.find(message)?.value
    }

    /** 初始化失败的产品提示。 */
    private fun userFacingSdkInitMessage(e: Exception, authCode: String?): String {
        val code = authCode ?: extractAuthCode(e.message)
        val suffix = code?.let { "（$it）" } ?: ""
        val msg = e.message ?: ""
        return when {
            msg.contains("L2001") -> "授权校验未通过$suffix。请确认本机已正确绑定或联系供应商。"
            msg.contains("L2002") -> "本地授权文件异常$suffix，可尝试重新授权。"
            msg.contains("L2003") -> "无法连接授权服务$suffix，请检查网络后重试。"
            msg.contains("L2004") -> "激活凭据无效或缺失$suffix，请检查配置或联系供应商。"
            msg.contains("L2005") || msg.contains("L2011") -> "授权服务暂时不可用$suffix，请稍后重试。"
            msg.contains("L2006") -> "授权名额已满$suffix，请联系供应商扩容或释放设备。"
            msg.contains("L2007") || msg.contains("L2009") -> "授权已过期或不可用$suffix，请续费或联系供应商。"
            msg.contains("L2008") -> "授权尚未生效$suffix，请检查系统时间。"
            msg.contains("L2010") -> "授权已被吊销$suffix，请联系供应商。"
            msg.contains("L2101") -> "无法获取设备标识$suffix。"
            msg.contains("L2102") -> "设备授权校验未通过$suffix。"
            msg.contains("L2104") -> "本地存储不可用$suffix，请检查存储与权限。"
            msg.contains("L2999") -> "未知授权错误$suffix。"
            msg.contains("激活失败", ignoreCase = true) ||
                msg.contains("创建代理失败", ignoreCase = true) ||
                msg.contains("激活过程中发生错误", ignoreCase = true) -> "激活失败$suffix。请检查网络与凭据。"
            msg.contains("timeout", ignoreCase = true) ||
                msg.contains("network", ignoreCase = true) ||
                msg.contains("Connection", ignoreCase = true) ||
                msg.contains("SocketTimeout", ignoreCase = true) -> "网络异常$suffix。首次使用通常需要联网激活。"
            msg.contains("license", ignoreCase = true) ||
                msg.contains("empty", ignoreCase = true) -> "需要联网完成授权$suffix。"
            code != null -> "初始化失败$suffix。请检查网络后重试或联系技术支持。"
            else -> "初始化失败。请检查网络与激活凭据后重试。"
        }
    }

    /** 按授权错误码提供重新授权入口。 */
    private fun maybeShowReauthorizeDialog(authCode: String): Boolean {
        val recoverableCodes = setOf("L2001", "L2002", "L2008", "L2009")
        if (!recoverableCodes.contains(authCode)) return false

        AlertDialog.Builder(this)
            .setTitle("授权失败")
            .setMessage("错误码 $authCode。\n\n是否尝试删除本地授权并重新联网激活？")
            .setNegativeButton("取消", null)
            .setPositiveButton("重新授权") { _, _ ->
                AlertDialog.Builder(this)
                    .setTitle("确认重新授权")
                    .setMessage("此操作将清理本地授权并重新联网申请授权，可能占用新的授权名额。是否继续？")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("确认") { _, _ ->
                        if (!isNetworkAvailable()) {
                            Toast.makeText(this, "当前无网络，无法执行重新授权", Toast.LENGTH_LONG).show()
                            appendLog("重新授权取消：网络不可用")
                            return@setPositiveButton
                        }

                        val deleted = deleteLocalLicenseFile()
                        if (!deleted) {
                            Toast.makeText(this, "无法清理本地授权，请重试", Toast.LENGTH_LONG).show()
                            appendLog("重新授权失败：无法清理本地授权")
                            return@setPositiveButton
                        }

                        appendLog("已清理本地授权，准备重新初始化")
                        updateUiState(UiState.IDLE)
                        startSdkWithMode(currentInteractionMode)
                    }
                    .show()
            }
            .show()

        return true
    }

    private fun startSdkWithMode(mode: InteractionMode) {
        if (!hasRecordPermission) {
            checkPermissions()
            return
        }

        if (isSdkInitializing) {
            Toast.makeText(this, "正在初始化中，请稍候...", Toast.LENGTH_SHORT).show()
            return
        }

        if (BuildConfig.ZIJIN_ACTIVATION_ACCESS_KEY.isBlank()) {
            Toast.makeText(
                this,
                "未配置激活凭据，请按接入文档完成配置",
                Toast.LENGTH_LONG
            ).show()
            appendLog("初始化取消：未配置激活凭据")
            return
        }

        currentInteractionMode = mode
        // 更新日志：模式选择
        val modeName = when (mode) {
            InteractionMode.SINGLE_TURN -> "单轮对话"
            InteractionMode.ONE_SHOT -> "极速直达(隐藏)"
            InteractionMode.CONTINUOUS -> "一唤醒多指令"
            InteractionMode.WAKE_ONLY -> "连续唤醒"
        }
        // 重置状态机，防止残留状态影响 UI
        currentState = AppState.WAITING_FOR_WAKEUP

        // 处理唤醒词字符串 (复用之前的逻辑)
        val rawWakeWords = wakeWordInput.text.toString().trim()
        val processedWakeWords = if (rawWakeWords.isEmpty()) {
            "小福小福"
        } else {
            rawWakeWords.split(Regex("[,，]"))
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .joinToString("/")
        }

        // 唤醒词未变更时复用已初始化的实例。
        val canReuseAgent = ::agent.isInitialized && initializedWakeWords == processedWakeWords
        if (canReuseAgent) {
            appendLog("已选择【$modeName】模式，复用已初始化引擎")
            runOnUiThread {
                try {
                    cancelCommandTimeoutTimer()
                    currentState = AppState.WAITING_FOR_WAKEUP
                    agent.reset()
                    agent.setWakeWordRecognitionMode()
                    if (currentInteractionMode == InteractionMode.ONE_SHOT) {
                        agent.setOneShotMode(true)
                    } else {
                        agent.setOneShotMode(false)
                    }
                    agent.setCommandWordList(commandWords)
                    agent.startListening()
                    updateUiState(UiState.LISTENING)
                    if (hasRecordPermission) {
                        startRecording()
                    } else {
                        Toast.makeText(this, "录音权限未授予，无法开始监听", Toast.LENGTH_LONG).show()
                    }
                    updateStatusTextForMode()
                    updateStatusBar(true)
                    appendLog("SDK 已复用，开始监听")
                } catch (e: Exception) {
                    Toast.makeText(this, "快速启动失败，正在尝试完整初始化", Toast.LENGTH_SHORT).show()
                    updateUiState(UiState.MODE_SELECTION)
                }
            }
            return
        }

        updateUiState(UiState.INITIALIZING)
        loadingStatusText.text = "正在启动语音引擎，请稍候..."
        appendLog("已选择【$modeName】模式，正在初始化...")

        // 唤醒词变更时重新创建实例。
        if (::agent.isInitialized) {
            try {
                agent.destroy()
            } catch (e: Exception) {
            } finally {
                initializedWakeWords = null
            }
        }

        isSdkInitializing = true
        thread(true) {
            try {
                val agentConfig = AgentConfig(
                    apiKey = BuildConfig.ZIJIN_ACTIVATION_ACCESS_KEY,
                    standardWakeWord = processedWakeWords,
                    onLog = ::handleLog
                )

                agent = Agent(this, agentConfig)
                initializedWakeWords = processedWakeWords
                agent.setListener(this@MainActivity)

                runOnUiThread {
                    // 根据模式设置 OneShot
                    if (currentInteractionMode == InteractionMode.ONE_SHOT) {
                        agent.setOneShotMode(true)
                    } else {
                        agent.setOneShotMode(false)
                    }

                    // 配置命令词列表。
                    agent.setCommandWordList(commandWords)

                    agent.startListening()
                    updateUiState(UiState.LISTENING)
                    
                    
                    // 检查权限后再启动录音
                    if (hasRecordPermission) {
                        startRecording()
                    } else {
                        Toast.makeText(this, "录音权限未授予，无法开始监听", Toast.LENGTH_LONG).show()
                    }

                    // 刷新界面文字提示
                    updateStatusTextForMode()
                    
                    // 更新状态栏和日志
                    updateStatusBar(true)
                    appendLog("SDK 初始化完成，开始监听")
                    appendLog("录音权限状态: ${if (hasRecordPermission) "已授予" else "未授予"}")
                    appendLog("提示：遇到授权问题，请向技术支持提供错误码")
                }
            } catch (e: Exception) {
                runOnUiThread {
                    val authCode = extractAuthCode(e.message)
                    val errorMessage = userFacingSdkInitMessage(e, authCode)
                    updateUiState(UiState.IDLE)
                    updateStatusBar(false)
                    appendLog("SDK 初始化失败: $errorMessage")

                    val handledByDialog = if (authCode != null) {
                        maybeShowReauthorizeDialog(authCode)
                    } else {
                        false
                    }
                    if (!handledByDialog) {
                        Toast.makeText(this, errorMessage, Toast.LENGTH_LONG).show()
                    }
                }
            } finally {
                isSdkInitializing = false
            }
        }
    }

    // 更新状态栏
    private fun updateStatusBar(sdkInitialized: Boolean) {
        runOnUiThread {
            if (::statusSdk.isInitialized) {
                statusSdk.text = if (sdkInitialized) "SDK: Initialized" else "SDK: Not Initialized"
            }
            if (::statusLicense.isInitialized) {
                statusLicense.text = if (sdkInitialized) "License: Active" else "License: Inactive"
            }
        }
    }

    private fun updateStatusTextForMode() {
        val wakeWord = wakeWordInput.text.toString().split(",").firstOrNull() ?: "小福小福"
        listeningHintText.text = when (currentInteractionMode) {
            InteractionMode.SINGLE_TURN -> "模式二：单轮对话\n请说 \"$wakeWord\" 唤醒"
            InteractionMode.ONE_SHOT -> "模式二：长句模式\n请说 \"$wakeWord 打开设置\""
            InteractionMode.CONTINUOUS -> "模式三：一唤醒多指令\n请说 \"$wakeWord\" 唤醒"
            InteractionMode.WAKE_ONLY -> "模式一：连续唤醒\n请说 \"$wakeWord\""
        }
    }


    /** 按顺序尝试可用音频源 */
    private val audioSourceCandidates = intArrayOf(
        MediaRecorder.AudioSource.MIC,        // 优先使用 MIC
        MediaRecorder.AudioSource.DEFAULT,
        MediaRecorder.AudioSource.VOICE_RECOGNITION
    )

    private fun initMicrophoneForListening(suppressErrorToast: Boolean = false): Boolean {
        val granted = ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        hasRecordPermission = granted
        if (!granted) {
            if (!suppressErrorToast) {
                checkPermissions()
            }
            return false
        }

        val minBufferSize = AudioRecord.getMinBufferSize(captureSampleRateInHz, captureChannelConfig, audioFormat)
        if (minBufferSize == AudioRecord.ERROR_BAD_VALUE || minBufferSize <= 0) {
            return false
        }

        val captureChannels = if (useStereoLeftChannelOnly) 2 else 1
        val targetBufferBytes = ((captureSampleRateInHz * captureChannels * 2L * audioRecordBufferMs) / 1000L).toInt()
        val audioRecordBufferBytes = kotlin.math.max(minBufferSize * 4, targetBufferBytes)

        for (source in audioSourceCandidates) {
            try {
                audioRecord?.release()
                audioRecord = null
                audioRecord = AudioRecord(source, captureSampleRateInHz, captureChannelConfig, audioFormat, audioRecordBufferBytes)
                if (audioRecord?.state == AudioRecord.STATE_INITIALIZED) {
                    currentAudioSource = source
                    appendLog("麦克风初始化成功")
                    appendLog("录音通道已就绪")
                    return true
                }
            } catch (e: Exception) {
            }
        }
        audioRecord = null
        if (!suppressErrorToast) {
            appendLog("麦克风初始化失败，请检查麦克风及录音权限")
            runOnUiThread {
                Toast.makeText(this, "麦克风初始化失败，请检查麦克风及录音权限", Toast.LENGTH_LONG).show()
            }
        }
        return false
    }


    private fun startRecording(suppressErrorToast: Boolean = false) {
        if (stopRecordingThread?.isAlive == true) {
            try {
                stopRecordingThread?.join(1500)
            } catch (_: InterruptedException) {
            }
        }
        // 检查 audioRecord 是否已创建
        if (audioRecord == null) {
            // 初始化麦克风并开始录音
            if (initMicrophoneForListening(suppressErrorToast)) {
                startRecordingInternal()
            } else if (!suppressErrorToast) {
                Toast.makeText(this, "麦克风初始化失败，请重启应用", Toast.LENGTH_SHORT).show()
            }
            return
        } else {
            // 检查 AudioRecord 状态是否正常
            if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
                // 重新初始化麦克风
                audioRecord?.release()
                audioRecord = null
                if (initMicrophoneForListening(suppressErrorToast)) {
                    startRecordingInternal()
                } else if (!suppressErrorToast) {
                    Toast.makeText(this, "麦克风重新初始化失败", Toast.LENGTH_SHORT).show()
                }
                return
            }
        }

        // 如果麦克风已就绪，直接开始录音
        startRecordingInternal()
    }

    private fun startAudioProcessingWorker() {
        if (isProcessingAudio) return
        audioChunkQueue.clear()
        isProcessingAudio = true
        processingThread = thread(start = true, priority = Thread.NORM_PRIORITY + 1) {
            var diagWindowStart = System.currentTimeMillis()
            var diagProcessed = 0
            var diagDropped = 0
            var diagProcMsTotal = 0L
            var diagProcMsMax = 0L
            while (isProcessingAudio || audioChunkQueue.isNotEmpty()) {
                try {
                    val chunk = audioChunkQueue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                    val t0 = System.nanoTime()
                    agent.processAudio48k(chunk)
                    val ms = (System.nanoTime() - t0) / 1_000_000
                    diagProcessed++
                    diagProcMsTotal += ms
                    if (ms > diagProcMsMax) diagProcMsMax = ms
                } catch (_: InterruptedException) {
                    // allow loop exit
                } catch (e: Exception) {
                    appendLog("音频处理失败，请重试")
                }

                val now = System.currentTimeMillis()
                if (now - diagWindowStart >= 5000) {
                    val avgMs = if (diagProcessed > 0) diagProcMsTotal.toFloat() / diagProcessed else 0f
                    diagWindowStart = now
                    diagProcessed = 0
                    diagDropped = 0
                    diagProcMsTotal = 0L
                    diagProcMsMax = 0L
                }
            }
        }
    }

    private fun startRecordingInternal() {
        // 防止重复启动录音线程
        if (isRecording) {
            return
        }
        
        // 确保旧线程已结束，防止多线程同时访问 AudioRecord（join 稍长以免快速重试时双线程共用）
        if (recordingThread?.isAlive == true) {
            try {
                recordingThread?.join(1000)
            } catch (e: InterruptedException) {
            }
        }
        
        isRecording = true
        lastPreEmphasisSample = 0f  // 预加重状态重置，避免跨会话延续
        if (use48kCaptureResampledTo16k) {
            startAudioProcessingWorker()
        }
        // 提升录音线程优先级
        recordingThread = thread(start = true, priority = Thread.MAX_PRIORITY) {
            try {
                // 直接开始录音，占据声卡资源
                audioRecord?.startRecording()
                // 等待录音启动稳定
                Thread.sleep(150)
                val recState = audioRecord?.recordingState
                appendLog("录音已启动")
                if (recState != AudioRecord.RECORDSTATE_RECORDING) {
                    appendLog("警告: 录音未正常启动")
                }
                val buffer = ShortArray(captureBufferSize)
                val floatBuffer = FloatArray(640)  // 16k 路径：输出 40ms = 640 samples
                val floatBuffer48k = FloatArray(captureSamplesPer80ms) // 48k 单声道 40ms = 1920 samples，循环内复用，避免频繁分配
                var consecutiveZeroReads = 0
                var lastErrorLogTime = 0L
                var lastVadDiagTime = System.currentTimeMillis()
                var firstFrameLogged = false
                // 录音统计
                var diagWindowStartMs = System.currentTimeMillis()
                var diagReadCount = 0
                var diagShortReadCount = 0
                var diagReadErrorCount = 0
                var diagSamplesReadTotal = 0L
                var diagProcessCount = 0
                var diagProcessCostMsTotal = 0L
                var diagProcessCostMsMax = 0L
                var diagLoopCostMsMax = 0L
                var diagDroppedByPlayback = 0
                var diagQueueDropCount = 0
                var diagQueueSizePeak = 0

                while (isRecording) {
                    val loopStartNs = System.nanoTime()
                    val numRead = audioRecord?.read(buffer, 0, buffer.size) ?: 0

                    if (numRead <= 0) {
                        diagReadErrorCount++
                        if (!isAppInForeground) {
                            // 退到后台期间系统限制麦克风采集属正常行为，不弹错误提示，等待 onStop 释放并在回前台时重建
                            consecutiveZeroReads = 0
                            try { Thread.sleep(20) } catch (_: InterruptedException) { }
                            continue
                        }
                        if (numRead < 0) {
                            if (System.currentTimeMillis() - lastErrorLogTime > 3000) {
                                appendLog("录音读取失败，请重试")
                                runOnUiThread { Toast.makeText(this@MainActivity, "录音读取失败，请重试", Toast.LENGTH_SHORT).show() }
                                lastErrorLogTime = System.currentTimeMillis()
                            }
                        }
                        consecutiveZeroReads++
                        if (consecutiveZeroReads == 40 && !foregroundMicRecoveryAttempted && !foregroundMicRecoveryInProgress) {
                            // 回前台瞬间部分机型音频策略尚未切回前台会导致旧 AudioRecord 持续读到 0，自动静默重建一次
                            foregroundMicRecoveryAttempted = true
                            restartMicrophoneInForeground()
                            break
                        }
                        if (consecutiveZeroReads == 150) {
                            appendLog("未收到麦克风数据，请检查麦克风")
                            runOnUiThread { Toast.makeText(this@MainActivity, "未检测到麦克风数据，请检查麦克风及录音权限", Toast.LENGTH_LONG).show() }
                        }
                        try { Thread.sleep(15) } catch (_: InterruptedException) { }
                        continue
                    }
                    consecutiveZeroReads = 0
                    foregroundMicRecoveryAttempted = false
                    diagReadCount++
                    diagSamplesReadTotal += numRead.toLong()
                    if (numRead < buffer.size) diagShortReadCount++

                    if (numRead > 0) {
                        // 计算声道电平。
                        var maxL = 0
                        var maxR = 0
                        if (useStereoLeftChannelOnly) {
                            for (i in 0 until numRead step 2) {
                                maxL = kotlin.math.max(maxL, kotlin.math.abs(buffer[i].toInt()))
                                if (i + 1 < numRead) {
                                    maxR = kotlin.math.max(maxR, kotlin.math.abs(buffer[i + 1].toInt()))
                                }
                            }
                            if (enableRealtimeDiagnosticLogs && System.currentTimeMillis() - lastVadDiagTime >= 5000) {
                                lastVadDiagTime = System.currentTimeMillis()
                            }
                        }
                        // 更新播放期间的静音计数。
                        if (!disablePlaybackFrameDrop && isAudioPlaying) {
                            postPlaybackMuteFrames = 1
                            diagDroppedByPlayback++
                            continue
                        }

                        // 处理播放后的静音帧。
                        if (!disablePlaybackFrameDrop && postPlaybackMuteFrames > 0) {
                            postPlaybackMuteFrames--
                            diagDroppedByPlayback++
                            continue
                        }

                        // 优化音频投送逻辑
                        // OneShot 模式下必须持续投送，不能被播放打断
                        val shouldProcess = currentInteractionMode == InteractionMode.ONE_SHOT ||
                                          currentInteractionMode == InteractionMode.WAKE_ONLY ||
                                          true // 播放状态已在上面处理

                        if (shouldProcess) {
                            // 计算输入电平。
                            var rawMaxAbs = 0
                            for (i in 0 until numRead) {
                                val a = kotlin.math.abs(buffer[i].toInt())
                                if (a > rawMaxAbs) rawMaxAbs = a
                            }
                            val now = System.currentTimeMillis()
                            val shouldLogDiag = now - lastVadDiagTime >= 5000
                            // 归一化采集数据并提交 SDK。
                            if (use48kCaptureResampledTo16k) {
                                val isStereo = audioRecord?.channelCount == 2
                                val leftCount = if (isStereo) numRead / 2 else numRead
                                for (i in 0 until leftCount) {
                                    val raw = if (isStereo) {
                                        if (useStereoLeftChannelOnly) {
                                            if (useStereoMixDownMono) {
                                                // 合并双声道。
                                                (buffer[i * 2].toInt() + buffer[i * 2 + 1].toInt()) / 2
                                            } else {
                                                buffer[i * 2].toInt()
                                            }
                                        } else {
                                            buffer[i].toInt()
                                        }
                                    } else {
                                        buffer[i].toInt()
                                    }
                                    floatBuffer48k[i] = raw / 32768.0f
                                }
                                if (leftCount > 0) {
                                    try {
                                        // 生产者：录音线程只负责入队，避免被 C++ 识别阻塞
                                        val chunk = if (leftCount == floatBuffer48k.size) {
                                            floatBuffer48k.copyOf()
                                        } else {
                                            floatBuffer48k.copyOf(leftCount)
                                        }
                                        if (!audioChunkQueue.offer(chunk)) {
                                            // 队列满时丢弃最旧帧，尽量保证实时性
                                            audioChunkQueue.poll()
                                            if (!audioChunkQueue.offer(chunk)) {
                                                diagQueueDropCount++
                                            }
                                        }
                                        if (audioChunkQueue.size > diagQueueSizePeak) {
                                            diagQueueSizePeak = audioChunkQueue.size
                                        }
                                        diagProcessCount++
                                    } catch (e: Exception) {
                                        appendLog("音频处理失败，请重试")
                                    }
                                }
                            } else {
                                // 归一化单声道数据。
                                for (i in 0 until numRead) {
                                    floatBuffer[i] = buffer[i] / 32768.0f
                                }
                                val outCount = numRead
                                var prev = lastPreEmphasisSample
                                for (i in 0 until outCount) {
                                    val x = floatBuffer[i]
                                    floatBuffer[i] = kotlin.math.max(-1.0f, kotlin.math.min(1.0f, x - preEmphasisAlpha * prev))
                                    prev = x
                                }
                                lastPreEmphasisSample = prev
                                if (outCount > 0) {
                                    var maxAbs = 0.0f
                                    var sumSq = 0.0
                                    for (i in 0 until outCount) {
                                        val a = kotlin.math.abs(floatBuffer[i])
                                        if (a > maxAbs) maxAbs = a
                                        sumSq += floatBuffer[i] * floatBuffer[i]
                                    }
                                    val rms = kotlin.math.sqrt(sumSq / outCount).toFloat()
                                    if (enableRealtimeDiagnosticLogs && !firstFrameLogged && outCount >= 640) {
                                        firstFrameLogged = true
                                    }
                                    if (enableRealtimeDiagnosticLogs && shouldLogDiag) {
                                        lastVadDiagTime = now
                                    }
                                }
                                try {
                                    val processStartNs = System.nanoTime()
                                    if (outCount == 640) {
                                        agent.processAudio(floatBuffer)
                                    } else {
                                        agent.processAudio(floatBuffer.sliceArray(0 until outCount))
                                    }
                                    val processCostMs = (System.nanoTime() - processStartNs) / 1_000_000
                                    diagProcessCount++
                                    diagProcessCostMsTotal += processCostMs
                                    if (processCostMs > diagProcessCostMsMax) diagProcessCostMsMax = processCostMs
                                } catch (e: Exception) {
                                    appendLog("音频处理失败，请重试")
                                }
                            }
                        }
                    }

                    val loopCostMs = (System.nanoTime() - loopStartNs) / 1_000_000
                    if (loopCostMs > diagLoopCostMsMax) diagLoopCostMsMax = loopCostMs
                    val nowDiag = System.currentTimeMillis()
                    if (nowDiag - diagWindowStartMs >= 5000) {
                        val avgRead = if (diagReadCount > 0) (diagSamplesReadTotal.toFloat() / diagReadCount) else 0f
                        val avgProcessMs = if (diagProcessCount > 0) (diagProcessCostMsTotal.toFloat() / diagProcessCount) else 0f
                        val channelFactor = if (useStereoLeftChannelOnly) 2 else 1
                        val expectedRead = captureSamplesPer80ms * channelFactor
                        val readCoverage = if (expectedRead > 0) avgRead / expectedRead else 0f
                        val processOverBudget = avgProcessMs >= 35.0f || diagProcessCostMsMax >= 45L
                        val readUnstable = diagShortReadCount > 0 || diagReadErrorCount > 0 || readCoverage < 0.95f
                        val loopHeavy = diagLoopCostMsMax >= 45L
                        // 更新统计窗口。
                        diagWindowStartMs = nowDiag
                        diagReadCount = 0
                        diagShortReadCount = 0
                        diagReadErrorCount = 0
                        diagSamplesReadTotal = 0L
                        diagProcessCount = 0
                        diagProcessCostMsTotal = 0L
                        diagProcessCostMsMax = 0L
                        diagLoopCostMsMax = 0L
                        diagDroppedByPlayback = 0
                        diagQueueDropCount = 0
                        diagQueueSizePeak = 0
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this@MainActivity, "录音服务异常，请重试", Toast.LENGTH_LONG).show()
                }
            } finally {
                appendLog("录音已结束")
            }
        }
    }

    private fun stopRecording() {
        isRecording = false
        isProcessingAudio = false

        // 立即捕获并清空当前实例引用，避免异步释放线程误释放回前台后新建的 AudioRecord
        val recordToRelease = audioRecord
        val recThreadToJoin = recordingThread
        val procThreadToJoin = processingThread
        audioRecord = null
        recordingThread = null
        processingThread = null

        // 使用后台线程：先 stop() 解除 read() 阻塞，再 join 等待线程退出，最后 release
        stopRecordingThread = thread(true) {
            try {
                if (recordToRelease != null) {
                    try { recordToRelease.stop() } catch (e: Exception) { }
                }
                // 等待录音线程发现 isRecording=false 并退出 while 循环
                recThreadToJoin?.join(1500)
                procThreadToJoin?.join(1500)
                audioChunkQueue.clear()

                if (recordToRelease != null) {
                    try { recordToRelease.release() } catch (e: Exception) { }
                }
            } catch (e: InterruptedException) {
            }
        }
    }

    private fun restartMicrophoneInForeground() {
        if (foregroundMicRecoveryInProgress) return
        foregroundMicRecoveryInProgress = true
        thread(true) {
            try {
                stopRecording()
                stopRecordingThread?.join(1500)
                Thread.sleep(200)
            } catch (_: InterruptedException) {
            }
            runOnUiThread {
                try {
                    if (isAppInForeground && uiState == UiState.LISTENING && ::agent.isInitialized && !isRecording) {
                        restoreAgentListeningState()
                        startRecording(suppressErrorToast = false)
                        if (isRecording) {
                            appendLog("已恢复监听")
                        }
                    }
                } finally {
                    foregroundMicRecoveryInProgress = false
                }
            }
        }
    }

    override fun onEvent(eventType: Int, eventJson: String) {
        runOnUiThread {
            when (eventType) {
                Agent.EVENT_WAKE_WORD_DETECTED -> {
                    // 处理唤醒事件。
                    handleWakeWordDetected(eventJson)
                }
                Agent.EVENT_COMMAND_DETECTED -> {
                    if (currentState == AppState.WAITING_FOR_COMMAND) {
                        handleCommandDetected(eventJson)
                    }
                }
            }
        }
    }
    
    // 处理唤醒词检测
    private fun handleWakeWordDetected(json: String) {
        // 忽略短间隔重复事件。
        val currentTime = System.currentTimeMillis()
        if (currentTime - lastWakeWordTime < 1500) {
            return
        }
        
        // 如果正在播放音频，忽略新的唤醒事件（防止重叠播放）
        if (isAudioPlaying) {
            return
        }
        
        lastWakeWordTime = currentTime

        appendLog("已唤醒")
        playSuccessAnimation()

        when (currentInteractionMode) {
            InteractionMode.WAKE_ONLY -> {
                // playAudioResponse 内部会正确处理停止和重新播放
                playAudioResponse(AUDIO_WOZAI)
                listeningHintText.text = "已唤醒 (连续唤醒模式)"
            }
            InteractionMode.ONE_SHOT -> {
                // 长句模式由 SDK 自动切换，更新界面状态。
                currentState = AppState.WAITING_FOR_COMMAND
                updateCommandModeHint()
            }
            InteractionMode.SINGLE_TURN, InteractionMode.CONTINUOUS -> {
                // playAudioResponse 内部会正确处理停止和重新播放
                playAudioResponse(AUDIO_WOZAI)
                // 切换至命令识别。
                currentState = AppState.WAITING_FOR_COMMAND
                agent.setCommandRecognitionMode()
                agent.setCommandWordList(commandWords)

                startCommandTimeoutTimer()
                updateCommandModeHint()
            }
        }
    }
    
    // 更新命令模式提示文本
    private fun updateCommandModeHint() {
        updateListeningUI()
    }
    
    // 处理命令词检测
    private fun handleCommandDetected(json: String) {
        cancelCommandTimeoutTimer()
        val command = parseCommandFromJson(json)
        if (command in commandWords) {
            appendLog("识别结果：$command")
        } else {
            appendLog("未识别到可用指令")
        }
        currentState = AppState.PROCESSING_COMMAND
        updateListeningUI()
        showSuccessIconWithoutAnimation()
        executeCommand(command)

        when (currentInteractionMode) {
            InteractionMode.ONE_SHOT -> {
                // 模式2：OneShot 识别完立刻结束
                resetToWaitingState()
            }

            InteractionMode.SINGLE_TURN -> {
                // 模式1：单轮，执行完立刻结束
                resetToWaitingState()
            }

            InteractionMode.CONTINUOUS -> {
                // 模式3：连续，重置计时器，继续监听
                currentState = AppState.WAITING_FOR_COMMAND
                startCommandTimeoutTimer() // 重新开始 15s 倒计时
                updateCommandModeHint()
            }

            InteractionMode.WAKE_ONLY -> {
                // 理论上不会进这里，但为了安全
                resetToWaitingState()
            }
        }
    }

    // 命令词成功时仅切换绿色图标，不播放提示音、不做缩放动画
    private fun showSuccessIconWithoutAnimation() {
        runOnUiThread {
            statusIconView.setImageResource(R.drawable.ic_success_checkmark)
            statusIconView.scaleX = 1f
            statusIconView.scaleY = 1f
            Handler(Looper.getMainLooper()).postDelayed({
                if (uiState == UiState.LISTENING) {
                    statusIconView.setImageResource(R.drawable.ic_microphone_background)
                }
            }, 1500)
        }
    }
    
    // 重置到等待唤醒状态
    private fun resetToWaitingState() {
        currentState = AppState.WAITING_FOR_WAKEUP
        agent.setWakeWordRecognitionMode()
        commandStatusText.visibility = View.GONE
        updateListeningUI()
    }
    
    // 启动命令超时定时器
    private fun startCommandTimeoutTimer() {
        cancelCommandTimeoutTimer()
        commandTimeoutHandler = Handler(Looper.getMainLooper())
        commandTimeoutRunnable = Runnable {
            if (currentState == AppState.WAITING_FOR_COMMAND) {
                resetToWaitingState()
            }
        }
        commandTimeoutHandler?.postDelayed(commandTimeoutRunnable!!, COMMAND_TIMEOUT_MS)
        
        // 添加倒计时更新（每1秒更新一次，让用户知道剩余时间）
        startCountdownUpdate()
    }
    
    // 启动倒计时更新（每1秒更新一次）
    private fun startCountdownUpdate() {
        if (currentState != AppState.WAITING_FOR_COMMAND) return
        
        countdownHandler = Handler(Looper.getMainLooper())
        var remainingSeconds = (COMMAND_TIMEOUT_MS / 1000).toInt()
        
        countdownRunnable = object : Runnable {
            override fun run() {
                if (currentState == AppState.WAITING_FOR_COMMAND && remainingSeconds > 0) {
                    val wakeWord = wakeWordInput.text.toString().split(",").firstOrNull()?.trim() ?: "小福小福"
                    when (currentInteractionMode) {
                        InteractionMode.ONE_SHOT -> {
                            listeningHintText.text = "我在，请连着说：'$wakeWord，开始录屏'"
                        }
                        InteractionMode.SINGLE_TURN, InteractionMode.CONTINUOUS -> {
                            listeningHintText.text = "我在，请下达指令（${remainingSeconds}秒内，可重复唤醒）"
                        }
                        InteractionMode.WAKE_ONLY -> {
                            listeningHintText.text = "已唤醒 (连续唤醒模式)"
                        }
                    }
                    remainingSeconds--
                    countdownHandler?.postDelayed(this, 1000)
                }
                // 如果状态改变或倒计时结束，自动停止
            }
        }
        countdownHandler?.postDelayed(countdownRunnable!!, 1000)
    }
    
    // 取消命令超时定时器
    private fun cancelCommandTimeoutTimer() {
        commandTimeoutRunnable?.let {
            commandTimeoutHandler?.removeCallbacks(it)
        }
        commandTimeoutRunnable = null
        
        // 取消倒计时更新
        countdownRunnable?.let {
            countdownHandler?.removeCallbacks(it)
        }
        countdownRunnable = null
    }
    
    // playAudioResponse：复用 MediaPlayer，避免 GC 抖动
    private fun playAudioResponse(audioFileName: String) {
        if (disablePromptAudioPlayback) {
            return
        }
        // 如果正在播放，直接返回，防止重复播放
        if (isAudioPlaying) {
            return
        }

        try {
            // 1. 如果 mediaPlayer 还没初始化，或者被意外回收了，则创建它
            if (mediaPlayer == null) {
                mediaPlayer = MediaPlayer()
                mediaPlayer?.setOnCompletionListener {
                    // 播放完成，恢复录音投送
                    isAudioPlaying = false
                    // 播放完不要 release，留着下次用
                }
                mediaPlayer?.setOnErrorListener { mp, what, extra ->
                    isAudioPlaying = false
                    mp.reset() // 出错时重置状态，以便下次使用
                    true
                }
            }

            // 2. 复用实例：重置到 Idle 状态，准备加载新资源
            mediaPlayer?.reset()

            // 3. 加载资源并播放
            val assetFileDescriptor = assets.openFd(audioFileName)
            mediaPlayer?.setDataSource(
                assetFileDescriptor.fileDescriptor,
                assetFileDescriptor.startOffset,
                assetFileDescriptor.length
            )
            assetFileDescriptor.close()

            isAudioPlaying = true
            mediaPlayer?.prepare()
            mediaPlayer?.start()


        } catch (e: Exception) {
            isAudioPlaying = false
            // 只有发生严重异常无法恢复时，才置空重建
            try {
                mediaPlayer?.release()
            } catch (releaseException: Exception) {
            }
            mediaPlayer = null
        }
    }
    
    // 从JSON解析命令
    private fun parseCommandFromJson(json: String): String {
        return try {
            // 简单的JSON解析，查找 "command" 字段
            val commandMatch = Regex("\"command\"\\s*:\\s*\"([^\"]+)\"").find(json)
            commandMatch?.groupValues?.get(1) ?: ""
        } catch (e: Exception) {
            ""
        }
    }
    
    // 执行命令
    private fun executeCommand(command: String) {
        
        // 显示命令执行状态
        showCommandStatus(command)
        
        // 这里可以添加具体的命令执行逻辑
        when (command) {
            "打开车窗" -> {
                // 执行打开车窗的操作
            }
            "关闭车窗" -> {
                // 执行关闭车窗的操作
            }
            "播放音乐" -> {
                // 执行播放音乐的操作
            }
            "打开音乐" -> {
                // 执行播放音乐的操作
            }
            "暂停音乐" -> {
                // 执行暂停音乐的操作
            }
            "打开空调" -> {
                // 执行打开空调的操作
            }
            "关闭空调" -> {
                // 执行关闭空调的操作
            }
            "打开设置" -> {
                // 执行打开设置的操作
            }
            "开始录屏" -> {
                // 执行开始录屏的操作
            }
            "回到主页" -> {
                // 执行回到主页的操作
            }
            else -> {
                showCommandStatus("未知命令: $command", isError = true)
            }
        }
    }
    
    // 显示命令执行状态
    private fun showCommandStatus(command: String, isError: Boolean = false) {
        runOnUiThread {
            commandStatusText.visibility = View.VISIBLE
            commandStatusText.text = if (isError) {
                "❌ $command"
            } else {
                "✅ 已执行：$command"
            }
            // 使用兼容的方式设置颜色
            val colorRes = if (isError) {
                android.R.color.holo_red_dark
            } else {
                android.R.color.holo_green_dark
            }
            commandStatusText.setTextColor(ContextCompat.getColor(this, colorRes))
            
            // 添加淡入动画
            commandStatusText.alpha = 0f
            commandStatusText.animate()
                .alpha(1f)
                .setDuration(300)
                .start()
            
            // 2秒后自动隐藏
            Handler(Looper.getMainLooper()).postDelayed({
                commandStatusText.animate()
                    .alpha(0f)
                    .setDuration(300)
                    .withEndAction {
                        commandStatusText.visibility = View.GONE
                    }
                    .start()
            }, 2000)
        }
    }

    // 切换日志面板展开/折叠
    private fun toggleLogPanel() {
        isLogExpanded = !isLogExpanded
        val logScrollView = listeningLogScrollView
        val toggleButton = findViewById<Button>(R.id.btn_toggle_log_listening)
        val logPanel = findViewById<android.widget.LinearLayout>(R.id.listening_log_panel)

        if (isLogExpanded) {
            // 展开运行记录。
            logScrollView.visibility = View.VISIBLE
            val layoutParams = logScrollView.layoutParams
            layoutParams.height = (resources.displayMetrics.heightPixels * 0.3).toInt()
            logScrollView.layoutParams = layoutParams
            toggleButton.text = "折叠"

            listeningLogContent.text = logLines.joinToString("\n")
            // 展开时重置滚动标志，允许自动滚动到底部
            isUserScrollingLog = false
            logScrollView.post {
                logScrollView.fullScroll(android.view.View.FOCUS_DOWN)
            }

            // 恢复整个日志面板的背景（圆角白底）
            logPanel.setBackgroundResource(R.drawable.log_panel_background)
        } else {
            // 折叠：仅隐藏日志内容区域
            logScrollView.visibility = View.GONE
            toggleButton.text = "展开"

            // 折叠时，如果不想显示底部的圆角白底，可以设为透明，
            // 但标题栏（titleBar）是子元素，它的灰色背景不受影响
            logPanel.setBackgroundColor(0x00000000)
        }
    }

    // 显示帮助浮层
    private fun showHelpOverlay() {
        val wakeWord = wakeWordInput.text.toString().split(",").firstOrNull()?.trim() ?: "小福小福"
        helpWakeWordHint.text = "唤醒词：$wakeWord"
        helpCommandWords.text = commandWords.joinToString("、")
        helpOverlay.visibility = View.VISIBLE
        helpOverlay.alpha = 0f
        helpOverlay.animate()
            .alpha(1f)
            .setDuration(300)
            .start()
    }

    // 隐藏帮助浮层
    private fun hideHelpOverlay() {
        helpOverlay.animate()
            .alpha(0f)
            .setDuration(300)
            .withEndAction {
                helpOverlay.visibility = View.GONE
            }
            .start()
    }

    // 更新命令词标签
    private fun updateCommandTags(isWakeUp: Boolean) {
        commandTagsLayout.removeAllViews()
        
        if (isWakeUp) {
            commandTagsContainer.visibility = View.VISIBLE
            for (command in commandWords) {
                val tagView = TextView(this).apply {
                    text = command
                    textSize = 14f
                    setPadding(32, 16, 32, 16)
                    background = ContextCompat.getDrawable(this@MainActivity, R.drawable.command_tag_background)
                    setTextColor(ContextCompat.getColor(this@MainActivity, android.R.color.black))
                }
                
                val layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = 12
                }
                tagView.layoutParams = layoutParams
                commandTagsLayout.addView(tagView)
            }
            
            // 抖动动画
            commandTagsContainer.alpha = 0f
            commandTagsContainer.animate()
                .alpha(1f)
                .setDuration(300)
                .withEndAction {
                    commandTagsContainer.animate()
                        .translationX(10f)
                        .setDuration(100)
                        .withEndAction {
                            commandTagsContainer.animate()
                                .translationX(-10f)
                                .setDuration(100)
                                .withEndAction {
                                    commandTagsContainer.animate()
                                        .translationX(0f)
                                        .setDuration(100)
                                        .start()
                                }
                                .start()
                        }
                        .start()
                }
                .start()
        } else {
            commandTagsContainer.visibility = View.GONE
        }
    }

    // 更新唤醒词显示
    private fun updateWakeWordDisplay() {
        val wakeWord = wakeWordInput.text.toString().split(",").firstOrNull()?.trim() ?: "小福小福"
        wakeWordDisplay.text = "试试说：'$wakeWord'"
    }

    // 统一更新监听页面的UI（根据当前状态）
    private fun updateListeningUI() {
        when (currentState) {
            AppState.WAITING_FOR_WAKEUP -> {
                listeningHintText.text = "正在聆听唤醒词..."
                updateCommandTags(false)
            }
            AppState.WAITING_FOR_COMMAND -> {
                val timeoutSeconds = COMMAND_TIMEOUT_MS / 1000
                val wakeWord = wakeWordInput.text.toString().split(",").firstOrNull()?.trim() ?: "小福小福"
                when (currentInteractionMode) {
                    InteractionMode.ONE_SHOT -> {
                        listeningHintText.text = "我在，请连着说：'$wakeWord，开始录屏'"
                    }
                    InteractionMode.SINGLE_TURN, InteractionMode.CONTINUOUS -> {
                        listeningHintText.text = "我在，请下达指令（${timeoutSeconds}秒内，可重复唤醒）"
                    }
                    InteractionMode.WAKE_ONLY -> {
                        listeningHintText.text = "已唤醒 (连续唤醒模式)"
                    }
                }
                updateCommandTags(true)
            }
            AppState.PROCESSING_COMMAND -> {
                listeningHintText.text = "正在处理..."
                updateCommandTags(true)
            }
        }
    }

    private fun updateUiState(newState: UiState) {
        uiState = newState
        loadingLayout.visibility = if (newState == UiState.INITIALIZING) View.VISIBLE else View.GONE
        inputLayout.visibility = if (newState == UiState.IDLE) View.VISIBLE else View.GONE
        modeSelectionLayout.visibility = if (newState == UiState.MODE_SELECTION) View.VISIBLE else View.GONE
        listeningLayout.visibility = if (newState == UiState.LISTENING) View.VISIBLE else View.GONE

        when (newState) {
            UiState.MODE_SELECTION -> {
                updateStatusBar(false)
            }
            UiState.LISTENING -> {
                statusIconView.setImageResource(R.drawable.ic_microphone_background)
                listeningHintText.alpha = 0.0f
                listeningHintText.visibility = View.VISIBLE
                updateWakeWordDisplay()
                updateListeningUI()
                listeningHintText.animate()
                    .alpha(1.0f)
                    .setDuration(800)
                    .setStartDelay(300)
                    .start()
            }
            UiState.IDLE -> {
                // 隐藏监听提示文本
                if (::listeningHintText.isInitialized) {
                    listeningHintText.visibility = View.GONE
                }
            }
            else -> {}
        }
    }

    private fun stopSdkAndGoToModeSelection() {
        // 1. 停止录音和释放资源 (复用 resetToStart 的部分逻辑)
        stopRecording()
        cancelCommandTimeoutTimer() // 别忘了取消倒计时

        // 不销毁 Agent，保留内存中的模型与状态，便于快速返回

        // 2. 切换 UI
        // 从 listeningLayout 切换到 modeSelectionLayout
        transitionToView(listeningLayout, modeSelectionLayout)
        updateUiState(UiState.MODE_SELECTION)
        // 返回模式选择页时刷新状态栏（以初始化状态为准）
        updateStatusBar(false)

    }

    private fun resetToStart() {
        stopRecording()
        cancelCommandTimeoutTimer()
        // 不销毁 Agent，后续如唤醒词变化会在 startSdkWithMode 中自动重建
        // 回退到输入页
        transitionToView(listeningLayout, inputLayout)
        updateUiState(UiState.IDLE)
    }

    private fun playSuccessAnimation() {
        runOnUiThread {
            statusIconView.setImageResource(R.drawable.ic_success_checkmark)
            // 使用更合理的缩放比例，避免超出边界
            statusIconView.animate()
                .scaleX(1.15f)
                .scaleY(1.15f)
                .setDuration(200)
                .setInterpolator(android.view.animation.DecelerateInterpolator())
                .withEndAction {
                    statusIconView.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(200)
                        .setInterpolator(android.view.animation.AccelerateInterpolator())
                        .start()
                }.start()
            Handler(Looper.getMainLooper()).postDelayed({
                if (uiState == UiState.LISTENING) {
                    statusIconView.setImageResource(R.drawable.ic_microphone_background)
                }
            }, 1500)
        }
    }

    private fun transitionToView(outgoing: View, incoming: View) {
        if (outgoing.visibility == View.GONE && incoming.visibility == View.VISIBLE) return
        
        outgoing.visibility = View.GONE
        incoming.visibility = View.VISIBLE
    }


    private fun restoreAgentListeningState() {
        agent.startListening()
        when (currentState) {
            AppState.WAITING_FOR_WAKEUP -> agent.setWakeWordRecognitionMode()
            AppState.WAITING_FOR_COMMAND, AppState.PROCESSING_COMMAND -> {
                agent.setCommandRecognitionMode()
                agent.setCommandWordList(commandWords)
                if (currentState == AppState.WAITING_FOR_COMMAND) {
                    startCommandTimeoutTimer()
                }
            }
        }
    }

    private fun scheduleForegroundListeningResume(delayMs: Long, isRetry: Boolean) {
        if (foregroundResumeRetryScheduled) return
        foregroundResumeRetryScheduled = true
        Handler(Looper.getMainLooper()).postDelayed({
            foregroundResumeRetryScheduled = false
            if (!isAppInForeground || uiState != UiState.LISTENING || !::agent.isInitialized) {
                return@postDelayed
            }
            hasRecordPermission = ActivityCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasRecordPermission) {
                checkPermissions()
                return@postDelayed
            }
            if (isRecording && audioRecord?.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                if (currentState == AppState.WAITING_FOR_COMMAND) {
                    startCommandTimeoutTimer()
                }
                return@postDelayed
            }
            thread(true) {
                try {
                    if (isRecording) {
                        stopRecording()
                    }
                    stopRecordingThread?.join(1500)
                } catch (_: InterruptedException) {
                }
                runOnUiThread {
                    if (!isAppInForeground || uiState != UiState.LISTENING || !::agent.isInitialized || isRecording) {
                        return@runOnUiThread
                    }
                    try {
                        restoreAgentListeningState()
                        startRecording(suppressErrorToast = !isRetry)
                        if (isRecording) {
                            appendLog("已恢复监听")
                        } else if (!isRetry) {
                            scheduleForegroundListeningResume(delayMs = 350L, isRetry = true)
                        } else {
                            appendLog("恢复监听失败，请重试")
                        }
                    } catch (e: Exception) {
                        if (!isRetry) {
                            scheduleForegroundListeningResume(delayMs = 350L, isRetry = true)
                        } else {
                            appendLog("恢复监听失败，请重试")
                        }
                    }
                }
            }
        }, delayMs)
    }

    override fun onPause() {
        super.onPause()
        isAppInForeground = false
        if (uiState == UiState.LISTENING && ::agent.isInitialized) {
            shouldResumeRecordingOnForeground = true
        }
        // 取消超时定时器
        cancelCommandTimeoutTimer()
    }

    override fun onStop() {
        super.onStop()
        isAppInForeground = false
        cancelCommandTimeoutTimer()
        // 退回桌面或切换到其他全屏应用时主动释放 AudioRecord，避免系统后台录音限制导致通道失效
        if (uiState == UiState.LISTENING && ::agent.isInitialized) {
            shouldResumeRecordingOnForeground = true
            if (isRecording || audioRecord != null) {
                stopRecording()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        isAppInForeground = true
        hasRecordPermission = ActivityCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (shouldResumeRecordingOnForeground && uiState == UiState.LISTENING && ::agent.isInitialized) {
            shouldResumeRecordingOnForeground = false
            foregroundMicRecoveryAttempted = false
            // 略微延后 120ms 等待窗口焦点与进程前台状态生效后再重新打开麦克风
            scheduleForegroundListeningResume(delayMs = 120L, isRetry = false)
        } else {
            shouldResumeRecordingOnForeground = false
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // 取消超时定时器
        cancelCommandTimeoutTimer()
        if(::agent.isInitialized) {
            agent.destroy()
            initializedWakeWords = null
        }
        
        // 释放 MediaPlayer
        mediaPlayer?.release()
        mediaPlayer = null
    }
    
}

