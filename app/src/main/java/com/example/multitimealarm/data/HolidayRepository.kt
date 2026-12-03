package com.example.multitimealarm.data

import android.content.Context
import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * 节假日数据库读写。
 *
 * 网络数据只在这里落库，闹钟调度与界面都读本地 Room，
 * 因此断网、接口限流都不会影响闹钟响铃（只是不会更新放假安排）。
 */
class HolidayRepository(context: Context) {

    private val db = AppDatabase.getInstance(context)
    private val dao = db.holidayDao()

    /** 全量数据的响应式视图，数据更新后列表与「下次响铃」自动重算 */
    fun observeCalendar(): Flow<HolidayCalendar> =
        dao.observeAll().map { HolidayCalendar.from(it) }

    suspend fun loadCalendar(): HolidayCalendar = HolidayCalendar.from(dao.getAll())

    suspend fun years(): List<Int> = dao.getYears()

    /**
     * 拉取并整体替换某一年的数据。
     *
     * 先完整下载解析、再开事务替换：网络或解析失败时旧数据原样保留，
     * 不会出现「拉到一半把已有的放假数据删了」的情况。
     *
     * @return 写入的天数
     */
    suspend fun syncYear(year: Int): Int {
        val days = HolidayApi.fetchYear(year)
        if (days.isEmpty()) throw IllegalStateException("$year 年没有返回任何节假日数据")
        val rows = days.map { HolidayEntity(it.date.toEpochDay(), year, it.holiday, it.name) }
        db.withTransaction {
            dao.deleteYear(year)
            dao.insertAll(rows)
        }
        return rows.size
    }
}
