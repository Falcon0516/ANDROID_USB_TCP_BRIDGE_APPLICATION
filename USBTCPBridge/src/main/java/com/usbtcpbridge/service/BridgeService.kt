package com.usbtcpbridge.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.net.wifi.WifiManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.usbtcpbridge.MainActivity
import com.usbtcpbridge.R
import com.usbtcpbridge.bridge.DataBridge
import com.usbtcpbridge.tcp.TCPManager
import com.usbtcpbridge.usb.USBManager
import com.usbtcpbridge.telemetry.TelemetryManager
import com.usbtcpbridge.telemetry.GPSManager
import com.usbtcpbridge.telemetry.UltrasonicManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * BridgeService is a foreground service that maintains the USB-TCP bridge.
 * It uses a WakeLock to prevent CPU sleep during data transfers.
 */
class BridgeService : Service(), 
    TCPManager.TCPListener, 
    USBManager.USBListener,
    DataBridge.BridgeListener {

    companion object {
        private const val TAG = "BridgeService"
        private const val NOTIFICATION_ID = 1
        private const val CHANNEL_ID = "usb_tcp_bridge_channel"
        private const val WAKELOCK_TAG = "USBTCPBridge:BridgeWakeLock"
        private const val WIFILOCK_TAG = "USBTCPBridge:BridgeWifiLock"

        const val ACTION_START = "com.usbtcpbridge.action.START"
        const val ACTION_STOP = "com.usbtcpbridge.action.STOP"
        
        const val EXTRA_TCP_PORT = "tcp_port"
        const val EXTRA_BAUD_RATE = "baud_rate"
        
        const val BROADCAST_ACTION = "com.usbtcpbridge.BRIDGE_STATUS"
        const val EXTRA_LOG_MESSAGE = "log_message"
        const val EXTRA_LOG_TYPE = "log_type"
        const val EXTRA_USB_CONNECTED = "usb_connected"
        const val EXTRA_TCP_CONNECTED = "tcp_connected"
        const val EXTRA_TCP_LISTENING = "tcp_listening"
        const val EXTRA_SERVICE_RUNNING = "service_running"
        
        const val EXTRA_TELEMETRY_RUNNING = "telemetry_running"
        const val EXTRA_TELEMETRY_CONNECTED = "telemetry_connected"
        const val EXTRA_GPS_RUNNING = "gps_running"
        const val EXTRA_GPS_CONNECTED = "gps_connected"
        const val EXTRA_ULTRASONIC_RUNNING = "ultrasonic_running"
        const val EXTRA_ULTRASONIC_CONNECTED = "ultrasonic_connected"

        const val DEFAULT_TCP_PORT = 1234
        const val DEFAULT_BAUD_RATE = 9600
    }

    // Log types for UI coloring
    enum class LogType {
        INFO, SUCCESS, WARNING, ERROR, DATA_IN, DATA_OUT
    }

    // Binder for activity communication
    inner class LocalBinder : Binder() {
        fun getService(): BridgeService = this@BridgeService
    }

    private val binder = LocalBinder()

    private lateinit var powerManager: PowerManager
    private lateinit var wifiManager: WifiManager
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null


    private var tcpManager: TCPManager? = null
    private var usbManager: USBManager? = null
    private var dataBridge: DataBridge? = null
    
    private var telemetryManager: TelemetryManager? = null
    private var gpsManager: GPSManager? = null
    private var ultrasonicManager: UltrasonicManager? = null

    private var tcpPort = DEFAULT_TCP_PORT
    private var baudRate = DEFAULT_BAUD_RATE
    private var telemetryPort = 1235
    private var gpsPort = 1236
    private var ultrasonicPort = 1237

    private var isServiceRunning = false
    private var isUsbConnected = false
    private var isTcpClientConnected = false
    private var isTcpListening = false

    // Log history for UI
    private val logHistory = CopyOnWriteArrayList<Pair<String, LogType>>()
    private val maxLogHistory = 500
    
    // Rate limit for overflow logs
    private var lastOverflowLogTime: Long = 0

    // Status listeners
    private val statusListeners = CopyOnWriteArrayList<StatusListener>()

    interface StatusListener {
        fun onStatusChanged(usbConnected: Boolean, tcpConnected: Boolean, tcpListening: Boolean)
        fun onLogMessage(message: String, type: LogType)
    }

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "Service created")
        
        powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                tcpPort = intent.getIntExtra(EXTRA_TCP_PORT, DEFAULT_TCP_PORT)
                baudRate = intent.getIntExtra(EXTRA_BAUD_RATE, DEFAULT_BAUD_RATE)
                startBridge()
            }
            ACTION_STOP -> {
                stopBridge()
                stopSelf()
            }
        }
        
        // Use REDELIVER_INTENT ensures service restarts with previous Intent if killed
        return START_REDELIVER_INTENT
    }

    override fun onBind(intent: Intent?): IBinder {
        return binder
    }

    override fun onDestroy() {
        Log.i(TAG, "Service destroyed")
        sendSafetyStop() // Emergency stop
        stopBridge()
        super.onDestroy()
    }

    /**
     * Start the bridge (TCP server, USB connection, data bridge)
     */
    private fun startBridge() {
        if (isServiceRunning) {
            Log.w(TAG, "Bridge already running")
            return
        }

        Log.i(TAG, "Starting bridge on TCP port $tcpPort with baud rate $baudRate")

        // Start as foreground service
        startForeground(NOTIFICATION_ID, createNotification("Starting..."))

        // Acquire WakeLocks (CPU + WiFi)
        acquireWakeLocks()

        // Initialize managers
        tcpManager = TCPManager(this)
        usbManager = USBManager(this, this)
        dataBridge = DataBridge(this)
        
        telemetryManager = TelemetryManager(this)
        gpsManager = GPSManager(this)
        ultrasonicManager = UltrasonicManager()

        // Start USB manager (registers receivers)
        usbManager?.start()

        // Start TCP server
        if (tcpManager?.start(tcpPort) == true) {
            addLog(getString(R.string.log_tcp_server_started, tcpPort), LogType.SUCCESS)
        }

        // Start Ultrasonic Manager (Auto-start on Port 8004)
        ultrasonicManager?.start(8004)
        addLog("Ultrasonic Server started on port 8004", LogType.INFO)

        // Auto-start other telemetry streams for persistence
        telemetryManager?.start(8001)
        addLog("Telemetry Server auto-started on port 8001", LogType.INFO)
        
        gpsManager?.start(8002) 
        addLog("GPS Server auto-started on port 8002", LogType.INFO)

        // Start data bridge
        dataBridge?.start()

        // Try to connect to USB device
        usbManager?.findAndConnect(baudRate)

        isServiceRunning = true
        addLog(getString(R.string.log_service_started), LogType.INFO)
        broadcastStatus()
        updateNotification("Listening on port $tcpPort")
    }

    /**
     * Stop the bridge and cleanup resources
     */
    private fun stopBridge() {
        if (!isServiceRunning) {
            return
        }

        Log.i(TAG, "Stopping bridge...")

        isServiceRunning = false

        // Stop data bridge first
        dataBridge?.stop()
        dataBridge = null

        // Stop USB
        usbManager?.stop()
        usbManager = null
        isUsbConnected = false

        // Stop TCP
        tcpManager?.stop()
        tcpManager = null
        isTcpClientConnected = false
        isTcpListening = false
        
        // Stop Telemetry
        telemetryManager?.stop()
        telemetryManager = null
        
        // Stop GPS
        gpsManager?.stop()
        gpsManager = null
        
        // Stop Ultrasonic
        ultrasonicManager?.stop()
        ultrasonicManager = null

        // Release WakeLocks
        releaseWakeLocks()

        // Stop foreground
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }

        addLog(getString(R.string.log_service_stopped), LogType.INFO)
        broadcastStatus()
    }

    /**
     * Acquire WakeLocks to prevent sleep during transfers
     */
    private fun acquireWakeLocks() {
        // CPU Lock
        if (wakeLock == null) {
            wakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                WAKELOCK_TAG
            )
        }
        wakeLock?.let { lock ->
            if (!lock.isHeld) {
                lock.acquire(10 * 60 * 60 * 1000L) // 10 hours max
                Log.i(TAG, "CPU WakeLock acquired")
            }
        }
        
        // WiFi Lock (High Perf)
        if (wifiLock == null) {
            wifiLock = wifiManager.createWifiLock(
                WifiManager.WIFI_MODE_FULL_HIGH_PERF, 
                WIFILOCK_TAG
            )
        }
        wifiLock?.let { lock ->
            if (!lock.isHeld) {
                lock.acquire()
                Log.i(TAG, "WiFi Lock acquired")
            }
        }
    }

    /**
     * Release the WakeLocks
     */
    private fun releaseWakeLocks() {
        wakeLock?.let { lock ->
            if (lock.isHeld) {
                lock.release()
                Log.i(TAG, "CPU WakeLock released")
            }
        }
        wakeLock = null

        wifiLock?.let { lock ->
            if (lock.isHeld) {
                lock.release()
                Log.i(TAG, "WiFi Lock released")
            }
        }
        wifiLock = null
    }

    /**
     * Create the notification channel (Android O+)
     */
    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_description)
                setShowBadge(false)
            }

            val notificationManager = getSystemService(NotificationManager::class.java)
            notificationManager?.createNotificationChannel(channel)
        }
    }

    /**
     * Create the foreground notification
     */
    private fun createNotification(status: String): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, BridgeService::class.java).apply {
            action = ACTION_STOP
        }
        
        val stopPendingIntent = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(status)
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentIntent(pendingIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.action_stop), stopPendingIntent)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    /**
     * Update the notification with new status
     */
    private fun updateNotification(status: String) {
        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager?.notify(NOTIFICATION_ID, createNotification(status))
    }

    /**
     * Add a log message
     */
    private fun addLog(message: String, type: LogType) {
        val timestamp = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        val logMessage = "[$timestamp] $message"
        
        Log.d(TAG, "Log: $logMessage")
        
        // Add to history
        logHistory.add(Pair(logMessage, type))
        while (logHistory.size > maxLogHistory) {
            logHistory.removeAt(0)
        }

        // Notify listeners
        statusListeners.forEach { it.onLogMessage(logMessage, type) }

        // Broadcast
        Intent(BROADCAST_ACTION).also { intent ->
            intent.setPackage(packageName)
            intent.putExtra(EXTRA_LOG_MESSAGE, logMessage)
            intent.putExtra(EXTRA_LOG_TYPE, type.ordinal)
            sendBroadcast(intent)
        }
    }

    /**
     * Broadcast current status to UI
     */
    private fun broadcastStatus() {
        statusListeners.forEach { 
            it.onStatusChanged(isUsbConnected, isTcpClientConnected, isTcpListening) 
        }

        Intent(BROADCAST_ACTION).also { intent ->
            intent.setPackage(packageName)
            intent.putExtra(EXTRA_USB_CONNECTED, isUsbConnected)
            intent.putExtra(EXTRA_TCP_CONNECTED, isTcpClientConnected)
            intent.putExtra(EXTRA_TCP_LISTENING, isTcpListening)
            intent.putExtra(EXTRA_TCP_LISTENING, isTcpListening)
            intent.putExtra(EXTRA_SERVICE_RUNNING, isServiceRunning)
            
            intent.putExtra(EXTRA_TELEMETRY_RUNNING, telemetryManager?.isRunning() == true)
            intent.putExtra(EXTRA_TELEMETRY_CONNECTED, telemetryManager?.isConnected() == true)
            intent.putExtra(EXTRA_GPS_RUNNING, gpsManager?.isRunning() == true)
            intent.putExtra(EXTRA_GPS_CONNECTED, gpsManager?.isConnected() == true)
            intent.putExtra(EXTRA_ULTRASONIC_RUNNING, ultrasonicManager?.isRunning() == true)
            intent.putExtra(EXTRA_ULTRASONIC_CONNECTED, ultrasonicManager?.isConnected() == true)
            
            sendBroadcast(intent)
        }
    }

    // Public methods for bound activity
    
    fun addStatusListener(listener: StatusListener) {
        statusListeners.add(listener)
    }

    fun removeStatusListener(listener: StatusListener) {
        statusListeners.remove(listener)
    }

    fun getLogHistory(): List<Pair<String, LogType>> = logHistory.toList()

    fun isRunning(): Boolean = isServiceRunning

    fun isUsbDeviceConnected(): Boolean = isUsbConnected

    fun isTcpClientConnected(): Boolean = isTcpClientConnected

    fun getCurrentTcpPort(): Int = tcpPort
    
    fun getCurrentBaudRate(): Int = baudRate
    
    // Telemetry Controls
    
    fun startTelemetry(port: Int) {
        telemetryManager?.start(port)
        telemetryPort = port
        addLog("Telemetry started on port $port", LogType.INFO)
        broadcastStatus()
    }
    
    fun stopTelemetry() {
        telemetryManager?.stop()
        addLog("Telemetry stopped", LogType.INFO)
        broadcastStatus()
    }
    
    fun isTelemetryRunning(): Boolean = telemetryManager?.isRunning() == true
    
    fun isTelemetryConnected(): Boolean = telemetryManager?.isConnected() == true
    
    fun startGPS(port: Int) {
        gpsManager?.start(port)
        gpsPort = port
        addLog("GPS started on port $port", LogType.INFO)
        broadcastStatus()
    }
    
    fun stopGPS() {
        gpsManager?.stop()
        addLog("GPS stopped", LogType.INFO)
        broadcastStatus()
    }
    
    fun isGpsRunning(): Boolean = gpsManager?.isRunning() == true
    
    fun isGpsConnected(): Boolean = gpsManager?.isConnected() == true
    
    // Ultrasonic Controls
    
    fun startUltrasonic(port: Int) {
        ultrasonicManager?.start(port)
        ultrasonicPort = port
        addLog("Ultrasonic started on port $port", LogType.INFO)
        broadcastStatus()
    }
    
    fun stopUltrasonic() {
        ultrasonicManager?.stop()
        addLog("Ultrasonic stopped", LogType.INFO)
        broadcastStatus()
    }
    
    fun isUltrasonicRunning(): Boolean = ultrasonicManager?.isRunning() == true
    
    fun isUltrasonicConnected(): Boolean = ultrasonicManager?.isConnected() == true

    // TCPManager.TCPListener implementation

    override fun onClientConnected(clientAddress: String) {
        isTcpClientConnected = true
        addLog(getString(R.string.log_tcp_client_connected, clientAddress), LogType.SUCCESS)
        broadcastStatus()
        updateNotification("Client: $clientAddress")
    }

    override fun onClientDisconnected() {
        isTcpClientConnected = false
        addLog(getString(R.string.log_tcp_client_disconnected), LogType.WARNING)
        broadcastStatus()
        updateNotification("Listening on port $tcpPort")
        sendSafetyStop() // Stop rover on disconnect
    }

    override fun onTcpDataReceived(data: ByteArray) {
        // Data from TCP client -> queue for USB
        dataBridge?.queueTcpData(data)
    }

    override fun onTcpError(error: String) {
        addLog(getString(R.string.log_error, error), LogType.ERROR)
    }

    override fun onServerStarted(port: Int) {
        isTcpListening = true
        broadcastStatus()
    }

    override fun onServerStopped() {
        isTcpListening = false
        isTcpClientConnected = false
        addLog(getString(R.string.log_tcp_server_stopped), LogType.INFO)
        broadcastStatus()
    }

    // USBManager.USBListener implementation

    override fun onDeviceConnected(deviceName: String) {
        isUsbConnected = true
        addLog(getString(R.string.log_usb_connected, deviceName), LogType.SUCCESS)
        broadcastStatus()
    }

    override fun onDeviceDisconnected() {
        isUsbConnected = false
        addLog(getString(R.string.log_usb_disconnected), LogType.WARNING)
        broadcastStatus()
    }

    // Buffer for accumulating partial serial lines for US: parsing
    private val usbLineBuffer = StringBuilder(256)

    override fun onUsbDataReceived(data: ByteArray) {
        val text = String(data)
        usbLineBuffer.append(text)

        // Process complete lines
        while (true) {
            val newlineIndex = usbLineBuffer.indexOf("\n")
            if (newlineIndex == -1) break

            val line = usbLineBuffer.substring(0, newlineIndex).trim()
            usbLineBuffer.delete(0, newlineIndex + 1)

            if (line.startsWith("US:")) {
                // Route ultrasonic data to UltrasonicManager
                ultrasonicManager?.onUltrasonicData(line)
            } else {
                // Forward non-US data to TCP as before
                val lineBytes = (line + "\n").toByteArray()
                dataBridge?.queueUsbData(lineBytes)
            }
        }
    }

    override fun onUsbError(error: String) {
        addLog(getString(R.string.log_error, error), LogType.ERROR)
    }

    override fun onPermissionRequired(device: UsbDevice) {
        addLog("USB permission required for ${device.deviceName}", LogType.WARNING)
    }

    // DataBridge.BridgeListener implementation

    override fun onUsbToTcpData(data: ByteArray): Boolean {
        return tcpManager?.write(data) ?: false
    }

    override fun onTcpToUsbData(data: ByteArray): Boolean {
        return usbManager?.write(data) ?: false
    }

    override fun onUsbToTcpBytes(count: Long) {
        // Could update stats in notification if needed
    }

    override fun onTcpToUsbBytes(count: Long) {
        // Could update stats in notification if needed
    }

    override fun onError(direction: String, error: String) {
        addLog(getString(R.string.log_error, "$direction: $error"), LogType.ERROR)
    }

    override fun onBufferOverflow(direction: String) {
        val now = System.currentTimeMillis()
        if (now - lastOverflowLogTime > 1000) {
            addLog("Buffer overflow in $direction - data dropped", LogType.WARNING)
            lastOverflowLogTime = now
        }
    }

    /**
     * Send emergency stop command to USB
     */
    private fun sendSafetyStop() {
        if (!isUsbConnected) return
        
        Log.w(TAG, "Sending SAFETY STOP to rover")
        try {
            val stopCmd = "M:0,0\n".toByteArray()
            usbManager?.write(stopCmd)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to send safety stop", e)
        }
    }
}
