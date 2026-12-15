package com.neekhar.pccontrol.feature.root

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.neekhar.pccontrol.core.theme.PcTheme
import com.neekhar.pccontrol.core.theme.tabular
import com.neekhar.pccontrol.core.ui.LocalPcWindowInfo
import com.neekhar.pccontrol.core.ui.PcButton
import com.neekhar.pccontrol.core.ui.PcButtonVariant
import com.neekhar.pccontrol.core.ui.PcCard
import com.neekhar.pccontrol.core.ui.PcErrorBanner
import com.neekhar.pccontrol.core.ui.PcScaffold
import com.neekhar.pccontrol.core.ui.rememberAdaptiveHorizontalPadding

@Composable
fun RootApprovalsScreen(viewModel: RootViewModel, onBack: () -> Unit) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val list = rememberLazyListState()
    val type = PcTheme.type
    val colors = PcTheme.colors
    LifecycleResumeEffect(viewModel) {
        viewModel.refreshEnrollmentState()
        onPauseOrDispose {}
    }
    PcScaffold(title = "Root approvals", onBack = onBack, listState = list) { padding ->
        val windowInfo = LocalPcWindowInfo.current
        val side = rememberAdaptiveHorizontalPadding(maxWidth = if (windowInfo.isDesktopLayout) 760.dp else 840.dp)
        LazyColumn(
            state = list,
            contentPadding = PaddingValues(side, padding.calculateTopPadding(), side, 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                PcCard {
                    Text(state.enrollment.label, style = type.collapsedTitle, color = colors.text)
                    Text("Host · ${state.host.ifBlank { "Unknown" }}", style = type.body, color = colors.textDim)
                    Text("Phone fingerprint", style = type.caption)
                    SelectionContainer {
                        Text(state.deviceFingerprint ?: "No key yet", style = type.cardTitle.tabular(), color = colors.text)
                    }
                }
            }
            state.enrollmentError?.let { message -> item { PcErrorBanner(message = message) } }
            item {
                val instructions = when (state.enrollment) {
                    EnrollmentState.CHECKING -> "Checking this phone’s key with the laptop…"
                    EnrollmentState.ENROLLED -> "This phone can sign root decisions with your biometric."
                    EnrollmentState.INVALID -> "Android invalidated this key. Create a replacement, then confirm its new fingerprint on the laptop."
                    EnrollmentState.REJECTED -> "Run sudo rootd-admin devices on the laptop and compare the fingerprint above. Submit this key again if it is missing."
                    EnrollmentState.MISSING -> "Set up this phone to send its public key to the laptop. You’ll confirm the fingerprint there."
                    EnrollmentState.PENDING -> "Within 15 minutes, run sudo rootd-admin enroll on the laptop and enter the fingerprint shown above. If the request expired, submit it again."
                    EnrollmentState.UNKNOWN -> "Check the connection and verify that rootd is running on the laptop."
                }
                Text(instructions, style = type.body, color = colors.text)
            }
            if (windowInfo.isDesktopLayout) {
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (state.enrollment != EnrollmentState.ENROLLED && state.enrollment != EnrollmentState.CHECKING) {
                            PcButton(
                                label = when (state.enrollment) {
                                    EnrollmentState.INVALID -> "Replace invalid key"
                                    EnrollmentState.PENDING, EnrollmentState.REJECTED -> "Submit key again"
                                    else -> "Set up this phone"
                                },
                                variant = PcButtonVariant.Subtle,
                                enabled = !state.enrollmentBusy && state.busyKey == null,
                                onClick = viewModel::requestEnrollment,
                            )
                        }
                        PcButton(
                            label = "Check enrollment",
                            variant = PcButtonVariant.Subtle,
                            busy = state.enrollmentBusy,
                            onClick = viewModel::refreshEnrollmentState,
                        )
                    }
                }
            } else {
                if (state.enrollment != EnrollmentState.ENROLLED && state.enrollment != EnrollmentState.CHECKING) {
                    item {
                        PcButton(
                            label = when (state.enrollment) {
                                EnrollmentState.INVALID -> "Replace invalid key"
                                EnrollmentState.PENDING, EnrollmentState.REJECTED -> "Submit key again"
                                else -> "Set up this phone"
                            },
                            variant = PcButtonVariant.Subtle,
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !state.enrollmentBusy && state.busyKey == null,
                            onClick = viewModel::requestEnrollment,
                        )
                    }
                }
                item {
                    PcButton(
                        label = "Check enrollment",
                        variant = PcButtonVariant.Subtle,
                        modifier = Modifier.fillMaxWidth(),
                        busy = state.enrollmentBusy,
                        onClick = viewModel::refreshEnrollmentState,
                    )
                }
            }
        }
    }
}
