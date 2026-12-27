package com.rpay.v2.features.manualpayment.presentation

import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.rpay.v2.R
import com.rpay.v2.core.utils.presentation.ResultDialogOverlay
import com.rpay.v2.core.utils.presentation.rememberPosScale
import com.rpay.v2.domain.config.UiMode
import com.rpay.v2.domain.machine.OutOfServiceReason
import com.rpay.v2.features.manualpayment.presentation.ManualPaymentContract.DialogState
import com.rpay.v2.features.manualpayment.presentation.ManualPaymentContract.Intent
import com.rpay.v2.features.manualpayment.presentation.ManualPaymentContract.State
import com.rpay.v2.features.manualpayment.presentation.ManualPaymentContract.UiEffect
import kotlinx.coroutines.delay

@Composable
fun ManualPaymentScreen(
    viewModel: ManualPaymentViewModel = hiltViewModel(),
    onOpenSettings: () -> Unit = {}
) {
    val state by viewModel.state.collectAsState()

    ManualPaymentSideEffects(state, viewModel, onOpenSettings)

    state.outOfServiceReason?.let { reason ->
        ManualOutOfServiceScreen(reason = reason, state = state, onIntent = viewModel::onIntent)
        return
    }

    Box(modifier = Modifier.fillMaxSize()) {
        AmountEntryContent(state = state, onIntent = viewModel::onIntent)

        if (state.isProcessing) ProcessingOverlay()

        when (val dialog = state.dialogState) {
            is DialogState.PaymentSuccess -> ResultDialogOverlay(
                visible = true,
                icon = Icons.Default.Check,
                iconColor = colorResource(R.color.success),
                message = stringResource(R.string.manual_payment_success, dialog.amountMinor.formatMinor())
            )

            is DialogState.PaymentFailure -> ResultDialogOverlay(
                visible = true,
                icon = Icons.Default.Close,
                iconColor = colorResource(R.color.error),
                message = stringResource(R.string.manual_payment_failed) + "\n" + dialog.message
            )

            DialogState.None -> Unit
        }
    }
}

@Composable
private fun AmountEntryContent(
    state: State,
    onIntent: (Intent) -> Unit
) {
    val scale = rememberPosScale()
    val primary = colorResource(R.color.primary)
    val logoSize = if (state.uiScale == UiMode.LARGE) 140.dp * scale else 100.dp * scale

    Column(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .background(Color.White)
    ) {
        Image(
            painter = painterResource(R.drawable.logo),
            contentDescription = "Logo",
            modifier = Modifier
                .size(logoSize)
                .align(Alignment.CenterHorizontally)
                .pointerInput(Unit) {
                    detectTapGestures(onLongPress = { onIntent(Intent.LogoLongPressed) })
                }
        )

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(primary, RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp))
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = stringResource(R.string.enter_amount),
                    color = Color.White,
                    fontSize = MaterialTheme.typography.titleMedium.fontSize * scale,
                    textAlign = TextAlign.Center,
                    fontWeight = FontWeight.SemiBold
                )

                Spacer(Modifier.height(8.dp))

                // Amount display
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color.White, RoundedCornerShape(16.dp))
                        .padding(vertical = 12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "${state.amountMinor.formatMinor()} SAR",
                        color = primary,
                        fontSize = 36.sp * scale,
                        fontWeight = FontWeight.Bold
                    )
                }

                Spacer(Modifier.height(12.dp))

                NumericKeypad(
                    enabled = !state.isProcessing,
                    onIntent = onIntent,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                )

                Spacer(Modifier.height(12.dp))

                Button(
                    onClick = { onIntent(Intent.PayPressed) },
                    enabled = state.canPay,
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colorResource(R.color.success),
                        contentColor = Color.White,
                        disabledContainerColor = Color.White.copy(alpha = 0.35f),
                        disabledContentColor = Color.White
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(64.dp * scale)
                ) {
                    Text(
                        text = stringResource(R.string.tap_to_pay_amount, state.amountMinor.formatMinor()),
                        textAlign = TextAlign.Center,
                        fontWeight = FontWeight.Bold,
                        fontSize = MaterialTheme.typography.titleMedium.fontSize * scale
                    )
                }

                FooterInfo(state = state, textColor = Color.White)
            }
        }

        if (state.showPasswordDialog) {
            ManualPasswordDialog(
                error = state.passwordError,
                onDismiss = { onIntent(Intent.PasswordDialogDismissed) },
                onSubmit = { onIntent(Intent.PasswordSubmitted(it)) }
            )
        }
    }
}

