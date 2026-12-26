package com.bloxywave.itimeextra

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.UUID

class MainActivity : Activity() {
    private lateinit var output: TextView
    private var scannerCallback: ScanCallback? = null
    private var gatt: BluetoothGatt? = null
    private val adapter: BluetoothAdapter? by lazy {
        (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
    }

    private val watchAddress = "96:43:6C:94:22:FD"
    private val cccd = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    private val knownServices = setOf(
        "00001800-0000-1000-8000-00805f9b34fb",
        "00001801-0000-1000-8000-00805f9b34fb",
        "0000180d-0000-1000-8000-00805f9b34fb",
        "0000180f-0000-1000-8000-00805f9b34fb",
        "0000180a-0000-1000-8000-00805f9b34fb",
        "0000feea-0000-1000-8000-00805f9b34fb",
        "0000fee7-0000-1000-8000-00805f9b34fb",
        "0000190e-0000-1000-8000-00805f9b34fb",
        "0000ae00-0000-1000-8000-00805f9b34fb"
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }
        val title = TextView(this).apply {
            text = "iTime Bluetooth Inspector\nRead-only watch diagnostics"
            textSize = 22f
            gravity = Gravity.CENTER
        }
        output = TextView(this).apply {
            textSize = 13f
            setTextIsSelectable(true)
            text = "Ready. Connect to your iTime watch to inspect its GATT services."
        }
        val scan = Button(this).apply {
            text = "Scan for iTime"
            setOnClickListener { startScan() }
        }
        val connect = Button(this).apply {
            text = "Connect to saved watch"
            setOnClickListener { connectSavedWatch() }
        }
        val disconnect = Button(this).apply {
            text = "Disconnect"
            setOnClickListener { closeGatt() }
        }
        root.addView(title)
        root.addView(scan)
        root.addView(connect)
        root.addView(disconnect)
        root.addView(ScrollView(this).apply {
            addView(output)
        }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        requestBluetoothPermissions()
    }

    private fun hasPermission(permission: String): Boolean =
        Build.VERSION.SDK_INT < 23 || checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun requestBluetoothPermissions() {
        val needed = if (Build.VERSION.SDK_INT >= 31) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        val missing = needed.filterNot(::hasPermission)
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 41)
    }

    private fun startScan() {
        if (Build.VERSION.SDK_INT >= 31 && !hasPermission(Manifest.permission.BLUETOOTH_SCAN)) {
            requestBluetoothPermissions()
            log("Bluetooth scan permission required.")
            return
        }
        val leScanner = adapter?.bluetoothLeScanner
        if (leScanner == null) {
            log("Bluetooth is unavailable or disabled.")
            return
        }
        log("Scanning for iTime (15 seconds)...")
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val device = result.device
                val name = try { device.name ?: result.scanRecord?.deviceName ?: "Unknown" }
                    catch (_: SecurityException) { "Permission required" }
                if (name.contains("itime", true) || device.address == watchAddress) {
                    log("Found: $name | ${device.address} | RSSI ${result.rssi} dBm")
                }
            }
            override fun onScanFailed(errorCode: Int) {
                log("Scan failed: $errorCode")
            }
        }
        scannerCallback = callback
        leScanner.startScan(callback)
        output.postDelayed({
            try { leScanner.stopScan(callback) } catch (_: SecurityException) {}
            if (scannerCallback === callback) scannerCallback = null
            log("Scan finished.")
        }, 15_000)
    }

    private fun connectSavedWatch() {
        if (Build.VERSION.SDK_INT >= 31 && !hasPermission(Manifest.permission.BLUETOOTH_CONNECT)) {
            requestBluetoothPermissions()
            log("Bluetooth connect permission required.")
            return
        }
        val device = try { adapter?.getRemoteDevice(watchAddress) }
        catch (e: IllegalArgumentException) { null }
        if (device == null) {
            log("Could not resolve saved watch address.")
            return
        }
        closeGatt()
        log("Connecting to iTime...")
        gatt = device.connectGatt(this, false, object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                runOnUiThread {
                    log("Connection status=$status state=$newState")
                    if (newState == BluetoothProfile.STATE_CONNECTED) {
                        g.discoverServices()
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                        log("Disconnected.")
                    }
                }
            }

            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                runOnUiThread {
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        log("Service discovery failed: $status")
                        return@runOnUiThread
                    }
                    log("GATT services discovered:")
                    g.services.forEach { service ->
                        log("\nSERVICE ${service.uuid} (${if (service.uuid.toString() in knownServices) "known" else "other"})")
                        service.characteristics.forEach { characteristic ->
                            log("  CHAR ${characteristic.uuid} [${properties(characteristic.properties)}]")
                            if (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_READ != 0) {
                                g.readCharacteristic(characteristic)
                            }
                            if (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) {
                                enableNotifications(g, characteristic, false)
                            }
                            if (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) {
                                enableNotifications(g, characteristic, true)
                            }
                        }
                    }
                }
            }

            override fun onCharacteristicRead(
                g: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
                status: Int
            ) {
                runOnUiThread {
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        log("READ ${characteristic.uuid}: ${value.toHex()} | ${value.toAscii()}")
                    } else log("READ failed ${characteristic.uuid}: $status")
                }
            }

            override fun onCharacteristicChanged(
                g: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray
            ) {
                runOnUiThread {
                    log("UPDATE ${characteristic.uuid}: ${value.toHex()} | ${value.toAscii()}")
                }
            }

            override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                runOnUiThread { log("Notification subscription ${descriptor.characteristic.uuid}: $status") }
            }
        })
    }

    private fun enableNotifications(
        g: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        indicate: Boolean
    ) {
        val descriptor = characteristic.getDescriptor(cccd) ?: return
        val enabled = g.setCharacteristicNotification(characteristic, true)
        if (!enabled) {
            log("Could not enable local notification routing for ${characteristic.uuid}")
            return
        }
        val value = if (indicate) BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                    else BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        if (Build.VERSION.SDK_INT >= 33) {
            g.writeDescriptor(descriptor, value)
        } else {
            @Suppress("DEPRECATION")
            descriptor.value = value
            @Suppress("DEPRECATION")
            g.writeDescriptor(descriptor)
        }
    }

    private fun properties(bits: Int): String {
        val labels = mutableListOf<String>()
        if (bits and 2 != 0) labels += "READ"
        if (bits and 4 != 0) labels += "WRITE_NO_RESPONSE"
        if (bits and 8 != 0) labels += "WRITE"
        if (bits and 16 != 0) labels += "NOTIFY"
        if (bits and 32 != 0) labels += "INDICATE"
        return labels.joinToString(", ").ifEmpty { "none" }
    }

    private fun closeGatt() {
        try { gatt?.disconnect(); gatt?.close() } catch (_: SecurityException) {}
        gatt = null
        log("GATT connection closed.")
    }

    private fun log(message: String) {
        output.append("\n$message")
    }

    private fun ByteArray.toHex(): String = joinToString(" ") { "%02X".format(it) }
    private fun ByteArray.toAscii(): String = map {
        val c = it.toInt() and 0xff
        if (c in 32..126) c.toChar() else '.'
    }.joinToString("")

    override fun onDestroy() {
        scannerCallback?.let {
            try { adapter?.bluetoothLeScanner?.stopScan(it) } catch (_: SecurityException) {}
        }
        closeGatt()
        super.onDestroy()
    }
}
