package com.vrsabu.esp32

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.*
import android.content.*
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.example.esp32campicturereceiver.ConnectedThread
import java.io.IOException
import java.util.*

class MainActivity : ComponentActivity() {

    private val TAG = "bluetooth setup"
    private var bluetoothAdapter: BluetoothAdapter? = null
    private var esp32CamDevice: BluetoothDevice? = null
    private var socket: BluetoothSocket? = null

    private val messages = mutableStateListOf<String>()
    private var connectedThread: ConnectedThread? = null
    private var receivedImage by mutableStateOf<Bitmap?>(null) // State for received image
    private var isReceivingImage by mutableStateOf(false)

    // UI state
    private var isScanning by mutableStateOf(false)
    private var isConnected by mutableStateOf(false)
    private var connectedDeviceName by mutableStateOf<String?>(null)
    private var lastTransferMs by mutableStateOf<Long?>(null)

    private var imageRequestStartTime by mutableStateOf<Long?>(null)

    // Launchers
    private val requestPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { perms ->
            if (perms.values.all { it }) {
                messages.add("Permissions granted. Tap Connect to start.")
            } else {
                messages.add("Permissions denied. Cannot proceed.")
            }
        }

    private val enableBtLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            // Regardless of result, attempt scan; user might have enabled BT from system UI.
            scanForBluetoothDevices()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Register receiver for device discovery and discovery finished
        val filter = IntentFilter(BluetoothDevice.ACTION_FOUND)
        filter.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
        registerReceiver(receiver, filter)

        setContent {
            BluetoothScreen(
                isConnected = isConnected,
                isScanning = isScanning,
                deviceName = connectedDeviceName,
                messages = messages,
                receivedImage = receivedImage,
                isReceivingImage = isReceivingImage,
                lastTransferMs = lastTransferMs,
                onConnectClick = { startBluetoothFlow() },
                onDisconnectClick = { disconnect() },
                onSendClick = {
                    if (!isConnected) {
                        messages.add("Not connected to a device.")
                        return@BluetoothScreen
                    }
                    try {
                        connectedThread?.write("p\n".toByteArray())
                        isReceivingImage = true
                        lastTransferMs = null
                        imageRequestStartTime = System.currentTimeMillis()
                        messages.add("Requested image (sent 'p').")
                    } catch (e: Exception) {
                        messages.add("Failed to send command: ${e.message}")
                    }
                }
            )
        }

        // Do not auto-connect on launch; just prepare adapter and wait for user action
        val bluetoothManager = getSystemService(BluetoothManager::class.java)
        bluetoothAdapter = bluetoothManager.adapter
        if (bluetoothAdapter == null) {
            messages.add("Device does not support Bluetooth")
        }

