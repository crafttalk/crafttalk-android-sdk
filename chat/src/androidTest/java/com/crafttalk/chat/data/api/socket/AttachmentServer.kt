package com.crafttalk.chat.data.api.socket

import android.graphics.Bitmap
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Local file storage for incoming socket events. */
internal class AttachmentServer : Closeable {
    private val listener = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    val host = "127.0.0.1:${listener.localPort}"
    private val png = ByteArrayOutputStream().apply {
        val bitmap = Bitmap.createBitmap(13, 7, Bitmap.Config.ARGB_8888)
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, this)
        bitmap.recycle()
    }.toByteArray()
    private val gif = Base64.decode("R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAUwAOw==", Base64.DEFAULT)
    private val worker = Executors.newSingleThreadExecutor()
    private val serving = worker.submit {
        try {
            while (!listener.isClosed) {
                listener.accept().use { client ->
                    client.soTimeout = 3000
                    val input = client.getInputStream().bufferedReader()
                    val path = input.readLine()?.split(" ")?.get(1) ?: return@use
                    while (!input.readLine().isNullOrEmpty()) Unit
                    val (type, bytes) = when {
                        path.endsWith(".gif") -> "image/gif" to gif
                        path.endsWith(".png") -> "image/png" to png
                        else -> "application/pdf" to "report".toByteArray()
                    }
                    val headers = "HTTP/1.1 200 OK\r\nContent-Type: $type\r\n" +
                        "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                    client.getOutputStream().apply { write(headers.toByteArray()); write(bytes); flush() }
                }
            }
        } catch (e: SocketException) {
            if (!listener.isClosed) throw e
        }
    }

    override fun close() {
        listener.close()
        worker.shutdown()
        serving.get(5, TimeUnit.SECONDS)
    }
}
