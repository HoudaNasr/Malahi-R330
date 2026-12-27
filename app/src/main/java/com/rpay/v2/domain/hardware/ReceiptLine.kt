package com.rpay.v2.domain.hardware


sealed interface ReceiptLine {
    data class Text(
        val text: String,
        val align: Align = Align.LEFT,
        val bold: Boolean = false,
        val size: Float = 22f
    ) : ReceiptLine

    data object Divider : ReceiptLine
    data class Qr(val data: String, val size: Int = 5) : ReceiptLine
    data class Feed(val lines: Int = 1) : ReceiptLine

    enum class Align(val value: Int) { LEFT(0), CENTER(1), RIGHT(2) }
}