package com.wucon.autoledger.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Delete
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

/**
 * 账单实体：微信 / 拼多多 / 银行卡短信 / 手动 四类账单统一入库。
 *
 * 去重设计：fingerprint 列建唯一索引，重复通知/重复短信插入时
 * 走 OnConflictStrategy.IGNORE 直接丢弃，从存储层根治重复记账。
 */
@Entity(
    tableName = "bills",
    indices = [Index(value = ["fingerprint"], unique = true)]
)
data class BillEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /** 去重指纹：SHA-256(渠道|方向|金额|分钟级时间) */
    val fingerprint: String,
    /** 渠道：WECHAT / PDD / BANK_SMS / MANUAL */
    val channel: String,
    /** 方向：EXPENSE / INCOME / REFUND */
    val direction: String,
    val amount: Double,
    /** 分类：餐饮 / 网购 / 交通 / 工资 ... */
    val category: String,
    /** 商户名（短信渠道可为空） */
    val merchant: String,
    /**
     * 商品 / 消费用途（尽力识别，可能为空）：
     * - 拼多多：商品标题（如"纯棉短袖T恤 男"）
     * - 银行短信/通知：交易用途描述（如"拼多多支付（付费通）网上支付"）
     * - 微信：通知里带"商品：xxx"时提取
     */
    val itemName: String? = null,
    /** 银行卡尾号（仅银行卡短信渠道） */
    val cardTail: String?,
    val remark: String?,
    /** 原始通知/短信文本，便于人工核对与正则调优 */
    val rawText: String,
    /** 交易发生时间（epoch 毫秒） */
    val occurredAt: Long,
    /** 入库时间 */
    val createdAt: Long,
    /** false = 待确认队列（解析置信度低，需人工核对） */
    val confirmed: Boolean = true
)

@Dao
interface BillDao {

    @Query("SELECT * FROM bills ORDER BY occurredAt DESC")
    fun observeAll(): Flow<List<BillEntity>>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(bill: BillEntity): Long

    @Update
    suspend fun update(bill: BillEntity)

    @Delete
    suspend fun delete(bill: BillEntity)

    @Query("SELECT COUNT(*) FROM bills WHERE fingerprint = :fingerprint")
    suspend fun countByFingerprint(fingerprint: String): Int
}

@Database(entities = [BillEntity::class], version = 2, exportSchema = false)
abstract class AppDatabase : RoomDatabase() {
    abstract fun billDao(): BillDao

    companion object {
        /** v1 → v2：新增 itemName 列（商品/消费用途），存量数据该列留空 */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE bills ADD COLUMN itemName TEXT")
            }
        }
    }
}

/** 单例仓库：监听器 / 接收器 / UI 共用 */
object LedgerRepository {

    @Volatile
    private var db: AppDatabase? = null

    fun get(context: Context): AppDatabase =
        db ?: synchronized(this) {
            db ?: Room.databaseBuilder(
                context.applicationContext,
                AppDatabase::class.java,
                "autoledger.db"
            )
                .addMigrations(AppDatabase.MIGRATION_1_2)
                .build()
                .also { db = it }
        }

    fun billDao(context: Context): BillDao = get(context).billDao()
}
