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
