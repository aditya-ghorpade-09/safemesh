package com.safemesh.app

import com.safemesh.app.data.CitizenProfile
import com.safemesh.app.data.EmergencyContact
import com.safemesh.app.data.ProfileContactsRepository
import com.safemesh.app.data.ProfileSaveResult
import com.safemesh.app.data.RestResponse
import com.safemesh.app.data.SupabaseRestTransport
import com.safemesh.app.onboarding.OnboardingPolicy
import com.safemesh.app.onboarding.OnboardingValidator
import com.safemesh.app.onboarding.PersonalDetailsValidationResult
import com.safemesh.app.onboarding.PostAuthDestination
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class StubOnboardingTransport(
    private val handler: (String, String, String?) -> RestResponse,
) : SupabaseRestTransport {
    val calls = mutableListOf<Triple<String, String, String?>>()

    override fun request(
        method: String,
        pathWithQuery: String,
        accessToken: String,
        jsonBody: String?,
        extraHeaders: Map<String, String>,
    ): RestResponse {
        calls.add(Triple(method, pathWithQuery, jsonBody))
        return handler(method, pathWithQuery, jsonBody)
    }
}

class OnboardingTest {

    @Test
    fun registrationAndPersonalDetailsValidationEnforcesRequiredFields() {
        assertNotNull(OnboardingValidator.validateSignUpConfirmation("secret123", ""))
        assertNotNull(OnboardingValidator.validateSignUpConfirmation("secret123", "different"))
        assertNull(OnboardingValidator.validateSignUpConfirmation("secret123", "secret123"))

        assertTrue(
            OnboardingValidator.validatePersonalDetails("", "+919876543210") is PersonalDetailsValidationResult.Invalid,
        )
        assertTrue(
            OnboardingValidator.validatePersonalDetails("A", "+919876543210") is PersonalDetailsValidationResult.Invalid,
        )
        assertTrue(
            OnboardingValidator.validatePersonalDetails("Asha Rao", "") is PersonalDetailsValidationResult.Invalid,
        )
        assertTrue(
            OnboardingValidator.validatePersonalDetails("Asha Rao", "123") is PersonalDetailsValidationResult.Invalid,
        )

        val valid = OnboardingValidator.validatePersonalDetails("  Asha Rao  ", " +91 (987) 654-3210 ")
        assertTrue(valid is PersonalDetailsValidationResult.Valid)
        val ok = valid as PersonalDetailsValidationResult.Valid
        assertEquals("Asha Rao", ok.fullName)
        assertEquals("+919876543210", ok.normalizedPhone)
    }

