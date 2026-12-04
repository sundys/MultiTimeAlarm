package com.example.multitimealarm.util

import android.content.Context
import android.content.Intent
import android.media.RingtoneManager
import android.net.Uri
import android.util.Log
import java.io.File
import java.io.IOException
import java.util.Locale

/**
 * 闹钟铃声配置存储。
 * 存储值：null = 系统默认；"silent" = 静音（仅振动）；其他 = 铃声 URI 字符串。
 *
 * 用户选的自定义铃声会**拷贝进应用私有目录**再记录文件路径：
 * 系统铃声选择器返回的 content:// 只带一次性读权限，重启/换机/被清理后就读不到了，
 * 那时 MediaPlayer 打不开文件只能退化成「只振动不出声」，用户会以为闹钟坏了。
 * 拷贝失败（文件过大、源不可读）时才退回直接引用原 URI，并尽力申请持久化权限。
 * 文件丢失时回退系统默认铃声——宁可响错声音，也不能静默。
 */
object RingtoneStore {

    private const val TAG = "RingtoneStore"

    private const val PREFS_NAME = "app_settings"
    private const val KEY_RINGTONE = "alarm_ringtone"
    private const val KEY_NAME = "alarm_ringtone_name"
    const val SILENT = "silent"

    /** 拷贝上限：铃声几 MB 足够，超过则直接引用原 URI，避免把整首歌拷进私有目录 */
    private const val MAX_COPY_BYTES = 20L * 1024 * 1024
    private const val DIR_NAME = "ringtone"
    private const val BASE_NAME = "alarm_ringtone"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** pickedUri 为 null 表示用户在系统选择器中选择了"静音" */
    fun save(context: Context, pickedUri: Uri?) {
        // 名称要在拷贝前读：拷贝后原 URI 不一定还能再打开
        val name = when {
            pickedUri == null -> "静音（仅振动）"
            else -> titleOf(context, pickedUri)
        }
        val copied = pickedUri?.let { copyToPrivateStorage(context, it) }
        if (pickedUri != null) takePersistablePermission(context, pickedUri)
        val stored = when {
            pickedUri == null -> SILENT
            copied != null -> Uri.fromFile(copied).toString()
            else -> pickedUri.toString()
        }
        deleteOtherCopies(context, copied)
        prefs(context).edit()
            .putString(KEY_RINGTONE, stored)
            .putString(KEY_NAME, name)
            .apply()
    }

    private fun loadRaw(context: Context): String? =
        prefs(context).getString(KEY_RINGTONE, null)

    /** 解析为可播放的铃声 URI；静音返回 null */
    fun resolveUri(context: Context): Uri? {
        // 重启后首次解锁前读不到 credential 存储的自定义铃声，直接回退系统默认铃声，
        // 避免直接启动阶段访问 CE SharedPreferences 抛异常导致整个响铃失败
        if (!isUserUnlocked(context)) return defaultAlarmUri()
        return when (val raw = loadRaw(context)) {
            SILENT -> null
            null -> defaultAlarmUri()
            else -> resolveStored(raw)
        }
    }

    private fun isUserUnlocked(context: Context): Boolean = runCatching {
        context.getSystemService(android.os.UserManager::class.java)?.isUserUnlocked ?: true
    }.getOrDefault(true)

    /** 私有目录里的拷贝优先，文件不在了就回退系统默认铃声 */
    private fun resolveStored(raw: String): Uri? {
        val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return defaultAlarmUri()
        if (uri.scheme == "file") {
            val path = uri.path
            if (path != null && File(path).exists()) return uri
            Log.w(TAG, "自定义铃声文件已丢失，回退系统默认铃声")
            return defaultAlarmUri()
        }
        return uri
    }

