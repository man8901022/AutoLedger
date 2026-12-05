package com.wucon.autoledger.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.util.Log
import com.wucon.autoledger.data.BillEntity
import com.wucon.autoledger.data.LedgerRepository
import com.wucon.autoledger.parser.BankSmsParser
import com.wucon.autoledger.parser.DedupUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * 短信监听接收器（需 RECEIVE_SMS 运行时权限）。
 *
 * 拦截新短信 -> 银行短信模板正则解析 -> 指纹去重 -> 入库。
 * 使用 goAsync 保证异步入库在广播生命周期内完成。
 */
class SmsReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return

        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        val appContext = context.applicationContext
        val pending = goAsync()

        CoroutineScope(Dispatchers.IO).launch {
            try {
                for (msg in messages) {
                    val sender = msg.originatingAddress ?: continue
                    val body = msg.messageBody ?: continue

                    val parsed = BankSmsParser.parse(sender, body, msg.timestampMillis)
                        ?: continue

                    val bill = BillEntity(
                        fingerprint = DedupUtil.fingerprint(
                            parsed.channel, parsed.direction, parsed.amount, parsed.occurredAt
                        ),
                        channel = parsed.channel,
                        direction = parsed.direction.name,
                        amount = parsed.amount,
                        category = parsed.category,
                        merchant = parsed.merchant,
                        itemName = parsed.itemName,
                        cardTail = parsed.cardTail,
                        remark = null,
                        rawText = parsed.rawText,
                        occurredAt = parsed.occurredAt,
                        createdAt = System.currentTimeMillis(),
                        confirmed = parsed.confirmed
                    )
                    val rowId = LedgerRepository.billDao(appContext).insertIgnore(bill)
                    if (rowId != -1L) {
                        Log.d(TAG, "银行卡短信入账: 尾号${parsed.cardTail} ${parsed.direction} ${parsed.amount}")
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private const val TAG = "AutoLedger"
    }
}
