package sk.tiguan.dpfwidget

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.SystemClock
import android.util.TypedValue
import android.widget.RemoteViews
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class DpfWidgetProvider : AppWidgetProvider() {

    companion object {
        const val ACTION_REFRESH = "sk.tiguan.dpfwidget.ACTION_REFRESH"
        const val ACTION_CLEAR_DTC = "sk.tiguan.dpfwidget.ACTION_CLEAR_DTC"

        private const val TARGET_MAC = "8D:04:F8:00:1F:7F"
        private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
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
        renderSavedState(context, appWidgetManager, appWidgetIds, isReading = false, overrideStatus = null)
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
        val triggerAt = SystemClock.elapsedRealtime() + 10_000L
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            alarmManager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pendingIntent)
        } else {
            alarmManager.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pendingIntent)
        }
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
    private fun startPulseAnimation(context: Context, isClearing: Boolean) {
        thread {
            val manager = AppWidgetManager.getInstance(context)
            var step = 0
            while (isBusy) {
                val ids = manager.getAppWidgetIds(ComponentName(context, DpfWidgetProvider::class.java))
                if (ids.isEmpty()) break

                val isBright = (step % 2 == 0)
                val pulseColor = if (isClearing) {
                    if (isBright) Color.parseColor("#FF6B6B") else Color.parseColor("#991B1B")
                } else {
                    if (isBright) Color.parseColor("#FBBF24") else Color.parseColor("#92400E")
                }
                val pulseSize = if (isBright) 13.5f else 12.0f

                for (id in ids) {
                    val views = RemoteViews(context.packageName, R.layout.dpf_widget_layout)
                    if (isClearing) {
                        views.setTextColor(R.id.txt_err_label, pulseColor)
                        views.setTextViewTextSize(R.id.txt_err_label, TypedValue.COMPLEX_UNIT_SP, pulseSize)
                    } else {
                        views.setTextColor(R.id.txt_dpf_label, pulseColor)
                        views.setTextViewTextSize(R.id.txt_dpf_label, TypedValue.COMPLEX_UNIT_SP, pulseSize)
                    }
                    manager.partiallyUpdateAppWidget(id, views)
                }

                step++
                try {
                    Thread.sleep(400)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    private interface ElmLink {
        fun send(cmd: String, delayMs: Long): String
        fun close()
    }

    @SuppressLint("MissingPermission")
    private class BleElmLink(context: Context, device: BluetoothDevice) : ElmLink {
        private val rxQueue = LinkedBlockingQueue<String>()
        private val readyLatch = CountDownLatch(1)
        private var gatt: BluetoothGatt? = null
        private var writeChar: BluetoothGattCharacteristic? = null
        private var notifyChar: BluetoothGattCharacteristic? = null
        private var connected = false

        private val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    g.discoverServices()
                } else {
                    connected = false
                    readyLatch.countDown()
                }
            }

            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    readyLatch.countDown()
                    return
                }
                for (service in g.services) {
                    val sUuid = service.uuid.toString().lowercase(Locale.US)
                    if (sUuid.startsWith("00001800") || sUuid.startsWith("00001801") || sUuid.startsWith("0000180a")) continue

                    var wCandidate: BluetoothGattCharacteristic? = null
                    var nCandidate: BluetoothGattCharacteristic? = null
                    for (ch in service.characteristics) {
                        val p = ch.properties
                        if ((p and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0 ||
                            (p and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
                        ) {
                            wCandidate = ch
                        }
                        if ((p and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0 ||
                            (p and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
                        ) {
                            nCandidate = ch
                        }
                    }
                    if (wCandidate != null && nCandidate != null) {
                        writeChar = wCandidate
                        notifyChar = nCandidate
                        break
                    }
                }

                val nChar = notifyChar
                if (writeChar != null && nChar != null) {
                    g.setCharacteristicNotification(nChar, true)
                    val desc = nChar.getDescriptor(CCCD_UUID)
                    if (desc != null) {
                        desc.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        g.writeDescriptor(desc)
                    } else {
                        connected = true
                        readyLatch.countDown()
                    }
                } else {
                    readyLatch.countDown()
                }
            }

            override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                connected = (status == BluetoothGatt.GATT_SUCCESS)
                readyLatch.countDown()
            }

            @Deprecated("Deprecated in Java")
            override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                val bytes = characteristic.value ?: return
                rxQueue.offer(String(bytes, Charsets.US_ASCII))
            }

            override fun onCharacteristicChanged(
                g: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray
            ) {
                rxQueue.offer(String(value, Charsets.US_ASCII))
            }
        }
        init {
            gatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            } else {
                device.connectGatt(context, false, callback)
            }
            readyLatch.await(5, TimeUnit.SECONDS)
            if (!connected || writeChar == null) {
                close()
                throw IllegalStateException("BLE_FAIL")
            }
            Thread.sleep(150)
        }

        override fun send(cmd: String, delayMs: Long): String {
            val g = gatt ?: return ""
            val w = writeChar ?: return ""
            rxQueue.clear()

            val payload = (cmd + "\r").toByteArray(Charsets.US_ASCII)
            val useNoResp = (w.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
            w.writeType = if (useNoResp) {
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            } else {
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            }
            w.value = payload
            g.writeCharacteristic(w)

            val sb = StringBuilder()
            val deadline = System.currentTimeMillis() + delayMs + 850L
            while (System.currentTimeMillis() < deadline) {
                val chunk = rxQueue.poll(40, TimeUnit.MILLISECONDS)
                if (chunk != null) {
                    sb.append(chunk)
                    if (sb.contains(">")) break
                }
            }
            return sb.toString().replace(">", "").replace("\r", "").replace("\n", "").trim()
        }

        override fun close() {
            try { gatt?.disconnect() } catch (_: Exception) {}
            try { gatt?.close() } catch (_: Exception) {}
            gatt = null
        }
    }

    private class SppElmLink(private val socket: BluetoothSocket) : ElmLink {
        private val input: InputStream = socket.inputStream
        private val output: OutputStream = socket.outputStream

        override fun send(cmd: String, delayMs: Long): String {
            while (input.available() > 0) input.read()
            output.write((cmd + "\r").toByteArray(Charsets.US_ASCII))
            output.flush()
            Thread.sleep(delayMs)

            val sb = StringBuilder()
            val deadline = System.currentTimeMillis() + 800L
            while (System.currentTimeMillis() < deadline) {
                if (input.available() > 0) {
                    val c = input.read().toChar()
                    if (c == '>') break
                    sb.append(c)
                } else {
                    Thread.sleep(20)
                }
            }
            return sb.toString().replace("\r", "").replace("\n", "").trim()
        }

        override fun close() {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    @SuppressLint("MissingPermission")
    private fun openElmLink(context: Context, device: BluetoothDevice): ElmLink {
        try {
            val m = device.javaClass.getMethod("createInsecureRfcommSocket", Int::class.javaPrimitiveType)
            val s1 = (m.invoke(device, 1) as BluetoothSocket).apply { connect() }
            return SppElmLink(s1)
        } catch (_: Exception) {}

        try {
            val s2 = device.createInsecureRfcommSocketToServiceRecord(SPP_UUID).apply { connect() }
            return SppElmLink(s2)
        } catch (_: Exception) {}

        try {
            return BleElmLink(context, device)
        } catch (_: Exception) {}

        throw IllegalStateException("CONN_FAIL")
    }
    @SuppressLint("MissingPermission")
    private fun runObdTask(context: Context, clearDtc: Boolean) {
        if (isBusy) return
        isBusy = true

        val manager = AppWidgetManager.getInstance(context)
        val ids = manager.getAppWidgetIds(ComponentName(context, DpfWidgetProvider::class.java))
        val statusMsg = if (clearDtc) "MAŽEM..." else null
        renderSavedState(context, manager, ids, isReading = true, overrideStatus = statusMsg)
        startPulseAnimation(context, clearDtc)

        thread {
            var link: ElmLink? = null
            try {
                val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
                val adapter: BluetoothAdapter? = btManager.adapter
                if (adapter == null || !adapter.isEnabled) {
                    throw IllegalStateException("BT_OFF")
                }

                try { adapter.cancelDiscovery() } catch (_: Exception) {}

                val bonded = adapter.bondedDevices
                val device = bonded?.firstOrNull {
                    it.address.equals(TARGET_MAC, ignoreCase = true)
                } ?: adapter.getRemoteDevice(TARGET_MAC)

                link = openElmLink(context, device)

                link.send("ATE0", 150)
                link.send("ATS0", 100)
                link.send("ATH0", 100)
                link.send("ATSP6", 150)
                
                val ecuHeaders = listOf("7E0", "7E1", "713", "70E", "714", "715", "710", "712", "740", "74C", "746", "74A", "74B")

                if (clearDtc) {
                    link.send("ATSH 7E0", 100)
                    link.send("04", 300)
                    for (hdr in ecuHeaders) {
                        link.send("ATSH $hdr", 80)
                        link.send("14FFFFFF", 200)
                    }
                    Thread.sleep(300)
                }

                link.send("ATSH 7E0", 100)
                var sootGrams = parseSootMass(link.send("22114F", 220))
                if (sootGrams < 0.0) {
                    sootGrams = parseSootMass(link.send("221150", 220))
                }
                val regenResp = link.send("221156", 180)
                val isRegen = isRegenActive(regenResp)

                val tempDpf = parseTempC(link.send("2211B2", 180), "6211B2")
                val tempTrb = parseTempC(link.send("2210FB", 180), "6210FB")

                val readPrefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val lastErrCheck = readPrefs.getLong("last_err_check", 0L)
                val nowMs = System.currentTimeMillis()
                val shouldCheckErrors = clearDtc || (nowMs - lastErrCheck >= 300_000L)

                var totalErrors = readPrefs.getInt("err_count", -1)
                if (shouldCheckErrors) {
                    totalErrors = 0
                    for (hdr in ecuHeaders) {
                        link.send("ATSH $hdr", 80)
                        val dtcResp = link.send("190208", 180)
                        totalErrors += countUdsDtcs(dtcResp)
                    }
                }

                val nowTime = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
                val prefs = readPrefs.edit()
                if (shouldCheckErrors) {
                    prefs.putLong("last_err_check", nowMs)
                }

                if (sootGrams >= 0.0) {
                    prefs.putFloat("soot_grams", sootGrams.toFloat())
                }
                if (tempDpf > -200) {
                    prefs.putInt("temp_dpf", tempDpf)
                }
                if (tempTrb > -200) {
                    prefs.putInt("temp_trb", tempTrb)
                }
                prefs.putBoolean("is_regen", isRegen)
                prefs.putInt("err_count", totalErrors)
                prefs.putString("last_time", nowTime)
                prefs.apply()

                isBusy = false
                renderSavedState(context, manager, ids, isReading = false, overrideStatus = null)
            } catch (e: Exception) {
                isBusy = false
                val errShort = (e.message ?: "ERR").take(14)
                renderSavedState(context, manager, ids, isReading = false, overrideStatus = errShort)
            } finally {
                try { link?.close() } catch (_: Exception) {}
                isBusy = false
            }
        }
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

    private fun parseTempC(resp: String, prefix: String): Int {
        val idx = resp.indexOf(prefix)
        val start = idx + prefix.length
        if (idx < 0 || resp.length < start + 4) return -999
        val hex = resp.substring(start, start + 4)
        val raw = hex.toIntOrNull(16) ?: return -999
        return ((raw / 10.0) - 273.1).toInt()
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
        isReading: Boolean,
        overrideStatus: String?
    ) {
        if (ids.isEmpty()) return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val grams = prefs.getFloat("soot_grams", -1f).toDouble()
        val tempTrb = prefs.getInt("temp_trb", -999)
        val tempDpf = prefs.getInt("temp_dpf", -999)
        val isRegen = prefs.getBoolean("is_regen", false)
        val errCount = prefs.getInt("err_count", -1)
        val lastTime = prefs.getString("last_time", "--:--") ?: "--:--"

        val isClearing = overrideStatus == "MAŽEM..."

        val dpfLabelColor = if (isReading && !isClearing) {
            Color.parseColor("#FBBF24")
        } else {
            Color.parseColor("#94A3B8")
        }

        val pct = if (grams >= 0.0) ((grams / MAX_SOOT_GRAMS) * 100.0).toInt().coerceIn(0, 100) else -1
        val pctText = if (pct >= 0) "$pct%" else "--%"

        val dpfTempStr = if (tempDpf > -200) " • ${tempDpf}°" else ""
        val gramsText = when {
            overrideStatus != null && !isClearing -> overrideStatus
            isRegen -> "REGEN!$dpfTempStr"
            grams >= 0.0 -> String.format(Locale.US, "%.1fg%s", grams, dpfTempStr)
            else -> "--.-g"
        }

        val dpfColor = when {
            isRegen || pct >= 85 -> Color.parseColor("#FF6B6B")
            pct >= 60 -> Color.parseColor("#FBBF24")
            pct >= 0 -> Color.parseColor("#38BDF8")
            else -> Color.parseColor("#64748B")
        }
        val gramsColor = if (isRegen) Color.parseColor("#FF6B6B") else Color.parseColor("#94A3B8")

        val turboTempText = if (tempTrb > -200) "${tempTrb}°" else "--°"
        val turboColor = when {
            tempTrb >= 750 -> Color.parseColor("#FF6B6B")
            tempTrb >= 450 -> Color.parseColor("#FBBF24")
            tempTrb > -200 -> Color.parseColor("#38BDF8")
            else -> Color.parseColor("#64748B")
        }

        val errLabelColor = if (isReading && isClearing) {
            Color.parseColor("#FF6B6B")
        } else {
            Color.parseColor("#94A3B8")
        }

        val errText = if (errCount >= 0) "$errCount" else "-"
        val errColor = when {
            errCount > 0 -> Color.parseColor("#FF6B6B")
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

            views.setTextViewText(R.id.txt_dpf_label, "DPF")
            views.setTextColor(R.id.txt_dpf_label, dpfLabelColor)
            views.setTextViewText(R.id.txt_dpf_pct, pctText)
            views.setTextColor(R.id.txt_dpf_pct, dpfColor)
            views.setTextViewText(R.id.txt_dpf_grams, gramsText)
            views.setTextColor(R.id.txt_dpf_grams, gramsColor)
            views.setTextViewTextSize(R.id.txt_dpf_label, TypedValue.COMPLEX_UNIT_SP, 12f)

            views.setTextViewText(R.id.txt_turbo_temp, turboTempText)
            views.setTextColor(R.id.txt_turbo_temp, turboColor)
            views.setTextViewText(R.id.txt_turbo_sub, "G235")

            views.setTextViewText(R.id.txt_err_label, "ERR")
            views.setTextColor(R.id.txt_err_label, errLabelColor)
            views.setTextViewText(R.id.txt_err_count, errText)
            views.setTextColor(R.id.txt_err_count, errColor)
            views.setTextViewText(R.id.txt_time, lastTime)
            views.setTextViewTextSize(R.id.txt_err_label, TypedValue.COMPLEX_UNIT_SP, 12f)

            views.setOnClickPendingIntent(R.id.zone_dpf, refreshPending)
            views.setOnClickPendingIntent(R.id.zone_turbo, refreshPending)
            views.setOnClickPendingIntent(R.id.zone_err, clearPending)

            manager.updateAppWidget(id, views)
        }
    }
}
