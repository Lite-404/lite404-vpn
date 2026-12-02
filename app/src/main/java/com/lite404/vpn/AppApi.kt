package com.lite404.vpn

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.provider.Settings
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.security.MessageDigest
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/** Токен из бота: L404-<base64url {"a":"host:port","f":"sha256 сертификата","k":"секрет"}>. */
data class Token(val addr: String, val fp: String, val key: String) {
    companion object {
        fun parse(raw: String): Token? {
            val s = raw.trim().replace("\\s".toRegex(), "")
            if (!s.startsWith("L404-")) return null
            return try {
                val json = String(Base64.decode(s.substring(5), Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP))
                val o = JSONObject(json)
                val t = Token(o.getString("a"), o.getString("f").lowercase(), o.getString("k"))
                if (t.addr.isBlank() || t.fp.length != 64 || t.key.isBlank()) null else t
            } catch (e: Exception) {
                null
            }
        }
    }
}

data class WdttServer(val name: String, val host: String, val port: Int, val password: String)
data class XrayServer(val name: String, val config: String)
data class UserInfo(
    val name: String, val enabled: Boolean, val expiresAt: Long,
    val up: Long, val down: Long, val total: Long, val devicesLimit: Int, val devices: Int,
    val paidUntil: Long = expiresAt, val queuedPeriods: Int = 0
)

data class AppConfig(
    val user: UserInfo,
    val vkHash: String,
    val wdtt: List<WdttServer>,
    val xray: List<XrayServer>,
    val error: String?,
    val fetchedAt: Long,
    /** Профили маршрутизации из панели: "happ", "incy" (см. Routing). */
    val routing: Map<String, JSONObject> = emptyMap()
) {
    companion object {
        fun parse(raw: String, fetchedAt: Long): AppConfig {
            val o = JSONObject(raw)
            val u = o.getJSONObject("user")
            val user = UserInfo(
                u.optString("name"), u.optBoolean("enabled"),
                u.optLong("expires_at").let { if (it in 1 until 100_000_000_000L) it * 1000 else it }, // сервер шлёт секунды
                u.optLong("up"), u.optLong("down"), u.optLong("total"),
                u.optInt("devices_limit"), u.optInt("devices"),
                u.optLong("paid_until", u.optLong("expires_at")).let { if (it in 1 until 100_000_000_000L) it * 1000 else it },
                u.optInt("queued_periods")
            )
            val wd = o.optJSONArray("wdtt") ?: JSONArray()
            val wdtt = (0 until wd.length()).map {
                val w = wd.getJSONObject(it)
                WdttServer(w.optString("name"), w.optString("host"), w.optInt("port", 56000), w.optString("password"))
            }
            val xr = o.optJSONArray("xray") ?: JSONArray()
            val xray = (0 until xr.length()).map {
                val c = xr.getJSONObject(it)
                XrayServer(c.optString("remarks").ifBlank { tr("Сервер %s", it + 1) }, c.toString())
            }
            val rt = o.optJSONObject("routing")
            val routing = rt?.keys()?.asSequence()?.mapNotNull { k -> rt.optJSONObject(k)?.let { k to it } }?.toMap() ?: emptyMap()
            return AppConfig(user, o.optString("vk_hash"), wdtt, xray, o.optString("error").ifBlank { null }, fetchedAt, routing)
        }
    }
}

class ApiException(val code: String, message: String) : Exception(message)

