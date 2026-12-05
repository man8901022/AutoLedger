package com.wucon.autoledger.service

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.wucon.autoledger.parser.BillIngester
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

/**
 * 通知监听服务（需用户在系统设置授予「通知使用权」）。
 *
 * 处理链路：目标包名过滤 → 模板/正则解析 → 指纹去重 → 幂等入库。
 * 断线补扫：服务连接时回溯最近 10 分钟的活跃通知，
 * 兜底"支付瞬间服务未绑定 / 微信前台不发通知、退出后才补发"造成的错过。
 */
class LedgerNotificationListener : NotificationListenerService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 目标渠道包名：微信 / 拼多多 / 银行 App（账户变动通知也走短信解析器） */
    private val targetPackages = setOf(
        "com.tencent.mm",          // 微信
        "com.xunmeng.pinduoduo",   // 拼多多
        "com.bankcomm.Bankcomm",   // 交通银行（实测拼多多支付通过交行通知推送）
        "com.bankcomm.maidanba"    // 买单吧（交行信用卡）
    )

    /** 补扫窗口：只回溯最近 10 分钟的活跃通知，避免老通知刷屏 */
    private val backfillWindowMs = TimeUnit.MINUTES.toMillis(10)

    override fun onListenerConnected() {
        Log.d(TAG, "通知监听服务已连接，目标包名: $targetPackages")
        super.onListenerConnected()
        // 断线补扫：重连后把通知栏里最近 10 分钟的目标通知重新过一遍解析链路
        // （指纹去重保证重复补扫不会重复入账）
        try {
            val cutoff = System.currentTimeMillis() - backfillWindowMs
            val recent = activeNotifications.orEmpty()
                .filter { it.packageName in targetPackages && it.postTime >= cutoff }
            Log.d(TAG, "断线补扫：发现 ${recent.size} 条窗口内目标通知")
            recent.forEach { process(it) }
        } catch (e: Exception) {
            Log.d(TAG, "断线补扫异常: ${e.message}")
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        process(sbn)
    }

    private fun process(sbn: StatusBarNotification) {
        val pkg = sbn.packageName
        if (pkg !in targetPackages) return

        val extras = sbn.notification.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: return
        // 优先取 BigText：微信"退款到账通知"等通知的短文本只有标题，
        // 金额/商户等关键信息在折叠的大文本里
        val text = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
            ?: extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
            ?: return
        Log.d(TAG, "收到目标通知: pkg=$pkg ongoing=${sbn.isOngoing} title=[$title] text=[$text]")

        if (sbn.isOngoing) return // 常驻通知（如音乐播放）不是账单
        if (text.isBlank()) return

        scope.launch {
            val result = BillIngester.ingest(applicationContext, title, text, sbn.postTime)
            when (result) {
                null -> Log.d(TAG, "目标通知未命中解析规则，忽略")
                BillIngester.Result.NEW -> Log.d(TAG, "自动入账成功: $title")
                BillIngester.Result.DUPLICATE -> Log.d(TAG, "重复通知已去重: $title")
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "AutoLedger"
    }
}
