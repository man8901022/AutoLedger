package com.wucon.autoledger.ui

import android.app.DatePickerDialog
import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wucon.autoledger.data.BillEntity
import com.wucon.autoledger.parser.Channels
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.max

/** 单日毫秒数 */
private const val DAY_MS = 24L * 60 * 60 * 1000

/** 主色（柱状图高亮 / 今日） */
private val COLOR_ACCENT = Color(0xFF378ADD)

/** 支出红 / 收入绿 / 结余蓝（国内记账习惯：红涨绿跌式配色用于金额语义） */
private val COLOR_EXPENSE = Color(0xFFC62828)
private val COLOR_INCOME = Color(0xFF2E7D32)
private val COLOR_BALANCE = Color(0xFF1565C0)

/** 渠道配色（微信蓝 / 拼多多橙 / 银行卡绿 / 手动琥珀） */
private val CHANNEL_COLORS = listOf(
    Color(0xFF378ADD),
    Color(0xFFD85A30),
    Color(0xFF1D9E75),
    Color(0xFFBA7517),
    Color(0xFF7F77DD)
)

private data class ChannelStat(val name: String, val amount: Double, val color: Color)

private data class TrendPoint(val label: String, val sum: Double, val highlight: Boolean)

/**
 * 统计时间范围模式。
 * recentDays > 0 表示"最近 N 天"，0 = 本月，-1 = 全部，-2 = 自定义。
 */
private enum class RangeMode(val label: String, val recentDays: Int) {
    MONTH("本月", 0),
    RECENT7("近7天", 7),
    RECENT30("近30天", 30),
    ALL("全部", -1),
    CUSTOM("自定义", -2)
}