    @Test
    fun profileCompletenessAndPostAuthRoutingHandleNewExistingAndOfflineUsers() {
        val incompleteEmpty = CitizenProfile(id = "u-1", fullName = "", phoneNumber = null)
        val incompleteNoPhone = CitizenProfile(id = "u-1", fullName = "Asha", phoneNumber = null)
        val complete = CitizenProfile(id = "u-1", fullName = "Asha", phoneNumber = "+919876543210")

        assertFalse(OnboardingPolicy.isProfileComplete(null))
        assertFalse(OnboardingPolicy.isProfileComplete(incompleteEmpty))
        assertFalse(OnboardingPolicy.isProfileComplete(incompleteNoPhone))
        assertTrue(OnboardingPolicy.isProfileComplete(complete))

        // New signup or signed-in user with missing profile -> Onboarding Step 2
        assertEquals(
            PostAuthDestination.ONBOARDING_PERSONAL_DETAILS,
            OnboardingPolicy.resolvePostAuthDestination(
                isNewSignUp = true,
                profile = incompleteEmpty,
                profileLoadFailed = false,
                hasSafeTimerDeepLink = false,
                hasGuardianDeepLink = false,
            ),
        )
        assertEquals(
            PostAuthDestination.ONBOARDING_PERSONAL_DETAILS,
            OnboardingPolicy.resolvePostAuthDestination(
                isNewSignUp = false,
                profile = incompleteNoPhone,
                profileLoadFailed = false,
                hasSafeTimerDeepLink = true,
                hasGuardianDeepLink = false,
            ),
        )

        // Existing user with complete profile -> never redirected to registration
        assertEquals(
            PostAuthDestination.HOME,
            OnboardingPolicy.resolvePostAuthDestination(
                isNewSignUp = false,
                profile = complete,
                profileLoadFailed = false,
                hasSafeTimerDeepLink = false,
                hasGuardianDeepLink = false,
            ),
        )
        assertEquals(
            PostAuthDestination.GUARDIAN_DEEP_LINK,
            OnboardingPolicy.resolvePostAuthDestination(
                isNewSignUp = false,
                profile = complete,
                profileLoadFailed = false,
                hasSafeTimerDeepLink = false,
                hasGuardianDeepLink = true,
            ),
        )

        // Existing user launching offline -> preserve Home access instead of forcing re-registration
        assertEquals(
            PostAuthDestination.HOME,
            OnboardingPolicy.resolvePostAuthDestination(
                isNewSignUp = false,
                profile = null,
                profileLoadFailed = true,
                hasSafeTimerDeepLink = false,
                hasGuardianDeepLink = false,
            ),
        )

        // Brand-new signup whose immediate profile fetch blipped stays in Onboarding
        assertEquals(
            PostAuthDestination.ONBOARDING_PERSONAL_DETAILS,
            OnboardingPolicy.resolvePostAuthDestination(
                isNewSignUp = true,
                profile = null,
                profileLoadFailed = true,
                hasSafeTimerDeepLink = false,
                hasGuardianDeepLink = false,
            ),
        )
    }

    @Test
    fun repositoryDoesNotMarkProfileCompleteOnSaveFailureAndPreservesContactsLimit() {
        val failTransport = StubOnboardingTransport { _, _, _ ->
            RestResponse(409, """{"message":"duplicate key value violates unique constraint"}""")
        }
        val failRepo = ProfileContactsRepository(
            supabaseUrl = "https://example.supabase.co",
            supabaseAnonKey = "anon",
            transport = failTransport,
            accessTokenProvider = { "jwt-1" },
            userIdProvider = { "u-1" },
        )

        val saveFail = failRepo.updateOwnProfile("Asha Rao", "+919876543210", "")
        assertTrue(saveFail is ProfileSaveResult.Failed)
        assertFalse(OnboardingPolicy.isProfileComplete(null))

        val okTransport = StubOnboardingTransport { method, _, _ ->
            if (method == "PATCH") {
                RestResponse(
                    200,
                    """[{"id":"u-1","full_name":"Asha Rao","phone_number":"+919876543210","has_safety_pin":false}]""",
                )
            } else {
                RestResponse(200, "[]")
            }
        }
        val okRepo = ProfileContactsRepository(
            supabaseUrl = "https://example.supabase.co",
            supabaseAnonKey = "anon",
            transport = okTransport,
            accessTokenProvider = { "jwt-1" },
            userIdProvider = { "u-1" },
        )
        val saveOk = okRepo.updateOwnProfile("Asha Rao", "+919876543210", "")
        assertTrue(saveOk is ProfileSaveResult.Saved)
        assertTrue(OnboardingPolicy.isProfileComplete((saveOk as ProfileSaveResult.Saved).profile))

        // Existing 5 contacts block extra inserts without altering existing list
        val fiveContacts = (1..5).map { idx ->
            EmergencyContact(
                id = "c-$idx",
                userId = "u-1",
                name = "Contact $idx",
                phoneNumber = "+1555019100$idx",
                priorityOrder = idx,
            )
        }
        val extraRes = okRepo.createEmergencyContact(
            name = "Extra",
            phoneNumber = "+15550191009",
            relationship = "Friend",
            existingContacts = fiveContacts,
        )
        assertTrue(extraRes is com.safemesh.app.data.ContactMutationResult.Failed)
        assertEquals(1, okTransport.calls.size) // Only the PATCH was executed
    }
}
