package com.safemesh.app.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.safemesh.app.data.EmergencyContact
import com.safemesh.app.data.ProfileContactsRepository
import com.safemesh.app.ui.components.SafeMeshCard
import com.safemesh.app.ui.components.SafeMeshFeedbackBanner
import com.safemesh.app.ui.components.SafeMeshSkeletonCard
import com.safemesh.app.ui.components.SafeMeshStaggeredSection
import com.safemesh.app.ui.components.SafeMeshStatusPill
import com.safemesh.app.ui.components.SafeMeshStatusTone
import com.safemesh.app.ui.components.SafeMeshTopBar
import com.safemesh.app.ui.theme.SafeMeshColors
import com.safemesh.app.ui.theme.SafeMeshShapes
import com.safemesh.app.ui.theme.SafeMeshSpacing

@Composable
fun EmergencyContactsScreen(
    contacts: List<EmergencyContact>,
    isLoading: Boolean,
    isSubmitting: Boolean,
    errorMessage: String?,
    successMessage: String?,
    hasSmsPermission: Boolean = false,
    smsPermissionDenied: Boolean = false,
    onRequestSmsPermission: () -> Unit = {},
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onCreateContact: (
        name: String,
        phoneNumber: String,
        relationship: String,
        notifyViaSms: Boolean,
        notifyViaPush: Boolean,
    ) -> Unit,
    onUpdateContact: (
        contactId: String,
        name: String,
        phoneNumber: String,
        relationship: String,
        notifyViaSms: Boolean,
        notifyViaPush: Boolean,
    ) -> Unit,
    onDeleteContact: (contactId: String) -> Unit,
    onReorderContacts: (orderedIds: List<String>) -> Unit,
) {
    var showForm by remember { mutableStateOf(false) }
    var editingContactId by remember { mutableStateOf<String?>(null) }
    var nameInput by remember { mutableStateOf("") }
    var phoneInput by remember { mutableStateOf("") }
    var relationshipInput by remember { mutableStateOf("") }
    var smsEnabled by remember { mutableStateOf(true) }
    var pushEnabled by remember { mutableStateOf(false) }
    var pendingDeleteContact by remember { mutableStateOf<EmergencyContact?>(null) }

    LaunchedEffect(successMessage) {
        if (!successMessage.isNullOrBlank()) {
            showForm = false
            editingContactId = null
        }
    }

    // Automatically close the form after a mutation succeeds
    val openAddForm: () -> Unit = {
        editingContactId = null
        nameInput = ""
        phoneInput = ""
        relationshipInput = ""
        smsEnabled = true
        pushEnabled = false
        showForm = true
    }

    val openEditForm: (EmergencyContact) -> Unit = { contact ->
        editingContactId = contact.id
        nameInput = contact.name
        phoneInput = contact.phoneNumber
        relationshipInput = contact.relationship.orEmpty()
        smsEnabled = contact.notifyViaSms
        pushEnabled = contact.notifyViaPush
        showForm = true
    }

    if (pendingDeleteContact != null) {
        val target = pendingDeleteContact!!
        AlertDialog(
            onDismissRequest = { if (!isSubmitting) pendingDeleteContact = null },
            title = { Text("Delete Emergency Contact?") },
            text = {
                Text(
                    "Remove ${target.name} (${target.phoneNumber}) from your trusted emergency contacts? Remaining priorities will be adjusted automatically.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDeleteContact = null
                        if (editingContactId == target.id) {
                            showForm = false
                        }
                        onDeleteContact(target.id)
                    },
                    enabled = !isSubmitting,
                ) {
                    Text("Delete", color = SafeMeshColors.EmergencyRed)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingDeleteContact = null },
                    enabled = !isSubmitting,
                ) {
                    Text("Cancel", color = SafeMeshColors.TextPrimary)
                }
            },
        )
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(SafeMeshColors.MainBackground),
        contentAlignment = Alignment.TopCenter,
    ) {
        val maxContentWidth = if (maxWidth > 600.dp) 560.dp else maxWidth
        Column(
            modifier = Modifier
                .widthIn(max = maxContentWidth)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = SafeMeshSpacing.Xl, vertical = SafeMeshSpacing.Lg),
            verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Lg),
        ) {
            SafeMeshTopBar(
                title = "Emergency Contacts",
                subtitle = "${contacts.size} of ${ProfileContactsRepository.MAX_CONTACTS} trusted contacts",
                onBack = onBack,
            )

            SafeMeshStaggeredSection(index = 0) {
                SafeMeshCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Trusted Contacts",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        )
                        SafeMeshStatusPill(
                            label = "${contacts.size} / ${ProfileContactsRepository.MAX_CONTACTS}",
                            tone = SafeMeshStatusTone.INFO,
                        )
                    }

                    Text(
                        text = "Contacts with SMS enabled receive an automatic SIM-based emergency text when an SOS is activated (requires SMS permission and an active SIM). Push alerts require the contact's SafeMesh account to have an active device.",
                        style = MaterialTheme.typography.bodySmall,
                        color = SafeMeshColors.TextSecondary,
                    )

                    SafeMeshFeedbackBanner(
                        message = when {
                            hasSmsPermission -> "SIM SMS Fallback: Ready (SMS permission granted)"
                            smsPermissionDenied -> "SIM SMS Fallback: Unavailable (SMS permission denied). SafeMesh uses your SIM card only to text SMS-enabled contacts during an SOS."
                            else -> "SIM SMS Fallback: SMS permission needed so SafeMesh can text your emergency contacts during an SOS."
                        },
                        tone = if (hasSmsPermission) SafeMeshStatusTone.SUCCESS else SafeMeshStatusTone.WARNING,
                        actionLabel = if (!hasSmsPermission) "Grant SMS" else null,
                        onAction = if (!hasSmsPermission) onRequestSmsPermission else null,
                    )

                    Spacer(modifier = Modifier.height(SafeMeshSpacing.Xs))

                    Button(
                        onClick = openAddForm,
                        enabled = !isLoading && !isSubmitting && contacts.size < ProfileContactsRepository.MAX_CONTACTS,
                        shape = SafeMeshShapes.ButtonShape,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = SafeMeshColors.PrimaryBlue,
                            contentColor = SafeMeshColors.White,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                    ) {
                        Text(
                            text = if (contacts.size >= ProfileContactsRepository.MAX_CONTACTS) {
                                "Maximum 5 Contacts Reached"
                            } else {
                                "Add Emergency Contact"
                            },
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            }

            SafeMeshFeedbackBanner(
                message = errorMessage,
                tone = SafeMeshStatusTone.DANGER,
                actionLabel = if (!isLoading && !isSubmitting) "Refresh" else null,
                onAction = onRefresh,
            )

            SafeMeshFeedbackBanner(
                message = successMessage,
                tone = SafeMeshStatusTone.SUCCESS,
            )

            AnimatedVisibility(
                visible = showForm,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically(),
            ) {
                ContactEditorCard(
                    isEditing = editingContactId != null,
                    name = nameInput,
                    phone = phoneInput,
                    relationship = relationshipInput,
                    smsEnabled = smsEnabled,
                    pushEnabled = pushEnabled,
                    isSubmitting = isSubmitting,
                    onNameChange = { nameInput = it },
                    onPhoneChange = { phoneInput = it },
                    onRelationshipChange = { relationshipInput = it },
                    onSmsChange = { smsEnabled = it },
                    onPushChange = { pushEnabled = it },
                    onCancel = { showForm = false },
                    onSave = {
                        val editId = editingContactId
                        if (editId == null) {
                            onCreateContact(nameInput, phoneInput, relationshipInput, smsEnabled, pushEnabled)
                        } else {
                            onUpdateContact(editId, nameInput, phoneInput, relationshipInput, smsEnabled, pushEnabled)
                        }
                    },
                )
            }

            if (isLoading && contacts.isEmpty()) {
                SafeMeshSkeletonCard(lines = 3)
                SafeMeshSkeletonCard(lines = 3)
            } else if (contacts.isEmpty()) {
                SafeMeshStaggeredSection(index = 1) {
                    SafeMeshCard {
                        Text(
                            text = "No Emergency Contacts Added",
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        )
                        Text(
                            text = "Add up to 5 trusted people who should be prioritized during an SOS alert.",
                            style = MaterialTheme.typography.bodySmall,
                            color = SafeMeshColors.TextSecondary,
                        )
                    }
                }
            } else {
                contacts.forEachIndexed { index, contact ->
                    SafeMeshStaggeredSection(index = index + 1) {
                        EmergencyContactCard(
                            contact = contact,
                            canMoveUp = index > 0 && !isSubmitting && !isLoading,
                            canMoveDown = index < contacts.lastIndex && !isSubmitting && !isLoading,
                            isBusy = isSubmitting || isLoading,
                            onMoveUp = {
                                val mutable = contacts.map { it.id }.toMutableList()
                                val temp = mutable[index - 1]
                                mutable[index - 1] = mutable[index]
                                mutable[index] = temp
                                onReorderContacts(mutable)
                            },
                            onMoveDown = {
                                val mutable = contacts.map { it.id }.toMutableList()
                                val temp = mutable[index + 1]
                                mutable[index + 1] = mutable[index]
                                mutable[index] = temp
                                onReorderContacts(mutable)
                            },
                            onEdit = { openEditForm(contact) },
                            onDelete = { pendingDeleteContact = contact },
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(SafeMeshSpacing.Lg))
        }
    }
}

@Composable
private fun ContactEditorCard(
    isEditing: Boolean,
    name: String,
    phone: String,
    relationship: String,
    smsEnabled: Boolean,
    pushEnabled: Boolean,
    isSubmitting: Boolean,
    onNameChange: (String) -> Unit,
    onPhoneChange: (String) -> Unit,
    onRelationshipChange: (String) -> Unit,
    onSmsChange: (Boolean) -> Unit,
    onPushChange: (Boolean) -> Unit,
    onCancel: () -> Unit,
    onSave: () -> Unit,
) {
    Card(
        shape = SafeMeshShapes.CardShape,
        colors = CardDefaults.cardColors(containerColor = SafeMeshColors.CardSurface),
        border = BorderStroke(1.5.dp, SafeMeshColors.PrimaryBlue),
        elevation = CardDefaults.cardElevation(defaultElevation = 4.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(SafeMeshSpacing.Xl),
            verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Md),
        ) {
            Text(
                text = if (isEditing) "Edit Emergency Contact" else "Add Emergency Contact",
                style = MaterialTheme.typography.titleMedium,
            )

            OutlinedTextField(
                value = name,
                onValueChange = onNameChange,
                label = { Text("Contact Name") },
                singleLine = true,
                enabled = !isSubmitting,
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = phone,
                onValueChange = onPhoneChange,
                label = { Text("Phone Number (7–15 digits, optional +)") },
                placeholder = { Text("e.g. +919876543210") },
                singleLine = true,
                enabled = !isSubmitting,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = relationship,
                onValueChange = onRelationshipChange,
                label = { Text("Relationship (optional)") },
                placeholder = { Text("e.g. Parent, Friend, Sibling") },
                singleLine = true,
                enabled = !isSubmitting,
                modifier = Modifier.fillMaxWidth(),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Notify via SMS", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Uses upcoming Android SIM SMS fallback when SOS activates.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Switch(
                    checked = smsEnabled,
                    onCheckedChange = onSmsChange,
                    enabled = !isSubmitting,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Notify via Push", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Delivers FCM push only if linked to a SafeMesh profile with an active device.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Switch(
                    checked = pushEnabled,
                    onCheckedChange = onPushChange,
                    enabled = !isSubmitting,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm),
            ) {
                OutlinedButton(
                    onClick = onCancel,
                    enabled = !isSubmitting,
                    shape = SafeMeshShapes.ButtonShape,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Cancel", color = SafeMeshColors.TextPrimary)
                }

                Button(
                    onClick = onSave,
                    enabled = !isSubmitting && name.trim().isNotEmpty() && phone.trim().isNotEmpty(),
                    shape = SafeMeshShapes.ButtonShape,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = SafeMeshColors.PrimaryBlue,
                        contentColor = SafeMeshColors.White,
                    ),
                    modifier = Modifier.weight(1f),
                ) {
                    if (isSubmitting) {
                        CircularProgressIndicator(
                            color = SafeMeshColors.White,
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                        )
                    } else {
                        Text(if (isEditing) "Update" else "Save")
                    }
                }
            }
        }
    }
}