/**
 * 数据统计分析模块（对应设计文档模块 4）：
 * 1. 时间范围切换（本月 / 近 7 天 / 近 30 天 / 全部 / 自定义日期区间）
 * 2. 区间收支汇总
 * 3. 三大渠道消费占比环形图
 * 4. 消费类目排行条形图
 * 5. 区间支出趋势（≤31 天按日，超过按月亮柱）
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun StatsScreen(bills: List<BillEntity>, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var mode by remember { mutableStateOf(RangeMode.MONTH) }

    // 自定义区间（当天 00:00 的毫秒时间戳）
    var customStart by remember { mutableStateOf<Long?>(null) }
    var customEnd by remember { mutableStateOf<Long?>(null) }
    var swapped by remember { mutableStateOf(false) }

    val dateFmt = remember { SimpleDateFormat("yyyy-MM-dd", Locale.CHINA) }

    val todayStart = startOfDay(System.currentTimeMillis())
    val monthStart = startOfMonth(System.currentTimeMillis())
    // "全部"区间起点 = 最早一笔账单（不限方向）所在日
    val allStart = remember(bills) {
        bills.minOfOrNull { it.occurredAt }?.let { startOfDay(it) } ?: todayStart
    }

    val (startFinal, endFinal) = when (mode) {
        RangeMode.MONTH -> monthStart to (todayStart + DAY_MS)
        RangeMode.RECENT7 -> (todayStart - 6 * DAY_MS) to (todayStart + DAY_MS)
        RangeMode.RECENT30 -> (todayStart - 29 * DAY_MS) to (todayStart + DAY_MS)
        RangeMode.ALL -> allStart to (todayStart + DAY_MS)
        RangeMode.CUSTOM -> {
            val a = customStart ?: monthStart
            val b = customEnd ?: todayStart
            minOf(a, b) to (maxOf(a, b) + DAY_MS)
        }
    }
    val dayCount = ((endFinal - startFinal) / DAY_MS).toInt().coerceAtLeast(1)

    val scoped = remember(bills, startFinal, endFinal) {
        bills.filter { it.occurredAt >= startFinal && it.occurredAt < endFinal }
    }
    val expenses = remember(scoped) { scoped.filter { it.direction == "EXPENSE" } }
    val total = expenses.sumOf { it.amount }
    val incomeTotal = scoped.filter { it.direction != "EXPENSE" }.sumOf { it.amount }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
    ) {
        // ---------- 时间范围选择 ----------
        FlowRow(
            Modifier.padding(top = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            RangeMode.entries.forEach { m ->
                FilterChip(
                    selected = mode == m,
                    onClick = {
                        mode = m
                        swapped = false
                        // 首次切到自定义：默认给"本月"区间的起止日期
                        if (m == RangeMode.CUSTOM && customStart == null && customEnd == null) {
                            customStart = monthStart
                            customEnd = todayStart
                        }
                    },
                    label = { Text(m.label) }
                )
            }
        }

        // 自定义区间：起止日期选择
        if (mode == RangeMode.CUSTOM) {
            Row(
                Modifier.fillMaxWidth().padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(
                    onClick = {
                        pickDate(context, customStart ?: monthStart) {
                            customStart = it
                            swapped = (customEnd ?: todayStart) < it
                        }
                    }
                ) { Text("开始 ${dateFmt.format(Date(customStart ?: monthStart))}", fontSize = 12.sp) }

                OutlinedButton(
                    onClick = {
                        pickDate(context, customEnd ?: todayStart) {
                            customEnd = it
                            swapped = it < (customStart ?: monthStart)
                        }
                    }
                ) { Text("结束 ${dateFmt.format(Date(customEnd ?: todayStart))}", fontSize = 12.sp) }
            }
        }

        Text(
            buildString {
                append("区间 ")
                append(dateFmt.format(Date(startFinal)))
                append(" ~ ")
                append(dateFmt.format(Date(endFinal - DAY_MS)))
                append("（$dayCount 天）")
                if (mode == RangeMode.CUSTOM && swapped) append(" · 起止已自动对调")
            },
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp)
        )

        // ---------- 区间收支汇总 ----------
        Row(
            Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 8.dp),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            StatItem("支出", total, COLOR_EXPENSE)
            StatItem("收入/退款", incomeTotal, COLOR_INCOME)
            StatItem("结余", incomeTotal - total, COLOR_BALANCE)
        }
        HorizontalDivider()

        if (expenses.isEmpty()) {
            Text(
                "该时间段内没有支出记录，换个区间或时间范围试试。",
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 24.dp)
            )
            return@Column
        }

        Text(
            "区间总支出 ¥%.2f".format(total),
            fontWeight = FontWeight.Bold,
            fontSize = 18.sp,
            modifier = Modifier.padding(top = 12.dp)
        )

        // ---------- 渠道占比 ----------
        val channelStats = remember(expenses) {
            listOf(
                Channels.WECHAT to "微信",
                Channels.PDD to "拼多多",
                Channels.BANK_SMS to "银行卡",
                Channels.MANUAL to "手动"
            ).mapIndexed { index, (channel, label) ->
                ChannelStat(
                    name = label,
                    amount = expenses.filter { it.channel == channel }.sumOf { it.amount },
                    color = CHANNEL_COLORS[index % CHANNEL_COLORS.size]
                )
            }.filter { it.amount > 0.0 }
        }

        Text(
            "三大渠道消费占比",
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(top = 20.dp, bottom = 8.dp)
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            DonutChart(stats = channelStats, total = total, modifier = Modifier.size(132.dp))
            Column(
                Modifier.padding(start = 20.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                channelStats.forEach { stat ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier
                                .size(10.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(stat.color)
                        )
                        Text(
                            "  ${stat.name}  ¥%.2f（%.1f%%）".format(
                                stat.amount, stat.amount / total * 100
                            ),
                            fontSize = 12.sp
                        )
                    }
                }
            }
        }

        // ---------- 类目排行 ----------
        val categoryStats = remember(expenses) {
            expenses.groupBy { it.category }
                .map { (name, list) -> name to list.sumOf { it.amount } }
                .sortedByDescending { it.second }
                .take(6)
        }
        Text(
            "消费类目排行",
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(top = 24.dp, bottom = 8.dp)
        )
        val maxCategory = categoryStats.firstOrNull()?.second ?: 1.0
        categoryStats.forEachIndexed { index, (name, amount) ->
            CategoryBar(
                name = name,
                amount = amount,
                ratio = (amount / maxCategory).toFloat(),
                color = CHANNEL_COLORS[index % CHANNEL_COLORS.size]
            )
        }

        // ---------- 区间支出趋势 ----------
        val (unit, points) = remember(expenses, startFinal, endFinal) {
            buildTrend(expenses, startFinal, endFinal)
        }
        Text(
            "支出趋势（$unit）",
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(top = 24.dp, bottom = 8.dp)
        )
        TrendChart(points = points)

        val peak = points.maxByOrNull { it.sum }
        if (peak != null && peak.sum > 0) {
            Text(
                "区间内最高：¥%.2f（%s）".format(peak.sum, peak.label),
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp)
            )
        }

        Text("", modifier = Modifier.height(24.dp))
    }
}

/** 区间收支数字 */
@Composable
private fun StatItem(label: String, amount: Double, color: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            "¥%.2f".format(amount),
            color = color,
            fontWeight = FontWeight.Bold,
            fontSize = 15.sp
        )
    }
}

