package com.watchclash.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions

class MainActivity : AppCompatActivity() {

    private lateinit var btnToggle: Button
    private lateinit var tvStatus: TextView
    private lateinit var tvProfile: TextView
    private lateinit var tvTraffic: TextView
    private lateinit var btnExportLog: Button
    private lateinit var btnReportError: Button
    private lateinit var btnExportConfig: Button
    private lateinit var spinner: Spinner
    private lateinit var tvCoreVersion: TextView
    private lateinit var tvAppVersion: TextView
    private lateinit var tvScreenShape: TextView
    private lateinit var btnLayout: Button
    private lateinit var btnCheckUpdate: Button
    private lateinit var btnHomepage: Button
    private lateinit var btnGithub: Button
    private lateinit var btnLanzou: Button
    private lateinit var btnCompat: Button
    private lateinit var btnScan: Button
    private lateinit var btnUrl: Button
    private lateinit var btnFile: Button
    private lateinit var btnNodes: Button
    private lateinit var btnUpdate: Button
    private lateinit var btnDeleteProfile: Button
    private lateinit var rgMode: RadioGroup
    private lateinit var rbGlobal: RadioButton
    private lateinit var rbRule: RadioButton
    private lateinit var rbDirect: RadioButton
    private lateinit var tvFeedback: TextView
    private lateinit var tvDisclaimer: TextView

    private var profileFiles: List<java.io.File> = emptyList()
    private val builtinProxies = setOf("DIRECT", "REJECT", "REJECT-DROP", "PASS", "COMPATIBLE", "GLOBAL")

    /** 正在程序化设置 Spinner 选择，抑制 onItemSelected 的副作用（否则会把当前配置错误切到列表第 0 项）。 */
    private var suppressSpinnerCallback = false
    /** 切换配置后待执行的重连动作：等待断开完成后再连接，避免竞态。 */
    private var pendingReconnect = false
    /** 测速进行中标志：防止连点测速按钮并发启动多个内核/线程导致结果错乱。 */
    private val testingNodes = java.util.concurrent.atomic.AtomicBoolean(false)
    /**
     * 测速会话代次：每次开始测速 +1；用户点连接/断开时也 +1。
     * 测速任务在发请求前比对代次，一旦发现用户已开始连接/断开（内核将被抢占重启），
     * 立即停止后续请求，避免对正在重启的 127.0.0.1:9090 狂发请求刷出成百上千行 ConnectException。
     */
    private val testEpoch = java.util.concurrent.atomic.AtomicInteger(0)

    private val stateListener: (VpnStatus.State) -> Unit = { s ->
        runOnUiThread {
            updateStatus(s)
            // 断开流程走到 IDLE/ERROR 后，执行切换配置排队的重连
            if (pendingReconnect && (s == VpnStatus.State.IDLE || s == VpnStatus.State.ERROR)) {
                pendingReconnect = false
                trafficHandler.removeCallbacks(reconnectRunnable)
                // 异步到主线程队尾再启动：避免在 setState(IDLE) 的同步回调里重入
                // onStartCommand(CONNECT)，否则外层 DISCONNECT 分支尚未返回、stopSelf 会误杀新连接。
                trafficHandler.post { startVpnService() }
            }
            // 连接成功后自动刷新一次流量余量
            if (s == VpnStatus.State.CONNECTED) autoRefreshTraffic()
        }
    }

    /** 定时刷新流量：前台时启动，退到后台停止，避免耗电。 */
    private val trafficHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val trafficRefreshRunnable = object : Runnable {
        override fun run() {
            autoRefreshTraffic()
            trafficHandler.postDelayed(this, 5 * 60 * 1000L)
        }
    }
    /** 切换配置后的兜底重连任务（生命周期结束时移除，避免后台误连/持有已销毁 Activity）。 */
    private val reconnectRunnable = Runnable { runPendingReconnectCheck() }
    private var reconnectRound = 0
    /** 进入软件时的延迟自动检测任务（生命周期结束时移除，避免持有已销毁 Activity）。 */
    private val autoCheckRunnable = Runnable { checkUpdate(true) }

    private val scanLauncher = registerForActivityResult(ScanContract()) { result ->
        val content = result.contents
        if (content != null) {
            appendLog("扫码结果: ${content.take(60)}…")
            importUrl(content)
        }
    }

