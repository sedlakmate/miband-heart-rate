package com.matesedlak.mibandheartrate

import android.Manifest
import android.bluetooth.*
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.ActivityCompat
import java.util.*

@RequiresApi(Build.VERSION_CODES.S)
class BleManager(private val context: Context) {

    private var bluetoothAdapter: BluetoothAdapter? = null
    private var bluetoothGatt: BluetoothGatt? = null
    private var authCharacteristic: BluetoothGattCharacteristic? = null
    private var hrCharacteristic: BluetoothGattCharacteristic? = null

    // A flag to know that we are in the process of enabling custom notifications
    private var enablingCustomNotifications = false

    var onStatusChanged: ((String) -> Unit)? = null
    var onHeartRateReceived: ((Int) -> Unit)? = null

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                onStatusChanged?.invoke("Connected. Discovering services...")
                if (ActivityCompat.checkSelfPermission(
                        context,
                        Manifest.permission.BLUETOOTH_CONNECT
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    onStatusChanged?.invoke("Permission BLUETOOTH_CONNECT not granted")
                    return
                }
                gatt.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                onStatusChanged?.invoke("Disconnected")
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                val authService = gatt.getService(UUID.fromString("0000fdab-0000-1000-8000-00805f9b34fb"))
                authCharacteristic = authService?.getCharacteristic(UUID.fromString("00000001-0000-1000-8000-00805f9b34fb"))
                val hrService = gatt.getService(UUID.fromString("0000180d-0000-1000-8000-00805f9b34fb"))
                hrCharacteristic = hrService?.getCharacteristic(UUID.fromString("00002a37-0000-1000-8000-00805f9b34fb"))

                if (authCharacteristic != null) {
                    onStatusChanged?.invoke("Authenticating...")
                    enableNotifications(gatt, authCharacteristic!!)
                } else {
                    onStatusChanged?.invoke("Auth characteristic not found")
                }
            }
        }

        // This is the modern callback for characteristic changes
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            if (characteristic.uuid == authCharacteristic?.uuid) {
                if (value.size > 3 && value[0] == 0x10.toByte() && value[1] == 0x02.toByte() && value[2] == 0x01.toByte()) {
                    val nonce = value.copyOfRange(3, value.size)
                    val encryptedNonce = CryptoUtils.encrypt(CryptoUtils.hexStringToByteArray(AUTH_KEY_HEX), nonce)
                    val response = byteArrayOf(0x03, 0x00) + encryptedNonce
                    writeValue(gatt, authCharacteristic!!, response)
                } else if (value.size == 3 && value[0] == 0x10.toByte() && value[1] == 0x03.toByte() && value[2] == 0x01.toByte()) {
                    onStatusChanged?.invoke("Authenticated. Enabling HR notifications...")
                    enableNotifications(gatt, hrCharacteristic!!)
                }
            } else if (characteristic.uuid == hrCharacteristic?.uuid) {
                val heartRate = if (value[0].toInt() and 0x01 == 0) {
                    value[1].toInt() and 0xFF
                } else {
                    ((value[1].toInt() and 0xFF) shl 8) or (value[2].toInt() and 0xFF)
                }
                onHeartRateReceived?.invoke(heartRate)
            }
        }
        
        // Deprecated version, kept for compatibility with older devices if necessary, but empty
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            // super.onCharacteristicChanged(gatt, characteristic)
        }


        override fun onCharacteristicWrite(gatt: BluetoothGatt?, characteristic: BluetoothGattCharacteristic?, status: Int) {
            super.onCharacteristicWrite(gatt, characteristic, status)
            if (status == BluetoothGatt.GATT_SUCCESS && enablingCustomNotifications) {
                enablingCustomNotifications = false
                Log.d("BleManager", "Custom notification enabled. Sending auth command.")
                writeValue(gatt!!, authCharacteristic!!, byteArrayOf(0x02, 0x00))
            }
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            super.onDescriptorWrite(gatt, descriptor, status)
             if (descriptor.characteristic.uuid == hrCharacteristic?.uuid) {
                Log.d("BleManager", "HR notifications enabled.")
            }
        }
    }

    fun connect() {
        if (ActivityCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_SCAN
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            onStatusChanged?.invoke("Permission BLUETOOTH_SCAN not granted")
            return
        }
        val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        bluetoothAdapter = bluetoothManager.adapter
        val device = bluetoothAdapter?.getRemoteDevice(DEVICE_MAC_ADDRESS)
        if (device == null) {
            onStatusChanged?.invoke("Device not found")
            return
        }
        bluetoothGatt = device.connectGatt(context, false, gattCallback)
    }

    private fun enableNotifications(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        if (ActivityCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            onStatusChanged?.invoke("Permission BLUETOOTH_CONNECT not granted")
            return
        }
        gatt.setCharacteristicNotification(characteristic, true)

        // Standard way to enable notifications
        val descriptor = characteristic.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"))
        if (descriptor != null) {
            descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            gatt.writeDescriptor(descriptor)
        } else {
            // Custom way for Mi Band auth
            if (characteristic.uuid == authCharacteristic?.uuid) {
                val notificationControlCharacteristic = characteristic.service.getCharacteristic(UUID.fromString("00000002-0000-1000-8000-00805f9b34fb"))
                if (notificationControlCharacteristic != null) {
                    enablingCustomNotifications = true
                    Log.d("BleManager", "Writing to custom notification characteristic.")
                    writeValue(gatt, notificationControlCharacteristic, byteArrayOf(0x01, 0x00))
                } else {
                     Log.e("BleManager", "Custom notification control characteristic not found.")
                }
            } else {
                Log.e("BleManager", "Descriptor not found for characteristic: ${characteristic.uuid}")
            }
        }
    }

    private fun writeValue(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
        if (ActivityCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            onStatusChanged?.invoke("Permission BLUETOOTH_CONNECT not granted")
            return
        }
        characteristic.value = value
        gatt.writeCharacteristic(characteristic)
    }
}
