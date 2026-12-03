package com.example.multitimealarm.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters

class Converters {
    @TypeConverter
    fun taskTypeToString(type: TaskType): String = type.name

    /**
     * 未知类型回退到 DAILY 而不是抛异常。
     * 直接 valueOf 的话，库里一旦出现本版本不认识的类型（例如用新版本的备份恢复旧版本），
     * 读取整个列表的 Flow 会直接崩溃并且无法自愈。
     */
    @TypeConverter
    fun stringToTaskType(value: String): TaskType =
        runCatching { TaskType.valueOf(value) }.getOrDefault(TaskType.DAILY)

    @TypeConverter
    fun intervalUnitToString(unit: IntervalUnit): String = unit.name

    @TypeConverter
    fun stringToIntervalUnit(value: String): IntervalUnit =
        runCatching { IntervalUnit.valueOf(value) }.getOrDefault(IntervalUnit.MINUTE)
}

@Database(
    entities = [
        AlarmTaskEntity::class,
        AlarmTimeEntity::class,
        AlarmHistoryEntity::class,
        HolidayEntity::class,
    ],
    version = 13,
    exportSchema = true,
)
@TypeConverters(Converters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun alarmDao(): AlarmDao

    abstract fun holidayDao(): HolidayDao

    companion object {
        @Volatile
        private var instance: AppDatabase? = null

        /** v1 -> v2：新增星期/每月/间隔/贪睡配置字段 */
        private val MIGRATION_1_2 = object : androidx.room.migration.Migration(1, 2) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE alarm_tasks ADD COLUMN weekdaysMask INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE alarm_tasks ADD COLUMN monthDay INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE alarm_tasks ADD COLUMN intervalMinutes INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE alarm_tasks ADD COLUMN snoozeMinutes INTEGER NOT NULL DEFAULT 5")
                db.execSQL("ALTER TABLE alarm_tasks ADD COLUMN snoozeMaxCount INTEGER NOT NULL DEFAULT 3")
                db.execSQL("ALTER TABLE alarm_times ADD COLUMN snoozeCount INTEGER NOT NULL DEFAULT 0")
            }
        }

        /** v2 -> v3：时间点精确到秒；任务增加小憩标记（旧版小憩条目按名称归位） */
        private val MIGRATION_2_3 = object : androidx.room.migration.Migration(2, 3) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE alarm_times ADD COLUMN `second` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE alarm_tasks ADD COLUMN isNap INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE alarm_tasks SET isNap = 1 WHERE type = 'ONCE' AND name LIKE '小憩%'")
            }
        }

        /** v5 -> v6：每月类型支持多日期 */
        private val MIGRATION_5_6 = object : androidx.room.migration.Migration(5, 6) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE alarm_tasks ADD COLUMN monthDays TEXT NOT NULL DEFAULT ''")
            }
        }

        /** v4 -> v5：任务增加备注字段 */
        private val MIGRATION_4_5 = object : androidx.room.migration.Migration(4, 5) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE alarm_tasks ADD COLUMN note TEXT NOT NULL DEFAULT ''")
            }
        }

        /** v3 -> v4：修复在 v3 前创建的小憩条目未标记 isNap 的问题 */
        private val MIGRATION_3_4 = object : androidx.room.migration.Migration(3, 4) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("UPDATE alarm_tasks SET isNap = 1 WHERE type = 'ONCE' AND name LIKE '小憩%'")
            }
        }

        /**
         * v6 -> v7：同一任务内 (时, 分, 秒) 唯一。
         *
         * 先清理历史数据里已有的重复时间点（保留每组 id 最小的一条）再建唯一索引，
         * 否则已存在重复的库在建索引时直接失败。
         */
        private val MIGRATION_6_7 = object : androidx.room.migration.Migration(6, 7) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL(
                    "DELETE FROM alarm_times WHERE id NOT IN " +
                        "(SELECT MIN(id) FROM alarm_times GROUP BY taskId, hour, minute, second)"
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS " +
                        "`index_alarm_times_taskId_hour_minute_second` " +
                        "ON `alarm_times` (`taskId`, `hour`, `minute`, `second`)"
                )
            }
        }

        /** v7 -> v8：新增响铃历史表 */
        private val MIGRATION_7_8 = object : androidx.room.migration.Migration(7, 8) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `alarm_history` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`taskId` INTEGER NOT NULL, " +
                        "`taskName` TEXT NOT NULL, " +
                        "`timeId` INTEGER NOT NULL, " +
                        "`hour` INTEGER NOT NULL, " +
                        "`minute` INTEGER NOT NULL, " +
                        "`second` INTEGER NOT NULL, " +
                        "`triggeredAt` INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_alarm_history_triggeredAt` " +
                        "ON `alarm_history` (`triggeredAt`)"
                )
            }
        }

        /** v8 -> v9：每月"最后一天"选项；间隔循环支持 分钟/小时/天/月 */
        private val MIGRATION_8_9 = object : androidx.room.migration.Migration(8, 9) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `alarm_tasks` ADD COLUMN `monthLastDay` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `alarm_tasks` ADD COLUMN `intervalValue` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `alarm_tasks` ADD COLUMN `intervalUnit` TEXT NOT NULL DEFAULT 'MINUTE'")
                // 旧数据只有 intervalMinutes：能整除天的按天、能整除小时的按小时，其余保持分钟
                db.execSQL(
                    "UPDATE `alarm_tasks` SET " +
                        "`intervalUnit` = CASE " +
                        "WHEN `intervalMinutes` > 0 AND `intervalMinutes` % 1440 = 0 THEN 'DAY' " +
                        "WHEN `intervalMinutes` > 0 AND `intervalMinutes` % 60 = 0 THEN 'HOUR' " +
                        "ELSE 'MINUTE' END, " +
                        "`intervalValue` = CASE " +
                        "WHEN `intervalMinutes` > 0 AND `intervalMinutes` % 1440 = 0 THEN `intervalMinutes` / 1440 " +
                        "WHEN `intervalMinutes` > 0 AND `intervalMinutes` % 60 = 0 THEN `intervalMinutes` / 60 " +
                        "ELSE `intervalMinutes` END " +
                        "WHERE `type` = 'INTERVAL'"
                )
            }
        }

        /** v10 -> v11：间隔循环新增开始日期（为空时沿用创建日） */
        private val MIGRATION_10_11 = object : androidx.room.migration.Migration(10, 11) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `alarm_tasks` ADD COLUMN `intervalStartEpochDay` INTEGER")
            }
        }

        /** v11 -> v12：响铃历史增加"漏响"标记（计划该响但没有响铃记录的补记） */
        private val MIGRATION_11_12 = object : androidx.room.migration.Migration(11, 12) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `alarm_history` ADD COLUMN `missed` INTEGER NOT NULL DEFAULT 0"
                )
            }
        }

        /** v9 -> v10：新增倒计时任务标记；旧"小憩"条目并入普通闹钟（小憩入口已移除） */
        private val MIGRATION_9_10 = object : androidx.room.migration.Migration(9, 10) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `alarm_tasks` ADD COLUMN `isCountdown` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE `alarm_tasks` SET `isNap` = 0 WHERE `isNap` = 1")
            }
        }

        /**
         * v12 -> v13：新增法定节假日排除规则与本地节假日库。
         *
         * 三个开关默认关闭，升级后已有闹钟的行为不变；节假日表初始为空，
         * 首次联网同步前所有日期都按普通日期处理（不会因为缺数据而停摆）。
         */
        private val MIGRATION_12_13 = object : androidx.room.migration.Migration(12, 13) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `alarm_tasks` ADD COLUMN `skipHolidays` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `alarm_tasks` ADD COLUMN `skipWeekends` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `alarm_tasks` ADD COLUMN `ringOnMakeUpDays` INTEGER NOT NULL DEFAULT 0")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `holiday_days` (" +
                        "`epochDay` INTEGER PRIMARY KEY NOT NULL, " +
                        "`year` INTEGER NOT NULL, " +
                        "`holiday` INTEGER NOT NULL, " +
                        "`name` TEXT NOT NULL)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_holiday_days_year` " +
                        "ON `holiday_days` (`year`)"
                )
            }
        }

        fun getInstance(context: Context): AppDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "multitime_alarm.db",
                )
                    .addMigrations(
                        MIGRATION_1_2,
                        MIGRATION_2_3,
                        MIGRATION_3_4,
                        MIGRATION_4_5,
                        MIGRATION_5_6,
                        MIGRATION_6_7,
                        MIGRATION_7_8,
                        MIGRATION_8_9,
                        MIGRATION_9_10,
                        MIGRATION_10_11,
                        MIGRATION_11_12,
                        MIGRATION_12_13,
                    )
                    .build()
                    .also { instance = it }
            }
    }
}