/** 环形图：按渠道金额占比绘制弧段 */
@Composable
private fun DonutChart(stats: List<ChannelStat>, total: Double, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val strokeWidth = size.minDimension * 0.20f
        val arcSize = Size(size.width - strokeWidth, size.height - strokeWidth)
        var startAngle = -90f
        stats.forEach { stat ->
            val sweep = (stat.amount / total * 360.0).toFloat()
            drawArc(
                color = stat.color,
                startAngle = startAngle,
                sweepAngle = (sweep - 2f).coerceAtLeast(1f), // 留 2° 间隙，视觉上分块清晰
                useCenter = false,
                topLeft = Offset(strokeWidth / 2, strokeWidth / 2),
                size = arcSize,
                style = Stroke(width = strokeWidth)
            )
            startAngle += sweep
        }
    }
}

/** 类目排行条：左侧类目名，中间比例条，右侧金额 */
@Composable
private fun CategoryBar(name: String, amount: Double, ratio: Float, color: Color) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(name, fontSize = 12.sp, modifier = Modifier.width(44.dp))
        Box(
            Modifier
                .weight(1f)
                .height(14.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
        ) {
            Box(
                Modifier
                    .fillMaxWidth(ratio.coerceIn(0.03f, 1f))
                    .height(14.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(color)
            )
        }
        Text(
            "  ¥%.2f".format(amount),
            fontSize = 12.sp,
            modifier = Modifier.width(76.dp)
        )
    }
}

/**
 * 区间支出趋势柱状图。
 * 柱子宽度按桶数自适应（weight），桶数多时抽稀日期标签，避免重叠。
 */