    private val fileLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importFile(uri)
    }

    // 自选位置保存导出配置：先让用户挑目录/文件名，再写入
    private var pendingExport: ConfigExporter.Prepared? = null
    private val exportLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val p = pendingExport
        pendingExport = null
        if (uri == null || p == null) return@registerForActivityResult
        val ok = ConfigExporter.writeToUri(this, uri, p.content)
        toast(getString(if (ok) R.string.export_config_saved else R.string.export_config_failed))
    }

    // 自选位置保存导出日志：与配置导出一致，默认拉起系统文件选择器让用户挑保存位置，
    // 不再用 FileProvider 分享（部分机型 FileProvider root 与日志目录不匹配会崩溃）。
    private var pendingLogText: String? = null
    private val logExportLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val text = pendingLogText
        pendingLogText = null
        if (uri == null || text == null) return@registerForActivityResult
        val ok = ConfigExporter.writeToUri(this, uri, text)
        toast(getString(if (ok) R.string.export_log_saved else R.string.export_log_failed))
    }

    // 自选位置保存安装包
    private var pendingApk: Pair<java.io.File, String>? = null
    private val apkSaveLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/vnd.android.package-archive")) { uri ->
        val p = pendingApk
        pendingApk = null
        if (uri == null || p == null) return@registerForActivityResult
        val ok = ApkDownloader.saveToUri(this, p.first, uri)
        toast(getString(if (ok) R.string.download_saved else R.string.download_save_failed))
    }

    private val vpnPrepareLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) startVpnService()
        else toast("已取消 VPN 授权")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        bindViews()
        applyLayout()

        btnLayout.setOnClickListener { showLayoutDialog() }
        btnCheckUpdate.setOnClickListener { checkUpdate(false) }
        tvTraffic.setOnClickListener {
            toast("正在更新流量余量…")
            autoRefreshTraffic()
        }
        btnHomepage.setOnClickListener { showLinkConfirm(getString(R.string.btn_homepage), getString(R.string.link_homepage_tip) + UpdateChecker.HOME_URL, UpdateChecker.HOME_URL) }
        btnGithub.setOnClickListener { showLinkConfirm(getString(R.string.btn_github), getString(R.string.link_github_tip) + UpdateChecker.GITHUB_URL, UpdateChecker.GITHUB_URL) }
        btnLanzou.setOnClickListener { openLanzouBackup() }
        btnCompat.setOnClickListener { showCompatDialog() }
        tvFeedback.setOnClickListener { sendFeedbackEmail() }
        tvDisclaimer.text = getString(R.string.disclaimer_content, getString(R.string.feedback_email))
        if (!AppPrefs.disclaimerAccepted) showDisclaimerDialog()

        refreshProfiles()
        refreshTraffic()
        updateStatus(VpnStatus.state)
        VpnStatus.addStateListener(stateListener)

        btnExportLog.setOnClickListener { exportLogs() }
        btnReportError.setOnClickListener {
            toast("正在上报错误日志…")
            ErrorReporter.reportManually(this)
        }
        btnExportConfig.setOnClickListener {
            try {
                val prepared = ConfigExporter.prepare(this)
                if (prepared == null) {
                    toast("暂无配置可导出")
                } else {
                    pendingExport = prepared
                    exportLauncher.launch(prepared.fileName)
                }
            } catch (e: Exception) {
                toast("导出失败: ${e.message}")
            }
        }

        btnToggle.setOnClickListener {
            when (VpnStatus.state) {
                VpnStatus.State.CONNECTED, VpnStatus.State.CONNECTING -> stopVpn()
                else -> connect()
            }
        }
        btnScan.setOnClickListener { startScan() }
        btnUrl.setOnClickListener { showUrlDialog() }
        btnFile.setOnClickListener { fileLauncher.launch(arrayOf("*/*")) }
        btnNodes.setOnClickListener { showNodeDialog() }
        btnUpdate.setOnClickListener { updateSubscription() }
        btnDeleteProfile.setOnClickListener { deleteProfile() }
        setupModeSelector()

        spinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                // 程序化 setSelection 触发的回调直接忽略，避免误切换当前配置
                if (suppressSpinnerCallback) return
                onProfileSelected(position)
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }

        val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"
        appendLog("内核版本: mihomo v1.19.34（$abi / 32+64 位通用）")
        appendLog("支持协议: SS/SSR/VMess/VLESS/Trojan/Hysteria/Hysteria2/TUIC/SSH/Snell/Naive/WireGuard 等")
        requestNotificationPermissionIfNeeded()

        // 进入软件自动检测更新（延迟避免与免责声明弹窗冲突）
        btnCheckUpdate.postDelayed(autoCheckRunnable, 1500)
    }

    private fun bindViews() {
        btnToggle = findViewById(R.id.btn_toggle)
        tvStatus = findViewById(R.id.tv_status)
        tvProfile = findViewById(R.id.tv_profile)
        tvTraffic = findViewById(R.id.tv_traffic)
        btnExportLog = findViewById(R.id.btn_export_log)
        btnReportError = findViewById(R.id.btn_report_error)
        btnExportConfig = findViewById(R.id.btn_export_config)
        spinner = findViewById(R.id.spinner_profile)
        tvCoreVersion = findViewById(R.id.tv_core_version)
        tvAppVersion = findViewById(R.id.tv_app_version)
        tvScreenShape = findViewById(R.id.tv_screen_shape)
        btnLayout = findViewById(R.id.btn_layout)
        btnCheckUpdate = findViewById(R.id.btn_check_update)
        btnHomepage = findViewById(R.id.btn_homepage)
        btnGithub = findViewById(R.id.btn_github)
        btnLanzou = findViewById(R.id.btn_lanzou)
        btnCompat = findViewById(R.id.btn_compat)
        btnScan = findViewById(R.id.btn_scan)
        btnUrl = findViewById(R.id.btn_url)
        btnFile = findViewById(R.id.btn_file)
        btnNodes = findViewById(R.id.btn_nodes)
        btnUpdate = findViewById(R.id.btn_update)
        btnDeleteProfile = findViewById(R.id.btn_delete_profile)
        rgMode = findViewById(R.id.rg_mode)
        rbGlobal = findViewById(R.id.rb_global)
        rbRule = findViewById(R.id.rb_rule)
        rbDirect = findViewById(R.id.rb_direct)
        tvFeedback = findViewById(R.id.tv_feedback)
        tvDisclaimer = findViewById(R.id.tv_disclaimer)
        tvCoreVersion.text = getString(R.string.core_version)
        tvAppVersion.text = getString(R.string.app_version_format, currentVersionName())
    }

    /** 应用用户选择的界面布局，并更新提示文字。 */
    private fun applyLayout() {
        WatchLayout.apply(this)
        val mode = WatchLayout.resolve(this)
        tvScreenShape.text = "当前布局: ${mode.label}（点上方按钮切换）"
        btnLayout.text = "界面布局: ${mode.label}"
    }

    /** 检测更新。auto=true 时静默（无新版本/失败不提示）。 */
    private fun checkUpdate(auto: Boolean) {
        if (!auto) {
            btnCheckUpdate.isEnabled = false
            btnCheckUpdate.text = getString(R.string.update_checking)
        }
        UpdateChecker.check(this) { result ->
            // 延迟触发的自动检测可能在 Activity 已销毁后才回调（如进入即点不同意退出），
            // 此时操作 UI / 弹窗会抛 BadTokenException / IllegalStateException，直接忽略。
            if (isFinishing || isDestroyed) return@check
            if (!auto) {
                btnCheckUpdate.isEnabled = true
                btnCheckUpdate.text = getString(R.string.btn_check_update)
            }
            result.fold(
                onSuccess = { info ->
                    if (info == null) {
                        if (!auto) toast(getString(R.string.update_latest))
                        return@fold
                    }
                    val msg = buildString {
                        append("当前版本: ").append(currentVersionName()).append("\n")
                        append("最新版本: ").append(info.versionName).append("\n\n")
                        if (info.notes.isNotBlank()) append(info.notes)
                    }
                    val buttons = ArrayList<Pair<String, () -> Unit>>()
                    buttons.add(getString(R.string.update_download) to {
                        val name = "WatchClash_v${info.versionName}_Universal.apk"
                        showDownloadDialog(info.downloadUrl, name)
                    })
                    if (info.lanzouUrl.isNotBlank()) {
                        buttons.add(getString(R.string.update_lanzou) to {
                            val pwd = info.lanzouPwd.ifBlank { UpdateChecker.pwdFromUrl(info.lanzouUrl) }
                            showLanzouLinkDialog(info.lanzouUrl, pwd, 0)
                        })
                    }
                    buttons.add(getString(R.string.update_visit_site) to { openHomepage() })
                    buttons.add(getString(R.string.dialog_cancel) to { })
                    showScrollDialog(
                        title = getString(R.string.update_dialog_title),
                        message = msg,
                        buttons = buttons.toTypedArray(),
                    )
                },
                onFailure = {
                    if (!auto) toast(getString(R.string.update_check_failed))
                },
            )
        }
    }

    private fun currentVersionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "unknown"
    } catch (_: Exception) {
        "unknown"
    }

    private fun openHomepage() {
        UpdateChecker.openHome(this)
    }

    /** 打开 GitHub 仓库页；没有可用浏览器时提示仓库地址。 */
    private fun openGithub() {
        if (!UpdateChecker.openGithub(this)) {
            toast(getString(R.string.github_open_failed))
        }
    }

    /**
     * 点击官网 / GitHub 时先弹出链接，由用户选择「复制链接」或「打开浏览器」。
     * @param title 弹窗标题
     * @param message 展示给用户的链接说明文字
     * @param url 实际链接
     */
    private fun showLinkConfirm(title: String, message: String, url: String) {
        showScrollDialog(
            title = title,
            message = message,
            buttons = arrayOf(
                getString(R.string.link_copy) to { copyLink(title, url) },
                getString(R.string.link_open_browser) to {
                    if (!UpdateChecker.openUrl(this, url)) {
                        toast(getString(R.string.link_open_failed) + "\n" + url)
                    }
                },
                getString(R.string.dialog_cancel) to { },
            ),
        )
    }

    /** 点击主页「蓝奏云下载（备用）」：实时从 version.json 取文件夹链接与提取码后弹窗确认。 */
    private fun openLanzouBackup() {
        toast(getString(R.string.lanzou_loading))
        UpdateChecker.fetchLanzouInfo { url, pwd ->
            if (isFinishing || isDestroyed) return@fetchLanzouInfo
            if (url.isNullOrBlank()) {
                toast(getString(R.string.lanzou_unavailable))
            } else {
                showLanzouLinkDialog(url, pwd, 0)
            }
        }
    }

    /** 蓝奏云专用弹窗：复制链接 / 打开浏览器 / 换备用域名，绕过部分地区 DNS 污染。 */
    private fun showLanzouLinkDialog(url: String, pwd: String, hostIndex: Int) {
        val currentUrl = UpdateChecker.lanzouAltUrl(url, hostIndex)
        val buttons = ArrayList<Pair<String, () -> Unit>>()
        buttons.add(getString(R.string.link_copy) to { copyLink(getString(R.string.btn_lanzou_backup), currentUrl) })
        buttons.add(getString(R.string.link_open_browser) to {
            if (!UpdateChecker.openUrl(this, currentUrl)) {
                toast(getString(R.string.link_open_failed) + "\n" + currentUrl)
            }
        })
        buttons.add(getString(R.string.link_lanzou_alt_host) to {
            showLanzouLinkDialog(url, pwd, hostIndex + 1)
        })
        buttons.add(getString(R.string.dialog_cancel) to { })
        showScrollDialog(
            title = getString(R.string.btn_lanzou_backup),
            message = lanzouMessage(currentUrl, pwd),
            buttons = buttons.toTypedArray(),
        )
    }

    /** 组装蓝奏云弹窗提示：链接 + 提取码。 */
    private fun lanzouMessage(url: String, pwd: String): String {
        val p = pwd.ifBlank { UpdateChecker.pwdFromUrl(url) }
        return if (p.isBlank()) {
            getString(R.string.link_lanzou_tip) + url
        } else {
            getString(R.string.link_lanzou_tip) + url + "\n" + getString(R.string.link_lanzou_pwd, p)
        }
    }

    /** 复制链接到剪贴板并提示。 */
    private fun copyLink(label: String, url: String) {
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText(label, url))
            toast(getString(R.string.link_copied))
        } catch (_: Exception) {
            toast("复制失败，请手动记录：$url")
        }
    }

    /** 弹出布局选择对话框。 */
    private fun showLayoutDialog() {
        val names = resources.getStringArray(R.array.layout_modes)
        val modes = WatchLayout.Mode.values()
        val currentIdx = modes.indexOf(WatchLayout.resolve(this))
        AlertDialog.Builder(this)
            .setTitle(R.string.layout_dialog_title)
            .setSingleChoiceItems(names, currentIdx) { dialog, which ->
                if (which in modes.indices) {
                    AppPrefs.layoutMode = modes[which].pref
                    applyLayout()
                    toast("已切换: ${modes[which].label}")
                }
                dialog.dismiss()
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    private fun connect() {
        // 用户开始连接：内核将被连接流程接管，使在途测速会话失效，停止其后续请求
        testEpoch.incrementAndGet()
        val profile = ProfileManager.current(this)
        if (profile == null) {
            toast("请先导入订阅配置")
            return
        }
        val intent = VpnService.prepare(this)
        if (intent != null) {
            vpnPrepareLauncher.launch(intent)
        } else {
            startVpnService()
        }
    }

    private fun startVpnService() {
        try {
            val intent = Intent(this, ClashVpnService::class.java).apply {
                action = ClashVpnService.ACTION_CONNECT
            }
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent)
            else startService(intent)
        } catch (e: Exception) {
            VpnStatus.log("启动 VPN 服务失败: ${e.message}")
            toast("启动服务失败，请重试")
        }
    }

    private fun stopVpn() {
        // 用户断开：内核即将退出，使在途测速会话失效，避免测速继续打 9090 报 ConnectException
        testEpoch.incrementAndGet()
        try {
            val intent = Intent(this, ClashVpnService::class.java).apply {
                action = ClashVpnService.ACTION_DISCONNECT
            }
            startService(intent)
        } catch (e: Exception) {
            VpnStatus.log("停止 VPN 服务失败: ${e.message}")
        }
    }

    private fun startScan() {
        val options = ScanOptions()
            .setPrompt("扫描订阅二维码")
            .setBeepEnabled(true)
            .setOrientationLocked(false)
            .setDesiredBarcodeFormats("QR_CODE")
        scanLauncher.launch(options)
    }

    private fun showUrlDialog() {
        val input = android.widget.EditText(this)
        input.hint = getString(R.string.url_hint)
        input.inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI
        AlertDialog.Builder(this)
            .setTitle(R.string.url_dialog_title)
            .setView(input)
            .setPositiveButton(R.string.dialog_ok) { _, _ ->
                val url = input.text.toString().trim()
                if (url.isNotEmpty()) importUrl(url)
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    private fun showNodeDialog() {
        // 关键：在主线程先快照「当前配置」，再交给后台线程读取。
        // 之前是在后台线程里二次读取 ProfileManager.current，切换配置瞬间
        // 存在竞态窗口，导致节点列表读到切换前的旧配置。
        val profile = ProfileManager.current(this)
        if (profile == null) {
            toast(getString(R.string.no_profile))
            return
        }
        val profileName = ProfileManager.displayName(profile)
        Thread {
            val groups = NodeSelector.readGroups(this, profile)
            if (groups.isEmpty()) {
                runOnUiThread { toast("当前配置没有可选择的节点") }
                return@Thread
            }
            // 在后台线程查询各组的当前选中节点（仅连接时内核可查），
            // 避免在主线程做同步网络请求导致 UI 卡顿/ANR。
            val connected = VpnStatus.state == VpnStatus.State.CONNECTED
            val currentMap = if (connected) {
                groups.associate { it.name to NodeSelector.current(it.name) }
            } else {
                emptyMap()
            }
            runOnUiThread {
                if (groups.size == 1) {
                    showNodeListDialog(groups.first(), profileName, currentMap[groups.first().name])
                } else {
                    val groupNames = groups.map { it.name }
                    val title = if (profileName.isNotEmpty())
                        "${getString(R.string.node_group_title)} · $profileName"
                    else
                        getString(R.string.node_group_title)
                    AlertDialog.Builder(this)
                        .setTitle(title)
                        .setItems(groupNames.toTypedArray()) { _, which ->
                            showNodeListDialog(groups[which], profileName, currentMap[groups[which].name])
                        }
                        .setNegativeButton(R.string.dialog_cancel, null)
                        .show()
                }
            }
        }.start()
    }

    private fun showNodeListDialog(group: NodeSelector.SelectorGroup, profileName: String = "", current: String? = null) {
        val nodes = group.nodes
        val labels = nodes.map { n -> if (n == current) "✓ $n" else n }
        val adapter = NodeAdapter(this, labels)
        val title = if (profileName.isNotEmpty())
            "${getString(R.string.node_dialog_title)} · $profileName · ${group.name}"
        else
            "${getString(R.string.node_dialog_title)} · ${group.name}"
        val dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setAdapter(adapter) { _, which -> switchNode(group.name, nodes[which]) }
            .setNegativeButton(R.string.dialog_cancel, null)
            .setNeutralButton(R.string.btn_test_nodes, null)
            .show()
        // 测速按钮：点击才测一次，测速过程中每行显示「正在测速」标识
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
            testNodes(nodes, adapter, current)
        }
    }

    /**
     * 后台有限并发测速，逐行更新延迟，避免整表 clear/add 造成闪烁。
     * 未连接时自动临时启动内核（仅内核，不建 VPN 隧道）用于测速，测完自动回收。
     */
    private fun testNodes(nodes: List<String>, adapter: NodeAdapter, current: String?) {
        if (nodes.isEmpty()) return
        // 防重入：连点测速时忽略后续点击，避免并发启动多个内核/线程
        if (!testingNodes.compareAndSet(false, true)) {
            toast("正在测速中，请稍候")
            return
        }
        // 记录本次测速会话代次：期间用户点连接/断开会使代次变化，据此中止在途请求
        val myEpoch = testEpoch.get()
        // 基础文本（含 ✓ 前缀），逐行写回，杜绝重名/并发错位
        val base = nodes.map { n -> if (n == current) "✓ $n" else n }
        // 1. 先统一置为「正在测速」，只刷新一次，不闪烁
        adapter.setAll(base.map { "$it（正在测速…）" })

        Thread {
            fun release() = testingNodes.set(false)
            // 连接中不测速，避免与连接流程竞争内核进程
            if (VpnStatus.state == VpnStatus.State.CONNECTING) {
                runOnUiThread {
                    adapter.setAll(base)
                    toast("正在连接，请稍候再测速")
                }
                release()
                return@Thread
            }
            // 2. 未连接时临时启动内核用于测速（仅内核，不建 VPN 隧道）
            val tempStart = !MihomoCore.isRunning()
            if (tempStart) {
                val profile = ProfileManager.current(this)
                if (profile == null) {
                    runOnUiThread {
                        adapter.setAll(base)
                        toast(getString(R.string.no_profile))
                    }
                    release()
                    return@Thread
                }
                val configFile = ConfigImporter.prepareForCore(this, profile)
                val started = MihomoCore.start(this, configFile.absolutePath)
                if (started.isFailure || !MihomoCore.waitReady(MihomoCore.API_PORT, 20000)) {
                    runOnUiThread {
                        adapter.setAll(base.map { "$it（测速失败）" })
                        toast("测速失败：内核未能启动")
                    }
                    MihomoCore.stop()
                    release()
                    return@Thread
                }
            }

            // 会话已被用户连接/断开操作取代？中止后续测速，不再碰 9090
            fun aborted(): Boolean = testEpoch.get() != myEpoch

            // 3. 等内核把 proxy-providers 的节点加载稳定后再读白名单。
            //    教训：仅等 API 端口就绪不够——端口监听时 provider 节点尚未注册，
            //    此刻读 /proxies 会得到空集，导致真实节点全被误判「内核中无此代理」。
            //    白名单为空（读取失败）时不过滤，避免误伤；否则只测内核确实存在的代理。
            if (aborted()) { release(); return@Thread }
            val available = NodeSelector.waitAvailableProxies()

            // 有限并发测速，逐行写回结果
            val executor = java.util.concurrent.Executors.newFixedThreadPool(
                minOf(6, maxOf(1, nodes.size))
            )
            val pending = java.util.concurrent.atomic.AtomicInteger(nodes.size)
            val okCount = java.util.concurrent.atomic.AtomicInteger(0)
            val failCount = java.util.concurrent.atomic.AtomicInteger(0)
            nodes.forEachIndexed { idx, n ->
                executor.execute {
                    // 每个请求前检查：会话失效则不发请求，剩余节点标记「已取消」，杜绝 ConnectException 风暴
                    if (aborted() || !MihomoCore.isRunning()) {
                        runOnUiThread { adapter.setAt(idx, "${base[idx]}（已取消）") }
                        if (pending.decrementAndGet() == 0) {
                            executor.shutdown()
                            appendLog("测速完成: 可用 ${okCount.get()} / 不可用 ${failCount.get()}，会话已取消")
                            release()
                        }
                        return@execute
                    }
                    val suffix = when {
                        n.uppercase() in builtinProxies -> "内置"
                        available.isNotEmpty() && n !in available -> "不可用"
                        else -> {
                            val d = NodeSelector.delay(n)
                            // 记录到黑名单：成功即移出（节点恢复），超时即加入（下次自动选择跳过）
                            // key 用配置文件名，与 ConfigImporter.prepareForCore 的隔离维度一致
                            val blKey = ProfileManager.current(this@MainActivity)?.nameWithoutExtension
                            if (d != null) NodeBlacklist.markSuccess(this@MainActivity, blKey, n)
                            else NodeBlacklist.markFailed(this@MainActivity, blKey, n)
                            if (d != null) "${d}ms" else "超时"
                        }
                    }
                    if (suffix.endsWith("ms") || suffix == "内置") okCount.incrementAndGet()
                    else failCount.incrementAndGet()
                    runOnUiThread { adapter.setAt(idx, "${base[idx]}（$suffix）") }
                    if (pending.decrementAndGet() == 0) {
                        executor.shutdown()
                        val ok = okCount.get()
                        val fail = failCount.get()
                        appendLog("测速完成: 可用 $ok / 超时或不可用 $fail（共 ${nodes.size}）")
                        // 多数节点超时（≥六成）说明这一组线路整体不通，多半是中转/IEPL 出口链路故障
                        // 或被目标站限制。给出可操作的提示，避免用户误以为 App 坏了、反复空测。
                        if (!aborted() && nodes.size >= 3 && fail >= nodes.size * 0.6) {
                            runOnUiThread {
                                toast("多数节点超时：多为中转/IEPL 出口链路故障或被限制，建议换家宽/原生节点")
                            }
                            appendLog("提示: 该组多数节点超时，建议切换家宽/原生 IP 节点或换订阅")
                        }
                        // 临时启动的内核在测速结束后回收；若期间用户已发起连接（会话失效）则交给连接流程管理，不误杀
                        if (tempStart && !aborted()) {
                            val st = VpnStatus.state
                            if (st == VpnStatus.State.IDLE || st == VpnStatus.State.ERROR) {
                                MihomoCore.stop()
                            }
                        }
                        release()
                    }
                }
            }
        }.start()
    }

    private fun switchNode(group: String, node: String) {
        toast("正在切换节点…")
        Thread {
            val r = NodeSelector.select(group, node)
            runOnUiThread {
                if (r.isSuccess) {
                    toast("已切换: $node")
                    appendLog("节点切换: $node")
                } else {
                    toast("${getString(R.string.switch_node_failed)}: ${r.exceptionOrNull()?.message ?: "未知错误"}")
                }
            }
        }.start()
    }

    private fun setupModeSelector() {
        // 先恢复上次选择的模式（此时尚未注册监听，避免误触发切换）
        when (ModeManager.load()) {
            ModeManager.GLOBAL -> rbGlobal.isChecked = true
            ModeManager.DIRECT -> rbDirect.isChecked = true
            else -> rbRule.isChecked = true
        }
        rgMode.setOnCheckedChangeListener { _, checkedId ->
            val mode = when (checkedId) {
                R.id.rb_global -> ModeManager.GLOBAL
                R.id.rb_direct -> ModeManager.DIRECT
                else -> ModeManager.RULE
            }
            ModeManager.save(mode)
            applyMode(mode)
        }
    }

    private fun applyMode(mode: String) {
        if (VpnStatus.state != VpnStatus.State.CONNECTED) {
            appendLog("代理模式已设为 ${modeLabel(mode)}（连接后生效）")
            return
        }
        Thread {
            val r = ModeManager.setMode(mode)
            runOnUiThread {
                if (r.isSuccess) {
                    toast("已切换模式: ${modeLabel(mode)}")
                    appendLog("代理模式: ${modeLabel(mode)}")
                } else {
                    toast("模式切换失败: ${r.exceptionOrNull()?.message ?: "未知错误"}")
                }
            }
        }.start()
    }

    private fun modeLabel(mode: String): String = when (mode) {
        ModeManager.GLOBAL -> getString(R.string.mode_global)
        ModeManager.DIRECT -> getString(R.string.mode_direct)
        else -> getString(R.string.mode_rule)
    }

    private fun importUrl(url: String) {
        toast("正在下载订阅…")
        Thread {
            try {
                val result = ConfigImporter.importUrl(this, url)
                runOnUiThread {
                    toast("${getString(R.string.import_success)}: ${result.file.name}（${result.proxyCount} 节点）")
                    // 记录订阅 URL，供「更新节点」使用
                    if (url.startsWith("http://", true) || url.startsWith("https://", true)) {
                        AppPrefs.subscriptionUrl = url
                    }
                    refreshProfiles()
                    refreshTraffic()
                }
            } catch (e: Exception) {
                runOnUiThread { toast("${getString(R.string.import_failed)}: ${e.message}") }
            }
        }.start()
    }

    /** 重新拉取订阅 URL，更新节点列表。 */
    private fun updateSubscription() {
        val profile = ProfileManager.current(this)
        val url = if (profile != null) {
            AppPrefs.subscriptionUrlFor(profile.name).ifEmpty { AppPrefs.subscriptionUrl }
        } else {
            AppPrefs.subscriptionUrl
        }
        if (url.isEmpty()) {
            toast(getString(R.string.no_subscription_url))
            return
        }
        toast("正在更新节点…")
        appendLog("正在更新订阅: ${url.take(60)}…")
        // 覆写当前配置文件，避免订阅首行变化导致每次更新都新建一份配置
        val fixedName = profile?.name
        Thread {
            try {
                val result = ConfigImporter.importUrl(this, url, fixedName)
                runOnUiThread {
                    try {
                        toast("${getString(R.string.update_success)}: ${result.proxyCount} 节点")
                        appendLog("订阅已更新: ${result.file.name}（${result.proxyCount} 节点）")
                        refreshProfiles()
                        refreshTraffic()
                        // 注意：不在异步回调里自动重连（手表上异步拉起 VPN 授权界面易崩溃）。
                        // 若正在连接，仅提示用户手动断开再连接以应用新节点。
                        if (VpnStatus.state == VpnStatus.State.CONNECTED || VpnStatus.state == VpnStatus.State.CONNECTING) {
                            toast("节点已更新，请断开后重新连接以生效")
                        }
                    } catch (e: Exception) {
                        appendLog("更新节点回调异常: ${e.message}")
                    }
                }
            } catch (e: Throwable) {
                runOnUiThread { toast("${getString(R.string.update_failed)}: ${e.message}") }
            }
        }.start()
    }


    private fun importFile(uri: Uri) {
        Thread {
            try {
                val raw = contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
                    ?: throw Exception("无法读取文件")
                val name = queryName(uri) ?: "profile_${System.currentTimeMillis()}"
                val result = ConfigImporter.importContent(this, name, raw)
                runOnUiThread {
                    toast("${getString(R.string.import_success)}: ${result.file.name}（${result.proxyCount} 节点）")
                    TrafficInfo.clear(this, result.file.name)
                    refreshProfiles()
                    refreshTraffic()
                }
            } catch (e: Exception) {
                runOnUiThread { toast("${getString(R.string.import_failed)}: ${e.message}") }
            }
        }.start()
    }

    private fun queryName(uri: Uri): String? {
        var name: String? = null
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) name = cursor.getString(idx)
        }
        return name
    }

    private fun refreshProfiles() {
        profileFiles = ProfileManager.list(this)
        val current = ProfileManager.current(this)
        val names = profileFiles.map { ProfileManager.displayName(it) }
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, names)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        // 抑制回调：setAdapter / setSelection 都会触发 onItemSelected，
        // 若不抑制会把当前配置错误地改成列表第 0 项（根因之一）
        suppressSpinnerCallback = true
        spinner.adapter = adapter
        val currentIdx = profileFiles.indexOfFirst { it.name == current?.name }
        if (currentIdx >= 0) spinner.setSelection(currentIdx)
        spinner.post { suppressSpinnerCallback = false }
        tvProfile.text = if (current != null) {
            "当前配置: ${ProfileManager.displayName(current)}"
        } else {
            getString(R.string.no_profile)
        }
    }

    /**
     * 用户在 Spinner 里选择配置。
     * - 幂等：选中的就是当前配置时不做任何切换，避免重复触发。
     * - 连接中切换：排队「断开→重连」，让新配置生效，而不是让旧内核继续跑。
     * - 切换后刷新流量显示（不同订阅的余量不同）。
     */
    private fun onProfileSelected(position: Int) {
        if (position !in profileFiles.indices) return
        val selected = profileFiles[position]
        val current = ProfileManager.current(this)
        if (current != null && current.name == selected.name) return  // 幂等，防止误触
        ProfileManager.setCurrent(selected.name)
        tvProfile.text = "当前配置: ${ProfileManager.displayName(selected)}"
        appendLog("切换配置: ${current?.name ?: "无"} -> ${selected.name}")
        refreshTraffic()          // 先显示本地缓存
        autoRefreshTraffic()      // 后台拉取该订阅的最新余量
        when (VpnStatus.state) {
            VpnStatus.State.CONNECTED, VpnStatus.State.CONNECTING -> {
                // 平滑切换：先断开，等状态回到 IDLE 后由 stateListener 触发重连
                toast("配置已切换，正在重新连接…")
                pendingReconnect = true
                reconnectRound = 0
                stopVpn()
                // 兜底：若 stateListener 未及时触发重连，由定时任务兜底
                trafficHandler.removeCallbacks(reconnectRunnable)
                trafficHandler.postDelayed(reconnectRunnable, 1500L)
            }
            else -> toast("已切换配置: ${ProfileManager.displayName(selected)}")
        }
    }

    /**
     * 兜底重连检查：最多重试两轮，避免在旧服务清理尚未完成时过早重连。
     * 直接 startVpnService（此前已授权过 VPN，无需再弹授权界面，
     * 也避免 App 退到后台时 launch 授权 Activity 崩溃）。
     */
    private fun runPendingReconnectCheck() {
        if (!pendingReconnect) return
        val state = VpnStatus.state
        if (state == VpnStatus.State.CONNECTING || state == VpnStatus.State.STOPPING) {
            reconnectRound++
            if (reconnectRound <= 2) {
                trafficHandler.postDelayed(reconnectRunnable, 1000L)
                return
            }
        }
        pendingReconnect = false
        trafficHandler.removeCallbacks(reconnectRunnable)
        toast("正在用新配置连接…")
        startVpnService()
    }

    /** 刷新首页的剩余流量显示（来自订阅响应头的 subscription-userinfo），按当前配置隔离。 */
    private fun refreshTraffic() {
        val profileName = ProfileManager.current(this)?.name
        tvTraffic.text = TrafficInfo.describe(TrafficInfo.load(this, profileName))
    }

    /**
     * 自动刷新流量余量：取当前配置对应的订阅 URL，后台轻量探测响应头。
     * 静默执行（不打扰用户），成功才更新显示与缓存；无 URL / 失败保持原样。
     */
    private fun autoRefreshTraffic() {
        val profile = ProfileManager.current(this)
        val url = if (profile != null) {
            AppPrefs.subscriptionUrlFor(profile.name).ifEmpty { AppPrefs.subscriptionUrl }
        } else {
            AppPrefs.subscriptionUrl
        }
        if (url.isEmpty()) return
        val capturedProfile = profile?.name
        Thread {
            try {
                val t = ConfigImporter.fetchTraffic(url)
                if (t != null) {
                    // 存到发起刷新时的配置，避免用户切换后串到别的配置
                    TrafficInfo.save(this, t, capturedProfile)
                    runOnUiThread {
                        // 仅当当前配置未变才刷新显示，防止并发切换导致错配
                        if (ProfileManager.current(this)?.name == capturedProfile) refreshTraffic()
                    }
                }
            } catch (_: Exception) {
                // 静默失败：不影响主流程，下次会自动重试
            }
        }.start()
    }

    override fun onResume() {
        super.onResume()
        // 回到前台立即刷新一次，并启动定时刷新（每 5 分钟）
        trafficHandler.removeCallbacks(trafficRefreshRunnable)
        autoRefreshTraffic()
        trafficHandler.postDelayed(trafficRefreshRunnable, 5000L)
    }

    override fun onPause() {
        super.onPause()
        trafficHandler.removeCallbacks(trafficRefreshRunnable)
        trafficHandler.removeCallbacks(reconnectRunnable)
        // 退后台时取消未完成的切换重连，避免回到前台前误触发连接
        pendingReconnect = false
    }

    override fun onDestroy() {
        trafficHandler.removeCallbacks(trafficRefreshRunnable)
        trafficHandler.removeCallbacks(reconnectRunnable)
        btnCheckUpdate.removeCallbacks(autoCheckRunnable)
        super.onDestroy()
        VpnStatus.removeStateListener(stateListener)
    }

    private fun updateStatus(state: VpnStatus.State) {
        when (state) {
            VpnStatus.State.IDLE -> {
                tvStatus.text = getString(R.string.status_idle)
                btnToggle.text = getString(R.string.btn_connect)
                btnToggle.isEnabled = true
            }
            VpnStatus.State.CONNECTING -> {
                tvStatus.text = getString(R.string.status_connecting)
                btnToggle.text = getString(R.string.btn_disconnect)
                btnToggle.isEnabled = true
            }
            VpnStatus.State.CONNECTED -> {
                tvStatus.text = getString(R.string.status_running)
                btnToggle.text = getString(R.string.btn_disconnect)
                btnToggle.isEnabled = true
            }
            VpnStatus.State.STOPPING -> {
                tvStatus.text = getString(R.string.status_stopping)
                btnToggle.isEnabled = false
            }
            VpnStatus.State.ERROR -> {
                tvStatus.text = "出错"
                btnToggle.text = getString(R.string.btn_connect)
                btnToggle.isEnabled = true
            }
        }
    }

    /** 日志写入全局缓冲（供导出），不再在界面实时显示。 */
    private fun appendLog(msg: String) {
        VpnStatus.log(msg)
    }

    /**
     * 导出日志：默认拉起系统文件选择器让用户自选保存位置，写入在回调中完成。
     * 彻底移除旧的 FileProvider 分享路径，规避部分机型
     * "Failed to find configured root that contains .../logs/..." 的崩溃。
     */
    private fun exportLogs() {
        val crash = CrashHandler.read(this)
        val body = buildString {
            append(VpnStatus.logsText())
            if (crash.isNotBlank()) {
                append("\n\n").append(crash)
            }
        }
        if (body.isBlank()) {
            toast("暂无日志")
            return
        }
        val ts = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.getDefault())
            .format(java.util.Date())
        val appVer = try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (_: Exception) {
            "unknown"
        }
        val fullText = buildString {
            append("WatchClash 运行日志\n")
            append("内核: mihomo v1.19.34 (32/64位通用)\n")
            append("版本: ").append(getString(R.string.core_version)).append("\n")
            append("App 版本: ").append(appVer).append("\n")
            append("导出时间: ").append(ts).append("\n")
            append("反馈邮箱: ").append(getString(R.string.feedback_email)).append("\n")
            append("==============================\n")
            append(body).append("\n")
        }
        pendingLogText = fullText
        try {
            logExportLauncher.launch("watchclash_log_$ts.txt")
        } catch (e: Exception) {
            pendingLogText = null
            toast("导出失败: ${e.message}")
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    /**
     * 手表窄屏专用对话框：竖排按钮 + 正文可滚动。
     * 系统 AlertDialog 的横排三按钮在手表小屏上会显示不全，故自行排版。
     * @param cancelable 是否可点击外部取消
     * @param buttons 按钮列表（文本 → 点击动作），按传入顺序从上到下竖排
     */
    private fun showScrollDialog(
        title: String,
        message: String,
        cancelable: Boolean = true,
        vararg buttons: Pair<String, () -> Unit>,
    ): android.app.Dialog {
        val view = layoutInflater.inflate(R.layout.dialog_scroll, null)
        // 圆角背景：贴合圆形手表屏，避免矩形白底的四个直角顶到圆边
        view.background = android.graphics.drawable.GradientDrawable().apply {
            setColor(0xFFFFFFFF.toInt())
            cornerRadius = dp(20f).toFloat()
        }
        view.findViewById<android.widget.TextView>(R.id.dlg_title).text = title
        view.findViewById<android.widget.TextView>(R.id.dlg_message).text = message
        val box = view.findViewById<LinearLayout>(R.id.dlg_buttons)
        val dialog = AlertDialog.Builder(this)
            .setView(view)
            .setCancelable(cancelable)
            .create()

        buttons.forEach { (label, action) ->
            val btn = Button(this).apply {
                text = label
                textSize = 13f
                isAllCaps = false
                minHeight = 0
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(38f),
                ).apply { topMargin = dp(5f) }
                setOnClickListener { action(); dialog.dismiss() }
            }
            box.addView(btn)
        }

        dialog.show()
        // 关键：整页可滚动 + 窗口尺寸严格落在圆形可视区内（内接正方形边长 ≈ 短边×0.707）。
        // 宽高都取短边 0.66，避免矩形四角顶到圆边，底部按钮也随滚动可见、不会被裁切。
        dialog.window?.let { w ->
            w.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(0x00000000))
            val dm = resources.displayMetrics
            val shortSide = minOf(dm.widthPixels, dm.heightPixels)
            w.setLayout((shortSide * 0.66f).toInt(), (shortSide * 0.62f).toInt())
        }
        return dialog
    }

    /** 内置下载对话框：显示进度，完成后可安装 / 保存安装包。 */
    private fun showDownloadDialog(url: String, fileName: String) {
        val view = layoutInflater.inflate(R.layout.dialog_download, null)
        view.background = android.graphics.drawable.GradientDrawable().apply {
            setColor(0xFFFFFFFF.toInt())
            cornerRadius = dp(20f).toFloat()
        }
        val bar = view.findViewById<android.widget.ProgressBar>(R.id.dl_bar)
        val pct = view.findViewById<TextView>(R.id.dl_pct)
        val detail = view.findViewById<TextView>(R.id.dl_detail)
        val box = view.findViewById<LinearLayout>(R.id.dl_buttons)

        val dialog = AlertDialog.Builder(this)
            .setView(view)
            .setCancelable(false)
            .create()

        fun addButton(label: String, action: () -> Unit, dismiss: Boolean = true) {
            val btn = Button(this).apply {
                text = label
                textSize = 13f
                isAllCaps = false
                minHeight = 0
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(38f)
                ).apply { topMargin = dp(5f) }
                setOnClickListener {
                    if (dismiss) dialog.dismiss()
                    action()
                }
            }
            box.addView(btn)
        }
        // 取消按钮（下载中）
        addButton(getString(R.string.btn_cancel), { ApkDownloader.cancel() })

        dialog.show()
        dialog.window?.let { w ->
            w.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(0x00000000))
            val dm = resources.displayMetrics
            val shortSide = minOf(dm.widthPixels, dm.heightPixels)
            w.setLayout((shortSide * 0.66f).toInt(), (shortSide * 0.62f).toInt())
        }

        ApkDownloader.download(this, url, fileName, object : ApkDownloader.Callback {
            override fun onProgress(percent: Int, downloaded: Long, total: Long) {
                runOnUiThread {
                    if (percent >= 0) {
                        bar.progress = percent
                        pct.text = "$percent%"
                    } else {
                        bar.isIndeterminate = true
                        pct.text = "已下载 ${downloaded / 1024} KB"
                    }
                    detail.text = if (total > 0)
                        "${downloaded / 1024} / ${total / 1024} KB" else "${downloaded / 1024} KB"
                }
            }

            override fun onDone(result: ApkDownloader.Result) {
                runOnUiThread {
                    if (!dialog.isShowing) return@runOnUiThread
                    box.removeAllViews()
                    if (result.error == "cancelled") {
                        dialog.dismiss()
                        toast("已取消下载")
                        return@runOnUiThread
                    }
                    if (result.file == null) {
                        pct.text = "下载失败"
                        detail.text = result.error ?: ""
                        addButton(getString(R.string.dialog_cancel), { })
                        return@runOnUiThread
                    }
                    // 下载完成
                    bar.progress = 100
                    pct.text = "下载完成"
                    detail.text = fileName
                    val apk = result.file
                    addButton(getString(R.string.btn_install), { ApkDownloader.install(this@MainActivity, apk) })
                    addButton(getString(R.string.btn_save_apk), {
                        try {
                            pendingApk = apk to fileName
                            apkSaveLauncher.launch(fileName)
                        } catch (e: Exception) {
                            toast("无法打开保存界面: ${e.message}")
                        }
                    })
                    addButton(getString(R.string.btn_cancel), { })
                }
            }
        })
    }

    private fun dp(value: Float): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
        }
    }

    /** 首次启动展示免责声明，同意后才能继续使用。 */
    private fun showDisclaimerDialog() {
        val content = getString(R.string.disclaimer_content, getString(R.string.feedback_email))
        showScrollDialog(
            title = getString(R.string.disclaimer_title),
            message = content,
            cancelable = false,
            buttons = arrayOf(
                getString(R.string.disclaimer_agree) to { AppPrefs.disclaimerAccepted = true },
                getString(R.string.disclaimer_disagree) to { finish() },
            ),
        )
    }

    /** 设备兼容说明：用手表友好的竖排滚动弹窗展示支持范围。 */
    private fun showCompatDialog() {
        var content = getString(R.string.compat_content)
        if (CompatibilityHint.looksLikePureHarmony(this)) {
            content = "⚠ 检测到疑似纯血鸿蒙环境：本安卓 APK 通常无法在 HarmonyOS NEXT 上安装/运行。\n\n" + content
        }
        showScrollDialog(
            title = getString(R.string.compat_title),
            message = content,
            buttons = arrayOf(
                getString(R.string.compat_open_site) to { openHomepage() },
                getString(R.string.compat_ok) to { },
            ),
        )
    }

    /** 点击反馈邮箱，尝试拉起邮件客户端；没有则提示邮箱地址。 */
    private fun sendFeedbackEmail() {
        val email = getString(R.string.feedback_email)
        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:$email"))
        try {
            startActivity(intent)
        } catch (_: Exception) {
            toast("反馈邮箱: $email")
        }
    }

    /** 删除当前选中的订阅配置。 */
    private fun deleteProfile() {
        val profile = ProfileManager.current(this)
        if (profile == null) {
            toast(getString(R.string.no_profile))
            return
        }
        val name = ProfileManager.displayName(profile)
        AlertDialog.Builder(this)
            .setTitle(R.string.delete_profile_title)
            .setMessage(getString(R.string.delete_profile_confirm, name))
            .setPositiveButton(R.string.dialog_ok) { _, _ ->
                ProfileManager.delete(this, profile.name)
                toast(getString(R.string.delete_profile_success))
                appendLog("已删除配置: $name")
                AppPrefs.setSubscriptionUrlFor(profile.name, "")
                TrafficInfo.clear(this, profile.name)
                refreshProfiles()
                refreshTraffic()
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }
}

/**
 * 节点列表适配器：按索引维护各行文本，测速时只更新对应行（notifyDataSetChanged），
 * 不做 clear/addAll 整表重建，避免节点列表在测速过程中闪烁。
 */
private class NodeAdapter(
    context: android.content.Context,
    initial: List<String>,
) : BaseAdapter() {
    private val inflater = LayoutInflater.from(context)
    private val labels = initial.toMutableList()

    override fun getCount(): Int = labels.size
    override fun getItem(position: Int): Any = labels[position]
    override fun getItemId(position: Int): Long = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = convertView as? TextView
            ?: inflater.inflate(android.R.layout.simple_list_item_1, parent, false) as TextView
        view.text = labels[position]
        return view
    }

    /** 一次性替换全部文本（测速开始/失败时使用）。 */
    fun setAll(texts: List<String>) {
        labels.clear()
        labels.addAll(texts)
        notifyDataSetChanged()
    }

    /** 只更新指定行的文本。 */
    fun setAt(position: Int, text: String) {
        if (position in labels.indices) {
            labels[position] = text
            notifyDataSetChanged()
        }
    }
}
