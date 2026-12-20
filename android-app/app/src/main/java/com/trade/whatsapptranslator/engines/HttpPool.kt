package com.trade.whatsapptranslator.engines

import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

object HttpPool {
    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(6, 5, TimeUnit.MINUTES))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun formatHttpError(provider: String, code: Int, body: String): String {
        val snippet = body.trim().take(180)
        return when (code) {
            401 -> "[$provider] 认证失败 (401)：请检查 API Key 是否填写正确或已失效。"
            402 -> "[$provider] 余额不足 (402)：请检查账号额度。"
            404 -> "[$provider] 模型或接口地址不存在 (404)：请检查 Base URL 与模型名。($snippet)"
            429 -> "[$provider] 请求频率超限 (429)：请稍后重试或检查并发限额。"
            in 500..599 -> "[$provider] 服务端临时异常 ($code)：$snippet"
            else -> "[$provider] HTTP $code 错误：$snippet"
        }
    }
}
