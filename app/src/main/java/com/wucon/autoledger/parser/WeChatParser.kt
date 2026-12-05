package com.wucon.autoledger.parser

/**
 * 微信支付通知解析器。
 *
 * 典型通知样例：
 *   title: 微信支付
 *   text : ￥25.00\n收款方：肯德基
 *   text : 微信支付收款￥8.00（已存入零钱）
 *   text : 你已成功转账给张三 ￥100.00
 */
object WeChatParser {

    private const val TAG_TEXT = "微信支付"

    /** 金额：￥/¥ + 数字，支持千分位与两位小数 */
    private val amountRegex = Regex("[￥¥]\\s*([0-9][0-9,]*(?:\\.\\d{1,2})?)")

    /** 收款方提取 */
    private val merchantRegex = Regex("收款方[:：]\\s*(\\S+)")

    /** 退款通知的商户名称提取 */
    private val merchantNameRegex = Regex("商户名称[:：]?\\s*(\\S+)")

    private val incomeKeywords = listOf("收款", "转账给你", "收到红包", "已存入零钱", "已收钱")
    private val refundKeywords = listOf("退款")

    /**
     * 银行/金融机构服务号消息的交易类预览关键词。
     * 微信把服务号消息聚合成一条「服务号」通知，预览只有卡片标题
     * （如"交通银行微银行: 交易提醒"），金额明细在会话内、通知里拿不到。
     */
    private val bankServiceKeywords = listOf(
        "交易提醒", "账户变动", "动账提醒", "还款", "账单", "尾号",
        "到账", "入账", "扣款", "消费", "支出", "存入", "转出", "退款", "支付"
    )

    /** 预览关键词 → 收支方向推断（推断错了也没关系，反正是待确认人工核对） */
    private val directionHints = listOf(
        "退款" to Direction.REFUND, "退回" to Direction.REFUND,
        "到账" to Direction.INCOME, "入账" to Direction.INCOME,
        "存入" to Direction.INCOME, "收入" to Direction.INCOME,
        "还款" to Direction.EXPENSE, "扣款" to Direction.EXPENSE,
        "消费" to Direction.EXPENSE, "支出" to Direction.EXPENSE,
        "支付" to Direction.EXPENSE, "转出" to Direction.EXPENSE
    )

    /** 银行卡尾号（兼容"尾号1234"和"尾号*3862"） */
    private val bankTailRegex = Regex("尾号\\*?(\\d{4})")

    fun parse(title: String, text: String, postTime: Long): ParsedBill? {
        // 1) 聊天转账/红包通知（如"[转账] 请收款"、"[转账] 已被接收"）：
        //    通知文本不含金额，无法直接入账，转为【待确认】账单（amount=0），
        //    由待确认队列人工补录金额（M2 编辑页）
        if (text.contains("[转账]")) {
            val incoming = text.contains("请收款")
            val outgoing = text.contains("已被接收")
            if (incoming || outgoing) {
                return ParsedBill(
                    channel = Channels.WECHAT,
                    direction = if (incoming) Direction.INCOME else Direction.EXPENSE,
                    amount = 0.0,
                    category = "转账",
                    merchant = title, // 聊天标题即对方昵称/群名
                    occurredAt = postTime,
                    rawText = "$title\n$text",
                    confirmed = false // 待确认：金额待补录
                )
            }
        }

        // 2) 银行/金融机构服务号通知（如"服务号：交通银行微银行: 交易提醒"）：
        //    通知预览不含金额，无法直接入账，转为【待确认】账单（amount=0），
        //    由待确认队列人工补录金额，避免整笔漏记
        parseBankServiceMessage(title, text, postTime)?.let { return it }

        // 3) 微信支付服务通知（含金额的标准路径）
        if (!(title.contains(TAG_TEXT) || text.contains(TAG_TEXT))) return null

        val amount = amountRegex.find(text)
            ?.groupValues?.get(1)?.replace(",", "")
            ?.toDoubleOrNull() ?: return null

        val direction = when {
            refundKeywords.any { text.contains(it) } -> Direction.REFUND
            incomeKeywords.any { text.contains(it) } -> Direction.INCOME
            else -> Direction.EXPENSE
        }

        // 商户名优先级：收款方： > 商户名称 > 不含金额的首行
        val merchant = merchantRegex.find(text)?.groupValues?.get(1)
            ?: merchantNameRegex.find(text)?.groupValues?.get(1)
            ?: text.lines()
                .firstOrNull {
                    it.isNotBlank() && !it.contains('￥') && !it.contains('¥') && !it.contains(TAG_TEXT)
                }?.trim()
            ?: ""

        val category = KeywordClassifier.classify(
            "$title $text",
            if (direction == Direction.INCOME) "转账" else "其他"
        )

        return ParsedBill(
            channel = Channels.WECHAT,
            direction = direction,
            amount = amount,
            category = category,
            merchant = merchant,
            itemName = ItemExtractor.extract(text),
            occurredAt = postTime,
            rawText = "$title\n$text"
        )
    }

    /**
     * 银行服务号聚合通知识别：
     *   title: 服务号（新版微信聚合推送）或账号名（如"交通银行微银行"）
     *   text : 账号名: 卡片标题（如"交通银行微银行: 交易提醒"）
     *
     * 判定条件（从严，避免把普通聊天误伤成待确认账单）：
     *   1. title 是"服务号"，或 title 本身含"银行"；
     *   2. 预览文本命中交易类关键词（交易提醒/还款/到账/尾号...）。
     * "微信支付"官方通知不含在内（走标准路径）。
     */
    private fun parseBankServiceMessage(title: String, text: String, postTime: Long): ParsedBill? {
        if (title.contains(TAG_TEXT) || text.contains(TAG_TEXT)) return null
        val isServiceAccount = title == "服务号" || title.contains("银行")
        if (!isServiceAccount) return null
        val preview = "$title $text"
        if (bankServiceKeywords.none { preview.contains(it) }) return null

        // 商户=服务号账号名：聚合通知格式"账号名: 预览"→ 冒号前；否则就是 title
        val merchant = if (title == "服务号") {
            text.substringBefore("：").substringBefore(":").trim()
                .ifBlank { "服务号" }
        } else {
            title
        }

        return ParsedBill(
            channel = Channels.WECHAT,
            direction = directionHints.firstOrNull { (kw, _) -> preview.contains(kw) }?.second
                ?: Direction.EXPENSE,
            amount = 0.0,
            category = KeywordClassifier.classify(preview, "其他"),
            merchant = merchant,
            cardTail = bankTailRegex.find(text)?.groupValues?.get(1),
            occurredAt = postTime,
            rawText = "$title\n$text",
            confirmed = false // 待确认：金额待人工补录
        )
    }
}
