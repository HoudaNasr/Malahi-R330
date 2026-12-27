package com.rpay.v2.data

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.os.IBinder
import android.util.Log
import com.rpay.v2.domain.hardware.ReceiptLine
import com.rpay.v2.domain.hardware.ReceiptPrinter
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import recieptservice.com.recieptservice.PrinterInterface
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Prints on the R330 built-in printer through the vendor's print service
 * (recieptservice.com.recieptservice), following "R330 Print service development document 1.1.1":
 * 1) PrinterInterface.aidl in package recieptservice.com.recieptservice
 * 2) bindService(...service.PrinterService)
 * 3) call the API after the binding succeeds.
 *
 * Binds once and keeps the connection; re-binds if the service dies.
 * Logs under "R330ReceiptPrinter".
 */
@Singleton
class R330ReceiptPrinter @Inject constructor(
    @ApplicationContext private val context: Context
) : ReceiptPrinter {

    @Volatile
    private var printer: PrinterInterface? = null

    @Volatile
    private var pendingBind: CompletableDeferred<PrinterInterface>? = null

    private val bindMutex = Mutex()
    private val printMutex = Mutex()

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            val p = PrinterInterface.Stub.asInterface(service)
            printer = p
            val version = runCatching { p.serviceVersion }.getOrNull()
            Log.i(TAG, "print service connected (version=$version)")
            pendingBind?.complete(p)
        }

        override fun onServiceDisconnected(name: ComponentName) {
            Log.w(TAG, "print service disconnected")
            printer = null
        }

        override fun onBindingDied(name: ComponentName) {
            Log.w(TAG, "print service binding died, will re-bind on next print")
            printer = null
            runCatching { context.unbindService(this) }
        }
    }

    override suspend fun printBitmap(bitmap: Bitmap): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching<Unit> {
            printMutex.withLock {                       // one receipt at a time
                val p = printer ?: bind()
                val scaled = scaleToPaper(bitmap)
                Log.d(TAG, "printing bitmap ${scaled.width}x${scaled.height} (original ${bitmap.width}x${bitmap.height})")
                p.setAlignment(ALIGN_CENTER)
                p.printBitmap(scaled)
                p.nextLine(FEED_LINES)                  // feed so the receipt can be torn off
                Log.i(TAG, "bitmap sent to printer")
            }
        }.onFailure {
            Log.e(TAG, "print failed: ${it.message}", it)
            if (it is android.os.DeadObjectException) printer = null
        }
    }

    override suspend fun printLines(lines: List<ReceiptLine>): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching<Unit> {
            printMutex.withLock {
                val p = printer ?: bind()
                Log.d(TAG, "printing ${lines.size} lines")
                lines.forEach { line ->
                    when (line) {
                        is ReceiptLine.Text -> {
                            p.setAlignment(line.align.value)
                            p.setTextBold(line.bold)
                            p.setTextSize(line.size)
                            p.printText(line.text + "\n")
                        }
                        ReceiptLine.Divider -> {
                            p.setAlignment(ReceiptLine.Align.LEFT.value)
                            p.setTextBold(false)
                            p.setTextSize(22f)
                            p.printText("-".repeat(32) + "\n")
                        }
                        is ReceiptLine.Qr -> {
                            p.setAlignment(ReceiptLine.Align.CENTER.value)
                            p.printQRCode(line.data, line.size, 2)
                        }
                        is ReceiptLine.Feed -> p.nextLine(line.lines)
                    }
                }
                p.setTextBold(false)
                p.nextLine(FEED_LINES)
                Log.i(TAG, "text receipt sent to printer")
            }
        }.onFailure {
            Log.e(TAG, "print failed: ${it.message}", it)
            if (it is android.os.DeadObjectException) printer = null
        }
    }

    private suspend fun bind(): PrinterInterface = bindMutex.withLock {
        printer?.let { return@withLock it }

        val deferred = CompletableDeferred<PrinterInterface>()
        pendingBind = deferred

        val intent = Intent().setClassName(SERVICE_PACKAGE, SERVICE_CLASS)
        Log.d(TAG, "binding to $SERVICE_PACKAGE/$SERVICE_CLASS")
        val bound = context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        if (!bound) {
            pendingBind = null
            throw IllegalStateException("R330 print service not found ($SERVICE_PACKAGE)")
        }

        try {
            withTimeout(BIND_TIMEOUT_MS) { deferred.await() }
        } finally {
            pendingBind = null
        }
    }

    /** 58 mm thermal paper is 384 dots wide: scale wider bitmaps down, keep the aspect ratio. */
    private fun scaleToPaper(src: Bitmap): Bitmap {
        if (src.width <= PAPER_WIDTH_PX) return src
        val height = src.height * PAPER_WIDTH_PX / src.width
        return Bitmap.createScaledBitmap(src, PAPER_WIDTH_PX, height, true)
    }

    private companion object {
        const val TAG = "R330ReceiptPrinter"
        const val SERVICE_PACKAGE = "recieptservice.com.recieptservice"
        const val SERVICE_CLASS = "recieptservice.com.recieptservice.service.PrinterService"
        const val PAPER_WIDTH_PX = 384
        const val ALIGN_CENTER = 1      // 0 left, 1 center, 2 right (doc 2.10)
        const val FEED_LINES = 4
        const val BIND_TIMEOUT_MS = 5_000L
    }
}