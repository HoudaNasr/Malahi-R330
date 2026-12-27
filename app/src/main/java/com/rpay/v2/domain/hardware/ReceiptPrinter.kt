package com.rpay.v2.domain.hardware

import android.graphics.Bitmap

interface ReceiptPrinter {
    suspend fun printBitmap(bitmap: Bitmap): Result<Unit>
    suspend fun printLines(lines: List<ReceiptLine>): Result<Unit>
}