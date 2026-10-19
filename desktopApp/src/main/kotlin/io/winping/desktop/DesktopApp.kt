package io.winping.desktop

import io.winping.core.ProtocolDefaults
import io.winping.data.JvmTextFile
import io.winping.desktop.discovery.UdpBeacon
import io.winping.desktop.sink.ClipboardSink
import io.winping.desktop.sink.CompositeSink
import io.winping.desktop.sink.HistorySink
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

/**
 * 桌面端的全部配置项，来自命令行参数或环境变量。
 *
 * 协议级默认值（端口、路径、目录名）统一从 [ProtocolDefaults] 取，
 * 与 Android 端共用一份，不在这里重复硬编码。
 */
data class Config(
    val listenHost: String = DEFAULT_HOST,
    val listenPort: Int = ProtocolDefaults.PORT,
    val path: String = ProtocolDefaults.PATH,
    val pairingKey: String,
    val clipboardMode: String = ClipboardSink.MODE_CODE,
    val historyPath: String = defaultHistoryPath(),
    val historyLimit: Int = HistorySink.DEFAULT_LIMIT,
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

        /**
         * 密钥字符集刻意剔除 `0/O/1/I/L` —— 密钥要靠用户肉眼照抄到手机端，
         * 易混字符会让「配对失败」被误判成链路问题。
         */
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

        /**
         * 取配对密钥：命令行与环境变量都没给时的兜底，保证双击即可运行。
         *
         * 首次运行生成随机密钥并落盘，之后复用同一份 —— 手机端只需配一次。
         * 落盘失败不回退成报错：宁可这次不持久化，也要让窗口开出来。
         */
        fun loadOrCreatePairingKey(path: String = defaultKeyPath()): String {
            val file = File(path)
            val existing = file.takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }
            existing?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }

            val generated = generatePairingKey()
            runCatching {
                file.parentFile?.mkdirs()
                file.writeText(generated)
            }
            return generated
        }

        private fun generatePairingKey(): String {
            val random = SecureRandom()
            return buildString(KEY_LENGTH) {
                repeat(KEY_LENGTH) { append(KEY_ALPHABET[random.nextInt(KEY_ALPHABET.length)]) }
            }
        }
    }
}

/**
 * 桌面端组装根 —— 唯一一处把端口和适配器接起来的地方。
 *
 * 换落地方式、换传输、加发现机制，都只动这里，[io.winping.desktop.sink] 与
 * [io.winping.desktop.transport] 保持不变。
 */
class DesktopApp(private val cfg: Config, private val log: (String) -> Unit = {}) {

    private val history = HistorySink(JvmTextFile(cfg.historyPath), cfg.historyLimit)

    private val sink = CompositeSink(
        sinks = listOf(
            ClipboardSink(cfg.clipboardMode),
            history,
        ),
        log = log,
    )

    private val server = BridgeServer(
        bindAddress = InetSocketAddress(cfg.listenHost, cfg.listenPort),
        path = cfg.path,
        pairingKey = cfg.pairingKey,
        sink = sink,
        log = log,
    )

    private var beacon: UdpBeacon? = null

    @Volatile
    private var startedAt: Long = 0L

    /**
     * 启动监听与信标。返回启动结果 —— **绑定失败必须让上层看见**：
     * `WebSocketServer.start()` 只会在 onError 里回调，不主动报错，
     * 若这里吞掉，用户会得到一个「窗口开着却永远不监听」的实例（进度 10-20 A.1）。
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
        runCatching { server.stop(STOP_TIMEOUT_MS) }
    }

    /** 供 UI 轮询的只读快照。 */
    fun snapshot(): UiState = UiState(
        status = status(),
        listen = listenLabel(),
        pairingKey = cfg.pairingKey,
        entries = history.entries().take(HISTORY_PREVIEW),
    )

    private fun status(): String {
        if (startedAt == 0L) return Strings.STATUS_NOT_STARTED
        val elapsedSeconds = (System.currentTimeMillis() - startedAt) / 1000
        return Strings.running(listenLabel(), elapsedSeconds)
    }

    private fun listenLabel(): String = "${cfg.listenHost}:${cfg.listenPort}${cfg.path}"

    /**
     * 信标只带定位所需的最少信息，不带任何短信内容。
     *
     * 走 [Beacon] 序列化而不是字符串拼接 —— path 或主机名里出现引号时，
     * 拼接会产出畸形 JSON，接收端解析失败且很难排查。
     */
    private fun beaconPayload(): String = Beacon.encode(
        Beacon(
            app = ProtocolDefaults.APP_ID,
            host = cfg.listenHost,
            port = cfg.listenPort,
            path = cfg.path,
        )
    )

    private companion object {
        const val STOP_TIMEOUT_MS = 2_000

        /**
         * 等待监听就绪的上限。正常路径下 onStart / onError 都是毫秒级返回，
         * 这个值只是「卡死」兜底 —— 必须留足余量，否则慢启动会被误判成绑定失败而拒启动。
         */
        const val BIND_TIMEOUT_MS = 10_000L

        const val HISTORY_PREVIEW = 50
    }
}

/** 启动结果：已监听，或绑定失败（含端口被占用）。 */
sealed interface StartOutcome {
    data object Ready : StartOutcome
    data class BindFailed(val reason: String) : StartOutcome
}

/**
 * 进程级单实例锁：用独占文件锁实现，第二个实例拿不到锁。
 *
 * 锁与密钥/历史同目录；进程退出时系统会自动释放，所以不需要显式清理文件。
 * 锁文件不可用时由上层决定如何兜底（端口绑定本身是第二道防线）。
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
