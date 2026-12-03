package com.example.multitimealarm.util

import android.app.ActivityManager
import android.content.Context

/**
 * 「隐藏最近任务卡片」设置。
 *
 * 开启后把本应用的任务标记为 `excludeFromRecents`：多任务界面里不再显示本应用，
 * 用户也就无法把它从最近任务里划掉（那是国产 ROM 上闹钟被悄悄关掉的常见原因之一）。
 *
 * 注意这只能挡住"用户手滑划掉"，不能阻止系统回收进程——真正的可靠性仍然依赖
 * AlarmManager 的注册，见 docs/开发文档.md 的「闹钟可靠性」一节。
 */
object RecentsStore {

    private const val PREFS_NAME = "app_settings"
    private const val KEY_HIDE_FROM_RECENTS = "hide_from_recents"

    fun isHidden(context: Context): Boolean =
        prefs(context).getBoolean(KEY_HIDE_FROM_RECENTS, false)

    /** 写入设置并立即应用到当前任务 */
    fun setHidden(context: Context, hidden: Boolean) {
        prefs(context).edit().putBoolean(KEY_HIDE_FROM_RECENTS, hidden).apply()
        apply(context)
    }

    /**
     * 把设置应用到本应用当前的全部任务。
     *
     * 任务被系统重建（例如进程被回收后重新打开）后标记会丢失，
     * 所以每次回到前台都要重新应用一次。
     */
    fun apply(context: Context) {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return
        val hidden = isHidden(context)
        // 个别 ROM 的 ActivityManager 实现可能抛异常（如未授权查询任务），失败不影响闹钟
        runCatching {
            manager.appTasks.forEach { it.setExcludeFromRecents(hidden) }
        }
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