        // If permissions are missing, request them up-front so Connect works smoothly later
        if (!hasBluetoothPermissions()) {
            requestPermissionLauncher.launch(requiredRuntimePermissions())
        }
    }

    private fun requiredRuntimePermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            // On Android 10/11 discovery needs location permission
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    private fun hasBluetoothPermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun startBluetoothFlow() {
        // Entry point from the Connect button
        if (!hasBluetoothPermissions()) {
            requestPermissionLauncher.launch(requiredRuntimePermissions())
            return
        }
        checkBluetoothActivation()
    }

    @SuppressLint("MissingPermission")
    private fun checkBluetoothActivation() {
        if (bluetoothAdapter == null) {
            val bluetoothManager = getSystemService(BluetoothManager::class.java)
            bluetoothAdapter = bluetoothManager.adapter
            if (bluetoothAdapter == null) {
                messages.add("Device does not support Bluetooth")
                return
            }
        }

        if (bluetoothAdapter?.isEnabled != true) {
            val enableBtIntent = Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)
            enableBtLauncher.launch(enableBtIntent)
        } else {
            scanForBluetoothDevices()
        }
    }

    @SuppressLint("MissingPermission")
    private fun scanForBluetoothDevices() {
        if (isScanning) return
        messages.add("Scanning for devices…")
        isScanning = true
        bluetoothAdapter?.cancelDiscovery()
        bluetoothAdapter?.startDiscovery()
    }

    // BroadcastReceiver for discovering devices
    private val receiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                BluetoothDevice.ACTION_FOUND -> {
                    val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                    }
                    val deviceName = device?.name

                    if (deviceName != null) {
                        if (deviceName.contains("ESP32")) {
                            esp32CamDevice = device
                            connectedDeviceName = deviceName
                            messages.add("$deviceName found! Connecting…")

                            bluetoothAdapter?.cancelDiscovery()
                            isScanning = false
                            try {
                                socket = device.createInsecureRfcommSocketToServiceRecord(
                                    UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
                                )
                                socket?.connect()

                                connectedThread = ConnectedThread(socket!!, { msg ->
                                    // Ensure UI-thread updates
                                    runOnUiThread {
                                        val trimmed = msg.trim()
                                        if (trimmed.isNotEmpty() && trimmed != "p" && trimmed.toIntOrNull() == null) {
                                            messages.add(msg)
                                        }
                                    }
                                }, { imageBytes ->
                                    // Decode and publish on UI thread
                                    runOnUiThread {
                                        val start = imageRequestStartTime
                                        val bmp = BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size)
                                        if (bmp != null) {
                                            receivedImage = bmp
                                            val elapsed = if (start != null) System.currentTimeMillis() - start else null
                                            lastTransferMs = elapsed
                                            messages.add(
                                                if (elapsed != null) "Image received (${bmp.width}x${bmp.height}) in ${elapsed} ms" else "Image received!"
                                            )
                                        } else {
                                            messages.add("Failed to decode image.")
                                        }
                                        isReceivingImage = false
                                    }
                                })
                                connectedThread?.start()

                                isConnected = true
                                messages.add("Connection successful. You can now request an image.")
                            } catch (e: IOException) {
                                Log.e(TAG, "Error creating socket", e)
                                messages.add("Failed to connect to ESP32: ${e.message}")
                                safeCloseSocket()
                                isConnected = false
                            }
                        } else {
                            // Optional: list other nearby devices briefly
                            messages.add(deviceName)
                        }
                    }
                }
                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                    isScanning = false
                    messages.add("Scan finished.")
                }
            }
        }
    }

    private fun disconnect() {
        isReceivingImage = false
        isScanning = false
        isConnected = false
        connectedDeviceName = null
        imageRequestStartTime = null
        safeCloseSocket()
        connectedThread = null
        messages.add("Disconnected.")
    }

    private fun safeCloseSocket() {
        try {
            socket?.close()
        } catch (e: IOException) {
            Log.w(TAG, "Error closing socket", e)
        } finally {
            socket = null
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterReceiver(receiver)
        disconnect()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BluetoothScreen(
    isConnected: Boolean,
    isScanning: Boolean,
    deviceName: String?,
    messages: List<String>,
    receivedImage: Bitmap?,
    isReceivingImage: Boolean,
    lastTransferMs: Long?,
    onConnectClick: () -> Unit,
    onDisconnectClick: () -> Unit,
    onSendClick: () -> Unit
) {
    Scaffold(
        topBar = {
            TopAppBar(title = { Text("ESP32-CAM Bluetooth Receiver") })
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .padding(16.dp)
                .fillMaxSize()
        ) {
            // Connection controls
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = when {
                                isConnected && deviceName != null -> "Connected to $deviceName"
                                isScanning -> "Scanning for ESP32…"
                                else -> "Not connected"
                            },
                            fontWeight = FontWeight.SemiBold
                        )
                        if (lastTransferMs != null) {
                            Spacer(Modifier.height(4.dp))
                            Text("Last image in ${lastTransferMs} ms", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    if (isConnected) {
                        OutlinedButton(onClick = onDisconnectClick) { Text("Disconnect") }
                    } else {
                        Button(onClick = onConnectClick, enabled = !isScanning) {
                            if (isScanning) {
                                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(8.dp))
                            }
                            Text("Connect")
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Action button
            Button(
                onClick = onSendClick,
                enabled = isConnected && !isReceivingImage,
                modifier = Modifier.padding(8.dp)
            ) {
                if (isReceivingImage) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                }
                Text("Mark Attendance")
            }

            if (isReceivingImage) {
                Text("Receiving image…", modifier = Modifier.padding(4.dp))
            }

            if (receivedImage != null) {
                Spacer(Modifier.height(8.dp))
                Text("Image received:", modifier = Modifier.padding(4.dp))
                Image(
                    bitmap = receivedImage.asImageBitmap(),
                    contentDescription = "Received Image",
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(240.dp)
                        .padding(8.dp)
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            Text("Logs:", fontWeight = FontWeight.SemiBold)
            Card(modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = true)) {
                LazyColumn(modifier = Modifier.fillMaxSize().padding(8.dp)) {
                    items(messages) { line ->
                        Text(text = line)
                    }
                }
            }
        }
    }
}