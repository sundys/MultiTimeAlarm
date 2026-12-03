package com.example.multitimealarm.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface HolidayDao {

    /** 全量节假日数据，数据变更后让闹钟列表 / 下次响铃重新计算 */
    @Query("SELECT * FROM holiday_days")
    fun observeAll(): Flow<List<HolidayEntity>>

    @Query("SELECT * FROM holiday_days")
    suspend fun getAll(): List<HolidayEntity>

    /** 已同步的年份（升序），用于判断缺哪一年、设置页展示数据覆盖范围 */
    @Query("SELECT DISTINCT year FROM holiday_days ORDER BY year")
    suspend fun getYears(): List<Int>

    @Query("DELETE FROM holiday_days WHERE year = :year")
    suspend fun deleteYear(year: Int)

    /** 冲突时覆盖：同一天以最新一次同步结果为准 */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(rows: List<HolidayEntity>)
}
