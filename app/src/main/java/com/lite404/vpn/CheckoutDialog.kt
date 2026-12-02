package com.lite404.vpn

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import kotlin.math.roundToInt
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class CheckoutOption(val sku: String, val rub: Long, val devices: Int, val gb: Long, val units: Long)
data class TrafficPrice(val gb: Long, val units: Long)
data class CheckoutCatalog(
    val renew: List<CheckoutOption>, val addons: List<CheckoutOption>, val methods: List<String>,
    val trafficPrices: List<TrafficPrice>, val rubRate: java.math.BigDecimal,
    val renewTrafficMax: Long, val addonsTrafficMax: Long, val currentDevices: Int, val currentGb: Long
) {
    fun option(base: Boolean, devices: Int, gb: Long): CheckoutOption? {
        val options = if (base) renew else addons
        options.firstOrNull { it.devices == devices && it.gb == gb }?.let { return it }
        if (gb !in 1L..(if (base) renewTrafficMax else addonsTrafficMax)) return null
        val fixed = options.firstOrNull { it.devices == devices && it.gb == 0L }
        if (fixed == null && (base || devices != 0)) return null
        val segments = trafficPrices.zipWithNext()
        val (low, high) = segments.firstOrNull { gb <= it.second.gb } ?: segments.lastOrNull() ?: return null
        val span = high.gb - low.gb
        val units = (fixed?.units ?: 0L) + low.units + ((gb - low.gb) * (high.units - low.units) + span - 1) / span
        val rub = (rubRate * units.toBigDecimal()).setScale(0, java.math.RoundingMode.HALF_EVEN)
            .longValueExact().coerceAtLeast(1L)
        val sku = listOfNotNull(fixed?.sku?.takeIf(String::isNotBlank), "g$gb").joinToString("_")
        return CheckoutOption(sku, rub, devices, gb, units)
    }
}

private enum class CheckoutStep { Intro, Category, Devices, Traffic, Payment }

