package com.wucon.autoledger.parser

import java.util.Calendar
import java.util.concurrent.TimeUnit

/**
 * 银行卡扣款短信解析器。
 *
 * 典型短信样例：
 *   【招商银行】您尾号1234的卡9月24日12:30消费100.00元（快捷支付）
 *   【工商银行】您尾号5678的账户9月24日12:30支出1500.00元，余额5200.00元
 *   【建设银行】您尾号8888的账户9月24日工资到账6523.40元
 *   【农业银行】您尾号9999的卡转账存入500.00元
 */
object BankSmsParser {

    /** 银行卡尾号（兼容"尾号1234"和"尾号*3862"两种格式） */
    private val tailRegex = Regex("尾号\\*?(\\d{4})")

    /**
     * 支出类：消费/扣款/支出/支付/转出/记账 + (用途描述) + 金额元
     * 关键词与金额之间允许最长 30 个非数字字符，
     * 兼容交行"支出（拼多多支付（付费通）网上支付）人民币183.60元"这类长商户描述。
     * group[1] = 用途描述，group[2] = 金额
     */
    private val expenseRegex =
        Regex("(?:消费|扣款|支出|支付|转出|记账|代扣|扣费)([^0-9]{0,30}?)([0-9][0-9,]*(?:\\.\\d{1,2})?)元")

    /** 收入类：到账/入账/收入/转入/存入/代发 + 用途 + 金额元 */
    private val incomeRegex =
        Regex("(?:到账|入账|收入|转入|存入|代发)([^0-9]{0,30}?)([0-9][0-9,]*(?:\\.\\d{1,2})?)元")

    /** 退款类 */
    private val refundRegex =
        Regex("(?:退款|退回)([^0-9]{0,30}?)([0-9][0-9,]*(?:\\.\\d{1,2})?)元")

    /** 金额前面紧邻的括号说明：收入（拼多多支付（付费通）退款）10.43元 */
    private val parenBeforeAmountRegex =
        Regex("([（(][^0-9]{2,40}[）)])\\s*[0-9][0-9,]*(?:\\.\\d{1,2})?元")

    /** 金额后面跟的用途描述：消费100.00元（快捷支付） */
    private val trailingUsageRegex = Regex("元\\s*[（(]([^）)]{2,30})[）)]")

    /** 用途描述里无意义的词，识别到这些直接丢弃 */
    private val USAGE_STOPWORDS = setOf("成功", "失败", "交易", "已完成", "人民币", "的", "于", "转", "atm")

    /** 短信/通知内交易时间：支持"9月24日12:30"和"2026年09月24日 08:28"两种 */
    private val dateRegex =
        Regex("(?:(\\d{4})年)?(\\d{1,2})月(\\d{1,2})日\\s*(\\d{1,2}):(\\d{2})")

    fun parse(sender: String, body: String, receivedAt: Long): ParsedBill? {
        // 银行短信判定：正文含"银行"或"尾号"，或发送方为银行客服号段
        val looksLikeBank = body.contains("银行") || body.contains("尾号") ||
            sender.startsWith("955") || sender.startsWith("1069")
        if (!looksLikeBank) return null

        val tail = tailRegex.find(body)?.groupValues?.get(1)

        val matched: MatchResult
        val direction: Direction
        when {
            refundRegex.containsMatchIn(body) -> {
                matched = refundRegex.find(body)!!
                direction = Direction.REFUND
            }
            incomeRegex.containsMatchIn(body) -> {
                matched = incomeRegex.find(body)!!
                direction = Direction.INCOME
            }
            expenseRegex.containsMatchIn(body) -> {
                matched = expenseRegex.find(body)!!
                direction = Direction.EXPENSE
            }
            else -> return null
        }

        val amount = matched.groupValues[2]
        val amountValue = amount.replace(",", "").toDoubleOrNull() ?: return null

        // 消费用途三级兜底：
        // 1) 关键词与金额之间的描述（如"支出（拼多多支付…）人民币183.60元"）
        // 2) 金额前紧邻的括号说明（如"收入（拼多多支付（付费通）退款）10.43元"，
        //    此时"退款"在括号内，第 1 级只能抓到"）"这类退化结果）
        // 3) 金额后的括号说明（如"消费100.00元（快捷支付）"）
        val itemName = cleanUsage(matched.groupValues[1])
            ?: cleanUsage(parenBeforeAmountRegex.find(body)?.groupValues?.get(1))
            ?: cleanUsage(trailingUsageRegex.find(body)?.groupValues?.get(1))

        return ParsedBill(
            channel = Channels.BANK_SMS,
            direction = direction,
            amount = amountValue,
            category = KeywordClassifier.classify(
                body,
                when (direction) {
                    Direction.INCOME -> "收入"
                    Direction.REFUND -> "退款"
                    else -> "其他"
                }
            ),
            merchant = "",
            itemName = itemName,
            cardTail = tail,
            occurredAt = resolveOccurredAt(body, receivedAt),
            rawText = body,
            // 银行短信模板化程度高，置信度可给到已确认；后续可加余额校验再降级
            confirmed = true
        )
    }

    /** 清洗用途描述：去"人民币"/两端标点，整体被括号包裹时去掉最外层括号 */
    private fun cleanUsage(raw: String?): String? {
        val src = raw?.trim().orEmpty()
        if (src.isEmpty()) return null
        var text = src
            .replace("人民币", "")
            .replace("\n", " ")
            .trim(' ', '\t', '，', ',', '、', '。', ':', '：', '于', '的')
        if (text.length > 3 &&
            ((text.startsWith("（") && text.endsWith("）")) ||
                (text.startsWith("(") && text.endsWith(")")))
        ) {
            text = text.substring(1, text.length - 1).trim()
        }
        if (text.isEmpty() || text.length > 40) return null
        if (USAGE_STOPWORDS.contains(text) || USAGE_STOPWORDS.contains(text.lowercase())) return null
        // 至少要有 2 个文字/数字字符，过滤掉"）""（"这类纯括号残渣
        if (text.count { it.isLetter() || it.isDigit() } < 2) return null
        return text
    }

    /** 短信里的"9月24日12:30"或"2026年09月24日 08:28"补全年份；解析失败退回接收时间 */
    private fun resolveOccurredAt(body: String, receivedAt: Long): Long {
        val m = dateRegex.find(body) ?: return receivedAt
        val yearStr = m.groupValues[1]
        val month = m.groupValues[2].toInt()
        val day = m.groupValues[3].toInt()
        val hour = m.groupValues[4].toInt()
        val minute = m.groupValues[5].toInt()
        val cal = Calendar.getInstance().apply {
            timeInMillis = receivedAt
        }
        val year = if (yearStr.isNotEmpty()) yearStr.toInt() else cal.get(Calendar.YEAR)
        cal.set(year, month - 1, day, hour, minute, 0)
        cal.set(Calendar.MILLISECOND, 0)
        var result = cal.timeInMillis
        // 短信日期在未来（跨年短信），回退一年
        if (result > receivedAt + TimeUnit.HOURS.toMillis(24)) {
            cal.set(Calendar.YEAR, year - 1)
            result = cal.timeInMillis
        }
        return result
    }
}