@Composable
private fun NumericKeypad(
    enabled: Boolean,
    onIntent: (Intent) -> Unit,
    modifier: Modifier = Modifier
) {
    val rows = listOf(
        listOf("1", "2", "3"),
        listOf("4", "5", "6"),
        listOf("7", "8", "9"),
        listOf("C", "0", "⌫")
    )

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        rows.forEach { row ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                row.forEach { key ->
                    KeypadButton(
                        label = key,
                        enabled = enabled,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                        onClick = {
                            when (key) {
                                "C" -> onIntent(Intent.ClearPressed)
                                "⌫" -> onIntent(Intent.DeletePressed)
                                else -> onIntent(Intent.DigitPressed(key.toInt()))
                            }
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun KeypadButton(
    label: String,
    enabled: Boolean,
    modifier: Modifier,
    onClick: () -> Unit
) {
    val isAction = label == "C" || label == "⌫"
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(14.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = if (isAction) Color.White.copy(alpha = 0.85f) else Color.White,
            contentColor = if (label == "C") colorResource(R.color.error) else colorResource(R.color.primary)
        ),
        modifier = modifier
    ) {
        Text(text = label, fontSize = 26.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun ProcessingOverlay() {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.4f))
            .pointerInput(Unit) { detectTapGestures { } }, // block keypad taps
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator(color = Color.White)
            Spacer(Modifier.height(12.dp))
            Text(
                text = "${stringResource(R.string.please_wait_en)}\n${stringResource(R.string.please_wait_ar)}",
                color = Color.White,
                textAlign = TextAlign.Center,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

@Composable
private fun ManualPaymentSideEffects(
    state: State,
    viewModel: ManualPaymentViewModel,
    onOpenSettings: () -> Unit
) {
    val context = LocalContext.current

    LaunchedEffect(state.dialogState) {
        if (state.dialogState != DialogState.None) {
            delay(3_000)
            viewModel.onIntent(Intent.ClearDialog)
        }
    }

    LaunchedEffect(Unit) {
        viewModel.uiEffects.collect { effect ->
            when (effect) {
                UiEffect.NavigateToSettings -> onOpenSettings()
                UiEffect.GetTid -> viewModel.getNearPayTid()
                is UiEffect.ShowToast ->
                    Toast.makeText(context, effect.message, Toast.LENGTH_SHORT).show()
            }
        }
    }
}

@Composable
private fun ManualOutOfServiceScreen(
    reason: OutOfServiceReason,
    state: State,
    onIntent: (Intent) -> Unit
) {
    val (title, message, icon) = when (reason) {
        OutOfServiceReason.MAINTENANCE ->
            Triple("Machine Under Maintenance", stringResource(R.string.maintenance), R.drawable.maintenance)

        OutOfServiceReason.SUBSCRIPTION_EXPIRED ->
            Triple("Subscription Expired", stringResource(R.string.subscription_expired), R.drawable.stoppedworking)

        // Not used here (no USB), kept so the when stays exhaustive.
        OutOfServiceReason.NOT_CONNECTED ->
            Triple("Not Available", stringResource(R.string.maintenance), R.drawable.maintenance)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.White)
    ) {
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(horizontal = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Image(
                painter = painterResource(R.drawable.logo),
                contentDescription = "Logo",
                modifier = Modifier
                    .size(140.dp)
                    .pointerInput(Unit) {
                        detectTapGestures(onLongPress = { onIntent(Intent.LogoLongPressed) })
                    }
            )
            Spacer(Modifier.height(10.dp))
            Image(painter = painterResource(icon), contentDescription = null, modifier = Modifier.size(80.dp))
            Spacer(Modifier.height(12.dp))
            Text(
                text = title,
                color = Color.Red,
                textAlign = TextAlign.Center,
                fontWeight = FontWeight.Bold,
                fontSize = MaterialTheme.typography.headlineMedium.fontSize,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = message,
                color = Color.Red,
                textAlign = TextAlign.Center,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.fillMaxWidth()
            )
        }

        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 10.dp)
        ) {
            FooterInfo(state = state, textColor = colorResource(R.color.primary))
        }

        if (state.showPasswordDialog) {
            ManualPasswordDialog(
                error = state.passwordError,
                onDismiss = { onIntent(Intent.PasswordDialogDismissed) },
                onSubmit = { onIntent(Intent.PasswordSubmitted(it)) }
            )
        }
    }
}

@Composable
private fun FooterInfo(state: State, textColor: Color) {
    val info = buildList {
        add("v${state.appVersion}")
        if (state.deviceSn.isNotBlank()) add(state.deviceSn)
        if (state.deviceTid.isNotBlank()) add("TID: ${state.deviceTid}")
    }.joinToString("  •  ")

    Text(
        text = info,
        color = textColor,
        fontSize = MaterialTheme.typography.bodySmall.fontSize,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp)
    )
}

@Composable
private fun ManualPasswordDialog(
    error: String?,
    onDismiss: () -> Unit,
    onSubmit: (String) -> Unit
) {
    var password by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Password Required") },
        text = {
            Column {
                Text("Please enter the password to access settings.")
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    placeholder = { Text("Enter Password") },
                    singleLine = true
                )
                if (!error.isNullOrBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = { Button(onClick = { onSubmit(password) }) { Text("OK") } },
        dismissButton = { Button(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun PreviewManualPayment() {
    MaterialTheme {
        AmountEntryContent(
            state = State(amountMinor = 1250, appVersion = "1.0.0", deviceSn = "SN-123456", deviceTid = "TID-987654"),
            onIntent = {}
        )
    }
}
