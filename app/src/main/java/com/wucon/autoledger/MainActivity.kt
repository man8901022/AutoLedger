package com.wucon.autoledger

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.wucon.autoledger.data.BillEntity
import com.wucon.autoledger.data.LedgerRepository
import com.wucon.autoledger.net.NotifyHubClient
import com.wucon.autoledger.parser.BillIngester
import com.wucon.autoledger.parser.BillReparser
import com.wucon.autoledger.parser.Channels
import com.wucon.autoledger.service.LedgerNotificationListener
import com.wucon.autoledger.ui.StatsScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Scaffold { padding ->
                    MainScreen(Modifier.padding(padding))
                }
            }
        }
    }
}

@Composable
fun MainScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current

    var bills by remember { mutableStateOf<List<BillEntity>>(emptyList()) }
    var listenerGranted by remember { mutableStateOf(false) }
    var smsGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.RECEIVE_SMS
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        )
    }

    // 账单实时刷新（监听服务/短信接收器入库后自动更新 UI）
    LaunchedEffect(Unit) {
        LedgerRepository.billDao(context).observeAll().collect { bills = it }
    }

    // 一次性回填/修复：v2 新增「商品/用途」字段后，用解析器重解析历史账单原文补全，
    // 避免老账单该字段永远空白；同时把"）"这类解析残渣修掉（视为未填充重新解析）
    LaunchedEffect(Unit) {
        val dao = LedgerRepository.billDao(context)
        val prefs = context.getSharedPreferences("autoledger", Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_ITEM_BACKFILL, false)) return@LaunchedEffect
        runCatching {
            val history = dao.observeAll().first()
            var filled = 0
            history.filter { !isMeaningfulItem(it.itemName) }.forEach { bill ->
                val parsed = BillReparser.reparseItemName(bill)
                val target = parsed?.takeIf { isMeaningfulItem(it) }
                if (target != bill.itemName) {
                    dao.update(bill.copy(itemName = target))
                    if (target != null) filled++
                }
            }
            prefs.edit().putBoolean(KEY_ITEM_BACKFILL, true).apply()
            android.util.Log.d("AutoLedger", "历史账单商品/用途回填完成，补全 $filled 笔")
        }
    }

    // 每次回到 App 前台（ON_RESUME）重新检测两项权限，
    // 这样从系统设置页授权返回后状态能立即刷新
    fun refreshPermissions() {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        listenerGranted = nm.isNotificationListenerAccessGranted(
            ComponentName(context, LedgerNotificationListener::class.java)
        )
        smsGranted = ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.RECEIVE_SMS
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    var autoRebound by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    // 账单编辑 / 手动补录对话框状态
    var editingBill by remember { mutableStateOf<BillEntity?>(null) }
    var showAddDialog by remember { mutableStateOf(false) }

    // 一键校对（从通知管家补账）对话框
    var showReconcileDialog by remember { mutableStateOf(false) }

    // 标签页：0 = 账单，1 = 统计
    var tab by remember { mutableStateOf(0) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshPermissions()
                // 自愈：每次打开 App 后自动请求系统重绑一次监听服务，
                // 避免 MIUI 重装/杀进程后"开关已开但服务未绑定"的假授权状态
                if (listenerGranted && !autoRebound) {
                    autoRebound = true
                    try {
                        NotificationListenerService.requestRebind(
                            ComponentName(context, LedgerNotificationListener::class.java)
                        )
                    } catch (_: Exception) {
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val smsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { smsGranted = it }

    Column(
        modifier = modifier.fillMaxSize().padding(horizontal = 16.dp)
    ) {
        Text(
            "自动记账",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(vertical = 12.dp)
        )

        // 编辑 / 新建对话框
        editingBill?.let { bill ->
            EditBillDialog(
                initial = bill,
                onSave = { updated ->
                    scope.launch {
                        LedgerRepository.billDao(context).update(updated)
                    }
                    editingBill = null
                },
                onDelete = {
                    scope.launch {
                        LedgerRepository.billDao(context).delete(bill)
                    }
                    editingBill = null
                },
                onDismiss = { editingBill = null }
            )
        }
        if (showAddDialog) {
            EditBillDialog(
                initial = null,
                onSave = { bill ->
                    scope.launch {
                        LedgerRepository.billDao(context).insertIgnore(bill)
                    }
                    showAddDialog = false
                },
                onDelete = null,
                onDismiss = { showAddDialog = false }
            )
        }

        if (showReconcileDialog) {
            ReconcileDialog(onDismiss = { showReconcileDialog = false })
        }

        TabRow(selectedTabIndex = tab) {
            Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("账单") })
            Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("统计") })
        }

        // 统计页（M3）：渠道占比 / 类目排行 / 近 7 日趋势
        if (tab == 1) {
            StatsScreen(
                bills = bills,
                modifier = Modifier.weight(1f)
            )
            return@Column
        }

        // 权限引导卡片
        Card(
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant
            ),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PermissionRow(
                    name = "通知使用权（微信/拼多多自动记账）",
                    granted = listenerGranted,
                    buttonText = if (listenerGranted) "重新绑定" else "去授权",
                    showWhenGranted = true,
                    onClick = {
                        if (listenerGranted) {
                            // 已授权但监听可能失效（MIUI 重装/杀进程后绑定丢失），
                            // 直接请求系统重新绑定监听服务，无需进设置页
                            try {
                                // 注意：requestRebind 是 NotificationListenerService 的静态方法，
                                // Kotlin 中必须通过基类名调用，不能通过子类名
                                NotificationListenerService.requestRebind(
                                    ComponentName(context, LedgerNotificationListener::class.java)
                                )
                                android.widget.Toast.makeText(
                                    context, "已请求系统重新绑定监听服务，请重新支付测试",
                                    android.widget.Toast.LENGTH_SHORT
                                ).show()
                            } catch (e: Exception) {
                                context.startActivity(
                                    Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                                )
                            }
                        } else {
                            context.startActivity(
                                Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                            )
                        }
                    }
                )
                PermissionRow(
                    name = "短信权限（银行卡自动记账）",
                    granted = smsGranted,
                    buttonText = "去授权",
                    onClick = { smsLauncher.launch(android.Manifest.permission.RECEIVE_SMS) }
                )
            }
        }

        // 收支汇总（退款冲抵：结余 = 收入 + 退款 - 支出）
        val expense = bills.filter { it.direction == "EXPENSE" }.sumOf { it.amount }
        val income = bills.filter { it.direction == "INCOME" }.sumOf { it.amount }
        val refund = bills.filter { it.direction == "REFUND" }.sumOf { it.amount }
        Row(
            Modifier.fillMaxWidth().padding(vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            SummaryItem("总支出", expense, Color(0xFFC62828))
            SummaryItem("总收入", income + refund, Color(0xFF2E7D32))
            SummaryItem("结余", income + refund - expense, Color(0xFF1565C0))
        }

        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("全部账单", fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
            OutlinedButton(
                onClick = { showReconcileDialog = true },
                modifier = Modifier.padding(end = 8.dp)
            ) {
                Text("⟳ 一键校对", fontSize = 13.sp)
            }
            OutlinedButton(onClick = { showAddDialog = true }) {
                Text("＋ 记一笔", fontSize = 13.sp)
            }
        }
        HorizontalDivider(Modifier.padding(vertical = 4.dp))

        if (bills.isEmpty()) {
            Text(
                "还没有账单。\n授权后用微信支付一笔、或用银行卡消费一笔即可自动入账。",
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 24.dp)
            )
        } else {
            LazyColumn {
                items(bills, key = { it.id }) { bill ->
                    BillRow(bill, onClick = { editingBill = bill })
                    HorizontalDivider()
                }
            }
        }
    }
}