@Composable
private fun TrendChart(points: List<TrendPoint>) {
    if (points.isEmpty()) return
    val maxSum = (points.maxOfOrNull { it.sum } ?: 0.0).coerceAtLeast(0.01)
    val showAmount = points.size <= 12
    val labelStride = ((points.size + 7) / 8).coerceAtLeast(1) // 最多显示 8 个日期标签

    Row(
        Modifier.fillMaxWidth().height(140.dp),
        verticalAlignment = Alignment.Bottom
    ) {
        points.forEachIndexed { index, point ->
            Column(
                Modifier.weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Bottom
            ) {
                if (showAmount && point.sum > 0) {
                    Text("%.0f".format(point.sum), fontSize = 9.sp, maxLines = 1)
                }
                Box(
                    Modifier
                        .fillMaxWidth(0.55f)
                        .height(max(2.0, point.sum / maxSum * 86.0).dp)
                        .clip(RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp))
                        .background(
                            if (point.highlight) COLOR_ACCENT
                            else MaterialTheme.colorScheme.surfaceVariant
                        )
                )
                Text(
                    if (index % labelStride == 0) point.label else "",
                    fontSize = 9.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Clip,
                    color = if (point.highlight) COLOR_ACCENT
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
        }
    }
}

/**
 * 构造趋势桶：
 * - 区间 ≤ 31 天：按日分桶（当天高亮）
 * - 区间 > 31 天：按月分桶，避免柱子过密
 * 返回值为 (单位说明, 数据点)。
 */
private fun buildTrend(
    expenses: List<BillEntity>,
    start: Long,
    end: Long
): Pair<String, List<TrendPoint>> {
    val days = (((end - start) + DAY_MS - 1) / DAY_MS).toInt().coerceAtLeast(1)
    val todayStart = startOfDay(System.currentTimeMillis())

    if (days <= 31) {
        val points = ArrayList<TrendPoint>(days)
        val cal = Calendar.getInstance().apply { timeInMillis = start }
        // 桶数多时横轴窄，标签退化为"几号"，避免"9/10"这类长标签被裁剪
        val shortLabel = days > 15
        repeat(days) {
            val dayStart = cal.timeInMillis
            val dayEnd = dayStart + DAY_MS
            points += TrendPoint(
                label = if (shortLabel) "${cal.get(Calendar.DAY_OF_MONTH)}"
                else "%d/%d".format(
                    cal.get(Calendar.MONTH) + 1,
                    cal.get(Calendar.DAY_OF_MONTH)
                ),
                sum = expenses
                    .filter { it.occurredAt >= dayStart && it.occurredAt < dayEnd }
                    .sumOf { it.amount },
                highlight = dayStart == todayStart
            )
            cal.add(Calendar.DAY_OF_YEAR, 1)
        }
        return "按日" to points
    }

    val points = ArrayList<TrendPoint>()
    val cal = Calendar.getInstance().apply {
        timeInMillis = start
        set(get(Calendar.YEAR), get(Calendar.MONTH), 1, 0, 0, 0)
        set(Calendar.MILLISECOND, 0)
    }
    var guard = 0
    while (cal.timeInMillis < end && guard++ < 300) {
        val monthStart = cal.timeInMillis
        val monthEnd = (cal.clone() as Calendar).apply { add(Calendar.MONTH, 1) }.timeInMillis
        points += TrendPoint(
            // 横轴窄，只标月份，具体年份由顶部"区间 yyyy-MM-dd ~ yyyy-MM-dd"说明
            label = "${cal.get(Calendar.MONTH) + 1}",
            sum = expenses
                .filter { it.occurredAt >= monthStart && it.occurredAt < monthEnd }
                .sumOf { it.amount },
            highlight = false
        )
        cal.add(Calendar.MONTH, 1)
    }
    return "按月" to points
}

/** 弹出系统日期选择器，回传所选日期的 00:00 时间戳 */
private fun pickDate(context: Context, initialMillis: Long, onPicked: (Long) -> Unit) {
    val cal = Calendar.getInstance().apply { timeInMillis = initialMillis }
    DatePickerDialog(
        context,
        { _, year, month, dayOfMonth ->
            val picked = Calendar.getInstance().apply {
                set(year, month, dayOfMonth, 0, 0, 0)
                set(Calendar.MILLISECOND, 0)
            }
            onPicked(picked.timeInMillis)
        },
        cal.get(Calendar.YEAR),
        cal.get(Calendar.MONTH),
        cal.get(Calendar.DAY_OF_MONTH)
    ).show()
}

private fun startOfDay(timestamp: Long): Long = Calendar.getInstance().apply {
    timeInMillis = timestamp
    set(Calendar.HOUR_OF_DAY, 0)
    set(Calendar.MINUTE, 0)
    set(Calendar.SECOND, 0)
    set(Calendar.MILLISECOND, 0)
}.timeInMillis

private fun startOfMonth(timestamp: Long): Long = Calendar.getInstance().apply {
    timeInMillis = timestamp
    set(Calendar.DAY_OF_MONTH, 1)
    set(Calendar.HOUR_OF_DAY, 0)
    set(Calendar.MINUTE, 0)
    set(Calendar.SECOND, 0)
    set(Calendar.MILLISECOND, 0)
}.timeInMillis
