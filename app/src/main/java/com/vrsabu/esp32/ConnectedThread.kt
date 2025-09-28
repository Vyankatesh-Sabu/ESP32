package com.example.esp32campicturereceiver

import android.bluetooth.BluetoothSocket
import android.graphics.BitmapFactory
import android.util.Log
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

class ConnectedThread(
    private val socket: BluetoothSocket,
    private val onMessageReceived: (String) -> Unit,
    private val onImageReceived: (ByteArray) -> Unit // New callback for image
) : Thread() {

    private val inStream: InputStream?
    private val outStream: OutputStream?
    private val buffer: ByteArray = ByteArray(500000)
    private val TAG = "bluetooth setup"

    init {
        var tmpIn: InputStream? = null
        var tmpOut: OutputStream? = null
        try {
            tmpIn = socket.inputStream
            tmpOut = socket.outputStream
        } catch (e: IOException) {
            Log.e(TAG, "Error occurred when creating I/O streams", e)
        }
        inStream = tmpIn
        outStream = tmpOut
    }

    override fun run() {
        var numBytes: Int
        val imageBuffer = mutableListOf<Byte>()
        var receivingImage = false
        while (true) {
            try {
                numBytes = inStream?.read(buffer) ?: break
                if (numBytes > 0) {
                    // JPEG start: 0xFFD8, end: 0xFFD9
                    val bytes = buffer.copyOfRange(0, numBytes)
                    val startIdx = bytes.indexOf(0xFF.toByte()).let { idx ->
                        if (idx != -1 && idx < bytes.size - 1 && bytes[idx + 1] == 0xD8.toByte()) idx else -1
                    }
                    val endIdx = bytes.indexOf(0xFF.toByte()).let { idx ->
                        if (idx != -1 && idx < bytes.size - 1 && bytes[idx + 1] == 0xD9.toByte()) idx else -1
                    }
                    if (receivingImage || startIdx != -1) {
                        receivingImage = true
                        imageBuffer.addAll(bytes.toList())
                        if (endIdx != -1) {
                            // End of image
                            receivingImage = false
                            val imageBytes = imageBuffer.toByteArray()
                            imageBuffer.clear()
                            onImageReceived(imageBytes)
                        }
                    } else {
                        // Not image, treat as text
                        val readMessage = String(bytes)
                        onMessageReceived(readMessage)
                    }
                }
            } catch (e: IOException) {
                Log.d(TAG, "Input stream disconnected", e)
                break
            }
        }
    }

    fun write(bytes: ByteArray) {
        try {
            outStream?.write(bytes)
        } catch (e: IOException) {
            Log.e(TAG, "Error occurred when sending data", e)
        }
    }

    fun cancel() {
        try {
            socket.close()
        } catch (e: IOException) {
            Log.e(TAG, "Could not close socket", e)
        }
    }
}