@Composable
private fun PermissionRow(
    name: String,
    granted: Boolean,
    buttonText: String,
    onClick: () -> Unit,
    showWhenGranted: Boolean = false
) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            "$name：${if (granted) "已授权" else "未授权"}",
            fontSize = 13.sp,
            modifier = Modifier.weight(1f)
        )
        if (!granted || showWhenGranted) {
            if (granted && showWhenGranted) {
                OutlinedButton(onClick = onClick) { Text(buttonText) }
            } else {
                Button(onClick = onClick) { Text(buttonText) }
            }
        }
    }
}

@Composable
private fun SummaryItem(label: String, amount: Double, color: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            "¥%.2f".format(amount),
            color = color,
            fontWeight = FontWeight.Bold,
            fontSize = 16.sp
        )
    }
}

@Composable
private fun BillRow(bill: BillEntity, onClick: () -> Unit = {}) {
    val fmt = remember { SimpleDateFormat("MM-dd HH:mm", Locale.CHINA) }
    val channelLabel = when (bill.channel) {
        Channels.WECHAT -> "微信"
        Channels.PDD -> "拼多多"
        Channels.BANK_SMS -> "银行卡" + (bill.cardTail?.let { "·$it" } ?: "")
        else -> "手动"
    }
    val amountColor = when {
        !bill.confirmed -> MaterialTheme.colorScheme.onSurfaceVariant // 待补录用灰色
        bill.direction == "INCOME" -> Color(0xFF2E7D32)
        bill.direction == "REFUND" -> Color(0xFF1565C0)
        else -> Color(0xFFC62828)
    }
    val amountText = when {
        bill.amount == 0.0 && !bill.confirmed -> "待补录"
        bill.direction == "EXPENSE" -> "-¥%.2f".format(bill.amount)
        else -> "+¥%.2f".format(bill.amount)
    }

    Row(
        Modifier.fillMaxWidth().padding(vertical = 10.dp).clickable(onClick = onClick),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                // 标题优先显示"买了什么"（商品/用途），没有才退回商户名/分类
                bill.itemName?.takeIf { it.isNotBlank() }
                    ?: bill.merchant.ifEmpty { bill.category },
                fontWeight = FontWeight.Medium,
                fontSize = 15.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                buildString {
                    append("$channelLabel · ${bill.category}")
                    // 标题已被商品名占用时，副标题补上商户/对方，信息不丢
                    if (!bill.itemName.isNullOrBlank() && bill.merchant.isNotBlank()) {
                        append(" · ${bill.merchant}")
                    }
                    if (!bill.confirmed) append(" · 待确认")
                    append(" · ${fmt.format(Date(bill.occurredAt))}")
                },
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Text(amountText, color = amountColor, fontWeight = FontWeight.Bold)
    }
}

