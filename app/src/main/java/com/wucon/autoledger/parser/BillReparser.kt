package com.wucon.autoledger.parser

import com.wucon.autoledger.data.BillEntity

/**
 * 历史账单重解析器。
 *
 * 用途：新增字段（如 v2 的 itemName）后，用解析器重新解析存量账单的
 * rawText 把字段补全，避免"新字段只对新账单生效，老账单永远空白"。
 * 只做只读解析，不改动金额/方向等已确认字段，安全无副作用。
 */
object BillReparser {

    /** 按渠道分派到对应解析器，返回可补全的商品/用途（无则 null） */
    fun reparseItemName(bill: BillEntity): String? {
        val raw = bill.rawText
        if (raw.isBlank()) return null
        return try {
            when (bill.channel) {
                Channels.WECHAT -> WeChatParser.parse(raw, raw, bill.occurredAt)?.itemName
                Channels.PDD -> PddParser.parse(raw, raw, bill.occurredAt)?.itemName
                Channels.BANK_SMS -> BankSmsParser.parse(raw, raw, bill.occurredAt)?.itemName
                else -> null
            }
        } catch (e: Exception) {
            null
        }
    }
}
