package io.winping.core

/** 两端共享的协议级常量，只此一份。 */
object ProtocolDefaults {

    /** UDP 发现信标端口。 */
    const val BEACON_PORT = 8871

    /** 手机端待发队列文件名。 */
    const val OUTBOX_FILE = "outbox.jsonl"

    /** 手机端 seq 高水位文件名。刻意与 [OUTBOX_FILE] 分开：队列清空后高水位仍须保留。 */
    const val OUTBOX_SEQ_FILE = "outbox.seq"

    /** 信标载荷里的应用标识。 */
    const val APP_ID = "winping"

    const val LOG_TAG = "WinPing"
}
