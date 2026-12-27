package com.rpay.v2.features.manualpayment.presentation

import android.content.Context
import android.util.Log
import androidx.lifecycle.viewModelScope
import com.rpay.v2.core.base.BaseViewModel
import com.rpay.v2.core.payment.RefactoredNearPayManager
import com.rpay.v2.core.utils.FileLogger
import com.rpay.v2.core.utils.enums.TransactionTypeLookup
import com.rpay.v2.core.utils.toBitmap
import com.rpay.v2.data.repository.AppPreferencesRepository
import com.rpay.v2.domain.config.UiConfigProvider
import com.rpay.v2.domain.hardware.ReceiptPrinter
import com.rpay.v2.domain.machine.OutOfServiceReason
import com.rpay.v2.domain.model.QrDiscountType
import com.rpay.v2.domain.transactions.HandlePaymentApprovalUseCase
import com.rpay.v2.features.manualpayment.presentation.ManualPaymentContract.DialogState
import com.rpay.v2.features.manualpayment.presentation.ManualPaymentContract.Intent
import com.rpay.v2.features.manualpayment.presentation.ManualPaymentContract.MAX_AMOUNT_MINOR
import com.rpay.v2.features.manualpayment.presentation.ManualPaymentContract.State
import com.rpay.v2.features.manualpayment.presentation.ManualPaymentContract.UiEffect
import com.rpay.v2.features.pay.domain.PaymentData
import com.rpay.v2.features.pay.domain.PaymentResult
import dagger.hilt.android.lifecycle.HiltViewModel
import io.nearpay.sdk.data.models.TransactionReceipt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException

/**
 * Manual payment: the cashier/customer types an amount on the keypad and pays with NearPay.
 * No USB / kiosk link is involved.
 *
 * On approval: print receipt -> send to backend -> success dialog -> back to an empty amount.
 */
