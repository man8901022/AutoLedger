package com.wucon.autoledger.net

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/** 通知管家（notify-hub）里的一条通知记录 */
data class HubMessage(
    val uid: String,
    val packageName: String,
    val appName: String,
    val title: String,
    val text: String,
    val postedAt: Long
)

/**
 * 通知管家服务端客户端（零第三方依赖，HttpURLConnection）。
 *
 * 服务端即 notify-hub（部署在 192.168.100.20:3000），提供
 * GET /api/messages?date=yyyy-MM-dd（Header: X-Token）。
 *
 * 时区注意：服务端按 UTC 分日，北京时间 0~8 点的通知会落在
 * 服务端"前一天"的桶里。因此按手机本地日期拉取时，同时取
 * UTC 的 D-1 与 D 两个桶，再在本地按毫秒区间过滤，保证不重不漏。
 */
object NotifyHubClient {

    /** 校对结果：按本地日期过滤后待解析的通知列表 */
    data class DayMessages(val total: Int, val messages: List<HubMessage>)

    /**
     * 拉取本地日期 date（yyyy-MM-dd，手机时区）的全部通知。
     * @throws Exception 网络失败 / 服务器返回非 2xx（含 token 错误 403）
     */
    fun fetchLocalDay(serverUrl: String, token: String, date: String): DayMessages {
        val dayStart = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).parse(date)?.time
            ?: error("日期格式错误：$date")
        return fetchRange(serverUrl, token, dayStart, dayStart + 86_400_000L)
    }

    /**
     * 拉取 [startMs, endMs) 区间内的全部通知。
     * 服务端分页上限 2000 条/桶，本地一天的通知量远小于该值，无需翻页。
     */
    fun fetchRange(serverUrl: String, token: String, startMs: Long, endMs: Long): DayMessages {
        val utc = TimeZone.getTimeZone("UTC")
        val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = utc }
        val cal = Calendar.getInstance(utc).apply { timeInMillis = startMs }
        cal.add(Calendar.DAY_OF_MONTH, -1)
        // 覆盖本地日期跨到的两个 UTC 桶：startMs 与 endMs-1 各自所属的 UTC 日期
        val buckets = linkedSetOf(dayFmt.format(cal.time), dayFmt.format(endMs - 1))

        val out = LinkedHashMap<String, HubMessage>()
        var total = 0
        for (bucket in buckets) {
            for (m in fetchBucket(serverUrl, token, bucket)) {
                total++
                if (m.postedAt in startMs until endMs && m.uid !in out) out[m.uid] = m
            }
        }
        return DayMessages(total, out.values.sortedBy { it.postedAt })
    }

    private fun fetchBucket(serverUrl: String, token: String, utcDate: String): List<HubMessage> {
        val url = "${normalizeUrl(serverUrl)}/api/messages?date=$utcDate"
        val conn = URL(url).openConnection() as HttpURLConnection
        return try {
            conn.connectTimeout = 8000
            conn.readTimeout = 30000
            conn.setRequestProperty("X-Token", token)
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = conn.errorStream?.use { it.readBytes().toString(StandardCharsets.UTF_8) } ?: ""
                error("服务器返回 HTTP $code${if (err.isNotBlank()) ": $err" else ""}")
            }
            val arr = JSONArray(conn.inputStream.use { it.readBytes().toString(StandardCharsets.UTF_8) })
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                HubMessage(
                    uid = o.optString("uid"),
                    packageName = o.optString("packageName"),
                    appName = o.optString("appName"),
                    title = o.optString("title"),
                    text = o.optString("text"),
                    postedAt = o.optLong("postedAt")
                )
            }
        } finally {
            conn.disconnect()
        }
    }

    /** 与通知管家 App 相同的容错：自动补 http://，未写端口补 :3000 */
    fun normalizeUrl(url: String): String {
        var u = url.trim().trimEnd('/')
        if (!u.startsWith("http://") && !u.startsWith("https://")) u = "http://$u"
        val schemeEnd = u.indexOf("://") + 3
        val rest = u.substring(schemeEnd)
        val hostPart = rest.substringBefore('/')
        if (!hostPart.contains(":")) {
            u = u.substring(0, schemeEnd) + hostPart + ":3000" + u.substring(schemeEnd + hostPart.length)
        }
        return u
    }
}
