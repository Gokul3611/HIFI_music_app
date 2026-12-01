package com.stash.core.media.output

import android.util.Log
import com.stash.core.media.native.StashDspNative
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.OutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * High-performance, zero-overhead TCP audio streamer for ESP32 Hi-Fi.
 *
 * Converts Media3 decoded audio (Float, Int16, Int24, Int32) into clean,
 * little-endian 32-bit signed integer PCM frames expected by the ESP32 I2S
 * DMA engine and PCM5102A DAC, and streams over TCP.
 */
object Esp32SocketStreamer {
    private const val TAG = "Esp32SocketStreamer"
    private const val CONTROL_PORT = 8889
    private const val SAMPLE_RATE_ACK_TIMEOUT_MS = 1200

    // Default ESP32 hotspot IP address and port
    @Volatile var espHost: String = "192.168.43.1"
    @Volatile var espPort: Int = 8888

    enum class DacMode(val code: Byte, val label: String) {
        PCM5102A(1.toByte(), "External PCM5102A (24-bit/96kHz)"),
        INTERNAL_DAC(2.toByte(), "ESP32 Built-in DAC (GPIO 25/26)"),
    }

    data class Esp32Status(
        val isConnected: Boolean = false,
        val isConnecting: Boolean = false,
        val host: String = espHost,
        val port: Int = espPort,
        val activeDacMode: DacMode = DacMode.PCM5102A,
        val sampleRateHz: Int? = null,
        val isHardwareVerified: Boolean = false,
        val latencyMs: Long? = null,
        val rssiDbm: Int? = null,
        val bufferPct: String? = null,
        val statusMessage: String? = null,
        val lastVerifiedAt: Long = 0L,
        val volume: Float = 1.0f,
    )

    private val _status = MutableStateFlow(Esp32Status())
    val status: StateFlow<Esp32Status> = _status.asStateFlow()

    @Volatile var dacMode: DacMode = DacMode.PCM5102A
        private set
    private val modeSwitchGeneration = java.util.concurrent.atomic.AtomicLong()

    @Volatile var volumeLevel: Float = 1.0f
        private set
    private var smoothedGain: Float = 1.0f

    fun setVolume(level: Float) {
        val clamped = level.coerceIn(0f, 1f)
        volumeLevel = clamped
        _status.value = _status.value.copy(volume = clamped)
    }

    /**
     * Sends a hardware mode switch command to ESP32 with strict two-way ACK verification.
     */
    fun switchDacMode(
        newMode: DacMode,
        timeoutMs: Int = 1800,
        onResult: ((Boolean, String) -> Unit)? = null,
    ) {
        dacMode = newMode
        val requestGeneration = modeSwitchGeneration.incrementAndGet()
        scope.launch {
            var confirmed = false
            val previousMode = _status.value.activeDacMode
            var responseMsg = "No acknowledgement received from ESP32."
            try {
                val reply = requestUdpCommand(
                    espHost,
                    Esp32WireProtocol.modeCommand(newMode.code),
                    timeoutMs,
                )
                Log.i(TAG, "ESP32 Mode Switch ACK: $reply")

                if (Esp32WireProtocol.isModeAcknowledgement(reply, newMode.code)) {
                    confirmed = true
                    responseMsg = "Hardware confirmed: Switched to ${newMode.label}"
                } else {
                    responseMsg = "ESP32 rejected DAC mode ${newMode.code}: $reply"
                }
            } catch (e: Exception) {
                Log.w(TAG, "Mode switch UDP ACK timeout: ${e.message}")
                responseMsg = "No ACK received from ESP32 ($espHost:8889). Check Wi-Fi connection."
            }

            if (modeSwitchGeneration.get() == requestGeneration) {
                if (!confirmed) dacMode = previousMode
                _status.value = _status.value.copy(
                    activeDacMode = if (confirmed) newMode else previousMode,
                    isHardwareVerified = confirmed,
                    statusMessage = responseMsg,
                    lastVerifiedAt = System.currentTimeMillis()
                )
            }

            withContext(Dispatchers.Main) {
                if (modeSwitchGeneration.get() == requestGeneration) {
                    onResult?.invoke(confirmed, responseMsg)
                }
            }
        }
    }