@HiltViewModel
class ManualPaymentViewModel @Inject constructor(
    private val context: Context,
    private val prefsRepo: AppPreferencesRepository,
    private val handlePaymentApprovalUseCase: HandlePaymentApprovalUseCase,
    private val nearPayManager: RefactoredNearPayManager,
    private val uiConfigProvider: UiConfigProvider,
    private val receiptPrinter: ReceiptPrinter,
) : BaseViewModel<State, Intent>(State()) {

    private val _uiEffects = MutableSharedFlow<UiEffect>()
    val uiEffects = _uiEffects.asSharedFlow()

    /** Amount of the payment that is open in NearPay right now (null = none). */
    private var pendingAmountMinor: Long? = null

    init {
        observeNearPayEvents()
        viewModelScope.launch { loadPosAvailability() }
        viewModelScope.launch { loadInitialState() }
    }

    override fun handleIntent(intent: Intent) {
        when (intent) {
            is Intent.DigitPressed -> onDigit(intent.digit)
            Intent.DeletePressed -> updateAmount { it / 10 }
            Intent.ClearPressed -> updateAmount { 0L }
            Intent.PayPressed -> startPayment()
            Intent.ClearDialog -> _state.update { it.copy(dialogState = DialogState.None) }

            Intent.LogoLongPressed -> _state.update {
                it.copy(showPasswordDialog = true, passwordError = null)
            }

            Intent.PasswordDialogDismissed -> _state.update {
                it.copy(showPasswordDialog = false, passwordError = null)
            }

            is Intent.PasswordSubmitted -> validatePassword(intent.value)
            is Intent.PaymentApproved -> onPaymentApproved(intent.data, intent.transactionTypeLookup)
            is Intent.PaymentFailed -> onPaymentFailed(intent.value.reason)
            is Intent.TidReceived -> updateDeviceTid(intent.tid)
        }
    }

    // ───────────────────────────── init ─────────────────────────────

    private suspend fun loadInitialState() {
        val tid = prefsRepo.getDeviceTid()
        _state.update {
            it.copy(
                appVersion = prefsRepo.getVersionName(),
                deviceSn = prefsRepo.getTerminalSn(),
                deviceTid = tid,
                uiScale = uiConfigProvider.uiMode
            )
        }
        if (tid.isBlank()) _uiEffects.emit(UiEffect.GetTid)
    }

    /** Same as kiosk but without the USB check. */
    private suspend fun loadPosAvailability() {
        combine(
            prefsRepo.observableSystemOutService(),
            prefsRepo.isSubscriptionValid()
        ) { isSystemOutService, isSubscriptionValid ->
            when {
                isSystemOutService -> OutOfServiceReason.MAINTENANCE
                !isSubscriptionValid -> OutOfServiceReason.SUBSCRIPTION_EXPIRED
                else -> null
            }
        }.collect { reason ->
            _state.update { it.copy(outOfServiceReason = reason) }
        }
    }

    private fun observeNearPayEvents() {
        viewModelScope.launch {
            nearPayManager.paymentEvents.collect { result ->
                when (result) {
                    is PaymentResult.Success -> {
                        val data = result.data
                        if (data?.transactionType == TransactionTypeLookup.Purchase) {
                            FileLogger.log(context, TAG, "PaymentResult.Success")
                            onIntent(Intent.PaymentApproved(data, TransactionTypeLookup.Purchase))
                        }
                    }

                    is PaymentResult.Failed -> {
                        if (result.transactionType == TransactionTypeLookup.Purchase) {
                            FileLogger.log(context, TAG, "PaymentResult.Failed: ${result.reason}")
                            onIntent(Intent.PaymentFailed(result))
                        }
                    }
                }
            }
        }
    }

    // ───────────────────────────── keypad ─────────────────────────────

    private fun onDigit(digit: Int) {
        if (digit !in 0..9) return
        updateAmount { current ->
            val next = current * 10 + digit
            if (next > MAX_AMOUNT_MINOR) current else next
        }
    }

    private fun updateAmount(transform: (Long) -> Long) {
        if (_state.value.isProcessing) return
        _state.update { it.copy(amountMinor = transform(it.amountMinor)) }
    }

    // ───────────────────────────── payment ─────────────────────────────

    private fun startPayment() {
        val s = _state.value
        if (!s.canPay) return

        if (!nearPayManager.isInitialized()) {
            emitToast("Payment is not ready yet, please try again")
            log("startPayment: NearPay is not initialized")
            return
        }

        pendingAmountMinor = s.amountMinor
        _state.update { it.copy(isProcessing = true) }
        log("startPayment: amount=${s.amountMinor}")

        viewModelScope.launch {
            try {
                val finishTimeOut = prefsRepo.getPaymentWaitDuration().toLong()
                withContext(Dispatchers.Main) {
                    nearPayManager.makePayment(
                        amount = s.amountMinor,
                        finishTimeOut = finishTimeOut
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("startPayment: could not start NearPay: ${e.message}")
                onPaymentFailed("Could not start the payment: ${e.message}")
            }
        }
    }

    private fun onPaymentApproved(paymentData: PaymentData, transactionType: TransactionTypeLookup) {
        val amount = pendingAmountMinor ?: _state.value.amountMinor
        pendingAmountMinor = null

        val receipt = paymentData.transactionData?.receipts?.firstOrNull()
        log("onPaymentApproved: amount=$amount uuid=${receipt?.transaction_uuid}")

        // Back to an empty amount, show success.
        _state.update {
            it.copy(
                isProcessing = false,
                amountMinor = 0L,
                lastTransaction = paymentData,
                dialogState = DialogState.PaymentSuccess(amount)
            )
        }

        viewModelScope.launch { printReceipt(receipt) }

        viewModelScope.launch {
            val result = handlePaymentApprovalUseCase(
                paymentData = paymentData,
                giftCount = null,
                slotCode = null,
                transactionType = transactionType,
                discountType = QrDiscountType.None,
                onTidUpdated = { tid -> updateDeviceTid(tid) }
            )
            handleTransactionResult(result)
        }
    }

    private fun onPaymentFailed(message: String?) {
        pendingAmountMinor = null
        log("onPaymentFailed: $message")
        // Keep the typed amount so the user can try again.
        _state.update {
            it.copy(
                isProcessing = false,
                dialogState = DialogState.PaymentFailure(message ?: "Payment failed")
            )
        }
    }

    /** Renders the NearPay receipt and prints it on the R330 printer. Failures are logged only. */
    private suspend fun printReceipt(receipt: TransactionReceipt?) {
        if (receipt == null) {
            log("printReceipt: no receipt in the NearPay result")
            return
        }
        try {
            val bitmap = receipt.toBitmap(context) ?: run {
                log("printReceipt: NearPay returned no receipt image")
                return
            }
            receiptPrinter.printBitmap(bitmap)
                .onSuccess { log("printReceipt: printed") }
                .onFailure { log("printReceipt: failed: ${it.message}") }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("printReceipt: unexpected error: ${e.message}")
        }
    }

    private suspend fun handleTransactionResult(result: Result<UUID>) {
        result
            .onSuccess { id -> _uiEffects.emit(UiEffect.ShowToast("Transaction successfully sent to backend: $id")) }
            .onFailure { e -> _uiEffects.emit(UiEffect.ShowToast("Transaction Failure: ${e.message ?: "Transaction failed"}")) }
    }

    // ───────────────────────────── TID / settings ─────────────────────────────

    fun getNearPayTid() {
        nearPayManager.getTid { tid ->
            tid?.let { onIntent(Intent.TidReceived(it)) }
        }
    }

    private fun updateDeviceTid(tid: String) {
        viewModelScope.launch {
            prefsRepo.setDeviceTid(tid)
            _state.update { it.copy(deviceTid = tid) }
        }
    }

    private fun validatePassword(entered: String) {
        viewModelScope.launch {
            if (entered == prefsRepo.getDevicePassword()) {
                _state.update { it.copy(showPasswordDialog = false) }
                _uiEffects.emit(UiEffect.NavigateToSettings)
            } else {
                _state.update { it.copy(passwordError = "Incorrect password") }
            }
        }
    }

    private fun emitToast(message: String) {
        viewModelScope.launch { _uiEffects.emit(UiEffect.ShowToast(message)) }
    }

    private fun log(message: String) {
        Log.d(TAG, message)
        FileLogger.log(context, TAG, message)
    }

    private companion object {
        const val TAG = "ManualPaymentViewModel"
    }
}