/** 可选分类 */
private val CATEGORIES = listOf("餐饮", "交通", "网购", "日用", "充值", "红包", "转账", "工资", "理财", "其他")

/** 历史账单「商品/用途」一次性回填标记（SharedPreferences key） */
private const val KEY_ITEM_BACKFILL = "item_name_backfill_v3"

/** 一键校对配置（SharedPreferences key） */
private const val KEY_RECON_SERVER = "reconcile_server"
private const val KEY_RECON_TOKEN = "reconcile_token"
private const val KEY_RECON_DATE = "reconcile_date"

/**
 * 一键校对：从通知管家（notify-hub 服务端）拉指定日期的全部通知，
 * 重新走「解析 → 指纹去重 → 幂等入库」链路，把漏记的账补回来。
 *
 * 典型场景：MIUI 杀掉监听服务 / 重装后通知使用权失效导致当天账单漏记，
 * 而通知管家全程记录了通知，可直接用它对账。
 */
@Composable
private fun ReconcileDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { context.getSharedPreferences("autoledger", Context.MODE_PRIVATE) }
    val today = remember { SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(Date()) }

    var date by remember { mutableStateOf(prefs.getString(KEY_RECON_DATE, today) ?: today) }
    var serverUrl by remember {
        mutableStateOf(prefs.getString(KEY_RECON_SERVER, "http://192.168.100.20:3000") ?: "")
    }
    var token by remember { mutableStateOf(prefs.getString(KEY_RECON_TOKEN, "change-me") ?: "") }
    var running by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    fun runReconcile() {
        if (running) return
        running = true
        result = null
        errorMsg = null
        val url = serverUrl.trim()
        val tk = token.trim()
        val d = date.trim()
        scope.launch(Dispatchers.IO) {
            try {
                val day = NotifyHubClient.fetchLocalDay(url, tk, d)
                var hit = 0
                var added = 0
                var dup = 0
                for (m in day.messages) {
                    when (BillIngester.ingest(context, m.title, m.text, m.postedAt)) {
                        BillIngester.Result.NEW -> { hit++; added++ }
                        BillIngester.Result.DUPLICATE -> { hit++; dup++ }
                        null -> { /* 非账单通知，忽略 */ }
                    }
                }
                prefs.edit()
                    .putString(KEY_RECON_SERVER, url)
                    .putString(KEY_RECON_TOKEN, tk)
                    .putString(KEY_RECON_DATE, d)
                    .apply()
                android.util.Log.d("AutoLedger", "一键校对完成: $d 拉取${day.messages.size} 命中$hit 新增$added 去重$dup")
                result = buildString {
                    append("$d 共拉取 ${day.messages.size} 条通知")
                    append("\n命中账单 $hit 条：✅ 新入账 $added 笔，已存在跳过 $dup 笔")
                    if (day.messages.isEmpty()) append("\n（当日无通知：检查服务端地址/日期是否正确）")
                    else if (hit == 0) append("\n（有通知但未命中任何账单规则）")
                }
            } catch (e: Exception) {
                errorMsg = e.message ?: "校对失败"
            } finally {
                withContext(Dispatchers.Main) { running = false }
            }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!running) onDismiss() },
        title = { Text("一键校对（从通知管家）") },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                Text(
                    "从通知管家服务端拉取指定日期的全部通知，重新解析补账；已入账的自动去重，不会重复记账。",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = date,
                    onValueChange = { date = it },
                    label = { Text("校对日期（yyyy-MM-dd）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = serverUrl,
                    onValueChange = { serverUrl = it },
                    label = { Text("通知管家服务端地址") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = token,
                    onValueChange = { token = it },
                    label = { Text("访问令牌（X-Token）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                if (running) {
                    Text("校对中，请稍候…", fontSize = 13.sp)
                }
                result?.let {
                    Text(
                        it,
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Medium
                    )
                }
                errorMsg?.let {
                    Text("校对失败：$it", fontSize = 13.sp, color = Color(0xFFC62828))
                }
            }
        },
        confirmButton = {
            Button(onClick = { runReconcile() }, enabled = !running) {
                Text(if (running) "校对中…" else "开始校对")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !running) { Text("关闭") }
        }
    )
}

/** 判断商品/用途字段是否有效：至少 2 个文字或数字字符（过滤"）"这类解析残渣） */
private fun isMeaningfulItem(value: String?): Boolean =
    value != null && value.count { it.isLetter() || it.isDigit() } >= 2

/**
 * 账单编辑 / 手动补录对话框。
 *
 * - initial = null：手动记一笔（新建）
 * - initial 非空：编辑已有账单（转账待补录 → 补金额并确认；或修改分类/备注/删除）
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun EditBillDialog(
    initial: BillEntity?,
    onSave: (BillEntity) -> Unit,
    onDelete: (() -> Unit)?,
    onDismiss: () -> Unit
) {
    val isNew = initial == null
    var amountText by remember {
        mutableStateOf(
            initial?.amount?.takeIf { it > 0.0 }?.let { "%.2f".format(it) } ?: ""
        )
    }
    var direction by remember { mutableStateOf(initial?.direction ?: "EXPENSE") }
    var category by remember {
        mutableStateOf(
            initial?.category?.takeIf { it in CATEGORIES } ?: "餐饮"
        )
    }
    var merchant by remember { mutableStateOf(initial?.merchant ?: "") }
    var itemName by remember { mutableStateOf(initial?.itemName ?: "") }
    var remark by remember { mutableStateOf(initial?.remark ?: "") }
    var invalid by remember { mutableStateOf(false) }

    fun buildBill(): BillEntity? {
        val amount = amountText.toDoubleOrNull() ?: return null
        if (amount <= 0.0) return null
        val now = System.currentTimeMillis()
        return if (isNew) {
            BillEntity(
                fingerprint = "MANUAL|${UUID.randomUUID()}",
                channel = Channels.MANUAL,
                direction = direction,
                amount = amount,
                category = category,
                merchant = merchant.trim(),
                itemName = itemName.trim().ifEmpty { null },
                cardTail = null,
                remark = remark.trim().ifEmpty { null },
                rawText = "手动录入",
                occurredAt = now,
                createdAt = now,
                confirmed = true
            )
        } else {
            initial!!.copy(
                direction = direction,
                amount = amount,
                category = category,
                merchant = merchant.trim(),
                itemName = itemName.trim().ifEmpty { null },
                remark = remark.trim().ifEmpty { null },
                confirmed = true
            )
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                when {
                    isNew -> "手动记一笔"
                    initial?.confirmed == false -> "补录金额"
                    else -> "编辑账单"
                }
            )
        },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                OutlinedTextField(
                    value = amountText,
                    onValueChange = {
                        if (it.isEmpty() || it.matches(Regex("^\\d{0,7}(\\.\\d{0,2})?$"))) {
                            amountText = it
                            invalid = false
                        }
                    },
                    label = { Text("金额（元）") },
                    isError = invalid,
                    supportingText = if (invalid) {
                        { Text("请输入大于 0 的金额") }
                    } else null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Text("方向", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = direction == "EXPENSE",
                        onClick = { direction = "EXPENSE" },
                        label = { Text("支出") }
                    )
                    FilterChip(
                        selected = direction == "INCOME",
                        onClick = { direction = "INCOME" },
                        label = { Text("收入") }
                    )
                    FilterChip(
                        selected = direction == "REFUND",
                        onClick = { direction = "REFUND" },
                        label = { Text("退款") }
                    )
                }

                Text("分类", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    CATEGORIES.forEach { cat ->
                        FilterChip(
                            selected = category == cat,
                            onClick = { category = cat },
                            label = { Text(cat, fontSize = 12.sp) }
                        )
                    }
                }

                OutlinedTextField(
                    value = itemName,
                    onValueChange = { itemName = it },
                    label = { Text("商品 / 用途（可空）") },
                    placeholder = { Text("如：纯棉短袖T恤、拼多多支付（付费通）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = merchant,
                    onValueChange = { merchant = it },
                    label = { Text("商户 / 对方（可空）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = remark,
                    onValueChange = { remark = it },
                    label = { Text("备注（可空）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                initial?.let {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(6.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .padding(8.dp)
                    ) {
                        Text(
                            "原始信息（通知 / 短信原文）",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            it.rawText,
                            fontSize = 11.sp,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = {
                buildBill()?.let(onSave) ?: run { invalid = true }
            }) { Text("保存") }
        },
        dismissButton = {
            Row {
                if (onDelete != null) {
                    TextButton(onClick = onDelete) {
                        Text("删除", color = Color(0xFFC62828))
                    }
                }
                TextButton(onClick = onDismiss) { Text("取消") }
            }
        }
    )
}
