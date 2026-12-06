package com.thelightphone.sample

import com.thelightphone.sdk.LightContacts
import com.thelightphone.sdk.shared.LightServiceMethod.GetPermission.Result
import kotlinx.coroutines.CancellationException

internal sealed interface ContactDirectory {
    data object Loading : ContactDirectory
    data object PermissionDenied : ContactDirectory
    data object Unavailable : ContactDirectory
    data class Ready(val contacts: List<LightContacts.Contact>) : ContactDirectory
}

internal data class ContactAddress(val value: String, val label: String)

internal sealed interface ContactSelection {
    data object NoAddress : ContactSelection
    data object Unavailable : ContactSelection
    data class Single(val address: ContactAddress) : ContactSelection
    data class Choose(val addresses: List<ContactAddress>) : ContactSelection
}

internal class ContactPickerSource(
    private val checkAccess: suspend () -> Result,
    private val loadContacts: suspend () -> List<LightContacts.Contact>,
    private val loadDetails: suspend (Long) -> LightContacts.Details?,
) {
    suspend fun load(): ContactDirectory = try {
        when (checkAccess()) {
            Result.Granted -> ContactDirectory.Ready(loadContacts())
            Result.Denied -> ContactDirectory.PermissionDenied
            else -> ContactDirectory.Unavailable
        }
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        ContactDirectory.Unavailable
    }

    suspend fun select(
        contact: LightContacts.Contact,
        contacts: List<LightContacts.Contact>,
    ): ContactSelection {
        return try {
            val details = loadDetails(contact.id) ?: return ContactSelection.Unavailable
            val phones = details.phones.addressChoices { number ->
                number.filterNot { it.isWhitespace() || it in "-()." }
            }
            val emails = details.emails.addressChoices { it.lowercase() }
            val addresses = phones + emails
            val hasSameName = contacts.any {
                it.id != contact.id && it.name.trim().equals(contact.name.trim(), ignoreCase = true)
            }
            when {
                addresses.isEmpty() -> ContactSelection.NoAddress
                addresses.size == 1 && !hasSameName -> ContactSelection.Single(addresses.single())
                else -> ContactSelection.Choose(addresses)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            ContactSelection.Unavailable
        }
    }
}

private fun List<LightContacts.LabeledValue>.addressChoices(key: (String) -> String): List<ContactAddress> =
    mapNotNull {
        val value = it.value.trim().takeIf(String::isNotEmpty) ?: return@mapNotNull null
        ContactAddress(value, it.label.trim())
    }.groupBy { key(it.value) }.values.map { duplicates ->
        duplicates.firstOrNull { it.label.isNotEmpty() } ?: duplicates.first()
    }
