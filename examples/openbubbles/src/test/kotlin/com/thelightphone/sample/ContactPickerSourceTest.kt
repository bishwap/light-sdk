package com.thelightphone.sample

import com.thelightphone.sdk.LightContacts
import com.thelightphone.sdk.LightContacts.LabeledValue
import com.thelightphone.sdk.shared.LightServiceMethod.GetPermission.Result
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest

class ContactPickerSourceTest {
    private val ada = LightContacts.Contact(17L, "Ada")

    @Test
    fun permissionDenialDoesNotReadContactsAndCanRecoverAfterGrant() = runTest {
        var permission = Result.Denied
        var reads = 0
        val source = ContactPickerSource(
            checkAccess = { permission },
            loadContacts = {
                reads++
                listOf(ada)
            },
            loadDetails = { error("No contact was selected") },
        )

        assertEquals(ContactDirectory.PermissionDenied, source.load())
        assertEquals(0, reads)

        permission = Result.Granted
        assertEquals(ContactDirectory.Ready(listOf(ada)), source.load())
        assertEquals(1, reads)
    }

    @Test
    fun blockedPermissionAndProviderErrorsReturnAnUnavailableState() = runTest {
        assertEquals(
            ContactDirectory.Unavailable,
            ContactPickerSource({ Result.BlockedByServer }, { error("Must not read") }, { null }).load(),
        )
        assertEquals(
            ContactDirectory.Unavailable,
            ContactPickerSource({ error("Permission check failed") }, { error("Must not read") }, { null }).load(),
        )
        assertEquals(
            ContactDirectory.Unavailable,
            ContactPickerSource({ Result.Granted }, { throw SecurityException("Permission revoked") }, { null }).load(),
        )
    }

    @Test
    fun contactWithoutPhoneOrEmailHasNoAddress() = runTest {
        val source = source { details(phones = listOf(LabeledValue("Home", " "))) }
        assertEquals(ContactSelection.NoAddress, source.select(ada))
    }

    @Test
    fun aSingleDistinctNumberIsTrimmedAndKeepsItsLabel() = runTest {
        val source = source { id ->
            assertEquals(ada.id, id)
            details(phones = listOf(LabeledValue("", " +1 555 0100 "), LabeledValue(" Mobile ", "+1 555 0100")))
        }
        assertEquals(
            ContactSelection.Single(ContactAddress("+1 555 0100", "Mobile")),
            source.select(ada),
        )
    }

    @Test
    fun multipleDistinctPhonesAndEmailsRemainExplicitChoices() = runTest {
        val source = source {
            details(
                phones = listOf(LabeledValue("Mobile", "+15550100"), LabeledValue("Work", "+15550101")),
                emails = listOf(
                    LabeledValue("Home", " ada@example.test "),
                    LabeledValue("Home", "ada@example.test"),
                    LabeledValue("Work", " "),
                    LabeledValue("Work", "ada@work.example"),
                ),
            )
        }

        assertEquals(
            ContactSelection.Multiple(
                listOf(
                    ContactAddress("+15550100", "Mobile"),
                    ContactAddress("+15550101", "Work"),
                    ContactAddress("ada@example.test", "Home"),
                    ContactAddress("ada@work.example", "Work"),
                ),
            ),
            source.select(ada),
        )
    }

    @Test
    fun missingOrUnreadableContactReturnsAnUnavailableSelection() = runTest {
        assertEquals(ContactSelection.Unavailable, source { null }.select(ada))
        assertEquals(ContactSelection.Unavailable, source { error("Provider unavailable") }.select(ada))
        assertFailsWith<CancellationException> { source { throw CancellationException() }.select(ada) }
    }

    private fun source(loadDetails: suspend (Long) -> LightContacts.Details?) =
        ContactPickerSource({ Result.Granted }, { listOf(ada) }, loadDetails)

    private fun details(
        phones: List<LabeledValue> = emptyList(),
        emails: List<LabeledValue> = emptyList(),
    ) = LightContacts.Details(
        id = ada.id,
        name = ada.name,
        phones = phones,
        emails = emails,
        addresses = emptyList(),
        websites = emptyList(),
        events = emptyList(),
        organization = null,
        note = null,
    )
}
