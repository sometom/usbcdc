package com.example

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity(), PicoSerialConnection.Listener {

    private lateinit var prefs: SharedPreferences
    private lateinit var usbManager: UsbManager
    private lateinit var serial: PicoSerialConnection
    private val logBuffer = TerminalLogBuffer()

    // Views
    private lateinit var rootContainer: View
    private lateinit var statusDot: View
    private lateinit var subtitleText: TextView
    private lateinit var connectButton: Button
    private lateinit var baudButton: TextView
    private lateinit var endingButton: TextView
    private lateinit var timestampToggleButton: TextView
    private lateinit var copyButton: ImageButton
    private lateinit var clearButton: ImageButton
    private lateinit var terminalScrollView: ScrollView
    private lateinit var terminalTextView: TextView
    private lateinit var emptyStateView: View
    private lateinit var jumpToBottomButton: ImageButton
    private lateinit var messageInput: EditText
    private lateinit var sendButton: Button

    // Persisted settings
    private var baudRate: Int = DEFAULT_BAUD_RATE
    private var lineEnding: LineEnding = LineEnding.LF
    private var showTimestamps: Boolean = false

    // UI state
    private var autoScroll: Boolean = true
    private var isConnecting: Boolean = false
    private var renderedCount: Int = 0
    private var hasUsbHost: Boolean = true
    private var pendingDevice: UsbDevice? = null
    private var receiverRegistered: Boolean = false

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    val device = extractUsbDevice(intent) ?: pendingDevice
                    pendingDevice = null
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    if (granted && device != null) {
                        openDevice(device)
                    } else {
                        isConnecting = false
                        updateConnectionUi(null)
                        appendEntry(EntryKind.ERR, getString(R.string.msg_permission_denied))
                    }
                }

                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    val device = extractUsbDevice(intent) ?: return
                    if (serial.isSupportedDevice(device)) {
                        appendEntry(
                            EntryKind.SYS,
                            getString(R.string.msg_device_attached_fmt, PicoSerialConnection.formatDeviceName(device)),
                        )
                        if (!serial.isConnected) {
                            requestAndConnect(device)
                        }
                    }
                }

                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val device = extractUsbDevice(intent) ?: return
                    val activeId = serial.connectedDeviceId
                    if (activeId != null && activeId == device.deviceId) {
                        serial.disconnect(
                            notify = true,
                            reason = getString(
                                R.string.msg_device_detached_fmt,
                                PicoSerialConnection.formatDeviceName(device),
                            ),
                        )
                    } else if (pendingDevice?.deviceId == device.deviceId) {
                        pendingDevice = null
                        isConnecting = false
                        updateConnectionUi(null)
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        baudRate = prefs.getInt(KEY_BAUD_RATE, DEFAULT_BAUD_RATE)
        lineEnding = LineEnding.fromName(prefs.getString(KEY_LINE_ENDING, LineEnding.LF.name))
        showTimestamps = prefs.getBoolean(KEY_SHOW_TIMESTAMPS, false)

        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        hasUsbHost = packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST)
        serial = PicoSerialConnection(usbManager, this)

        bindViews()
        applyWindowInsets()
        setupListeners()
        refreshUtilityBarUi()
        updateConnectionUi(null)
        updateEmptyState()

        registerUsbReceiver()
        handleLaunchIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunchIntent(intent)
    }

    override fun onDestroy() {
        if (receiverRegistered) {
            try {
                unregisterReceiver(usbReceiver)
            } catch (_: IllegalArgumentException) {
            }
            receiverRegistered = false
        }
        serial.shutdown()
        super.onDestroy()
    }

    private fun bindViews() {
        rootContainer = findViewById(R.id.rootContainer)
        statusDot = findViewById(R.id.statusDot)
        subtitleText = findViewById(R.id.subtitleText)
        connectButton = findViewById(R.id.connectButton)
        baudButton = findViewById(R.id.baudButton)
        endingButton = findViewById(R.id.endingButton)
        timestampToggleButton = findViewById(R.id.timestampToggleButton)
        copyButton = findViewById(R.id.copyButton)
        clearButton = findViewById(R.id.clearButton)
        terminalScrollView = findViewById(R.id.terminalScrollView)
        terminalTextView = findViewById(R.id.terminalTextView)
        emptyStateView = findViewById(R.id.emptyStateView)
        jumpToBottomButton = findViewById(R.id.jumpToBottomButton)
        messageInput = findViewById(R.id.messageInput)
        sendButton = findViewById(R.id.sendButton)
    }

    private fun applyWindowInsets() {
        rootContainer.setOnApplyWindowInsetsListener { view, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bars = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
                )
                val ime = insets.getInsets(WindowInsets.Type.ime())
                val bottom = maxOf(bars.bottom, ime.bottom)
                view.setPadding(bars.left, bars.top, bars.right, bottom)
            } else {
                @Suppress("DEPRECATION")
                view.setPadding(
                    insets.systemWindowInsetLeft,
                    insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight,
                    insets.systemWindowInsetBottom,
                )
            }
            insets
        }
        rootContainer.requestApplyInsets()
    }

    private fun setupListeners() {
        connectButton.setOnClickListener {
            if (serial.isConnected) {
                serial.disconnect(notify = true, reason = getString(R.string.msg_disconnected))
            } else {
                scanAndConnect()
            }
        }

        baudButton.setOnClickListener { showBaudMenu(it) }
        endingButton.setOnClickListener { showEndingMenu(it) }

        timestampToggleButton.setOnClickListener {
            showTimestamps = !showTimestamps
            prefs.edit().putBoolean(KEY_SHOW_TIMESTAMPS, showTimestamps).apply()
            refreshUtilityBarUi()
            rebuildTerminalText(preserveScroll = true)
        }

        copyButton.setOnClickListener { copySessionLog() }
        clearButton.setOnClickListener { clearSessionLog() }

        jumpToBottomButton.setOnClickListener {
            autoScroll = true
            jumpToBottomButton.visibility = View.GONE
            scrollToBottom()
        }

        terminalScrollView.setOnScrollChangeListener { _, _, _, _, _ ->
            val atBottom = isScrolledToBottom()
            autoScroll = atBottom
            jumpToBottomButton.visibility = if (!atBottom && !logBuffer.isEmpty()) View.VISIBLE else View.GONE
        }

        sendButton.setOnClickListener { sendCurrentInput() }
        messageInput.setOnEditorActionListener { _, actionId, event ->
            val isEnter = event != null &&
                event.keyCode == KeyEvent.KEYCODE_ENTER &&
                event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_SEND || isEnter) {
                sendCurrentInput()
                true
            } else {
                false
            }
        }
    }

    private fun registerUsbReceiver() {
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(usbReceiver, filter)
        }
        receiverRegistered = true
    }

    private fun handleLaunchIntent(intent: Intent?) {
        if (intent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            val device = extractUsbDevice(intent) ?: return
            if (!serial.isConnected && serial.isSupportedDevice(device)) {
                requestAndConnect(device)
            }
        }
    }

    private fun scanAndConnect() {
        if (!hasUsbHost) {
            appendEntry(EntryKind.ERR, getString(R.string.msg_no_usb_host))
            Toast.makeText(this, R.string.msg_no_usb_host, Toast.LENGTH_SHORT).show()
            return
        }

        val candidates = serial.findCandidateDevices()
        if (candidates.isEmpty()) {
            appendEntry(EntryKind.SYS, getString(R.string.msg_no_device))
            Toast.makeText(this, R.string.msg_no_device, Toast.LENGTH_SHORT).show()
            return
        }

        if (candidates.size == 1) {
            requestAndConnect(candidates.first())
        } else {
            val menu = PopupMenu(this, connectButton)
            candidates.forEachIndexed { idx, device ->
                menu.menu.add(0, idx, idx, PicoSerialConnection.formatDeviceName(device))
            }
            menu.setOnMenuItemClickListener { item ->
                requestAndConnect(candidates[item.itemId])
                true
            }
            menu.show()
        }
    }

    private fun requestAndConnect(device: UsbDevice) {
        if (usbManager.hasPermission(device)) {
            openDevice(device)
            return
        }

        isConnecting = true
        pendingDevice = device
        updateConnectionUi(null)
        appendEntry(EntryKind.SYS, getString(R.string.msg_permission_requested))

        val permissionIntent = Intent(ACTION_USB_PERMISSION).setPackage(packageName)
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pendingIntent = PendingIntent.getBroadcast(this, 0, permissionIntent, flags)
        usbManager.requestPermission(device, pendingIntent)
    }

    private fun openDevice(device: UsbDevice) {
        isConnecting = true
        updateConnectionUi(null)
        val started = serial.connect(device, baudRate)
        if (!started) {
            isConnecting = false
            updateConnectionUi(null)
        }
    }

    private fun showBaudMenu(anchor: View) {
        val menu = PopupMenu(this, anchor)
        BAUD_RATES.forEachIndexed { idx, rate ->
            menu.menu.add(0, idx, idx, "$rate baud")
        }
        menu.setOnMenuItemClickListener { item ->
            val chosen = BAUD_RATES[item.itemId]
            if (chosen != baudRate) {
                baudRate = chosen
                prefs.edit().putInt(KEY_BAUD_RATE, baudRate).apply()
                refreshUtilityBarUi()
                if (serial.isConnected) {
                    if (serial.setBaudRate(baudRate)) {
                        appendEntry(EntryKind.SYS, getString(R.string.msg_baud_updated_fmt, baudRate))
                        updateConnectionUi(currentDeviceLabel)
                    }
                }
            }
            true
        }
        menu.show()
    }

    private fun showEndingMenu(anchor: View) {
        val menu = PopupMenu(this, anchor)
        val endings = LineEnding.entries
        endings.forEachIndexed { idx, ending ->
            menu.menu.add(0, idx, idx, ending.label)
        }
        menu.setOnMenuItemClickListener { item ->
            val chosen = endings[item.itemId]
            if (chosen != lineEnding) {
                lineEnding = chosen
                prefs.edit().putString(KEY_LINE_ENDING, lineEnding.name).apply()
                refreshUtilityBarUi()
                appendEntry(EntryKind.SYS, getString(R.string.msg_ending_updated_fmt, lineEnding.label))
            }
            true
        }
        menu.show()
    }

    private fun sendCurrentInput() {
        val raw = messageInput.text?.toString().orEmpty()
        if (!serial.isConnected) {
            Toast.makeText(this, R.string.msg_not_connected_send, Toast.LENGTH_SHORT).show()
            return
        }

        val payload = raw + lineEnding.sequence
        if (payload.isEmpty()) {
            return
        }

        serial.send(payload)
        val echo = if (raw.isEmpty()) "[${lineEnding.label}]" else raw
        appendEntry(EntryKind.TX, echo)
        messageInput.text?.clear()
        autoScroll = true
        jumpToBottomButton.visibility = View.GONE
        scrollToBottom()
    }

    private fun copySessionLog() {
        val text = logBuffer.toPlainText(showTimestamps)
        if (text.isEmpty()) {
            Toast.makeText(this, R.string.msg_nothing_to_copy, Toast.LENGTH_SHORT).show()
            return
        }
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.clipboard_label), text))
        Toast.makeText(this, R.string.msg_copied, Toast.LENGTH_SHORT).show()
    }

    private fun clearSessionLog() {
        logBuffer.clear()
        renderedCount = 0
        terminalTextView.text = ""
        autoScroll = true
        jumpToBottomButton.visibility = View.GONE
        updateEmptyState()
    }

    private fun refreshUtilityBarUi() {
        baudButton.text = getString(R.string.action_baud_fmt, baudRate)
        endingButton.text = getString(R.string.action_ending_fmt, lineEnding.label)

        if (showTimestamps) {
            timestampToggleButton.setBackgroundResource(R.drawable.bg_chip_active)
            timestampToggleButton.setTextColor(getColor(R.color.accent_soft))
        } else {
            timestampToggleButton.setBackgroundResource(R.drawable.bg_chip_idle)
            timestampToggleButton.setTextColor(getColor(R.color.text_primary))
        }
    }

    private var currentDeviceLabel: String? = null

    private fun updateConnectionUi(deviceName: String?) {
        val connected = serial.isConnected
        currentDeviceLabel = if (connected) deviceName else null

        val dotDrawable = statusDot.background.mutate()
        val dotColor = when {
            connected -> getColor(R.color.status_connected)
            isConnecting -> getColor(R.color.status_connecting)
            else -> getColor(R.color.status_disconnected)
        }
        if (dotDrawable is GradientDrawable) {
            dotDrawable.setColor(dotColor)
        } else {
            dotDrawable.setTint(dotColor)
        }

        when {
            connected -> {
                val label = deviceName ?: "Raspberry Pi Pico"
                subtitleText.text = getString(R.string.status_connected_fmt, label, baudRate)
                connectButton.text = getString(R.string.action_disconnect)
                connectButton.setBackgroundResource(R.drawable.bg_button_secondary)
                connectButton.setTextColor(getColor(R.color.text_primary))
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            isConnecting -> {
                subtitleText.text = getString(R.string.status_connecting)
                connectButton.text = getString(R.string.action_disconnect)
                connectButton.setBackgroundResource(R.drawable.bg_button_secondary)
                connectButton.setTextColor(getColor(R.color.text_primary))
            }
            else -> {
                subtitleText.text = getString(R.string.status_disconnected)
                connectButton.text = getString(R.string.action_connect)
                connectButton.setBackgroundResource(R.drawable.bg_button_primary)
                connectButton.setTextColor(getColor(R.color.on_accent))
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    private fun appendEntry(kind: EntryKind, text: String) {
        val entry = LogEntry(System.currentTimeMillis(), kind, text)
        val prevSize = logBuffer.size
        logBuffer.add(entry)
        val evicted = logBuffer.size <= prevSize
        updateEmptyState()

        val shouldFollow = autoScroll
        if (evicted || renderedCount != prevSize) {
            // Buffer evicted old entries (entry cap or char cap); rebuild once to stay in sync.
            rebuildTerminalText(preserveScroll = !shouldFollow)
        } else {
            val formatted = buildEntrySpan(entry, prependNewline = renderedCount > 0)
            // Using append() preserves active long-press text selection handles during live streams.
            terminalTextView.append(formatted)
            renderedCount = logBuffer.size
        }

        if (shouldFollow) {
            scrollToBottom()
        } else {
            jumpToBottomButton.visibility = View.VISIBLE
        }
    }

    private fun rebuildTerminalText(preserveScroll: Boolean) {
        val previousY = terminalScrollView.scrollY
        val sb = SpannableStringBuilder()
        val entries = logBuffer.snapshot()
        entries.forEachIndexed { index, entry ->
            sb.append(buildEntrySpan(entry, prependNewline = index > 0))
        }
        terminalTextView.text = sb
        renderedCount = entries.size
        updateEmptyState()

        if (preserveScroll) {
            terminalScrollView.post {
                terminalScrollView.scrollTo(0, previousY)
            }
        } else {
            scrollToBottom()
        }
    }

    private fun buildEntrySpan(entry: LogEntry, prependNewline: Boolean): SpannableStringBuilder {
        val span = SpannableStringBuilder()
        if (prependNewline) {
            span.append('\n')
        }

        if (showTimestamps) {
            val tsStart = span.length
            span.append('[')
            span.append(TerminalLogBuffer.formatTimestamp(entry.timestampMs))
            span.append("] ")
            span.setSpan(
                ForegroundColorSpan(getColor(R.color.log_time)),
                tsStart,
                span.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }

        val bodyStart = span.length
        span.append(TerminalLogBuffer.formatPrefix(entry))
        span.append(entry.text)
        val bodyColor = when (entry.kind) {
            EntryKind.RX -> getColor(R.color.log_rx)
            EntryKind.TX -> getColor(R.color.log_tx)
            EntryKind.SYS -> getColor(R.color.log_sys)
            EntryKind.ERR -> getColor(R.color.log_err)
        }
        span.setSpan(
            ForegroundColorSpan(bodyColor),
            bodyStart,
            span.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
        return span
    }

    private fun updateEmptyState() {
        emptyStateView.visibility = if (logBuffer.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun isScrolledToBottom(): Boolean {
        val child = terminalScrollView.getChildAt(0) ?: return true
        val diff = child.bottom - (terminalScrollView.height + terminalScrollView.scrollY)
        return diff <= SCROLL_BOTTOM_SLOP_PX
    }

    private fun scrollToBottom() {
        terminalScrollView.post {
            val child = terminalScrollView.getChildAt(0) ?: return@post
            val targetY = maxOf(0, child.bottom + terminalScrollView.paddingBottom - terminalScrollView.height)
            terminalScrollView.scrollTo(0, targetY)
        }
    }

    private fun extractUsbDevice(intent: Intent): UsbDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }

    // PicoSerialConnection.Listener callbacks (always delivered on main thread)
    override fun onConnected(deviceName: String, baudRate: Int) {
        isConnecting = false
        updateConnectionUi(deviceName)
        appendEntry(EntryKind.SYS, getString(R.string.msg_connected_fmt, deviceName, baudRate))
    }

    override fun onDisconnected(reason: String?) {
        isConnecting = false
        updateConnectionUi(null)
        appendEntry(EntryKind.SYS, reason ?: getString(R.string.msg_disconnected))
    }

    override fun onLineReceived(line: String) {
        appendEntry(EntryKind.RX, line)
    }

    override fun onError(message: String) {
        appendEntry(EntryKind.ERR, message)
    }

    companion object {
        private const val ACTION_USB_PERMISSION = "com.aistudio.picoserial.USB_PERMISSION"
        private const val PREFS_NAME = "pico_serial_prefs"
        private const val KEY_BAUD_RATE = "baud_rate"
        private const val KEY_LINE_ENDING = "line_ending"
        private const val KEY_SHOW_TIMESTAMPS = "show_timestamps"

        private const val DEFAULT_BAUD_RATE = 115200
        private const val SCROLL_BOTTOM_SLOP_PX = 80

        private val BAUD_RATES = listOf(9600, 19200, 38400, 57600, 115200, 230400, 921600)
    }
}