@Composable
internal fun CheckoutDialog(model: AppModel, renew: Boolean, onClose: () -> Unit) {
    val context = LocalContext.current
    val token = model.token ?: return
    val scope = rememberCoroutineScope()
    val first = if (renew) CheckoutStep.Intro else CheckoutStep.Category
    var step by remember { mutableStateOf(first) }
    var category by remember { mutableStateOf(CheckoutStep.Devices) }
    var combined by remember { mutableStateOf(false) }
    var catalog by remember(token) { mutableStateOf<CheckoutCatalog?>(null) }
    var devices by remember { mutableIntStateOf(0) }
    var traffic by remember { mutableStateOf("0") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }

    LaunchedEffect(token, reload) {
        try {
            catalog = withContext(Dispatchers.IO) { AppApi.checkoutCatalog(context, token) }
            error = null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            error = "Не удалось загрузить цены"
        }
    }

    val options = if (renew) catalog?.renew.orEmpty() else catalog?.addons.orEmpty()
    val baseRub = options.firstOrNull { it.sku.isEmpty() }?.rub ?: 0L
    val deviceOptions = options.filter { it.gb == 0L }.toMutableList().apply {
        if (combined && !renew) add(0, CheckoutOption("", 0, 0, 0, 0))
    }
    val maxTraffic = (if (renew) catalog?.renewTrafficMax else catalog?.addonsTrafficMax) ?: 0L
    val amount = traffic.toLongOrNull()
    val choice = amount?.let { catalog?.option(renew, devices, it) }
    val deviceChoice = deviceOptions.firstOrNull { it.devices == devices }
    val shownTotal = if (step == CheckoutStep.Devices) choice?.rub ?: deviceChoice?.rub else choice?.rub

    fun back() {
        error = null
        step = when (step) {
            CheckoutStep.Intro, CheckoutStep.Category -> { onClose(); first }
            CheckoutStep.Devices -> first
            CheckoutStep.Traffic -> if (renew || combined) CheckoutStep.Devices else CheckoutStep.Category
            CheckoutStep.Payment -> if (renew || combined) CheckoutStep.Traffic else category
        }
    }

    fun stars() = openUrl(context, "$BOT_URL?start=stars_renew_none")

    fun pay(method: String) {
        val option = choice ?: return
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                val url = withContext(Dispatchers.IO) { AppApi.checkout(context, token, method, renew, option) }
                if (model.token != token) return@launch
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                error = when (e.code) {
                    "price_changed" -> "Цена изменилась. Обновите список."
                    "payment_pending" -> "Есть незавершённый платёж"
                    "purchase_unavailable" -> "Этот вариант сейчас недоступен."
                    else -> "Не удалось открыть оплату. Попробуйте позже."
                }
            } catch (_: Exception) {
                error = "Не удалось открыть оплату. Попробуйте позже."
            } finally {
                busy = false
            }
        }
    }

    Dialog(onDismissRequest = { if (!busy) back() }) {
        Surface(shape = RoundedCornerShape(24.dp), color = Card, contentColor = Color.White) {
            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val title = when (step) {
                        CheckoutStep.Intro -> "Продлить подписку"
                        CheckoutStep.Category -> "Доп. пакеты"
                        CheckoutStep.Devices -> "Устройства"
                        CheckoutStep.Traffic -> "Трафик"
                        CheckoutStep.Payment -> "Оплата"
                    }
                    Text(tr(title), Modifier.weight(1f), fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                    IconButton(onClick = onClose, enabled = !busy) {
                        Icon(Icons.Default.Close, tr("Закрыть"))
                    }
                }
                key(step) {
                    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(9.dp)) {
                        when (step) {
                            CheckoutStep.Intro -> {
                                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                                    .background(Accent.copy(alpha = .09f)).padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(9.dp)) {
                                    CheckoutBenefit("Calendar", tr("30 дней"))
                                    CheckoutBenefit("Traffic", tr("500 ГБ"))
                                    CheckoutBenefit("Devices", tr("5 устройств"))
                                }
                                Button(onClick = { step = CheckoutStep.Devices }, modifier = Modifier.fillMaxWidth()) {
                                    Text(tr("Продлить"))
                                }
                                CheckoutMethod("Stars", "Продлить через Telegram Stars", Color(0xFFFFD86B), true) {
                                    stars()
                                }
                            }
                            CheckoutStep.Category -> {
                                CheckoutMethod("Devices", "Устройства", Accent, true) {
                                    combined = false
                                    devices = 0
                                    traffic = "0"
                                    category = CheckoutStep.Devices
                                    step = category
                                }
                                CheckoutMethod("Traffic", "Трафик", Color(0xFF72DCC3), true) {
                                    combined = false
                                    devices = 0
                                    traffic = "0"
                                    category = CheckoutStep.Traffic
                                    step = category
                                }
                                CheckoutMethod("Traffic", "Устройства и трафик", Color(0xFF91C4FF), true) {
                                    combined = true
                                    devices = 0
                                    traffic = "0"
                                    category = CheckoutStep.Devices
                                    step = category
                                }
                            }
                            CheckoutStep.Devices -> {
                                deviceOptions.forEach { option ->
                                    CheckoutChoice(option, (option.rub - baseRub).coerceAtLeast(0L), option.devices == devices) { devices = option.devices }
                                }
                            }
                            CheckoutStep.Traffic -> {
                                if (maxTraffic > 0) {
                                    val sliderMax = minOf(maxTraffic, 1000L).toFloat()
                                    GlassSlider((amount ?: 0L).coerceIn(0L, sliderMax.toLong()).toFloat(),
                                        0f..sliderMax, (sliderMax.toInt() - 1).coerceAtLeast(0),
                                        { traffic = it.roundToInt().toString() }, label = tr("Трафик"))
                                    OutlinedTextField(
                                        value = traffic,
                                        onValueChange = { input -> if (input.length <= 10 && input.all { it in '0'..'9' }) traffic = input },
                                        label = { Text(tr("Трафик (ГБ)")) },
                                        singleLine = true,
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                        isError = amount != null && amount > maxTraffic,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                } else if (catalog != null) {
                                    Text(tr("Трафик недоступен"), color = Muted, fontSize = 13.sp)
                                }
                            }
                            CheckoutStep.Payment -> {
                                choice?.let { selected ->
                                    if (renew) CheckoutBenefit("Calendar", tr("30 дней"))
                                    val deviceLimit = if (renew) 5 else catalog?.currentDevices ?: 0
                                    val trafficLimit = if (renew) 500L else catalog?.currentGb ?: 0L
                                    val totalDevices = if (deviceLimit == 0 || selected.devices < 0) "∞" else
                                        (deviceLimit.toLong() + selected.devices).toString()
                                    val totalTraffic = if (trafficLimit == 0L) "∞" else "${trafficLimit + selected.gb} ${tr("ГБ")}"
                                    CheckoutBenefit("Devices", tr("Устройства: %s", totalDevices))
                                    CheckoutBenefit("Traffic", tr("Трафик: %s", totalTraffic))
                                }
                            }
                        }

                        if (step == CheckoutStep.Devices || step == CheckoutStep.Traffic || step == CheckoutStep.Payment) {
                            if (catalog == null && error == null) {
                                LinearProgressIndicator(Modifier.fillMaxWidth())
                            } else if (catalog != null && options.isEmpty()) {
                                Text(tr("Этот вариант сейчас недоступен."), color = Muted, fontSize = 13.sp)
                            }
                            CheckoutTotal(shownTotal)
                        }
                        if (step == CheckoutStep.Payment) {
                            if ("sbp" in catalog?.methods.orEmpty()) {
                                CheckoutMethod("Bank", "СБП", Color(0xFF72DCC3), choice != null && !busy) { pay("sbp") }
                            }
                            if ("crypto" in catalog?.methods.orEmpty()) {
                                CheckoutMethod("Crypto", "Криптовалюта", Color(0xFFF9B765), choice != null && !busy) { pay("crypto") }
                            }
                        }
                        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                        error?.takeIf { step != CheckoutStep.Intro && step != CheckoutStep.Category }?.let {
                            Text(tr(it), color = Danger, fontSize = 12.sp)
                            if (catalog == null || it == "Цена изменилась. Обновите список.") {
                                TextButton(onClick = { catalog = null; error = null; reload++ }) { Text(tr("Обновить")) }
                            }
                        }
                    }
                }
                if (step != CheckoutStep.Intro && step != CheckoutStep.Category) {
                    Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = ::back, enabled = !busy) { Text(tr("Назад")) }
                        if (step != CheckoutStep.Payment) {
                            Button(onClick = {
                                if (step == CheckoutStep.Devices && (renew || combined)) step = CheckoutStep.Traffic
                                else {
                                    if (step == CheckoutStep.Devices) traffic = "0"
                                    step = CheckoutStep.Payment
                                }
                            }, enabled = if (step == CheckoutStep.Devices) deviceChoice != null else choice != null) { Text(tr("Далее")) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CheckoutTotal(rub: Long?) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Accent.copy(alpha = .10f)).padding(11.dp),
        horizontalArrangement = Arrangement.SpaceBetween) {
        Text(tr("Итого"), fontWeight = FontWeight.Medium, fontSize = 14.sp)
        Text(rub?.let { "$it ₽" } ?: "—", color = Accent, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
    }
}

private fun packTitle(option: CheckoutOption): String = when {
    option.devices < 0 -> tr("∞ устройств")
    option.devices == 1 -> tr("+1 устройство")
    option.devices > 0 -> tr("+%s устройств", option.devices)
    option.gb == 1000L -> tr("+1 ТБ")
    option.gb > 0 -> tr("+%s ГБ", option.gb)
    else -> tr("Без пакета")
}

@Composable
private fun CheckoutBenefit(symbol: String, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        SettingsSymbol(symbol, Accent, Modifier.size(19.dp))
        Text(label, fontSize = 14.sp)
    }
}

