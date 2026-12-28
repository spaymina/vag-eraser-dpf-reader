package sk.tiguan.dpfwidget

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.SystemClock
import android.widget.RemoteViews
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.concurrent.thread

class DpfWidgetProvider : AppWidgetProvider() {

    companion object {
        const val ACTION_REFRESH = "sk.tiguan.dpfwidget.ACTION_REFRESH"
        const val ACTION_CLEAR_DTC = "sk.tiguan.dpfwidget.ACTION_CLEAR_DTC"

        private const val TARGET_MAC = "8D:04:F8:00:1F:7F"
        private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        private const val PREFS_NAME = "tiguan_dpf_prefs"
        private const val MAX_SOOT_GRAMS = 24.0

        @Volatile
        private var isBusy = false
    }

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        scheduleNextAlarm(context)
    }

    override fun onDisabled(context: Context) {
        super.onDisabled(context)
        cancelAlarm(context)
    }

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        renderSavedState(context, appWidgetManager, appWidgetIds, null)
        scheduleNextAlarm(context)
        runObdTask(context.applicationContext, clearDtc = false)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        when (intent.action) {
            ACTION_REFRESH -> {
                scheduleNextAlarm(context)
                runObdTask(context.applicationContext, clearDtc = false)
            }
            ACTION_CLEAR_DTC -> {
                scheduleNextAlarm(context)
                runObdTask(context.applicationContext, clearDtc = true)
            }
        }
    }

    private fun scheduleNextAlarm(context: Context) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(context, DpfWidgetProvider::class.java).apply {
            action = ACTION_REFRESH
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pendingIntent = PendingIntent.getBroadcast(context, 101, intent, flags)
        val triggerAt = SystemClock.elapsedRealtime() + 120_000L
        alarmManager.set(AlarmManager.ELAPSED_REALTIME, triggerAt, pendingIntent)
    }

    private fun cancelAlarm(context: Context) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(context, DpfWidgetProvider::class.java).apply {
            action = ACTION_REFRESH
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pendingIntent = PendingIntent.getBroadcast(context, 101, intent, flags)
        alarmManager.cancel(pendingIntent)
    }

    @SuppressLint("MissingPermission")
    private fun runObdTask(context: Context, clearDtc: Boolean) {
        if (isBusy) return
        isBusy = true

        val manager = AppWidgetManager.getInstance(context)
        val ids = manager.getAppWidgetIds(ComponentName(context, DpfWidgetProvider::class.java))
        val statusMsg = if (clearDtc) "MAŽEM..." else "ČÍTAM..."
        renderSavedState(context, manager, ids, statusMsg)

        thread {
            var socket: BluetoothSocket? = null
            try {
                val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
                val adapter: BluetoothAdapter? = btManager.adapter
                if (adapter == null || !adapter.isEnabled) {
                    throw IllegalStateException("BT OFF")
                }

                val device = adapter.bondedDevices?.firstOrNull {
                    it.address.equals(TARGET_MAC, ignoreCase = true)
                } ?: adapter.getRemoteDevice(TARGET_MAC)

                socket = try {
                    val s = device.createInsecureRfcommSocketToServiceRecord(SPP_UUID)
                    s.connect()
                    s
                } catch (_: Exception) {
                    // Záložný spôsob pre autorádiá PX5 (priamy RFCOMM kanál 1)
                    val m = device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                    val s2 = m.invoke(device, 1) as BluetoothSocket
                    s2.connect()
                    s2
                }

                val input = socket!!.inputStream
                val output = socket!!.outputStream

                // Rýchla inicializácia pre VW Tiguan 5N (11-bit 500k CAN)
                sendCmd(output, input, "ATE0", 150)
                sendCmd(output, input, "ATS0", 100)
                sendCmd(output, input, "ATH0", 100)
                sendCmd(output, input, "ATSP6", 150)

                val ecuHeaders = listOf("7E0", "7E1", "713", "714", "715", "70E", "710", "712")

                if (clearDtc) {
                    sendCmd(output, input, "ATSH 7E0", 100)
                    sendCmd(output, input, "04", 300)
                    for (hdr in ecuHeaders) {
                        sendCmd(output, input, "ATSH $hdr", 80)
                        sendCmd(output, input, "14FFFFFF", 200)
                    }
                    Thread.sleep(300)
                }

                // 1. Čítanie DPF z motora (7E0)
                sendCmd(output, input, "ATSH 7E0", 100)
                var sootGrams = parseSootMass(sendCmd(output, input, "22114F", 250))
                if (sootGrams < 0.0) {
                    sootGrams = parseSootMass(sendCmd(output, input, "221150", 250))
                }
                val regenResp = sendCmd(output, input, "221156", 200)
                val isRegen = isRegenActive(regenResp)

                // 2. Spočítanie aktívnych/potvrdených chýb (DTC) naprieč jednotkami
                var totalErrors = 0
                for (hdr in ecuHeaders) {
                    sendCmd(output, input, "ATSH $hdr", 80)
                    val dtcResp = sendCmd(output, input, "190208", 200)
                    totalErrors += countUdsDtcs(dtcResp)
                }

                val nowTime = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
                val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                if (sootGrams >= 0.0) {
                    prefs.putFloat("soot_grams", sootGrams.toFloat())
                }
                prefs.putBoolean("is_regen", isRegen)
                prefs.putInt("err_count", totalErrors)
                prefs.putString("last_time", nowTime)
                prefs.apply()

                renderSavedState(context, manager, ids, null)
            } catch (e: Exception) {
                val errShort = (e.message ?: "ERR").take(14)
                renderSavedState(context, manager, ids, errShort)
            } finally {
                try { socket?.close() } catch (_: Exception) {}
                isBusy = false
            }
        }
    }

    private fun sendCmd(out: OutputStream, inp: InputStream, cmd: String, delayMs: Long): String {
        while (inp.available() > 0) inp.read()
        out.write((cmd + "\r").toByteArray(Charsets.US_ASCII))
        out.flush()
        Thread.sleep(delayMs)

        val sb = StringBuilder()
        val deadline = System.currentTimeMillis() + 800L
        while (System.currentTimeMillis() < deadline) {
            if (inp.available() > 0) {
                val c = inp.read().toChar()
                if (c == '>') break
                sb.append(c)
            } else {
                Thread.sleep(20)
            }
        }
        return sb.toString().replace("\r", "").replace("\n", "").trim()
    }

    private fun parseSootMass(resp: String): Double {
        val idx = resp.indexOf("62114F")
        val idxCalc = resp.indexOf("621150")
        val start = when {
            idx >= 0 -> idx + 6
            idxCalc >= 0 -> idxCalc + 6
            else -> return -1.0
        }
        if (resp.length < start + 4) return -1.0
        val hex = resp.substring(start, start + 4)
        val raw = hex.toIntOrNull(16)?.toShort()?.toInt() ?: return -1.0
        return (raw / 100.0).coerceAtLeast(0.0)
    }

    private fun isRegenActive(resp: String): Boolean {
        val idx = resp.indexOf("621156")
        if (idx < 0 || resp.length < idx + 8) return false
        val statusByte = resp.substring(idx + 6, idx + 8).toIntOrNull(16) ?: 0
        return statusByte > 0
    }

    private fun countUdsDtcs(resp: String): Int {
        val idx = resp.indexOf("5902")
        if (idx < 0 || resp.length <= idx + 6) return 0
        val payload = resp.substring(idx + 6)
        return payload.length / 8
    }

    private fun renderSavedState(
        context: Context,
        manager: AppWidgetManager,
        ids: IntArray,
        overrideStatus: String?
    ) {
        if (ids.isEmpty()) return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val grams = prefs.getFloat("soot_grams", -1f).toDouble()
        val isRegen = prefs.getBoolean("is_regen", false)
        val errCount = prefs.getInt("err_count", -1)
        val lastTime = prefs.getString("last_time", "--:--") ?: "--:--"

        val pct = if (grams >= 0.0) ((grams / MAX_SOOT_GRAMS) * 100.0).toInt().coerceIn(0, 100) else -1
        val pctText = if (pct >= 0) "$pct%" else "--%"
        val gramsText = when {
            overrideStatus != null -> overrideStatus
            isRegen -> "REGEN!"
            grams >= 0.0 -> String.format(Locale.US, "%.1f g", grams)
            else -> "--.- g"
        }

        val dpfColor = when {
            isRegen || pct >= 85 -> Color.parseColor("#F43F5E")
            pct >= 60 -> Color.parseColor("#F59E0B")
            pct >= 0 -> Color.parseColor("#38BDF8")
            else -> Color.parseColor("#64748B")
        }

        val errText = if (errCount >= 0) "$errCount" else "-"
        val errColor = when {
            errCount > 0 -> Color.parseColor("#F43F5E")
            errCount == 0 -> Color.parseColor("#4ADE80")
            else -> Color.parseColor("#94A3B8")
        }

        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }

        val refreshIntent = Intent(context, DpfWidgetProvider::class.java).apply { action = ACTION_REFRESH }
        val refreshPending = PendingIntent.getBroadcast(context, 1, refreshIntent, flags)

        val clearIntent = Intent(context, DpfWidgetProvider::class.java).apply { action = ACTION_CLEAR_DTC }
        val clearPending = PendingIntent.getBroadcast(context, 2, clearIntent, flags)

        for (id in ids) {
            val views = RemoteViews(context.packageName, R.layout.dpf_widget_layout)
            views.setTextViewText(R.id.txt_dpf_pct, pctText)
            views.setTextColor(R.id.txt_dpf_pct, dpfColor)
            views.setTextViewText(R.id.txt_dpf_grams, gramsText)

            views.setTextViewText(R.id.txt_err_count, errText)
            views.setTextColor(R.id.txt_err_count, errColor)
            views.setTextViewText(R.id.txt_time, lastTime)

            views.setOnClickPendingIntent(R.id.zone_dpf, refreshPending)
            views.setOnClickPendingIntent(R.id.zone_err, clearPending)
            manager.updateAppWidget(id, views)
        }
    }
}
