package com.example.multitimealarm.util

import android.content.Context

/**
 * 响铃行为设置：翻转静音、音量键静音、渐增音量。
 *
 * 三项均默认关闭，由用户在设置页按需开启；所有开关在响铃开始时读取，
 * 修改后下次响铃生效（音量键静音在响铃页会实时读取，便于关闭后立刻恢复系统音量键行为）。
 */
object RingBehaviorStore {

    private const val PREFS_NAME = "app_settings"
    private const val KEY_FLIP_MUTE = "ring_flip_mute"
    private const val KEY_VOLUME_KEY_MUTE = "ring_volume_key_mute"
    private const val KEY_GRADUAL_VOLUME = "ring_gradual_volume"

    /** 翻转静音：响铃时把手机从屏幕朝上翻到朝下，按任务配置贪睡 */
    fun isFlipMuteEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_FLIP_MUTE, false)

    fun setFlipMuteEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_FLIP_MUTE, enabled).apply()
    }

    /** 音量键静音：响铃时按音量加 / 减键，按任务配置贪睡 */
    fun isVolumeKeyMuteEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_VOLUME_KEY_MUTE, false)

    fun setVolumeKeyMuteEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_VOLUME_KEY_MUTE, enabled).apply()
    }

    /** 渐增音量：响铃后由低到高逐渐增加到最大音量 */
    fun isGradualVolumeEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_GRADUAL_VOLUME, false)

    fun setGradualVolumeEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_GRADUAL_VOLUME, enabled).apply()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