    /**
     * Pings the ESP32 over UDP to measure round-trip latency, RSSI, and active hardware state.
     */
    fun pingOrQueryStatus(
        host: String = espHost,
        timeoutMs: Int = 2000,
        onResult: ((Boolean, Esp32Status) -> Unit)? = null,
    ) {
        scope.launch {
            try {
                val startTime = System.currentTimeMillis()
                val response = requestUdpCommand(host, "GET_STATUS", timeoutMs)
                val latency = System.currentTimeMillis() - startTime
                Log.i(TAG, "ESP32 UDP Status response: $response (latency=${latency}ms)")
                val remoteStatus = Esp32WireProtocol.parseStatus(response)
                    ?: throw IOException("Invalid ESP32 status response")

                val newStatus = _status.value.copy(
                    host = host,
                    activeDacMode = remoteStatus.mode,
                    sampleRateHz = remoteStatus.sampleRateHz,
                    isHardwareVerified = true,
                    latencyMs = latency,
                    rssiDbm = remoteStatus.rssiDbm,
                    bufferPct = remoteStatus.bufferPct,
                    statusMessage = "Verified via UDP in ${latency}ms (Signal: ${remoteStatus.rssiDbm ?: -50} dBm)",
                    lastVerifiedAt = System.currentTimeMillis()
                )
                _status.value = newStatus

                withContext(Dispatchers.Main) {
                    onResult?.invoke(true, newStatus)
                }
            } catch (e: Exception) {
                Log.w(TAG, "UDP Ping to $host:8889 failed: ${e.message}")
                val failStatus = _status.value.copy(
                    latencyMs = null,
                    isHardwareVerified = false,
                    statusMessage = "ESP32 not responding: ${e.message}"
                )
                _status.value = failStatus
                withContext(Dispatchers.Main) {
                    onResult?.invoke(false, failStatus)
                }
            }
        }
    }

    @Volatile private var socket: Socket? = null
    @Volatile private var outputStream: OutputStream? = null
    private val isConnecting = AtomicBoolean(false)
    val isConnected = AtomicBoolean(false)
    private val connectionLock = Any()
    private var connectionGeneration = 0L

    // Decoupled asynchronous transmission queue with backpressure pacing
    private data class AudioChunk(val bytes: ByteArray, val sampleRateHz: Int)
    private val sendQueue = java.util.concurrent.LinkedBlockingQueue<AudioChunk>(64)
    @Volatile private var senderThread: Thread? = null
    private val rustNetHandle: Long = if (StashDspNative.isLoaded) StashDspNative.esp32NetCreate() else 0L

    /** Returns true if the streamer is connected and has room in the transmission queue. */
    fun hasCapacity(): Boolean {
        if (rustNetHandle != 0L) {
            return StashDspNative.esp32NetHasCapacity(rustNetHandle)
        }
        return isConnected.get() && sendQueue.remainingCapacity() > 4
    }

