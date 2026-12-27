package com.safemesh.app.onboarding

import com.safemesh.app.data.CitizenProfile
import com.safemesh.app.data.PhoneNormalizer

enum class OnboardingStep {
    PERSONAL_DETAILS,
    EMERGENCY_CONTACTS,
}

enum class PostAuthDestination {
    HOME,
    SAFE_TIMER_DEEP_LINK,
    GUARDIAN_DEEP_LINK,
    ONBOARDING_PERSONAL_DETAILS,
}

sealed class PersonalDetailsValidationResult {
    data class Valid(
        val fullName: String,
        val normalizedPhone: String,
    ) : PersonalDetailsValidationResult()

    data class Invalid(val message: String) : PersonalDetailsValidationResult()
}

data class OnboardingUiState(
    val step: OnboardingStep = OnboardingStep.PERSONAL_DETAILS,
    val fullNameInput: String = "",
    val phoneNumberInput: String = "",
    val isSavingPersonalDetails: Boolean = false,
    val personalDetailsError: String? = null,
    val contactsError: String? = null,
    val contactsSuccessMessage: String? = null,
)

object OnboardingValidator {
    fun validateSignUpConfirmation(
        password: String,
        confirmPassword: String,
    ): String? {
        if (confirmPassword.isEmpty()) {
            return "Please confirm your password."
        }
        if (password != confirmPassword) {
            return "Passwords do not match."
        }
        return null
    }

    fun validatePersonalDetails(
        fullName: String,
        phoneNumber: String,
    ): PersonalDetailsValidationResult {
        val trimmedName = fullName.trim()
        if (trimmedName.isEmpty()) {
            return PersonalDetailsValidationResult.Invalid("Full name is required.")
        }
        if (trimmedName.length < 2) {
            return PersonalDetailsValidationResult.Invalid(
                "Enter your full name (at least 2 characters).",
            )
        }

        val trimmedPhone = phoneNumber.trim()
        if (trimmedPhone.isEmpty()) {
            return PersonalDetailsValidationResult.Invalid("Phone number is required.")
        }
        val normalizedPhone = PhoneNormalizer.normalizeOrNull(trimmedPhone)
            ?: return PersonalDetailsValidationResult.Invalid(
                "Enter a valid phone number (7 to 15 digits, optional leading +).",
            )

        return PersonalDetailsValidationResult.Valid(
            fullName = trimmedName,
            normalizedPhone = normalizedPhone,
        )
    }
}

object OnboardingPolicy {
    fun isProfileComplete(profile: CitizenProfile?): Boolean {
        if (profile == null) return false
        return profile.fullName.trim().isNotEmpty() &&
            PhoneNormalizer.normalizeOrNull(profile.phoneNumber) != null
    }

    fun resolvePostAuthDestination(
        isNewSignUp: Boolean,
        profile: CitizenProfile?,
        profileLoadFailed: Boolean,
        hasSafeTimerDeepLink: Boolean,
        hasGuardianDeepLink: Boolean,
    ): PostAuthDestination {
        if (profile != null) {
            if (!isProfileComplete(profile)) {
                return PostAuthDestination.ONBOARDING_PERSONAL_DETAILS
            }
            return when {
                hasSafeTimerDeepLink -> PostAuthDestination.SAFE_TIMER_DEEP_LINK
                hasGuardianDeepLink -> PostAuthDestination.GUARDIAN_DEEP_LINK
                else -> PostAuthDestination.HOME
            }
        }

        if (isNewSignUp) {
            return PostAuthDestination.ONBOARDING_PERSONAL_DETAILS
        }

        // Preserve existing user access to Home/SOS if profile fetch fails offline on relaunch.
        if (profileLoadFailed) {
            return when {
                hasSafeTimerDeepLink -> PostAuthDestination.SAFE_TIMER_DEEP_LINK
                hasGuardianDeepLink -> PostAuthDestination.GUARDIAN_DEEP_LINK
                else -> PostAuthDestination.HOME
            }
        }

        return PostAuthDestination.ONBOARDING_PERSONAL_DETAILS
    }
}
