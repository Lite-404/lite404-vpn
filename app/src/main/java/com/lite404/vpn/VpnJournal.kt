package com.lite404.vpn

import android.content.Context
import android.app.ActivityManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import java.io.File
import java.io.RandomAccessFile
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

internal object VpnJournal {
    private val format = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss.SSS")
    private val secrets = Regex("""(?i)\b(token|password|authorization|private[ _-]?key|vk_hash(?:es)?|secret|cookie)["']?\s*[:=]\s*(?:bearer\s+)?[^\s,;]+""")
    private val links = Regex("""(?i)\b(?:https?|vless|vmess|trojan|ss)://\S+""")
    private val credentials = Regex("""\b(?:L404-[\w-]+|[A-Za-z0-9_+/-]{32,}={0,2})\b""")

    fun enabled(ctx: Context, mode: VpnMode) = file(ctx, mode, "enabled").exists()

    fun setEnabled(ctx: Context, mode: VpnMode, enabled: Boolean) {
        val marker = file(ctx, mode, "enabled")
        if (enabled) marker.createNewFile() else marker.delete()
        if (mode == VpnMode.WDTT) TunnelManager.isLoggingEnabled = marker.exists()
    }

    fun network(ctx: Context, mode: VpnMode, event: String, network: Network) {
        if (!enabled(ctx, mode)) return
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(network)
        val link = cm.getLinkProperties(network)
        val transport = when {
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "wifi"
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "cellular"
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "ethernet"
            else -> "unknown"
        }
        record(ctx, mode, "network: $event · id=$network · $transport · if=${link?.interfaceName} · mtu=${link?.mtu} · DNS count=${link?.dnsServers?.size} · validated=${caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)} · captive=${caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)}")
    }

    fun failure(ctx: Context, mode: VpnMode, source: String, error: Throwable) {
        if (!enabled(ctx, mode)) return
        record(ctx, mode, "$source: ${error.javaClass.simpleName} · ${error.message}")
        error.stackTrace.take(12).forEach { record(ctx, mode, "  at $it") }
        error.cause?.let { record(ctx, mode, "  caused by ${it.javaClass.simpleName} · ${it.message}") }
    }

    fun recordCoreExit(ctx: Context) {
        if (Build.VERSION.SDK_INT < 30 || !enabled(ctx, VpnMode.XRAY)) return
        runCatching {
            ctx.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(ctx.packageName, 0, 12)
                .firstOrNull { it.processName == "${ctx.packageName}:xray" &&
                    System.currentTimeMillis() - it.timestamp in 0..30_000L }
                ?.let {
                    drainCore(ctx, VpnMode.XRAY, final = true)
                    record(ctx, VpnMode.XRAY, "Android process exit · pid=${it.pid} · reason=${it.reason} · status=${it.status} · importance=${it.importance} · ${it.description.orEmpty()}")
                }
        }
    }

    fun coreFile(ctx: Context, mode: VpnMode) = file(ctx, mode, "core")

    // sing-box opens its output in append mode. Periodically drain it into the
    // bounded, sanitized journal; never expose the raw file through Copy/Share.
    fun drainCore(ctx: Context, mode: VpnMode, final: Boolean = false) {
        val source = coreFile(ctx, mode)
        if (!source.exists()) return
        runCatching {
            RandomAccessFile(source, "rw").use { raw ->
                val size = raw.length()
                if (size == 0L) return@use
                val start = (size - 64 * 1024).coerceAtLeast(0)
                if (enabled(ctx, mode)) {
                    raw.seek(start)
                    val data = ByteArray((size - start).toInt())
                    raw.readFully(data)
                    val text = data.decodeToString()
                    if (start > 0) record(ctx, mode, "core: diagnostic output exceeded capture window")
                    val lines = if (start > 0) text.substringAfter('\n', "") else text
                    lines.lineSequence().filter(String::isNotBlank).forEach { record(ctx, mode, "core: $it") }
                }
                raw.setLength(0)
            }
            if (final) source.delete()
        }
    }

    @Synchronized
    fun record(ctx: Context, mode: VpnMode, message: String) {
        if (!enabled(ctx, mode)) return
        val text = credentials.replace(links.replace(secrets.replace(message, "$1=[…]"), "[…]"), "[…]")
            .replace(Regex("[\\r\\n]+"), " ").take(1000)
        access(ctx, mode) { journal ->
            val entry = ("${LocalDateTime.now().format(format)}  pid=${android.os.Process.myPid()}  $text\n").toByteArray()
            if (journal.length() + entry.size > 256 * 1024) {
                val limit = 192 * 1024
                journal.seek((journal.length() - limit).coerceAtLeast(0))
                val tail = ByteArray(minOf(journal.length(), limit.toLong()).toInt())
                journal.readFully(tail)
                val start = tail.indexOf(10.toByte()) + 1
                journal.setLength(0)
                journal.write(tail, start, tail.size - start)
            }
            journal.seek(journal.length())
            journal.write(entry)
        }
    }

    @Synchronized
    fun read(ctx: Context, mode: VpnMode): String {
        if (!file(ctx, mode, "txt").exists()) return ""
        return access(ctx, mode) {
            ByteArray(it.length().toInt()).also(it::readFully).decodeToString()
        }.orEmpty()
    }

    @Synchronized
    fun clear(ctx: Context, mode: VpnMode) {
        access(ctx, mode) { it.setLength(0) }
    }

    private fun file(ctx: Context, mode: VpnMode, suffix: String) =
        File(ctx.filesDir, "journal_${mode.name.lowercase()}.$suffix")

    private inline fun <T> access(ctx: Context, mode: VpnMode, block: (RandomAccessFile) -> T): T? = runCatching {
        RandomAccessFile(file(ctx, mode, "txt"), "rw").use { log ->
            log.channel.lock().use { block(log) }
        }
    }.getOrNull()
}
