package io.winping.desktop

import io.winping.core.AesGcmSealer
import io.winping.core.Envelope
import io.winping.core.ProtocolDefaults
import io.winping.data.JvmTextFile
import io.winping.desktop.discovery.UdpBeacon
import io.winping.desktop.sink.ClipboardSink
import io.winping.desktop.sink.CompositeSink
import io.winping.desktop.sink.DuplicateGuardSink
import io.winping.desktop.sink.HistorySink
import io.winping.desktop.sink.LandResult
import io.winping.desktop.sink.Sink
import io.winping.desktop.transport.BridgeServer
import io.winping.desktop.ui.Strings
import io.winping.desktop.ui.UiState
import io.winping.protocol.Beacon
import java.io.File
import java.net.InetSocketAddress
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.StandardOpenOption
import java.security.SecureRandom

/** 桌面端配置项，来自命令行/环境变量；协议级默认值统一取 [ProtocolDefaults]。 */
data class Config(
    val listenHost: String = DEFAULT_HOST,
    val listenPort: Int = ProtocolDefaults.PORT,
    val path: String = ProtocolDefaults.PATH,
    val pairingKey: String,
    val clipboardMode: String = ClipboardSink.MODE_CODE,
    val historyPath: String = defaultHistoryPath(),
    val historyLimit: Int = HistorySink.DEFAULT_LIMIT,
    /**
     * UDP 发现信标，`-beacon false` 关闭（见审查 R-10 / R-37）。
     * 载荷里的 `host` 只是参考值（默认绑 `0.0.0.0` 通配地址），接收方一律以数据报源地址为准。
     */
    val enableBeacon: Boolean = true,
    val beaconPort: Int = ProtocolDefaults.BEACON_PORT,
    val beaconIntervalMs: Long = ProtocolDefaults.BEACON_INTERVAL_MS,
) {
    companion object {
        /** 绑定所有网卡。收窄到单个网卡可以进一步降低暴露面。 */
        const val DEFAULT_HOST = "0.0.0.0"

        /** 密钥文件与历史同目录，双击启动时找不到就现生成一份。 */
        private const val KEY_FILE = "pairing-key.txt"
        private const val KEY_LENGTH = 8

        /** 单实例锁文件，与密钥/历史同目录。 */
        private const val LOCK_FILE = "instance.lock"

        /** 托盘常驻开关的落盘文件，与密钥同目录；读不出按「开」。 */
        private const val TRAY_RESIDENT_FILE = "tray-resident.txt"

        /** 监听端口的落盘文件，与密钥同目录；界面改端口后写这里，下次启动沿用。 */
        private const val PORT_FILE = "port.txt"

        private val PORT_RANGE = 1..65535

        /** 密钥字符集剔除 `0/O/1/I/L`：密钥要靠肉眼照抄到手机端，易混字符会让配对失败被误判成链路问题。 */
        private const val KEY_ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"

        fun defaultHistoryPath(): String {
            val home = System.getProperty("user.home") ?: "."
            return File(home, "${ProtocolDefaults.APP_DIR}${File.separator}${ProtocolDefaults.HISTORY_FILE}").path
        }

        fun defaultKeyPath(): String {
            val home = System.getProperty("user.home") ?: "."
            return File(home, "${ProtocolDefaults.APP_DIR}${File.separator}${KEY_FILE}").path
        }

        fun defaultLockPath(): String {
            val home = System.getProperty("user.home") ?: "."
            return File(home, "${ProtocolDefaults.APP_DIR}${File.separator}${LOCK_FILE}").path
        }

        fun defaultTrayResidentPath(): String {
            val home = System.getProperty("user.home") ?: "."
            return File(home, "${ProtocolDefaults.APP_DIR}${File.separator}${TRAY_RESIDENT_FILE}").path
        }

        fun defaultPortPath(): String {
            val home = System.getProperty("user.home") ?: "."
            return File(home, "${ProtocolDefaults.APP_DIR}${File.separator}${PORT_FILE}").path
        }

        /** 读取上次保存的端口；文件不存在/内容非法时返回 null，由调用方回退默认端口。 */
        fun loadPort(path: String = defaultPortPath()): Int? = File(path).takeIf { it.isFile }
            ?.let { runCatching { it.readText() }.getOrNull() }
            ?.trim()
            ?.toIntOrNull()
            ?.takeIf { it in PORT_RANGE }

        /** 尽力落盘、失败不报错，与密钥落盘同口径。 */
        fun savePort(port: Int, path: String = defaultPortPath()) {
            if (port !in PORT_RANGE) return
            runCatching {
                File(path).parentFile?.mkdirs()
                File(path).writeText(port.toString())
            }
        }

        /** 托盘常驻偏好：默认开（关窗隐藏到托盘）；文件不存在/读不出也按默认。 */
        fun loadTrayResident(path: String = defaultTrayResidentPath()): Boolean =
            File(path).takeIf { it.isFile }
                ?.let { runCatching { it.readText() }.getOrNull() }
                ?.trim()
                ?.let { it != "false" }
                ?: true

        /** 尽力落盘、失败不报错，与密钥落盘同口径。 */
        fun saveTrayResident(enabled: Boolean, path: String = defaultTrayResidentPath()) {
            runCatching {
                File(path).parentFile?.mkdirs()
                File(path).writeText(enabled.toString())
            }
        }

        /**
         * 解析本次生效的配对密钥，并**统一落盘**形成单一真源。
         * 显式给的也必须落盘：否则「先带 -key 调试、之后改双击」会拿到另一把随机密钥，手机端必须重配（进度 10-20 §九#6）。
         */
        fun resolvePairingKey(explicit: String?, path: String = defaultKeyPath()): String {
            if (explicit.isNullOrBlank()) return loadOrCreatePairingKey(path)

            if (readPersistedKey(path) != explicit) persistKey(path, explicit)
            return explicit
        }

        /** 取配对密钥的兜底（命令行/环境变量都没给）：首次生成随机密钥并落盘，之后复用同一份。 */
        fun loadOrCreatePairingKey(path: String = defaultKeyPath()): String {
            readPersistedKey(path)?.let { return it }

            val generated = generatePairingKey()
            persistKey(path, generated)
            return generated
        }

        /** 读取已落盘密钥；文件不存在或读不出内容时返回 null。 */
        private fun readPersistedKey(path: String): String? = File(path).takeIf { it.isFile }
            ?.let { runCatching { it.readText() }.getOrNull() }
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

        /** 尽力落盘、失败不报错：安全软件/沙箱可能拦写 `%USERPROFILE%\.winping\`，不能因此让窗口开不出来。 */
        private fun persistKey(path: String, key: String) {
            runCatching {
                File(path).parentFile?.mkdirs()
                File(path).writeText(key)
            }
        }

        private fun generatePairingKey(): String {
            val random = SecureRandom()
            return buildString(KEY_LENGTH) {
                repeat(KEY_LENGTH) { append(KEY_ALPHABET[random.nextInt(KEY_ALPHABET.length)]) }
            }
        }

        /** 生成一把新密钥并**立即落盘**（界面「刷新密钥」用），落盘复用 [resolvePairingKey] 保证单一真源。 */
        fun newPairingKey(): String = resolvePairingKey(explicit = generatePairingKey())
    }
}