    private fun defaultAlarmUri(): Uri? =
        RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)

    /** 当前铃声的展示名；旧版本只存了 URI 时现算一次 */
    fun displayName(context: Context): String {
        val raw = loadRaw(context)
        val storedName = prefs(context).getString(KEY_NAME, null)
        return when {
            raw == SILENT -> "静音（仅振动）"
            raw == null -> "系统默认"
            !storedName.isNullOrBlank() -> storedName
            else -> titleOf(context, runCatching { Uri.parse(raw) }.getOrNull())
        }
    }

    private fun titleOf(context: Context, uri: Uri?): String {
        if (uri == null) return "自定义铃声"
        return runCatching { RingtoneManager.getRingtone(context, uri)?.getTitle(context) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: "自定义铃声"
    }

    /**
     * 把选中的铃声复制到 filesDir/ringtone/ 下。
     * 返回拷贝好的文件；源不可读、为空或超过 [MAX_COPY_BYTES] 时返回 null（调用方退回直接引用）。
     */
    private fun copyToPrivateStorage(context: Context, uri: Uri): File? {
        return runCatching {
            val dir = File(context.filesDir, DIR_NAME).apply { mkdirs() }
            val target = File(dir, BASE_NAME + extensionOf(context, uri))
            // 已经是这份拷贝本身（重复保存同一铃声）：不再自我复制
            val sourcePath = if (uri.scheme == "file") uri.path else null
            if (sourcePath != null && File(sourcePath).absolutePath == target.absolutePath) {
                return@runCatching target
            }
            val input = context.contentResolver.openInputStream(uri)
                ?: throw IOException("无法读取所选铃声")
            val temp = File(dir, "$BASE_NAME.part")
            try {
                input.use { src ->
                    temp.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            val read = src.read(buf)
                            if (read == -1) break
                            total += read
                            if (total > MAX_COPY_BYTES) throw IOException("铃声文件过大（超过 ${MAX_COPY_BYTES / 1024 / 1024}MB）")
                            out.write(buf, 0, read)
                        }
                    }
                }
                if (temp.length() == 0L) throw IOException("铃声文件为空")
                if (target.exists()) runCatching { target.delete() }
                if (!temp.renameTo(target)) throw IOException("保存铃声失败")
            } catch (e: Exception) {
                runCatching { temp.delete() }
                throw e
            }
            target
        }.onFailure {
            Log.w(TAG, "铃声拷贝失败，改为直接引用原 URI", it)
        }.getOrNull()
    }

    private fun takePersistablePermission(context: Context, uri: Uri) {
        // 只有 DocumentsProvider 的 URI 支持持久化授权；其他情况会抛异常，忽略即可
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        }
    }

    /** 删除除 [keep] 以外的旧拷贝（换铃声后不留下多个音频占空间） */
    private fun deleteOtherCopies(context: Context, keep: File?) {
        File(context.filesDir, DIR_NAME).listFiles()
            ?.filter { keep == null || it.absolutePath != keep.absolutePath }
            ?.forEach { runCatching { it.delete() } }
    }

    /** 按 MIME / 原文件名推断扩展名（只影响可读性，播放靠内容识别） */
    private fun extensionOf(context: Context, uri: Uri): String {
        val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull()
        val fromMime = when (mime) {
            "audio/mpeg", "audio/mp3" -> "mp3"
            "audio/ogg", "audio/vorbis", "application/ogg" -> "ogg"
            "audio/mp4", "audio/aac", "audio/m4a", "audio/x-m4a" -> "m4a"
            "audio/wav", "audio/x-wav", "audio/wave" -> "wav"
            "audio/flac", "audio/x-flac" -> "flac"
            "audio/amr" -> "amr"
            "audio/midi", "audio/x-midi" -> "mid"
            else -> null
        }
        if (fromMime != null) return ".$fromMime"
        val fromPath = uri.lastPathSegment?.substringAfterLast('.', "")?.lowercase(Locale.ROOT).orEmpty()
        return if (fromPath in AUDIO_EXTENSIONS) ".$fromPath" else ".audio"
    }

    private val AUDIO_EXTENSIONS = setOf(
        "mp3", "ogg", "oga", "m4a", "aac", "wav", "flac", "amr", "mid", "midi", "opus", "weba",
    )
}
