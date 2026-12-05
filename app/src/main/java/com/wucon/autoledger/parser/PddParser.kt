package com.wucon.autoledger.parser

/**
 * 拼多多通知解析器。
 *
 * 典型通知样例：
 *   title: 拼多多
 *   text : 订单支付成功！实付￥39.90
 *   text : 拼单成功，你的宝贝已发货
 *
 * 注意：拼多多推送文案多变且部分订单只推物流信息，
 * 解析不到实付金额的通知直接忽略（不进待确认队列，避免噪声）。
 */
object PddParser {

    /** 视为"已支付"的关键字 */
    private val payKeywords = listOf("支付成功", "付款成功", "实付", "拼单成功")

    private val amountRegex = Regex("[￥¥]\\s*([0-9][0-9,]*(?:\\.\\d{1,2})?)")

    fun parse(title: String, text: String, postTime: Long): ParsedBill? {
        val full = "$title $text"
        if (payKeywords.none { full.contains(it) }) return null

        val amount = amountRegex.find(text)
            ?.groupValues?.get(1)?.replace(",", "")
            ?.toDoubleOrNull() ?: return null

        // 商品名：优先"商品：xxx"/「xxx」，其次取不含金额的那一行作为兜底
        val goodsLine = text.lines()
            .firstOrNull {
                it.isNotBlank() && !it.contains('￥') && !it.contains('¥')
            }?.trim().orEmpty()
        val itemName = ItemExtractor.extract(text)
            ?: goodsLine.takeIf { it.isNotEmpty() && !it.contains("拼多多") && it.length <= 40 }

        return ParsedBill(
            channel = Channels.PDD,
            direction = Direction.EXPENSE,
            amount = amount,
            category = "网购",
            merchant = "拼多多",
            itemName = itemName,
            occurredAt = postTime,
            rawText = "$title\n$text"
        )
    }
}