    private fun startSenderThread(os: OutputStream, generation: Long) {
        senderThread?.interrupt()
        senderThread = Thread({
            var configuredSampleRate = 0
            var rejectedSampleRate: Int? = null
            try {
                while (isCurrentConnection(generation, os) && !Thread.currentThread().isInterrupted) {
                    val chunk = sendQueue.poll(500, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
                    if (!isCurrentConnection(generation, os)) break

                    if (chunk.sampleRateHz != configuredSampleRate) {
                        if (rejectedSampleRate == chunk.sampleRateHz) continue
                        rejectedSampleRate = null
                        val rateReply = runCatching {
                            requestUdpCommandWithRetry(
                                espHost,
                                Esp32WireProtocol.sampleRateCommand(chunk.sampleRateHz),
                                SAMPLE_RATE_ACK_TIMEOUT_MS,
                                attempts = 2,
                            )
                        }.getOrNull()
                        if (rateReply == null) {
                            Log.w(TAG, "UDP RATE:${chunk.sampleRateHz} ACK timed out; continuing stream")
                            configuredSampleRate = chunk.sampleRateHz
                            _status.value = _status.value.copy(sampleRateHz = configuredSampleRate)
                        } else if (!Esp32WireProtocol.isSampleRateAcknowledgement(rateReply, chunk.sampleRateHz)) {
                            rejectedSampleRate = chunk.sampleRateHz
                            _status.value = _status.value.copy(
                                statusMessage = "ESP32 rejected ${chunk.sampleRateHz} Hz audio: $rateReply",
                            )
                            continue
                        } else {
                            configuredSampleRate = chunk.sampleRateHz
                            _status.value = _status.value.copy(sampleRateHz = configuredSampleRate)
                        }
                    }

                    os.write(chunk.bytes)
                }
            } catch (e: Exception) {
                if (isCurrentConnection(generation, os)) {
                    Log.w(TAG, "Sender thread error: ${e.message}")
                    closeConnection(generation, os)
                }
            }
        }, "Esp32TcpSender").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun requestUdpCommandWithRetry(
        host: String,
        command: String,
        timeoutMs: Int,
        attempts: Int = 2,
    ): String {
        var lastError: Exception? = null
        repeat(attempts.coerceAtLeast(1)) {
            try {
                return requestUdpCommand(host, command, timeoutMs)
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: IOException("UDP command failed: $command")
    }

    private fun requestUdpCommand(host: String, command: String, timeoutMs: Int): String {
        val address = InetAddress.getByName(host)
        val bytes = command.toByteArray(Charsets.US_ASCII)
        DatagramSocket().use { udp ->
            udp.soTimeout = timeoutMs
            udp.send(DatagramPacket(bytes, bytes.size, address, CONTROL_PORT))

            val responseBytes = ByteArray(128)
            val response = DatagramPacket(responseBytes, responseBytes.size)
            udp.receive(response)
            if (response.address != address || response.port != CONTROL_PORT) {
                throw IOException("Unexpected UDP reply from ${response.address}:${response.port}")
            }
            return String(response.data, 0, response.length, Charsets.US_ASCII).trim()
        }
    }

    // Reusable conversion buffer on the audio thread (zero GC churn)
    private var outBytes = ByteArray(16384)

    /**
     * Connects to the ESP32 audio receiver asynchronously.
     */
    fun connect(
        host: String = espHost,
        port: Int = espPort,
        onResult: ((Boolean, String) -> Unit)? = null,
    ) {
        if (isConnected.get()) {
            if (espHost == host && espPort == port) {
                onResult?.invoke(true, "Already connected to $host:$port")
                return
            }
            close()
        }
        if (!isConnecting.compareAndSet(false, true)) return

        val generation = synchronized(connectionLock) { connectionGeneration }
        _status.value = _status.value.copy(isConnecting = true, host = host, port = port, statusMessage = "Connecting to $host:$port...")

        scope.launch {
            if (rustNetHandle != 0L) {
                try {
                    Log.i(TAG, "Connecting to ESP32 Hi-Fi Audio Server at $host:$port (Rust Engine)...")
                    val reply = StashDspNative.esp32NetConnect(rustNetHandle, host, port)
                    if (reply != null && reply.startsWith("OK:")) {
                        val greetingLine = reply.removePrefix("OK:").takeIf { it.isNotEmpty() }
                        val greetingMode = greetingLine?.let(Esp32WireProtocol::parseGreeting)
                        val hardwareVerified = greetingMode != null
                        val verifiedMode = greetingMode ?: dacMode
                        synchronized(connectionLock) {
                            dacMode = verifiedMode
                            espHost = host
                            espPort = port
                            isConnected.set(true)
                            isConnecting.set(false)
                            _status.value = _status.value.copy(
                                isConnected = true,
                                isConnecting = false,
                                host = host,
                                port = port,
                                activeDacMode = verifiedMode,
                                isHardwareVerified = hardwareVerified,
                                statusMessage = if (hardwareVerified) "Connected & Hardware Confirmed (Rust)" else "Connected to $host:$port (Rust)",
                                lastVerifiedAt = System.currentTimeMillis(),
                            )
                        }
                        withContext(Dispatchers.Main) {
                            onResult?.invoke(true, "Connected to ESP32 at $host:$port")
                        }
                        return@launch
                    } else {
                        val err = reply?.removePrefix("ERR:") ?: "Native connect failed"
                        closeConnection(generation, null, err)
                        withContext(Dispatchers.Main) {
                            onResult?.invoke(false, err)
                        }
                        return@launch
                    }
                } finally {
                    synchronized(connectionLock) {
                        if (connectionGeneration == generation) isConnecting.set(false)
                    }
                }
            }
            var pendingSocket: Socket? = null
            try {
                Log.i(TAG, "Connecting to ESP32 Hi-Fi Audio Server at $host:$port...")
                val sock = Socket().also { pendingSocket = it }
                sock.tcpNoDelay = true
                sock.sendBufferSize = 64 * 1024
                sock.connect(InetSocketAddress(host, port), 3000)

                val os = sock.getOutputStream()
                val ins = sock.getInputStream()

                // Try to read initial greeting from ESP32
                var verifiedMode = dacMode
                var hardwareVerified = false
                try {
                    sock.soTimeout = 1200
                    val reader = ins.bufferedReader()
                    val line = reader.readLine()
                    Log.i(TAG, "Received greeting from ESP32: $line")
                    val greetingMode = line?.let(Esp32WireProtocol::parseGreeting)
                    if (greetingMode != null) {
                        hardwareVerified = true
                        verifiedMode = greetingMode
                    }
                    sock.soTimeout = 0
                } catch (e: Exception) {
                    sock.soTimeout = 0
                }

                val installed = synchronized(connectionLock) {
                    if (connectionGeneration != generation || !isConnecting.get()) {
                        false
                    } else {
                        dacMode = verifiedMode
                        socket = sock
                        outputStream = os
                        espHost = host
                        espPort = port
                        isConnected.set(true)
                        _status.value = _status.value.copy(
                            isConnected = true,
                            isConnecting = false,
                            host = host,
                            port = port,
                            activeDacMode = verifiedMode,
                            isHardwareVerified = hardwareVerified,
                            statusMessage = if (hardwareVerified) "Connected & Hardware Confirmed" else "Connected to $host:$port",
                            lastVerifiedAt = System.currentTimeMillis()
                        )
                        startSenderThread(os, generation)
                        true
                    }
                }
                if (!installed) {
                    sock.close()
                    return@launch
                }

                withContext(Dispatchers.Main) {
                    onResult?.invoke(true, "Connected to ESP32 at $host:$port")
                }
                Log.i(TAG, "Connected to ESP32! Bit-perfect 32-bit PCM stream active.")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to connect to ESP32 ($host:$port): ${e.message}")
                runCatching { pendingSocket?.close() }
                closeConnection(generation, null, "Connection failed: ${e.message}")
                withContext(Dispatchers.Main) {
                    onResult?.invoke(false, "Connection failed: ${e.message}")
                }
            } finally {
                synchronized(connectionLock) {
                    if (connectionGeneration == generation) isConnecting.set(false)
                }
            }
        }
    }

    /**
     * Broadcasts UDP discovery packet on port 8889 to find the ESP32 IP on the network.
     * When ESP32 responds with "HIFI_DAC_HERE", updates espHost and triggers connection.
     */
    fun discoverAndConnect(
        onDiscovered: ((String) -> Unit)? = null,
        onFailed: (() -> Unit)? = null,
    ) {
        scope.launch {
            var foundIp: String? = null
            var datagramSocket: DatagramSocket? = null
            try {
                datagramSocket = DatagramSocket()
                datagramSocket.broadcast = true
                datagramSocket.soTimeout = 2500 // 2.5 seconds discovery window

                val message = "HIFI_DISCOVER".toByteArray()

                // Collect broadcast addresses across all network interfaces
                val broadcastTargets = mutableSetOf<InetAddress>()
                try {
                    broadcastTargets.add(InetAddress.getByName("255.255.255.255"))
                } catch (e: Exception) {}

                try {
                    val interfaces = NetworkInterface.getNetworkInterfaces()
                    while (interfaces.hasMoreElements()) {
                        val netIf = interfaces.nextElement()
                        if (netIf.isLoopback || !netIf.isUp) continue
                        for (addr in netIf.interfaceAddresses) {
                            val bcast = addr.broadcast
                            if (bcast != null) {
                                broadcastTargets.add(bcast)
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Interface enumeration note: ${e.message}")
                }

                for (target in broadcastTargets) {
                    try {
                        val packet = DatagramPacket(message, message.size, target, 8889)
                        datagramSocket.send(packet)
                    } catch (e: Exception) {}
                }
                Log.i(TAG, "Sent UDP discovery broadcasts to ${broadcastTargets.size} targets on port 8889")

                val buffer = ByteArray(128)
                val deadlineNanos = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(2500)
                while (foundIp == null) {
                    val remainingMs = java.util.concurrent.TimeUnit.NANOSECONDS
                        .toMillis(deadlineNanos - System.nanoTime())
                    if (remainingMs <= 0) break
                    datagramSocket.soTimeout = remainingMs.coerceAtLeast(1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

                    val responsePacket = DatagramPacket(buffer, buffer.size)
                    datagramSocket.receive(responsePacket)
                    val response = String(responsePacket.data, 0, responsePacket.length, Charsets.US_ASCII).trim()
                    val discoveredMode = Esp32WireProtocol.parseDiscovery(response) ?: continue
                    val ip = responsePacket.address?.hostAddress ?: continue

                    Log.i(TAG, "Auto-discovered ESP32 Hi-Fi Receiver at IP: $ip")
                    foundIp = ip
                    espHost = ip
                    _status.value = _status.value.copy(
                        host = ip,
                        activeDacMode = discoveredMode,
                        isHardwareVerified = true,
                        statusMessage = "Discovered at $ip (${discoveredMode.label})",
                    )
                    withContext(Dispatchers.Main) {
                        onDiscovered?.invoke(ip)
                    }
                    connect(ip, onResult = { connected, _ ->
                        if (!connected) onFailed?.invoke()
                    })
                }
            } catch (e: Exception) {
                Log.w(TAG, "UDP Auto-Discovery timed out or failed: ${e.message}")
            } finally {
                try {
                    datagramSocket?.close()
                } catch (e: Exception) {}

                if (foundIp == null) {
                    // Try fallback to mDNS if available
                    try {
                        val mdnsAddr = InetAddress.getByName("music-dac.local")
                        val ip = mdnsAddr.hostAddress
                        if (ip != null) {
                            Log.i(TAG, "Resolved mDNS music-dac.local at: $ip")
                            foundIp = ip
                            espHost = ip
                            withContext(Dispatchers.Main) {
                                onDiscovered?.invoke(ip)
                            }
                            connect(ip, onResult = { connected, _ ->
                                if (!connected) onFailed?.invoke()
                            })
                        }
                    } catch (e: Exception) {
                        withContext(Dispatchers.Main) {
                            onFailed?.invoke()
                        }
                    }
                }
            }
        }
    }

    /**
     * Converts decoded Media3 ByteBuffer into 32-bit signed little-endian PCM
     * and writes directly to the ESP32 socket.
     */
    @Synchronized
    fun writePcm(buffer: ByteBuffer, inFormat: SampleFormat, sampleRateHz: Int, playerGain: Float = 1f) {
        if (!isConnected.get()) {
            if (!isConnecting.get()) connect()
            if (!isConnecting.get()) return
        }

        try {
            val view = buffer.duplicate().order(ByteOrder.nativeOrder())
            val remaining = view.remaining()
            if (remaining == 0) return

            val level = volumeLevel.coerceIn(0f, 1f)
            val targetGain = (level * level) * playerGain.coerceIn(0f, 1f) // Quadratic perceptual curve
            val unityGain = targetGain >= 0.9999f && smoothedGain >= 0.9999f
            if (unityGain) smoothedGain = 1.0f

            val frameCount = remaining / inFormat.frameSize(2)
            val expectedBytes = frameCount * 8
            if (expectedBytes <= 0) return

            if (rustNetHandle != 0L && buffer.isDirect) {
                val packed = StashDspNative.esp32NetWritePcmDirect(
                    handle = rustNetHandle,
                    srcBuf = buffer,
                    srcOffset = buffer.position(),
                    srcLen = remaining,
                    formatOrdinal = inFormat.ordinal,
                    sampleRateHz = sampleRateHz,
                    targetGain = targetGain,
                    smoothedGain = smoothedGain,
                    unityGain = unityGain,
                )
                if (packed >= 0L) {
                    smoothedGain = Float.fromBits((packed ushr 32).toInt())
                    if (!StashDspNative.esp32NetIsConnected(rustNetHandle)) {
                        close()
                    }
                    return
                }
            }

            val byteCount: Int
            if (StashDspNative.isLoaded && buffer.isDirect) {
                ensureBuffer(expectedBytes)
                val packed = StashDspNative.esp32PackPcmDirect(
                    srcBuf = buffer,
                    srcOffset = buffer.position(),
                    srcLen = remaining,
                    formatOrdinal = inFormat.ordinal,
                    outBytes = outBytes,
                    targetGain = targetGain,
                    smoothedGain = smoothedGain,
                    unityGain = unityGain,
                )
                if (packed > 0L) {
                    byteCount = (packed and 0xFFFF_FFFFL).toInt()
                    smoothedGain = Float.fromBits((packed ushr 32).toInt())
                } else {
                    return
                }
            } else {
                byteCount = when (inFormat) {
                SampleFormat.INT32 -> {
                    val frameCount = remaining / 8
                    val bc = frameCount * 8
                    if (bc == 0) return
                    ensureBuffer(bc)
                    view.get(outBytes, 0, bc)
                    if (!unityGain) {
                        val alpha = 1.0 - kotlin.math.exp(-1.0 / (sampleRateHz.coerceAtLeast(8000) * 0.010))
                        var g = smoothedGain.toDouble().coerceIn(0.0, 1.0)
                        val target = targetGain.toDouble().coerceIn(0.0, 1.0)
                        var idx = 0
                        for (f in 0 until frameCount) {
                            g += (target - g) * alpha
                            if (kotlin.math.abs(target - g) < 1e-6) g = target
                            for (ch in 0..1) {
                                val raw = (outBytes[idx].toInt() and 0xFF) or
                                    ((outBytes[idx + 1].toInt() and 0xFF) shl 8) or
                                    ((outBytes[idx + 2].toInt() and 0xFF) shl 16) or
                                    (outBytes[idx + 3].toInt() shl 24)
                                val v = kotlin.math.round(raw.toDouble() * g).toLong()
                                    .coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
                                outBytes[idx] = (v and 0xFF).toByte()
                                outBytes[idx + 1] = ((v ushr 8) and 0xFF).toByte()
                                outBytes[idx + 2] = ((v ushr 16) and 0xFF).toByte()
                                outBytes[idx + 3] = ((v ushr 24) and 0xFF).toByte()
                                idx += 4
                            }
                        }
                        smoothedGain = g.toFloat()
                    }
                    bc
                }
                SampleFormat.FLOAT -> {
                    val frameCount = remaining / 8
                    val sampleCount = frameCount * 2
                    val bc = sampleCount * 4
                    if (bc == 0) return
                    ensureBuffer(bc)
                    val floats = view.asFloatBuffer()
                    val maxGain = if (unityGain) 1.0 else kotlin.math.max(smoothedGain.toDouble().coerceIn(0.0, 1.0), targetGain.toDouble().coerceIn(0.0, 1.0))
                    var needsKnee = false
                    for (i in 0 until sampleCount) {
                        val raw = floats.get(i).let { if (it.isFinite()) it.toDouble() else 0.0 }
                        if (kotlin.math.abs(raw * maxGain) > 1.0) {
                            needsKnee = true
                            break
                        }
                    }
                    val alpha = 1.0 - kotlin.math.exp(-1.0 / (sampleRateHz.coerceAtLeast(8000) * 0.010))
                    var g = smoothedGain.toDouble().coerceIn(0.0, 1.0)
                    val target = targetGain.toDouble().coerceIn(0.0, 1.0)
                    var outIdx = 0
                    for (f in 0 until frameCount) {
                        val gain = if (unityGain) 1.0 else {
                            g += (target - g) * alpha
                            if (kotlin.math.abs(target - g) < 1e-6) g = target
                            g
                        }
                        for (ch in 0..1) {
                            val raw = floats.get(f * 2 + ch).let { if (it.isFinite()) it.toDouble() else 0.0 }
                            var x = raw * gain
                            if (needsKnee) {
                                val ax = kotlin.math.abs(x)
                                if (ax > 0.96) {
                                    val over = ax - 0.96
                                    x = kotlin.math.sign(x) * (0.96 + 0.04 * (over / (0.04 + over)))
                                }
                            }
                            val v = kotlin.math.round(x * 2147483648.0).toLong()
                                .coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
                            outBytes[outIdx++] = (v and 0xFF).toByte()
                            outBytes[outIdx++] = ((v ushr 8) and 0xFF).toByte()
                            outBytes[outIdx++] = ((v ushr 16) and 0xFF).toByte()
                            outBytes[outIdx++] = ((v ushr 24) and 0xFF).toByte()
                        }
                    }
                    if (!unityGain) smoothedGain = g.toFloat()
                    bc
                }
                SampleFormat.INT24 -> {
                    val frameCount = remaining / 6
                    val sampleCount = frameCount * 2
                    val bc = sampleCount * 4
                    if (bc == 0) return
                    ensureBuffer(bc)
                    var pos = view.position()
                    val alpha = 1.0 - kotlin.math.exp(-1.0 / (sampleRateHz.coerceAtLeast(8000) * 0.010))
                    var g = smoothedGain.toDouble().coerceIn(0.0, 1.0)
                    val target = targetGain.toDouble().coerceIn(0.0, 1.0)
                    var outIdx = 0
                    for (f in 0 until frameCount) {
                        if (!unityGain) {
                            g += (target - g) * alpha
                            if (kotlin.math.abs(target - g) < 1e-6) g = target
                        }
                        for (ch in 0..1) {
                            if (unityGain) {
                                outBytes[outIdx++] = 0.toByte()
                                outBytes[outIdx++] = view.get(pos)
                                outBytes[outIdx++] = view.get(pos + 1)
                                outBytes[outIdx++] = view.get(pos + 2)
                            } else {
                                val raw = ((view.get(pos).toInt() and 0xFF) shl 8) or
                                    ((view.get(pos + 1).toInt() and 0xFF) shl 16) or
                                    (view.get(pos + 2).toInt() shl 24)
                                val v = kotlin.math.round(raw.toDouble() * g).toLong()
                                    .coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
                                outBytes[outIdx++] = (v and 0xFF).toByte()
                                outBytes[outIdx++] = ((v ushr 8) and 0xFF).toByte()
                                outBytes[outIdx++] = ((v ushr 16) and 0xFF).toByte()
                                outBytes[outIdx++] = ((v ushr 24) and 0xFF).toByte()
                            }
                            pos += 3
                        }
                    }
                    if (!unityGain) smoothedGain = g.toFloat()
                    bc
                }
                SampleFormat.INT16 -> {
                    val frameCount = remaining / 4
                    val sampleCount = frameCount * 2
                    val bc = sampleCount * 4
                    if (bc == 0) return
                    ensureBuffer(bc)
                    val shorts = view.asShortBuffer()
                    val alpha = 1.0 - kotlin.math.exp(-1.0 / (sampleRateHz.coerceAtLeast(8000) * 0.010))
                    var g = smoothedGain.toDouble().coerceIn(0.0, 1.0)
                    val target = targetGain.toDouble().coerceIn(0.0, 1.0)
                    var outIdx = 0
                    for (f in 0 until frameCount) {
                        if (!unityGain) {
                            g += (target - g) * alpha
                            if (kotlin.math.abs(target - g) < 1e-6) g = target
                        }
                        for (ch in 0..1) {
                            val raw = shorts.get(f * 2 + ch).toInt() shl 16
                            val v = if (unityGain) {
                                raw
                            } else {
                                kotlin.math.round(raw.toDouble() * g).toLong()
                                    .coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
                            }
                            outBytes[outIdx++] = (v and 0xFF).toByte()
                            outBytes[outIdx++] = ((v ushr 8) and 0xFF).toByte()
                            outBytes[outIdx++] = ((v ushr 16) and 0xFF).toByte()
                            outBytes[outIdx++] = ((v ushr 24) and 0xFF).toByte()
                        }
                    }
                    if (!unityGain) smoothedGain = g.toFloat()
                    bc
                }
            }
            }

            // Hand off chunk to transmission queue with bounded wait (no frame drops)
            val chunk = ByteArray(byteCount)
            System.arraycopy(outBytes, 0, chunk, 0, byteCount)
            val queued = AudioChunk(chunk, sampleRateHz)
            if (!sendQueue.offer(queued, 150, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                Log.w(TAG, "sendQueue saturated; pace backpressure applied")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Socket write error: ${e.message}. Reconnecting...")
            close()
        }
    }

    private fun ensureBuffer(required: Int) {
        if (outBytes.size < required) {
            outBytes = ByteArray(required)
        }
    }

    fun clearPendingAudio() {
        if (rustNetHandle != 0L) {
            StashDspNative.esp32NetClearPending(rustNetHandle)
            return
        }
        sendQueue.clear()
        scope.launch {
            runCatching {
                requestUdpCommand(espHost, "FLUSH", timeoutMs = 300)
            }
        }
    }

    fun close() = closeConnection()

    private fun isCurrentConnection(generation: Long, os: OutputStream): Boolean =
        synchronized(connectionLock) {
            connectionGeneration == generation && outputStream === os && isConnected.get()
        }

    private fun closeConnection(
        expectedGeneration: Long? = null,
        expectedOutput: OutputStream? = null,
        message: String = "Disconnected",
    ) {
        val oldResources = synchronized(connectionLock) {
            if (expectedGeneration != null && connectionGeneration != expectedGeneration) return
            if (expectedOutput != null && outputStream !== expectedOutput) return

            connectionGeneration++
            isConnected.set(false)
            isConnecting.set(false)
            val oldThread = senderThread
            val oldOutput = outputStream
            val oldSocket = socket
            senderThread = null
            outputStream = null
            socket = null
            sendQueue.clear()
            _status.value = _status.value.copy(
                isConnected = false,
                isConnecting = false,
                isHardwareVerified = false,
                sampleRateHz = null,
                latencyMs = null,
                rssiDbm = null,
                bufferPct = null,
                statusMessage = message,
            )
            Triple(oldThread, oldOutput, oldSocket)
        }

        oldResources.first?.interrupt()
        if (rustNetHandle != 0L) {
            StashDspNative.esp32NetDisconnect(rustNetHandle)
        }
        try { oldResources.second?.close() } catch (_: Exception) {}
        try { oldResources.third?.close() } catch (_: Exception) {}
    }

}

internal object Esp32WireProtocol {
    data class DeviceStatus(
        val mode: Esp32SocketStreamer.DacMode,
        val sampleRateHz: Int?,
        val rssiDbm: Int?,
        val bufferPct: String?,
    )

    private val modePattern = Regex("(?:^|[:,\\s])MODE:([12])(?:[,\\s]|$)")
    private val ratePattern = Regex("(?:^|,)RATE:(\\d+)(?:,|$)")
    private val rssiPattern = Regex("(?:^|,)RSSI:(-?\\d+)(?:,|$)")
    private val bufferPattern = Regex("(?:^|,)BUFFER:(100|[0-9]?[0-9])%(?:,|$)")

    fun modeCommand(modeCode: Byte): String = "MODE:${modeCode.toInt()}"

    fun sampleRateCommand(sampleRateHz: Int): String = "RATE:$sampleRateHz"

    fun isModeAcknowledgement(reply: String, expectedMode: Byte): Boolean =
        reply.trim() == "MODE_ACK:${expectedMode.toInt()}"

    fun isSampleRateAcknowledgement(reply: String, expectedRateHz: Int): Boolean =
        reply.trim() == "RATE_ACK:$expectedRateHz"

    fun parseDiscovery(reply: String): Esp32SocketStreamer.DacMode? {
        if (!reply.startsWith("HIFI_DAC_HERE")) return null
        return modePattern.find(reply)?.groupValues?.getOrNull(1)?.toIntOrNull()?.toMode()
    }

    fun parseGreeting(reply: String): Esp32SocketStreamer.DacMode? {
        if (!reply.startsWith("HIFI_CONNECTED")) return null
        return modePattern.find(reply)?.groupValues?.getOrNull(1)?.toIntOrNull()?.toMode()
    }

    fun parseStatus(reply: String): DeviceStatus? {
        if (!reply.startsWith("HIFI_STATUS:")) return null
        val mode = modePattern.find(reply)?.groupValues?.getOrNull(1)?.toIntOrNull()?.toMode() ?: return null
        val sampleRateHz = ratePattern.find(reply)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (reply.contains("RATE:") && sampleRateHz == null) return null
        val rssiDbm = rssiPattern.find(reply)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (reply.contains("RSSI:") && rssiDbm == null) return null
        val bufferPct = bufferPattern.find(reply)?.groupValues?.getOrNull(1)?.let { "$it%" }
        if (reply.contains("BUFFER:") && bufferPct == null) return null

        return DeviceStatus(mode, sampleRateHz, rssiDbm, bufferPct)
    }

    private fun Int.toMode(): Esp32SocketStreamer.DacMode? = when (this) {
        1 -> Esp32SocketStreamer.DacMode.PCM5102A
        2 -> Esp32SocketStreamer.DacMode.INTERNAL_DAC
        else -> null
    }
}
