package com.example.multitimealarm.data

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate

/**
 * 法定节假日数据源。
 *
 * 主源：Timor 节假日 API（免费免 Key，返回全年放假与调休补班安排）
 * 备用：NateScarlet/holiday-cn 的静态 JSON（国务院公告数据，经 jsDelivr 分发）
 *
 * 解析函数是纯函数，单独暴露给单元测试；网络请求只在 [fetchYear] 里做。
 */
object HolidayApi {

    /** 一天的数据：是否放假 + 节日 / 补班名称 */
    data class Day(val date: LocalDate, val holiday: Boolean, val name: String)

    /**
     * 获取失败的原因分类。
     *
     * 分开是为了给用户一句能行动的话：断网提示检查网络，服务异常提示稍后重试，
     * 数据没公布则不必当成错误；具体的技术细节放在 [cause] 里只写日志。
     */
    sealed class FetchException(message: String, cause: Throwable? = null) :
        Exception(message, cause) {
        /** 网络不可用：无网络、DNS 失败、连接 / 读取超时等 */
        class Network(message: String, cause: Throwable? = null) : FetchException(message, cause)

        /** 服务端可达但返回异常：HTTP 错误码、响应不是预期的 JSON 等 */
        class Service(message: String, cause: Throwable? = null) : FetchException(message, cause)

        /** 该年份安排尚未公布：接口正常，但没有任何放假 / 补班数据 */
        class NotPublished(val year: Int) : FetchException("$year 年节假日安排尚未公布")
    }

    /** 非 2xx 的响应：用于和真正的网络异常区分开 */
    private class HttpStatusException(val code: Int) : IOException("HTTP $code")

    private const val TIMOR_URL = "https://timor.tech/api/holiday/year/%d/"
    private const val HOLIDAY_CN_URL =
        "https://cdn.jsdelivr.net/gh/NateScarlet/holiday-cn@master/%d.json"

    /** 响应体积上限：正常全年数据只有几十 KB，防止异常响应把内存打满 */
    private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024

    private const val CONNECT_TIMEOUT_MS = 8000
    private const val READ_TIMEOUT_MS = 10000

    /**
     * 获取某年的全年数据；两个数据源依次尝试，都失败时抛出分类后的 [FetchException]。
     *
     * 只返回有明确放假 / 补班标记的日期，普通周末不返回（客户端按星期判断）。
     */
    fun fetchYear(year: Int): List<Day> {
        val errors = mutableListOf<Exception>()
        val sources = listOf<Pair<String, (String, Int) -> List<Day>>>(
            "Timor" to ::parseTimor,
            "holiday-cn" to ::parseHolidayCn,
        )
        for ((name, parser) in sources) {
            val url = if (name == "Timor") TIMOR_URL.format(year) else HOLIDAY_CN_URL.format(year)
            try {
                val days = parser(httpGet(url), year)
                if (days.isNotEmpty()) return days
                // 接口正常但没有数据：多半是该年份安排还没公布
                errors += FetchException.NotPublished(year)
            } catch (e: Exception) {
                errors += classify(e, year)
            }
        }
        throw mergeErrors(errors, year)
    }

    /** 把底层异常归入用户可理解的类别 */
    private fun classify(error: Exception, year: Int): Exception = when (error) {
        is FetchException -> error
        is HttpStatusException ->
            if (error.code == 404) FetchException.NotPublished(year)
            else FetchException.Service("服务返回 HTTP ${error.code}", error)
        is java.net.UnknownHostException -> FetchException.Network("网络不可用", error)
        is java.net.ConnectException -> FetchException.Network("网络不可用", error)
        is java.net.SocketTimeoutException -> FetchException.Network("网络超时", error)
        is java.net.SocketException -> FetchException.Network("网络异常", error)
        is IOException -> FetchException.Network("网络异常", error)
        else -> FetchException.Service("返回数据异常", error)
    }

    /**
     * 两个数据源都失败时，挑一个对用户最有用的结论：
     * 网络问题优先（用户能直接处理），其次是服务异常，最后才是「尚未公布」。
     */
    private fun mergeErrors(errors: List<Exception>, year: Int): FetchException {
        val network = errors.firstOrNull { it is FetchException.Network }
        if (network != null) return FetchException.Network("网络不可用", network)
        val service = errors.firstOrNull { it is FetchException.Service }
        if (service != null) return FetchException.Service("节假日服务暂时不可用", service)
        return FetchException.NotPublished(year)
    }

    /**
     * 解析 Timor 全年接口。
     *
     * `holiday` 对象里 `holiday=true` 是放假、`holiday=false` 是调休补班；
     * key 是 `MM-dd`，条目里通常还有完整的 `date`，以 `date` 为准。
     */
    internal fun parseTimor(body: String, year: Int): List<Day> {
        val root = JSONObject(body)
        val code = root.optInt("code", -1)
        if (code != 0) throw IllegalStateException("接口返回码 $code")
        val holiday = root.optJSONObject("holiday") ?: return emptyList()
        val result = mutableListOf<Day>()
        val keys = holiday.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val item = holiday.optJSONObject(key) ?: continue
            // date 缺失时用「年份 + MM-dd」拼出来，兼容只给 key 的旧响应
            val dateText = item.optString("date").takeIf { it.length >= 10 } ?: "$year-$key"
            val date = runCatching { LocalDate.parse(dateText.take(10)) }.getOrNull() ?: continue
            if (date.year != year) continue
            result += Day(
                date = date,
                holiday = item.optBoolean("holiday", false),
                name = item.optString("name").trim(),
            )
        }
        return result.distinctBy { it.date }.sortedBy { it.date }
    }

    /**
     * 解析 holiday-cn 的静态 JSON。
     *
     * 结构：`{"year":2026,"days":[{"name":"元旦","date":"2026-01-01","isOffDay":true}, …]}`
     * `isOffDay=true` 为放假，`false` 为调休补班。
     */
    internal fun parseHolidayCn(body: String, year: Int): List<Day> {
        val root = JSONObject(body)
        val days = root.optJSONArray("days") ?: return emptyList()
        val result = mutableListOf<Day>()
        for (i in 0 until days.length()) {
            val item = days.optJSONObject(i) ?: continue
            val date = runCatching { LocalDate.parse(item.optString("date").take(10)) }
                .getOrNull() ?: continue
            if (date.year != year) continue
            result += Day(
                date = date,
                holiday = item.optBoolean("isOffDay", false),
                name = item.optString("name").trim(),
            )
        }
        return result.distinctBy { it.date }.sortedBy { it.date }
    }

    private fun httpGet(url: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "MultiTimeAlarm/1.0 (Android)")
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val bytes = stream?.use { readLimited(it) } ?: ByteArray(0)
            if (code !in 200..299) {
                // 只抛状态码：调用方按 404 / 其他错误码区分为「未公布」或「服务异常」
                throw HttpStatusException(code)
            }
            return bytes.toString(Charsets.UTF_8)
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    private fun readLimited(input: java.io.InputStream): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            out.write(buffer, 0, read)
            if (out.size() > MAX_RESPONSE_BYTES) {
                throw IOException("响应体积异常")
            }
        }
        return out.toByteArray()
    }
}