/**
 * 桌面端组装根 —— 唯一一处把端口和适配器接起来的地方。
 * [onLanded] 每成功落地一条回调一次（带 seq），界面据此立刻刷新并弹托盘提示，不等轮询。
 */
class DesktopApp(
    private val cfg: Config,
    private val log: (String) -> Unit = {},
    private val onLanded: (seq: Long) -> Unit = {},
) {

    private val history = HistorySink(JvmTextFile(cfg.historyPath), cfg.historyLimit)

    /** 界面「点击历史条目重新复制」用的剪贴板适配器，模式与自动落地一致。 */
    private val clipboard = ClipboardSink(cfg.clipboardMode)

    /**
     * 落地链：**幂等闸门 → 剪贴板 + 历史**。
     * 闸门必须在最外层且用历史预热，顺序不能反（ARCHITECTURE §3.1）：否则 ACK 丢失的重发会重复写剪贴板/历史。
     */
    private val guarded = DuplicateGuardSink(
        delegate = CompositeSink(
            sinks = listOf(
                clipboard,
                history,
            ),
            log = log,
        ),
        seenIds = history.entries().map { it.id },
        log = log,
    )

    /** [guarded] 外包一层只为在落地成功时喊一声 [onLanded]，业务仍全在闸门里面。 */
    private val sink = object : Sink by guarded {
        override fun deliver(envelope: Envelope): LandResult = guarded.deliver(envelope).also { result ->
            if (result.ok) onLanded(envelope.seq)
        }
    }

    /** 当前生效的配对密钥，可被界面「刷新密钥」运行中更换（换掉同时落盘，重启后仍生效）。 */
    @Volatile
    private var pairingKey: String = cfg.pairingKey

    /** 当次监听端口，界面可运行中更换；换完立即落盘，下次启动沿用。 */
    @Volatile
    private var listenPort: Int = cfg.listenPort

    /** 当前 WS 服务实例；改端口时整体换新，不在原实例上重置。 */
    @Volatile
    private var server: BridgeServer = createServer(listenPort)

    /** WS 线程要读写间隔，主线程创建，故需 volatile 保证可见性。 */
    @Volatile
    private var beacon: UdpBeacon? = null

    /** 低占用模式是否生效（对端已离开局域网）。 */
    @Volatile
    private var lowPower = false

    private var lowPowerGrace: Thread? = null

    /** 低占用的进出判定要原子，否则判断与切换之间被连线事件插队。 */
    private val powerLock = Any()

    private fun createServer(port: Int): BridgeServer = BridgeServer(
        bindAddress = InetSocketAddress(cfg.listenHost, port),
        path = cfg.path,
        pairingKey = pairingKey,
        sealer = AesGcmSealer(pairingKey),
        sink = sink,
        log = log,
        onPeerPresenceChanged = ::onPeerPresenceChanged,
    )

    /** 界面「刷新密钥」：生成新密钥 → 落盘 → 对后续握手即时生效。返回新密钥供界面展示。 */
    fun refreshPairingKey(): String {
        val newKey = Config.newPairingKey()
        // 鉴权摘要与解封密钥用同一把、原子一起换：新密钥握手一通过，密文也得立刻能解。
        server.updatePairingKey(newKey, AesGcmSealer(newKey))
        pairingKey = newKey
        log("transport/lan: pairing key refreshed (restart 后仍生效)")
        return newKey
    }

    /**
     * 界面「修改端口」：先在新端口起服务，就绪后才停旧端口并落盘。
     * 失败时旧监听保持原样（手机端不受影响），原因交给界面提示。
     */
    fun changePort(newPort: Int): StartOutcome {
        if (newPort == listenPort) return StartOutcome.Ready

        val candidate = createServer(newPort)
        candidate.start()
        val failure = candidate.awaitReady(BIND_TIMEOUT_MS)
        if (failure != null) {
            runCatching { candidate.stop(STOP_TIMEOUT_MS) }
            return StartOutcome.BindFailed(failure.message ?: failure::class.simpleName ?: "bind failed")
        }

        val old = server
        server = candidate
        listenPort = newPort
        Config.savePort(newPort)
        restartBeacon()
        // 旧端口的手机连接会被断开；手机端地址需同步改（或重新自动发现）。
        runCatching { old.stop(STOP_TIMEOUT_MS) }
        log("transport/lan: listening port changed to $newPort（手机端地址需同步修改）")
        return StartOutcome.Ready
    }

    /** 信标载荷在创建时固定，换端口必须整体重建，不能只改间隔。 */
    private fun restartBeacon() {
        beacon?.stop()
        beacon = if (cfg.enableBeacon) {
            UdpBeacon(
                port = cfg.beaconPort,
                payload = beaconPayload(),
                everyMs = if (lowPower) LOW_POWER_BEACON_MS else cfg.beaconIntervalMs,
                log = log,
            ).also { it.start() }
        } else {
            null
        }
    }

    /** 界面「清空历史」：落盘与内存一起清；幂等闸门保留已见 id，旧消息重发仍不会重复落地。 */
    fun clearHistory(): Boolean = history.clear().also { ok ->
        log(if (ok) "sink/history: cleared" else "sink/history: clear failed")
    }

    /** 界面点历史条目：把这条重新写回剪贴板（剪贴板被别处覆盖后的兜底）。 */
    fun copyToClipboard(envelope: Envelope): Boolean = clipboard.deliver(envelope).ok

    @Volatile
    private var startedAt: Long = 0L

    /**
     * 启动监听与信标。**绑定失败必须让上层看见**：`WebSocketServer.start()` 只在 onError 回调、
     * 不主动报错，吞掉会得到「窗口开着却永远不监听」的实例（进度 10-20 A.1）。
     */
    fun start(): StartOutcome {
        server.start()
        val failure = server.awaitReady(BIND_TIMEOUT_MS)
        if (failure != null) {
            return StartOutcome.BindFailed(failure.message ?: failure::class.simpleName ?: "bind failed")
        }

        startedAt = System.currentTimeMillis()

        if (cfg.enableBeacon) {
            beacon = UdpBeacon(
                port = cfg.beaconPort,
                payload = beaconPayload(),
                everyMs = cfg.beaconIntervalMs,
                log = log,
            ).also { it.start() }
        }
        return StartOutcome.Ready
    }

    fun stop() {
        beacon?.stop()
        lowPowerGrace?.interrupt()
        lowPowerGrace = null
        runCatching { server.stop(STOP_TIMEOUT_MS) }
    }

    /** 手机进出局域网：离开延迟降耗（避抖动），回来立即恢复。 */
    private fun onPeerPresenceChanged(present: Boolean) {
        if (present) {
            lowPowerGrace?.interrupt()
            lowPowerGrace = null
            leaveLowPower()
        } else {
            scheduleLowPower()
        }
    }

    private fun scheduleLowPower() {
        lowPowerGrace?.interrupt()
        lowPowerGrace = Thread({
            try {
                Thread.sleep(LOW_POWER_GRACE_MS)
            } catch (_: InterruptedException) {
                return@Thread
            }
            if (!server.hasAuthedPeer()) enterLowPower()
        }, "winping-lowpower").apply {
            isDaemon = true
            start()
        }
    }

    private fun enterLowPower() {
        synchronized(powerLock) {
            // 宽限期结束时可能刚连回来：再确认一次，否则会带着在线的对端把信标调慢。
            if (lowPower || server.hasAuthedPeer()) return
            lowPower = true
            log("power: 对端已离开局域网，进入低占用模式（信标放缓）")
            beacon?.setIntervalMs(LOW_POWER_BEACON_MS)
            System.gc()
        }
    }

    private fun leaveLowPower() {
        synchronized(powerLock) {
            if (!lowPower) return
            lowPower = false
            log("power: 对端回到局域网，退出低占用模式")
            beacon?.setIntervalMs(cfg.beaconIntervalMs)
        }
    }

    /** 供 UI 轮询的只读快照。 */
    fun snapshot(): UiState = UiState(
        status = status(),
        listen = listenLabel(),
        port = listenPort,
        pairingKey = pairingKey,
        entries = history.entries().take(HISTORY_PREVIEW),
    )

    private fun status(): String {
        if (startedAt == 0L) return Strings.STATUS_NOT_STARTED
        val elapsedSeconds = (System.currentTimeMillis() - startedAt) / 1000
        return Strings.running(listenLabel(), elapsedSeconds)
    }

    private fun listenLabel(): String = "${cfg.listenHost}:$listenPort${cfg.path}"

    /** 信标只带定位所需的最少信息，不带短信内容。必须走 [Beacon] 序列化：手工拼 JSON 遇引号会产出畸形载荷。 */
    private fun beaconPayload(): String = Beacon.encode(
        Beacon(
            app = ProtocolDefaults.APP_ID,
            host = cfg.listenHost,
            port = listenPort,
            path = cfg.path,
        ),
    )

    private companion object {
        const val STOP_TIMEOUT_MS = 2_000

        /** 等待监听就绪的上限，只是「卡死」兜底；须留足余量，否则慢启动会被误判成绑定失败。 */
        const val BIND_TIMEOUT_MS = 10_000L

        const val HISTORY_PREVIEW = 50

        /** 对端离开后延迟多久才进低占用，压住短暂断线抖动。 */
        const val LOW_POWER_GRACE_MS = 60_000L

        /** 低占用期的信标间隔：拉长到 30s，仍可被偶尔回网的对端重新发现，只是慢一点。 */
        const val LOW_POWER_BEACON_MS = 30_000L
    }
}

/** 启动结果：已监听，或绑定失败（含端口被占用）。 */
sealed interface StartOutcome {
    data object Ready : StartOutcome
    data class BindFailed(val reason: String) : StartOutcome
}

/**
 * 进程级单实例锁（独占文件锁）。进程退出时系统自动释放，无需清理文件；
 * 锁文件不可用时由上层兜底，端口绑定本身是第二道防线。
 */
class InstanceLock private constructor(
    private val channel: FileChannel,
    private val lock: FileLock,
) {
    fun release() {
        runCatching { lock.release() }
        runCatching { channel.close() }
    }

    companion object {
        /** 返回已持有的锁；**null 表示另一个实例已持有**；异常表示锁文件不可用。 */
        fun acquire(path: String): InstanceLock? {
            val file = File(path)
            file.parentFile?.let { runCatching { it.mkdirs() } }
            val channel = FileChannel.open(
                file.toPath(),
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
            )
            val lock = channel.tryLock() ?: run {
                channel.close()
                return null
            }
            return InstanceLock(channel, lock)
        }
    }
}