@Composable
private fun EmergencyContactCard(
    contact: EmergencyContact,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    isBusy: Boolean,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    SafeMeshCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "#${contact.priorityOrder}  ${contact.name}",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                )
                Text(
                    text = contact.phoneNumber,
                    style = MaterialTheme.typography.bodyMedium,
                    color = SafeMeshColors.TextSecondary,
                )
                if (!contact.relationship.isNullOrBlank()) {
                    Text(
                        text = contact.relationship,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            SafeMeshStatusPill(
                label = if (contact.linkedProfileId != null) "Linked" else "Phone Only",
                tone = if (contact.linkedProfileId != null) SafeMeshStatusTone.SUCCESS else SafeMeshStatusTone.NEUTRAL,
            )
        }

        Text(
            text = "SMS: ${if (contact.notifyViaSms) "Enabled" else "Off"}  •  Push: ${
                when {
                    !contact.notifyViaPush -> "Off"
                    contact.linkedProfileId != null -> "Enabled (linked)"
                    else -> "Enabled (unlinked)"
                }
            }",
            style = MaterialTheme.typography.bodySmall,
            color = SafeMeshColors.TextSecondary,
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Xs),
        ) {
            OutlinedButton(
                onClick = onMoveUp,
                enabled = canMoveUp,
                shape = SafeMeshShapes.ButtonShape,
                modifier = Modifier.weight(1f),
            ) {
                Text("Up", color = SafeMeshColors.PrimaryBlue)
            }
            OutlinedButton(
                onClick = onMoveDown,
                enabled = canMoveDown,
                shape = SafeMeshShapes.ButtonShape,
                modifier = Modifier.weight(1f),
            ) {
                Text("Down", color = SafeMeshColors.PrimaryBlue)
            }
            OutlinedButton(
                onClick = onEdit,
                enabled = !isBusy,
                shape = SafeMeshShapes.ButtonShape,
                modifier = Modifier.weight(1f),
            ) {
                Text("Edit", color = SafeMeshColors.TextPrimary)
            }
            TextButton(
                onClick = onDelete,
                enabled = !isBusy,
            ) {
                Text("Delete", color = SafeMeshColors.EmergencyRed)
            }
        }
    }
}
