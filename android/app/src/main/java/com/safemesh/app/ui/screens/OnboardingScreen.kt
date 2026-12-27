package com.safemesh.app.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.safemesh.app.data.EmergencyContact
import com.safemesh.app.data.ProfileContactsRepository
import com.safemesh.app.onboarding.OnboardingStep
import com.safemesh.app.onboarding.OnboardingUiState
import com.safemesh.app.ui.components.SafeMeshBrandLogo
import com.safemesh.app.ui.theme.SafeMeshColors
import com.safemesh.app.ui.theme.SafeMeshShapes
import com.safemesh.app.ui.theme.SafeMeshSpacing

@Composable
fun OnboardingScreen(
    email: String,
    uiState: OnboardingUiState,
    emergencyContacts: List<EmergencyContact>,
    isLoadingContacts: Boolean,
    isMutatingContacts: Boolean,
    onFullNameChange: (String) -> Unit,
    onPhoneNumberChange: (String) -> Unit,
    onSavePersonalDetails: () -> Unit,
    onAddEmergencyContact: (
        name: String,
        phoneNumber: String,
        relationship: String,
        notifyViaSms: Boolean,
    ) -> Unit,
    onDeleteEmergencyContact: (contactId: String) -> Unit,
    onFinishOnboarding: () -> Unit,
    onSignOut: () -> Unit,
) {
    var contactName by remember { mutableStateOf("") }
    var contactPhone by remember { mutableStateOf("") }
    var contactRelationship by remember { mutableStateOf("") }
    var contactNotifySms by remember { mutableStateOf(true) }

    LaunchedEffect(uiState.contactsSuccessMessage) {
        if (!uiState.contactsSuccessMessage.isNullOrBlank()) {
            contactName = ""
            contactPhone = ""
            contactRelationship = ""
            contactNotifySms = true
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(SafeMeshColors.MainBackground),
        contentAlignment = Alignment.TopCenter,
    ) {
        val maxContentWidth = if (maxWidth > 600.dp) 540.dp else maxWidth
        val isCompactLayout = maxWidth < 360.dp
        Column(
            modifier = Modifier
                .widthIn(max = maxContentWidth)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = SafeMeshSpacing.Xl, vertical = SafeMeshSpacing.Lg),
            verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Lg),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Md),
                    modifier = Modifier.weight(1f),
                ) {
                    SafeMeshBrandLogo(
                        size = if (isCompactLayout) 40.dp else 46.dp,
                        useFullVariant = false,
                    )
                    Column {
                        Text(
                            text = "SafeMesh",
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                            color = SafeMeshColors.EmergencyRed,
                        )
                        Text(
                            text = "Complete Your Profile",
                            style = MaterialTheme.typography.titleLarge,
                        )
                        if (email.isNotBlank()) {
                            Text(
                                text = email,
                                style = MaterialTheme.typography.bodySmall,
                                color = SafeMeshColors.TextSecondary,
                            )
                        }
                    }
                }

                TextButton(
                    onClick = onSignOut,
                    enabled = !uiState.isSavingPersonalDetails && !isMutatingContacts,
                ) {
                    Text("Sign Out", color = SafeMeshColors.EmergencyRed)
                }
            }

            // Step indicator
            Surface(
                shape = SafeMeshShapes.PillShape,
                color = SafeMeshColors.PrimaryBlueSoft,
            ) {
                Text(
                    text = when (uiState.step) {
                        OnboardingStep.PERSONAL_DETAILS -> "Step 2 of 3 · Personal Details"
                        OnboardingStep.EMERGENCY_CONTACTS -> "Step 3 of 3 · Emergency Contacts (Optional)"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = SafeMeshColors.PrimaryBlue,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }

            when (uiState.step) {
                OnboardingStep.PERSONAL_DETAILS -> {
                    Card(
                        shape = SafeMeshShapes.CardShape,
                        colors = CardDefaults.cardColors(containerColor = SafeMeshColors.CardSurface),
                        border = BorderStroke(1.dp, SafeMeshColors.CardBorder),
                        elevation = CardDefaults.cardElevation(defaultElevation = 4.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(SafeMeshSpacing.Xl),
                            verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Md),
                        ) {
                            Text(
                                text = "Personal Details",
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = "Enter your full name and phone number so your emergency profile is ready before using SafeMesh.",
                                style = MaterialTheme.typography.bodySmall,
                                color = SafeMeshColors.TextSecondary,
                            )

                            OutlinedTextField(
                                value = uiState.fullNameInput,
                                onValueChange = onFullNameChange,
                                label = { Text("Full Name *") },
                                singleLine = true,
                                enabled = !uiState.isSavingPersonalDetails,
                                modifier = Modifier.fillMaxWidth(),
                            )

                            OutlinedTextField(
                                value = uiState.phoneNumberInput,
                                onValueChange = onPhoneNumberChange,
                                label = { Text("Phone Number *") },
                                placeholder = { Text("+919876543210") },
                                singleLine = true,
                                enabled = !uiState.isSavingPersonalDetails,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                                modifier = Modifier.fillMaxWidth(),
                            )

                            if (!uiState.personalDetailsError.isNullOrBlank()) {
                                Surface(
                                    shape = SafeMeshShapes.ButtonShape,
                                    color = SafeMeshColors.ErrorSurface,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        text = uiState.personalDetailsError,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = SafeMeshColors.ErrorText,
                                        modifier = Modifier.padding(SafeMeshSpacing.Md),
                                    )
                                }
                            }

                            Spacer(modifier = Modifier.height(SafeMeshSpacing.Xs))

                            Button(
                                onClick = onSavePersonalDetails,
                                enabled = !uiState.isSavingPersonalDetails,
                                shape = SafeMeshShapes.ButtonShape,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = SafeMeshColors.PrimaryBlue,
                                    contentColor = SafeMeshColors.White,
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(50.dp),
                            ) {
                                if (uiState.isSavingPersonalDetails) {
                                    CircularProgressIndicator(
                                        color = SafeMeshColors.White,
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp,
                                    )
                                } else {
                                    Text("Save & Continue", style = MaterialTheme.typography.labelLarge)
                                }
                            }
                        }
                    }
                }

                OnboardingStep.EMERGENCY_CONTACTS -> {
                    Card(
                        shape = SafeMeshShapes.CardShape,
                        colors = CardDefaults.cardColors(containerColor = SafeMeshColors.CardSurface),
                        border = BorderStroke(1.dp, SafeMeshColors.CardBorder),
                        elevation = CardDefaults.cardElevation(defaultElevation = 4.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(SafeMeshSpacing.Xl),
                            verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Md),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "Trusted Emergency Contacts",
                                    style = MaterialTheme.typography.titleMedium,
                                )
                                Text(
                                    text = "${emergencyContacts.size}/${ProfileContactsRepository.MAX_CONTACTS}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = SafeMeshColors.PrimaryBlue,
                                )
                            }

                            Text(
                                text = "Optional: add up to 5 trusted people to notify during an SOS. You can skip now and manage contacts anytime.",
                                style = MaterialTheme.typography.bodySmall,
                                color = SafeMeshColors.TextSecondary,
                            )

                            if (!uiState.contactsError.isNullOrBlank()) {
                                Surface(
                                    shape = SafeMeshShapes.ButtonShape,
                                    color = SafeMeshColors.ErrorSurface,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        text = uiState.contactsError,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = SafeMeshColors.ErrorText,
                                        modifier = Modifier.padding(SafeMeshSpacing.Md),
                                    )
                                }
                            }

                            if (!uiState.contactsSuccessMessage.isNullOrBlank()) {
                                Surface(
                                    shape = SafeMeshShapes.ButtonShape,
                                    color = SafeMeshColors.SafeGreenSoft,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        text = uiState.contactsSuccessMessage,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = SafeMeshColors.SafeGreen,
                                        modifier = Modifier.padding(SafeMeshSpacing.Md),
                                    )
                                }
                            }

                            if (isLoadingContacts && emergencyContacts.isEmpty()) {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    CircularProgressIndicator(
                                        color = SafeMeshColors.PrimaryBlue,
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                    )
                                    Text("Loading contacts...", style = MaterialTheme.typography.bodySmall)
                                }
                            } else if (emergencyContacts.isNotEmpty()) {
                                Column(verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm)) {
                                    emergencyContacts.forEach { contact ->
                                        Surface(
                                            shape = SafeMeshShapes.ButtonShape,
                                            color = SafeMeshColors.MainBackground,
                                            border = BorderStroke(1.dp, SafeMeshColors.CardBorder),
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(SafeMeshSpacing.Md),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Column(modifier = Modifier.weight(1f)) {
                                                    Text(
                                                        text = "#${contact.priorityOrder} ${contact.name}",
                                                        style = MaterialTheme.typography.titleSmall,
                                                    )
                                                    val details = listOfNotNull(
                                                        contact.relationship?.takeIf { it.isNotBlank() },
                                                        contact.phoneNumber,
                                                        if (contact.notifyViaSms) "SMS" else "SMS off",
                                                    ).joinToString(" · ")
                                                    Text(
                                                        text = details,
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = SafeMeshColors.TextSecondary,
                                                    )
                                                }
                                                TextButton(
                                                    onClick = { onDeleteEmergencyContact(contact.id) },
                                                    enabled = !isMutatingContacts,
                                                ) {
                                                    Text("Remove", color = SafeMeshColors.EmergencyRed)
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            if (emergencyContacts.size < ProfileContactsRepository.MAX_CONTACTS) {
                                OutlinedTextField(
                                    value = contactName,
                                    onValueChange = { contactName = it },
                                    label = { Text("Contact Name") },
                                    singleLine = true,
                                    enabled = !isMutatingContacts,
                                    modifier = Modifier.fillMaxWidth(),
                                )

                                OutlinedTextField(
                                    value = contactPhone,
                                    onValueChange = { contactPhone = it },
                                    label = { Text("Contact Phone Number") },
                                    placeholder = { Text("+919876543210") },
                                    singleLine = true,
                                    enabled = !isMutatingContacts,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                                    modifier = Modifier.fillMaxWidth(),
                                )

                                OutlinedTextField(
                                    value = contactRelationship,
                                    onValueChange = { contactRelationship = it },
                                    label = { Text("Relationship (optional)") },
                                    singleLine = true,
                                    enabled = !isMutatingContacts,
                                    modifier = Modifier.fillMaxWidth(),
                                )

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "Notify via SMS on SOS",
                                            style = MaterialTheme.typography.bodyMedium,
                                        )
                                        Text(
                                            text = "Send fallback SMS alerts during SOS activation.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = SafeMeshColors.TextSecondary,
                                        )
                                    }
                                    Switch(
                                        checked = contactNotifySms,
                                        onCheckedChange = { contactNotifySms = it },
                                        enabled = !isMutatingContacts,
                                    )
                                }

                                OutlinedButton(
                                    onClick = {
                                        onAddEmergencyContact(
                                            contactName,
                                            contactPhone,
                                            contactRelationship,
                                            contactNotifySms,
                                        )
                                    },
                                    enabled = !isMutatingContacts,
                                    shape = SafeMeshShapes.ButtonShape,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    if (isMutatingContacts) {
                                        CircularProgressIndicator(
                                            color = SafeMeshColors.PrimaryBlue,
                                            modifier = Modifier.size(16.dp),
                                            strokeWidth = 2.dp,
                                        )
                                    } else {
                                        Text("Add Contact", color = SafeMeshColors.PrimaryBlue)
                                    }
                                }
                            } else {
                                Text(
                                    text = "Maximum of 5 emergency contacts reached.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = SafeMeshColors.SafeGreen,
                                )
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm),
                    ) {
                        OutlinedButton(
                            onClick = onFinishOnboarding,
                            enabled = !isMutatingContacts,
                            shape = SafeMeshShapes.ButtonShape,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp),
                        ) {
                            Text("Skip for Now", color = SafeMeshColors.TextPrimary)
                        }

                        Button(
                            onClick = onFinishOnboarding,
                            enabled = !isMutatingContacts,
                            shape = SafeMeshShapes.ButtonShape,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = SafeMeshColors.SafeGreen,
                                contentColor = SafeMeshColors.White,
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp),
                        ) {
                            Text("Finish Setup", style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
        }
    }
}