object AppApi {
    /** Один и тот же HWID — для подписки 3X-UI и для WDTT (в панели и в боте это одно устройство). */
    @SuppressLint("HardwareIds")
    fun hwid(ctx: Context): String =
        Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID) ?: "unknown"

    /** Запрос данных по токену. Сертификат сервера сверяется с отпечатком из токена. */
    fun fetch(ctx: Context, token: Token): String =
        request(ctx, token, "/app/v1/config", JSONObject())

    fun checkoutCatalog(ctx: Context, token: Token): CheckoutCatalog {
        val result = JSONObject(request(ctx, token, "/app/v1/checkout", JSONObject().put("method", "catalog")))
        fun options(key: String) = result.getJSONArray(key).let { array ->
            List(array.length()) { index ->
                val row = array.getJSONObject(index)
                CheckoutOption(row.getString("sku"), row.getLong("rub"), row.getInt("devices"), row.getLong("gb"), row.getLong("units"))
            }
        }
        val methods = result.getJSONArray("methods")
        val prices = result.getJSONArray("traffic_prices")
        val limits = result.getJSONObject("limits")
        return CheckoutCatalog(
            options("renew"), options("addons"), List(methods.length()) { methods.getString(it) },
            List(prices.length()) { index ->
                prices.getJSONArray(index).let { TrafficPrice(it.getLong(0), it.getLong(1)) }
            },
            result.getString("rub_rate").toBigDecimal(),
            limits.getLong("renew"), limits.getLong("addons"),
            result.getInt("current_devices"), result.getLong("current_gb")
        )
    }

    fun checkout(ctx: Context, token: Token, method: String, base: Boolean, option: CheckoutOption): String {
        require(method in setOf("sbp", "crypto"))
        val data = JSONObject().put("method", method).put("base", base)
            .put("sku", option.sku).put("expected_rub", option.rub)
        val result = JSONObject(request(ctx, token, "/app/v1/checkout", data))
        check(result.optBoolean("ok"))
        val url = result.getString("url")
        val uri = java.net.URI(url)
        check(uri.scheme == "https" && uri.host != null && uri.userInfo == null)
        return url
    }

    private fun request(ctx: Context, token: Token, path: String, data: JSONObject): String {
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                val got = MessageDigest.getInstance("SHA-256").digest(chain[0].encoded)
                    .joinToString("") { "%02x".format(it) }
                if (got != token.fp) throw java.security.cert.CertificateException(tr("сертификат сервера не совпадает с токеном"))
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }
        val headers = linkedMapOf(
            "Authorization" to "Bearer ${token.key}",
            "Cache-Control" to "no-cache",
            "X-HWID" to hwid(ctx),
            "X-Device-OS" to "Android",
            "X-Ver-OS" to Build.VERSION.RELEASE,
            "X-Device-Model" to "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
            "User-Agent" to "Lite404VPN/${BuildConfig.VERSION_NAME} (Android)",
            "Content-Type" to "application/json"
        )
        val payload = data.toString().toByteArray()
        val timeout = if (path == "/app/v1/checkout") 45_000 else 20_000
        val host = DirectHttps.apiHost(token.addr)
        val port = DirectHttps.API_PORT
        val failures = mutableListOf<Throwable>()
        var res: Pair<Int, String>? = null
        // 1) Имя через свой DNS (DoH) → соединение на найденный IP, SNI и Host = имя
        for (ip in DirectHttps.resolve(host)) {
            res = runCatching { DirectHttps.post(ssl, ip, port, host, path, headers, payload, 10000, timeout) }
                .onFailure { failures += it }.getOrNull()
            if (res != null) break
        }
        // 2) Свой DNS недоступен — через системный DNS
        val (code, body) = res ?: try {
            post(ssl, "$host:$port", path, headers, payload, timeout)
        } catch (e: java.io.IOException) {
            failures.forEach { e.addSuppressed(it) }
            throw e
        }
        val err = runCatching { JSONObject(body).optString("error") }.getOrDefault("")
        when {
            code == 403 -> throw ApiException("bad_token", tr("Токен не подходит. Возьмите новый в боте @lite404bot"))
            code == 429 -> throw ApiException("rate_limit", tr("Слишком часто. Попробуйте через минуту"))
            code != 200 -> throw ApiException(err.ifBlank { "http_$code" }, tr("Сервер ответил %s", code))
        }
        return body
    }

    /** Обычный путь: по имени из токена, через системный DNS. */
    private fun post(ssl: SSLContext, addr: String, path: String, headers: Map<String, String>, payload: ByteArray, timeout: Int): Pair<Int, String> {
        val c = URL("https://$addr$path").openConnection() as HttpsURLConnection
        c.sslSocketFactory = ssl.socketFactory
        c.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true } // доверие — по отпечатку
        c.connectTimeout = 10000
        c.readTimeout = timeout
        c.instanceFollowRedirects = false
        c.requestMethod = "POST"
        c.doOutput = true
        headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
        try {
            c.outputStream.use { it.write(payload) }
            val code = c.responseCode
            val body = (if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            return code to body
        } finally {
            c.disconnect()
        }
    }

    fun errorText(code: String?): String? = when (code) {
        null -> null
        "device_limit" -> tr("Достигнут лимит устройств. Удалите ненужное устройство в боте")
        "expired" -> tr("Подписка закончилась или выключена. Продлите её в боте")
        "json_sub_disabled" -> tr("На сервере выключена JSON-подписка (админу: wdtt doctor)")
        "sub_format" -> tr("Сервер прислал непонятную подписку")
        else -> tr("Ошибка подписки: %s", code)
    }
}
