package com.rpay.v2.data.kiosk

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.rpay.v2.domain.kiosk.TransportData
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.BlockingQueue
import java.util.concurrent.TimeUnit

/**
 * USB cable link to the kiosk PC on the R330, using Android Open Accessory (AOA) mode.
 *
 * The R330 SDK has no serial-port API, so the cable works the other way round:
 * the kiosk PC is the USB host, switches the R330 into accessory mode (USB ID 18D1:2D00)
 * and announces itself as manufacturer "RPay", model "R330 Link" (res/xml/accessory_filter.xml).
 * The accessory is then a file: bytes from the PC come in on an input stream, replies go out on an output stream.
 *
 * Same contract as the Q3's CloudposSerialTransportData, so the PAYwizard code in the ViewModel is unchanged:
 * open() / read(buffer, timeoutMs) returning 0 on timeout / write() / close().
 *
 * Reconnect handling:
 * - Every open() creates a fresh [Connection] with its own queue and reader thread, so a reader left over
 *   from the previous cable session can never push "end of stream" into the new session.
 * - close() closes the input stream, output stream and file descriptor, so the kernel releases the
 *   accessory and the next openAccessory() doesn't fail as "busy".
 * - USB_ACCESSORY_DETACHED closes the link right away and resets the permission throttle,
 *   so after a re-plug the app asks for permission immediately if Android dropped it.
 *
 * Logs under "UsbAccessoryTransport". Filter with: adb logcat -s UsbAccessoryTransport
 */
