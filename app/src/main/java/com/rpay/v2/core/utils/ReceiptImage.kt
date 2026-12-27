package com.rpay.v2.core.utils

import io.nearpay.sdk.utils.listeners.BitmapListener
import io.nearpay.sdk.utils.toImage

import android.content.Context
import android.graphics.Bitmap
import com.rpay.v2.domain.hardware.ReceiptLine
import io.nearpay.sdk.data.models.TransactionReceipt
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
// toImage and BitmapListener come from the NearPay SDK: let Android Studio add their imports (Alt+Enter)

/** Renders a NearPay receipt to a Bitmap for printing; null if NearPay couldn't render it. */
suspend fun TransactionReceipt.toBitmap(
    context: Context,
    receiptWidth: Int = 850,   // 58 mm thermal paper
    fontSize: Int = 30
): Bitmap? = suspendCancellableCoroutine { cont ->
    toImage(context, receiptWidth, fontSize, object : BitmapListener {
        override fun result(bitmap: Bitmap?) {
            if (cont.isActive) cont.resume(bitmap)
        }
    })
}

fun TransactionReceipt.toReceiptLines(terminalSn: String): List<ReceiptLine> = buildList {
    add(ReceiptLine.Text("RPay Kiosk", ReceiptLine.Align.CENTER, bold = true, size = 28f))
    add(ReceiptLine.Text("$start_date  $start_time", ReceiptLine.Align.CENTER))
    add(ReceiptLine.Divider)
    add(ReceiptLine.Text("Terminal: $terminalSn"))
    add(ReceiptLine.Text("TID: $tid"))
    add(ReceiptLine.Text("Card: $pan"))
    add(ReceiptLine.Text("RRN: $retrieval_reference_number"))
    approval_code?.let { add(ReceiptLine.Text("Approval: ${it.value}")) }
    add(ReceiptLine.Text("Amount: SAR ${amount_authorized.value}", bold = true, size = 26f))
    add(ReceiptLine.Text(if (is_approved) "APPROVED" else "DECLINED", ReceiptLine.Align.CENTER, bold = true, size = 28f))
    add(ReceiptLine.Divider)
    add(ReceiptLine.Qr(qr_code))
    add(ReceiptLine.Text("Thank you", ReceiptLine.Align.CENTER))
}