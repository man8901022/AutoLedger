package com.wucon.autoledger.parser

import java.security.MessageDigest

/** 收支方向 */
enum class Direction { EXPENSE, INCOME, REFUND }

/** 渠道常量 */
object Channels {
    const val WECHAT = "WECHAT"
    const val PDD = "PDD"
    const val BANK_SMS = "BANK_SMS"
    const val MANUAL = "MANUAL"
}

/**
 * 解析结果中间模型：
 * 监听层解析出 ParsedBill，再统一映射为 BillEntity 入库。
 */
data class ParsedBill(
    val channel: String,
    val direction: Direction,
    val amount: Double,
    val category: String,
    val merchant: String,
    /** 商品 / 消费用途（尽力识别，识别不到为 null） */
    val itemName: String? = null,
    val cardTail: String? = null,
    val occurredAt: Long,
    val rawText: String,
    /** false = 进待确认队列 */
    val confirmed: Boolean = true
)

/**
 * 商品 / 消费用途提取器（尽力识别，识别不到返回 null）。
 *
 * 设计取舍：宁可漏识别（返回 null，不显示商品行）也不要错识别，
 * 因为错误的"商品名"比没有商品名更误导用户。
 */
object ItemExtractor {

    /** 显式标注：商品：xxx / 商品名称：xxx / 宝贝标题：xxx */
    private val labeledRegex =
        Regex("(?:商品|宝贝|货品)(?:名称|详情|标题)?[:：]\\s*([^\\n，,。;；]{2,40})")

    /** 引用号包裹：您购买的「夏季纯棉短袖」已支付 / 【xxxx】下单成功 */
    private val quotedRegex = Regex("[「『【\\[“\"]([^」』】\\]”\"]{2,40})[」』】\\]”\"]")

    /** 命中这些词说明不是商品名（渠道名、状态词等噪声） */
    private val NOISE = listOf(
        "拼多多", "微信支付", "支付宝", "支付成功", "付款成功", "订单号",
        "退款", "银行", "尾号", "通知", "提醒", "到账", "成功", "失败"
    )

    fun extract(text: String): String? {
        labeledRegex.find(text)?.groupValues?.get(1)?.trim()
            ?.takeIf { it.length >= 2 }
            ?.let { return it }

        return quotedRegex.findAll(text)
            .map { it.groupValues[1].trim() }
            .firstOrNull { candidate ->
                candidate.length >= 2 &&
                    !candidate.contains('¥') && !candidate.contains('￥') &&
                    NOISE.none { candidate.contains(it) }
            }
    }
}

/**
 * 关键词分类器：按预设关键词库自动归类。
 * 顺序即优先级（linkedMapOf 保序），先命中先归类。
 */
object KeywordClassifier {

    private val rules: Map<String, List<String>> = linkedMapOf(
        "餐饮" to listOf("餐", "奶茶", "咖啡", "外卖", "美团", "饿了么", "肯德基", "麦当劳", "餐厅", "小吃", "烧烤"),
        "交通" to listOf("滴滴", "打车", "出行", "地铁", "公交", "加油", "火车", "机票", "单车", "停车"),
        "网购" to listOf("拼多多", "淘宝", "京东", "拼单", "订单", "购物", "商品"),
        "日用" to listOf("超市", "便利", "百货", "日用", "商店", "水果"),
        "充值" to listOf("充值", "话费", "流量", "水电", "燃气", "缴费", "宽带"),
        "红包" to listOf("红包"),
        "工资" to listOf("工资", "薪资", "代发"),
        "理财" to listOf("理财", "基金", "余额宝", "零钱通"),
        "转账" to listOf("转账")
    )

    fun classify(text: String, fallback: String): String =
        rules.entries.firstOrNull { (_, kws) -> kws.any { text.contains(it) } }?.key ?: fallback
}

/**
 * 去重指纹生成器。
 *
 * 同一笔交易常触发多条通知（如微信支付凭证 + 商户推送），
 * 用「渠道 + 方向 + 金额 + 分钟级时间」做 SHA-256 指纹，
 * 配合数据库唯一索引 + IGNORE 策略实现幂等入库。
 */
object DedupUtil {

    /**
     * 指纹 = SHA-256(渠道|方向|金额|分钟级时间)。
     *
     * extra：附加区分字段（如商户名）。待确认账单（amount=0）必须传商户名，
     * 否则同一分钟内两笔不同的待确认账单会因指纹相同被误去重吞掉一笔。
     */
    fun fingerprint(
        channel: String,
        direction: Direction,
        amount: Double,
        occurredAt: Long,
        extra: String = ""
    ): String {
        val minute = occurredAt / 60_000
        val raw = "$channel|${direction.name}|%.2f|$minute|$extra".format(amount)
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }
}