@Composable
private fun CheckoutChoice(option: CheckoutOption, extraRub: Long, selected: Boolean, onClick: () -> Unit) {
    val label = packTitle(option)
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
        .background(if (selected) Accent.copy(alpha = .10f) else Color.White.copy(alpha = .04f))
        .clickable(role = Role.RadioButton, onClick = onClick)
        .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        RadioButton(selected = selected, onClick = null, modifier = Modifier.size(19.dp))
        Text(label, Modifier.weight(1f), fontSize = 13.sp)
        Text(if (extraRub > 0) "+$extraRub ₽" else "0 ₽", color = if (selected) Accent else Muted, fontSize = 13.sp)
    }
}

@Composable
private fun CheckoutMethod(symbol: String, label: String, tint: Color, enabled: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color.White.copy(alpha = .055f))
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick).padding(10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.size(33.dp).clip(RoundedCornerShape(9.dp)).background(tint.copy(alpha = .14f)),
            contentAlignment = Alignment.Center) {
            SettingsSymbol(symbol, if (enabled) tint else Muted, Modifier.size(20.dp))
        }
        Text(tr(label), Modifier.weight(1f), color = if (enabled) Color.White else Muted, fontSize = 14.sp)
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = Muted, modifier = Modifier.size(18.dp))
    }
}
