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
        assertEquals(ContactSelection.NoAddress, source.select(ada, listOf(ada)))
    }

    @Test
    fun aSingleDistinctNumberIsTrimmedAndKeepsItsLabel() = runTest {
        val source = source { id ->
            assertEquals(ada.id, id)
            details(phones = listOf(LabeledValue("", " +1 555 0100 "), LabeledValue(" Mobile ", "+1 555 0100")))
        }
        assertEquals(
            ContactSelection.Single(ContactAddress("+1 555 0100", "Mobile")),
            source.select(ada, listOf(ada)),
        )
    }

    @Test
    fun formattedVariantsOfTheSamePhoneNumberResolveToOneAddress() = runTest {
        for ((display, duplicate) in listOf(
            "+1 (555) 123-4567" to "+15551234567",
            "(555) 123-4567" to "555-123-4567",
            "555.123.4567" to "5551234567",
        )) {
            val source = source {
                details(phones = listOf(LabeledValue("Mobile", " $display "), LabeledValue("Work", duplicate)))
            }

            assertEquals(ContactSelection.Single(ContactAddress(display, "Mobile")), source.select(ada, listOf(ada)))
        }
    }

    @Test
    fun phoneDeduplicationPreservesLeadingPlusAndExtensionMarkers() = runTest {
        val values = listOf("+15551234567", "15551234567", "+15551234568") +
            listOf(',', ';', '#', '*').map { "+15551234567${it}12" }
        val source = source {
            details(
                phones = values.map { LabeledValue("Work", it) } +
                    LabeledValue("Home", "+1 (555) 123-4567,12"),
            )
        }

        assertEquals(
            ContactSelection.Choose(values.map { ContactAddress(it, "Work") }),
            source.select(ada, listOf(ada)),
        )
    }

    @Test
    fun emailDeduplicationIgnoresCaseButPreservesTheDisplayAddress() = runTest {
        val source = source {
            details(emails = listOf(
                LabeledValue("Home", " Ada@Example.test "),
                LabeledValue("Work", "ada@example.test"),
            ))
        }

        assertEquals(
            ContactSelection.Single(ContactAddress("Ada@Example.test", "Home")),
            source.select(ada, listOf(ada)),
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
            ContactSelection.Choose(
                listOf(
                    ContactAddress("+15550100", "Mobile"),
                    ContactAddress("+15550101", "Work"),
                    ContactAddress("ada@example.test", "Home"),
                    ContactAddress("ada@work.example", "Work"),
                ),
            ),
            source.select(ada, listOf(ada)),
        )
    }

    @Test
    fun aSingleAddressRequiresConfirmationWhenAnotherContactSharesTheNormalizedName() = runTest {
        val otherAda = LightContacts.Contact(19L, "  aDA ")
        val grace = LightContacts.Contact(21L, "Grace")
        val address = ContactAddress("ada@example.test", "Home")
        val source = source { details(emails = listOf(LabeledValue(address.label, address.value))) }

        assertEquals(ContactSelection.Choose(listOf(address)), source.select(ada, listOf(ada, otherAda)))
        assertEquals(ContactSelection.Single(address), source.select(ada, listOf(ada, grace)))
    }

    @Test
    fun missingOrUnreadableContactReturnsAnUnavailableSelection() = runTest {
        val contacts = listOf(ada)
        assertEquals(ContactSelection.Unavailable, source { null }.select(ada, contacts))
        assertEquals(ContactSelection.Unavailable, source { error("Provider unavailable") }.select(ada, contacts))
        assertFailsWith<CancellationException> { source { throw CancellationException() }.select(ada, contacts) }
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
