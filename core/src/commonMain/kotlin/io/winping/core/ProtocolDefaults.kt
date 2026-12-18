package io.winping.core

/** 两端共享的协议级常量，只此一份。 */
object ProtocolDefaults {

    const val BEACON_PORT = 8871

    const val OUTBOX_FILE = "outbox.jsonl"

    /** 手机端 seq 高水位文件名。刻意与 [OUTBOX_FILE] 分开：队列清空后高水位仍须保留。 */
    const val OUTBOX_SEQ_FILE = "outbox.seq"

    /** 判重与永久失败状态，仍只存应用私有目录。 */
    const val SYNC_STATE_FILE = "sync-state.json"

    const val APP_ID = "winping"

    const val LOG_TAG = "WinPing"
}
