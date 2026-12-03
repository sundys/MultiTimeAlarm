package com.example.multitimealarm

import android.app.Application
import android.util.Log
import com.example.multitimealarm.notify.AlarmNotifier
import com.example.multitimealarm.scheduler.AlarmScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class MultiTimeAlarmApp : Application() {

    val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        AlarmNotifier.ensureChannel(this)
        // 冷启动时兜底重调度一次（覆盖 BOOT_COMPLETED 之外的进程被杀场景）。
        // 调度异常只记日志不崩溃，否则任何 ROM 差异都会造成启动即闪退的死循环。
        applicationScope.launch {
            // 更新安装完成后进程会被替换，这里在冷启动时清理已安装的旧安装包
            runCatching {
                com.example.multitimealarm.util.UpdateDownloader.cleanupInstalledApks(this@MultiTimeAlarmApp)
            }.onFailure { Log.w("MultiTimeAlarmApp", "清理安装包失败", it) }
            runCatching {
                // 漏响检测必须排在重排之前：重排会先取消再重新登记计划，
                // 跑晚了就把这次要判定的计划覆盖掉了
                com.example.multitimealarm.scheduler.MissedAlarmChecker
                    .checkAndRecord(this@MultiTimeAlarmApp)
            }.onFailure {
                Log.e("MultiTimeAlarmApp", "漏响检测失败", it)
            }
            runCatching {
                AlarmScheduler.rescheduleAll(this@MultiTimeAlarmApp)
            }.onFailure {
                Log.e("MultiTimeAlarmApp", "启动重调度失败", it)
            }
            // 冷启动同样兜底恢复倒计时闹钟（进程被杀后 AlarmManager 注册可能已被 ROM 清理）
            runCatching {
                com.example.multitimealarm.scheduler.TimerScheduler.restore(this@MultiTimeAlarmApp)
            }.onFailure {
                Log.e("MultiTimeAlarmApp", "倒计时恢复失败", it)
            }
            // 常驻通知跟随最新的下个闹钟（设置里开启时才显示）
            runCatching {
                AlarmNotifier.refreshNextAlarmNotification(this@MultiTimeAlarmApp)
            }.onFailure {
                Log.w("MultiTimeAlarmApp", "刷新下个闹钟通知失败", it)
            }
        }
        // 法定节假日数据补全：单独协程，网络慢不耽误上面的闹钟重排。
        // 首次打开应用时把当年（11/25 后含次年）的放假与补班数据同步到本地 Room。
        applicationScope.launch {
            runCatching {
                com.example.multitimealarm.data.HolidayUpdater.ensureFresh(this@MultiTimeAlarmApp)
            }.onFailure { Log.w("MultiTimeAlarmApp", "节假日数据同步失败", it) }
        }
    }
}
