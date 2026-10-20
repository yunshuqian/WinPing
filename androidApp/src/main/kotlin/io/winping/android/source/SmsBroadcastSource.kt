package io.winping.android.source

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.provider.Telephony
import io.winping.core.RawSms
import io.winping.core.SmsSource

/** 入站适配器之一：把系统 `SMS_RECEIVED` 广播翻译成 [RawSms]；判重/提取/入队都在 core。 */
class SmsBroadcastSource(private val context: Context) : SmsSource {

    override val name: String = "sms-broadcast"

    private var receiver: BroadcastReceiver? = null

    override fun start(onMessage: (RawSms) -> Unit) {
        if (receiver != null) return

        val registered = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
                val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent).orEmpty()
                if (parts.isEmpty()) return

                val from = parts.first().displayOriginatingAddress.orEmpty()
                val body = parts.joinToString(separator = "") { it.messageBody.orEmpty() }
                if (body.isEmpty()) return

                onMessage(
                    RawSms(
                        from = from,
                        body = body,
                        receivedAt = System.currentTimeMillis(),
                    ),
                )
            }
        }

        val filter = IntentFilter(Telephony.Sms.Intents.SMS_RECEIVED_ACTION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(registered, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(registered, filter)
        }
        receiver = registered
    }

    override fun stop() {
        receiver?.let { runCatching { context.unregisterReceiver(it) } }
        receiver = null
    }
}
