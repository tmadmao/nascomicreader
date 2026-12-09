package com.nascomic.reader

import android.app.Application
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * 进程入口。除启动计数外不放别的初始化，冷启动路径越短越好。
 */
class NasComicApp : Application() {

    override fun onCreate() {
        super.onCreate()
        CoroutineScope(Dispatchers.IO).launch { reportStart() }
    }

    /**
     * 只上报一件事：应用启动了。
     *
     * 不报书目、路径、阅读进度、账号与设备型号，不写任何设备标识；会话 ID 每次进程启动
     * 重新生成、不落盘。服务端另外按「当天的盐 + 客户端 IP + 系统版本/语言」算一个当日
     * 用户哈希，盐每日轮换并即时删除，所以同一天内重复安装、多次打开只算一个人，
     * 跨天则无法关联同一台设备。
     *
     * 后台的 Users 是「日均去重人数」，不是累计装机数——加持久标识才能算出后者，
     * 那与不收集设备信息的口径冲突，别加。
     *
     * 计数失败不影响使用：异常就地吞掉，不提示、不重试。
     */
    private fun reportStart() {
        runCatching {
            val timestamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.format(Date())
            val body = JSONObject().apply {
                put("timestamp", timestamp)
                put("sessionId", UUID.randomUUID().toString())
                put("eventName", "app_started")
                put("systemProps", JSONObject().apply {
                    put("isDebug", BuildConfig.DEBUG)
                    put("osName", "Android")
                    put("osVersion", Build.VERSION.RELEASE)
                    put("locale", Locale.getDefault().language)
                    put("appVersion", BuildConfig.VERSION_NAME)
                    put("appBuildNumber", BuildConfig.VERSION_CODE.toString())
                    put("sdkVersion", "nascomic@1")
                })
                put("props", JSONObject())
            }
            val request = Request.Builder()
                .url(APTABASE_URL)
                .header("App-Key", APTABASE_KEY)
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()
            val client = OkHttpClient.Builder()
                .callTimeout(5, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false)
                .followRedirects(false)
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) Log.w(TAG, "analytics HTTP ${response.code}")
            }
        }.onFailure { Log.w(TAG, "analytics unavailable: ${it.javaClass.simpleName}") }
    }

    private companion object {
        const val TAG = "NasComicStart"
        const val APTABASE_URL = "https://us.aptabase.com/api/v0/event"
        const val APTABASE_KEY = "A-US-6169845345"
    }
}
