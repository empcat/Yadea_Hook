package com.ghhccghk.yadeahook

import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 把雅迪智行 App 当前会话的 Bearer token 上报到自建 VPS，供 Home Assistant 拉取。
 *
 * 只是复用 App 已有的会话：不登录、不刷新、不改写任何请求，所以不会把手机 App 顶下线。
 * 触发点：LoginCaptureHook 捕获到登录 token 或任意请求的 Authorization 头时调用
 * [onToken]；同一 token 最多 10 分钟上报一次，另外每 30 分钟定时重发一次（App 进程存活期间）。
 */
object TokenSync {
    private const val TAG = "YadeaTokenSync"
    private const val ENDPOINT = "https://zbi.ylobo.com/yadea/token.php"
    private const val MIN_INTERVAL_MS = 10 * 60 * 1000L
    private const val PERIODIC_MINUTES = 30L
    private const val TIMEOUT_MS = 15_000

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "YadeaTokenSync").apply { isDaemon = true }
    }
    private val scheduler = ScheduledThreadPoolExecutor(1) { r ->
        Thread(r, "YadeaTokenSyncPeriodic").apply { isDaemon = true }
    }

    @Volatile private var lastToken: String = ""
    @Volatile private var lastAttemptAt: Long = 0L
    @Volatile private var periodicStarted: Boolean = false

    fun onToken(token: String?) {
        if (token.isNullOrBlank()) return
        val now = System.currentTimeMillis()
        if (token == lastToken && now - lastAttemptAt < MIN_INTERVAL_MS) return
        lastToken = token
        lastAttemptAt = now
        startPeriodic()
        executor.execute { push(token) }
    }

    private fun startPeriodic() {
        if (periodicStarted) return
        synchronized(this) {
            if (periodicStarted) return
            periodicStarted = true
            scheduler.scheduleAtFixedRate({
                val token = lastToken
                if (token.isNotBlank()) {
                    lastAttemptAt = System.currentTimeMillis()
                    executor.execute { push(token) }
                }
            }, PERIODIC_MINUTES, PERIODIC_MINUTES, TimeUnit.MINUTES)
        }
    }

    private fun push(token: String) {
        try {
            val account = extractAccount(token)
            val body = JSONObject().apply {
                put("token", token)
                if (account.isNotBlank()) put("account", account)
            }.toString()
            val conn = (URL(ENDPOINT).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            try {
                conn.outputStream.use { out ->
                    OutputStreamWriter(out, StandardCharsets.UTF_8).use { it.write(body) }
                }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val resp = stream?.use { it.readBytes().toString(StandardCharsets.UTF_8) } ?: ""
                if (code in 200..299) {
                    Log.i(TAG, "token sync ok account=$account")
                } else {
                    Log.w(TAG, "token sync failed HTTP $code $resp")
                }
            } finally {
                conn.disconnect()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "token sync error: ${t.message}")
        }
    }

    private fun extractAccount(token: String): String {
        return try {
            val parts = token.split('.')
            if (parts.size < 2) return ""
            val payload = Base64.decode(parts[1], Base64.URL_SAFE or Base64.NO_WRAP)
            val json = JSONObject(String(payload, StandardCharsets.UTF_8))
            val userInfo = json.optString("userInfo")
            if (userInfo.isBlank()) "" else JSONObject(userInfo).optString("mobile")
        } catch (_: Throwable) {
            ""
        }
    }
}
