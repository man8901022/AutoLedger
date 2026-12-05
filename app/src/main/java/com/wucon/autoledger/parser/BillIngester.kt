package com.wucon.autoledger.parser

import android.content.Context
import com.wucon.autoledger.data.BillEntity
import com.wucon.autoledger.data.LedgerRepository

/**
 * 统一入账桥接器：把一条"通知文本"（标题 + 正文 + 时间）走完
 * 解析（微信/拼多多/银行短信三个解析器）→ 指纹去重 → 幂等入库 的完整链路。
 *
 * 两个调用方：
 * - LedgerNotificationListener：实时通知监听
 * - 一键校对（MainActivity.ReconcileDialog）：从通知管家（notify-hub）拉历史通知补账
 *
 * 抽出来是为了保证"实时入账"和"校对补账"对同一笔通知产生完全相同的
 * fingerprint，校对重复补账时被唯一索引兜住，绝不会记成两笔。
 */
object BillIngester {

    enum class Result {
        /** 新入账 */
        NEW,
        /** 命中解析但指纹已存在（重复通知/校对重复补账），已去重跳过 */
        DUPLICATE
    }

    /**
     * 尝试把一条通知入账。
     * @return null = 未命中任何解析规则（不是账单通知）；
     *         否则返回 NEW / DUPLICATE。
     */
    suspend fun ingest(context: Context, title: String, text: String, occurredAt: Long): Result? {
        val parsed = WeChatParser.parse(title, text, occurredAt)
            ?: PddParser.parse(title, text, occurredAt)
            ?: BankSmsParser.parse(title, text, occurredAt)
            ?: return null

        val bill = BillEntity(
            fingerprint = DedupUtil.fingerprint(
                parsed.channel, parsed.direction, parsed.amount, parsed.occurredAt,
                // 待确认账单金额恒为 0，必须混入商户名区分，防止同分钟互吞
                extra = if (!parsed.confirmed) parsed.merchant else ""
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
        val rowId = LedgerRepository.billDao(context).insertIgnore(bill)
        return if (rowId != -1L) Result.NEW else Result.DUPLICATE
    }
}
