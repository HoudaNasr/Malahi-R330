package com.rpay.v2.features.manualpayment.presentation

import com.rpay.v2.core.base.UiIntent
import com.rpay.v2.core.base.UiState
import com.rpay.v2.core.utils.enums.TransactionTypeLookup
import com.rpay.v2.domain.config.UiMode
import com.rpay.v2.domain.machine.OutOfServiceReason
import com.rpay.v2.features.pay.domain.PaymentData
import com.rpay.v2.features.pay.domain.PaymentResult

object ManualPaymentContract {

    /** Largest amount the keypad accepts, in halalas (99,999.99 SAR). */
    const val MAX_AMOUNT_MINOR = 9_999_999L

    data class State(
        /** Typed amount in minor units (halalas): typing 1,2,5,0 gives 1250 = 12.50 SAR. */
        val amountMinor: Long = 0L,
        val isProcessing: Boolean = false,
        val outOfServiceReason: OutOfServiceReason? = null,
        val dialogState: DialogState = DialogState.None,
        val uiScale: UiMode = UiMode.COMPACT,
        val appVersion: String = "",
        val deviceSn: String = "",
        val deviceTid: String = "",
        val lastTransaction: PaymentData? = null,
        val showPasswordDialog: Boolean = false,
        val passwordError: String? = null,
    ) : UiState {
        val canPay: Boolean get() = amountMinor > 0 && !isProcessing
    }

    sealed interface Intent : UiIntent {
        data class DigitPressed(val digit: Int) : Intent
        object DeletePressed : Intent
        object ClearPressed : Intent
        object PayPressed : Intent
        object ClearDialog : Intent

        object LogoLongPressed : Intent
        object PasswordDialogDismissed : Intent
        data class PasswordSubmitted(val value: String) : Intent

        data class PaymentApproved(
            val data: PaymentData,
            val transactionTypeLookup: TransactionTypeLookup
        ) : Intent

        data class PaymentFailed(val value: PaymentResult.Failed) : Intent
        data class TidReceived(val tid: String) : Intent
    }

    sealed interface UiEffect {
        data class ShowToast(val message: String) : UiEffect
        object NavigateToSettings : UiEffect
        object GetTid : UiEffect
    }

    sealed class DialogState {
        object None : DialogState()
        data class PaymentSuccess(val amountMinor: Long) : DialogState()
        data class PaymentFailure(val message: String) : DialogState()
    }
}

/** 1250 -> "12.50" */
fun Long.formatMinor(): String = "%d.%02d".format(this / 100, this % 100)