class UsbAccessoryTransportData(
    context: Context
) : TransportData {

    private val appContext = context.applicationContext
    private val usbManager = appContext.getSystemService(Context.USB_SERVICE) as UsbManager?

    private val lock = Any()

    /** One cable session: descriptor, streams, its own queue and its own reader thread. */
    private class Connection(
        val id: Int,
        val descriptor: ParcelFileDescriptor,
        val input: FileInputStream,
        val output: FileOutputStream
    ) {
        val received: BlockingQueue<ByteArray> = ArrayBlockingQueue(QUEUE_CAPACITY)

        @Volatile
        var closed = false

        var readerThread: Thread? = null
        var pending: ByteArray? = null
        var pendingPos = 0
    }

    @Volatile
    private var connection: Connection? = null

    private var lastPermissionRequestAt = 0L
    private var openCount = 0

    @Volatile
    private var totalBytesIn = 0L

    @Volatile
    private var totalBytesOut = 0L

    private val detachReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != UsbManager.ACTION_USB_ACCESSORY_DETACHED) return
            Log.w(TAG, "USB_ACCESSORY_DETACHED: cable unplugged or PC released the accessory")
            synchronized(lock) {
                lastPermissionRequestAt = 0L              // ask again right away after re-plug
                closeLocked("accessory detached")
            }
        }
    }

    init {
        ContextCompat.registerReceiver(
            appContext,
            detachReceiver,
            IntentFilter(UsbManager.ACTION_USB_ACCESSORY_DETACHED),
            ContextCompat.RECEIVER_EXPORTED
        )
        Log.d(TAG, "created; listening for USB_ACCESSORY_DETACHED")
    }

    override fun description(): String = "USB accessory"

    // ─────────────────────────── open ───────────────────────────

    @Throws(IOException::class)
    override fun open() {
        synchronized(lock) {
            openLocked()
        }
    }

    private fun openLocked() {
        openCount++
        Log.i(TAG, "open #$openCount requested on thread '${Thread.currentThread().name}'")

        // Close our own previous session, if any, before opening again.
        if (connection != null) {
            Log.w(TAG, "open #$openCount: previous session still open, closing it first")
            closeLocked("before open #$openCount")
        }

        val manager = usbManager ?: run {
            Log.e(TAG, "open #$openCount failed: no UsbManager on this device")
            throw IOException("USB service not available")
        }

        val accessory = findKioskAccessory(manager) ?: run {
            Log.d(TAG, "open #$openCount: no kiosk accessory yet (PC hasn't switched the cable to accessory mode)")
            throw IOException("USB accessory: waiting for the kiosk PC to connect over the cable")
        }
        Log.i(TAG, "open #$openCount: found accessory ${accessory.manufacturer} / ${accessory.model} / version=${accessory.version}")

        if (!manager.hasPermission(accessory)) {
            Log.w(TAG, "open #$openCount: no permission for this accessory")
            requestPermission(manager, accessory)
            throw IOException("USB accessory: allow the app to use the kiosk PC on the terminal screen")
        }

        val descriptor = manager.openAccessory(accessory) ?: run {
            Log.e(TAG, "open #$openCount failed: openAccessory returned null (accessory busy: an old session not released?)")
            throw IOException("USB accessory could not be opened (busy)")
        }

        val newConnection = Connection(
            id = openCount,
            descriptor = descriptor,
            input = FileInputStream(descriptor.fileDescriptor),
            output = FileOutputStream(descriptor.fileDescriptor)
        )
        startReader(newConnection)
        connection = newConnection

        Log.i(TAG, "open #$openCount OK: link ready (session ${newConnection.id})")
    }

    private fun findKioskAccessory(manager: UsbManager): UsbAccessory? {
        val accessories = manager.accessoryList ?: return null
        accessories.forEach {
            Log.d(TAG, "accessory present: manufacturer=${it.manufacturer} model=${it.model}")
        }
        return accessories.firstOrNull {
            it.manufacturer == MANUFACTURER && it.model == MODEL
        }
    }

    private fun requestPermission(manager: UsbManager, accessory: UsbAccessory) {
        val now = SystemClock.elapsedRealtime()
        if (lastPermissionRequestAt != 0L && now - lastPermissionRequestAt < PERMISSION_RETRY_MS) {
            Log.d(TAG, "permission still pending; not asking again yet")
            return
        }
        lastPermissionRequestAt = now

        val intent = Intent(ACTION_USB_PERMISSION).setPackage(appContext.packageName)
        // UsbManager adds extras to this intent, so it must be mutable on Android 12+.
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        manager.requestPermission(
            accessory,
            PendingIntent.getBroadcast(appContext, 0, intent, flags)
        )
        Log.i(TAG, "asked the user for USB accessory permission")
    }

    /**
     * The accessory stream has no read timeout: read() blocks until bytes arrive or the cable goes.
     * A background thread per session does the blocking reads and queues each chunk into that
     * session's own queue, so read(buffer, timeoutMs) can return 0 on timeout like the CloudPOS serial port.
     */
    private fun startReader(conn: Connection) {
        val thread = Thread({
            val buffer = ByteArray(READ_CHUNK_SIZE)
            try {
                while (!conn.closed && !Thread.currentThread().isInterrupted) {
                    val count = conn.input.read(buffer)
                    if (count < 0) {
                        Log.w(TAG, "reader #${conn.id}: end of stream (cable unplugged or PC closed the accessory)")
                        break
                    }
                    if (count > 0) conn.received.put(buffer.copyOf(count))
                }
            } catch (e: IOException) {
                if (conn.closed) Log.d(TAG, "reader #${conn.id}: stopped after close")
                else Log.w(TAG, "reader #${conn.id}: stream ended: ${e.message}")
            } catch (_: InterruptedException) {
                Log.d(TAG, "reader #${conn.id}: interrupted")
            } finally {
                conn.received.offer(END_OF_STREAM)      // only this session's queue
                Log.d(TAG, "reader #${conn.id}: finished")
            }
        }, "usb-accessory-reader-${conn.id}")
        thread.isDaemon = true
        conn.readerThread = thread
        thread.start()
    }

    // ─────────────────────────── read ───────────────────────────

    @Throws(IOException::class)
    override fun read(buffer: ByteArray, timeoutMs: Int): Int {
        val conn = connection ?: run {
            Log.w(TAG, "read() called but accessory is closed")
            throw IOException("USB accessory closed")
        }

        val chunk: ByteArray = conn.pending ?: run {
            val next = try {
                conn.received.poll(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return 0
            } ?: return 0                                   // nothing arrived within timeoutMs

            if (next === END_OF_STREAM) {
                Log.w(TAG, "read: session ${conn.id} ended (in=$totalBytesIn out=$totalBytesOut)")
                synchronized(lock) {
                    if (connection === conn) closeLocked("session ${conn.id} ended")
                }
                throw IOException("USB accessory disconnected")
            }
            conn.pending = next
            conn.pendingPos = 0
            next
        }

        val count = minOf(buffer.size, chunk.size - conn.pendingPos)
        System.arraycopy(chunk, conn.pendingPos, buffer, 0, count)
        conn.pendingPos += count
        if (conn.pendingPos >= chunk.size) conn.pending = null

        totalBytesIn += count
        Log.d(TAG, "RX $count bytes (total in=$totalBytesIn): ${hex(buffer, count)}")
        return count
    }

    // ─────────────────────────── write ───────────────────────────

    @Throws(IOException::class)
    override fun write(data: ByteArray) {
        val conn = connection ?: run {
            Log.w(TAG, "write() called but accessory is closed (${data.size} bytes dropped)")
            throw IOException("USB accessory closed")
        }
        try {
            conn.output.write(data)
            conn.output.flush()
            totalBytesOut += data.size
            Log.d(TAG, "TX ${data.size} bytes (total out=$totalBytesOut): ${hex(data, data.size)}")
        } catch (e: IOException) {
            Log.e(TAG, "TX ${data.size} bytes FAILED on session ${conn.id}: ${e.message}", e)
            throw IOException("USB accessory write failed: ${e.message}", e)
        }
    }

    // ─────────────────────────── close ───────────────────────────

    override fun close() {
        synchronized(lock) {
            closeLocked("close()")
        }
    }

    private fun closeLocked(reason: String) {
        val conn = connection
        connection = null
        if (conn == null) {
            Log.d(TAG, "$reason: nothing to close")
            return
        }
        Log.i(TAG, "$reason: closing session ${conn.id} (in=$totalBytesIn out=$totalBytesOut)")
        conn.closed = true

        // Close the streams AND the descriptor so the kernel releases the accessory
        // (otherwise the next openAccessory() can fail as busy until the app restarts).
        try { conn.input.close() } catch (e: IOException) { Log.w(TAG, "$reason: input close failed: ${e.message}") }
        try { conn.output.close() } catch (e: IOException) { Log.w(TAG, "$reason: output close failed: ${e.message}") }
        try { conn.descriptor.close() } catch (e: IOException) { Log.w(TAG, "$reason: descriptor close failed: ${e.message}") }

        conn.readerThread?.interrupt()
        conn.readerThread = null
        conn.received.offer(END_OF_STREAM)              // wake a read() still waiting on this session
    }

    // ─────────────────────────── helpers ───────────────────────────

    private fun hex(bytes: ByteArray, length: Int): String {
        val n = minOf(length, HEX_LOG_LIMIT)
        val sb = StringBuilder(n * 3)
        for (i in 0 until n) {
            if (i > 0) sb.append(' ')
            sb.append(String.format("%02X", bytes[i].toInt() and 0xFF))
        }
        if (length > n) sb.append(" … (+${length - n})")
        return sb.toString()
    }

    companion object {
        private const val TAG = "UsbAccessoryTransport"

        /** Must match res/xml/accessory_filter.xml and what the kiosk service announces. */
        const val MANUFACTURER = "RPay"
        const val MODEL = "R330 Link"

        const val ACTION_USB_PERMISSION = "com.rpay.v2.USB_ACCESSORY_PERMISSION"

        /** Accessory reads must ask for at least 16 KB or some Android versions drop data. */
        private const val READ_CHUNK_SIZE = 16 * 1024
        private const val QUEUE_CAPACITY = 256
        private const val PERMISSION_RETRY_MS = 30_000L
        private const val HEX_LOG_LIMIT = 64

        private val END_OF_STREAM = ByteArray(0)
    }
}