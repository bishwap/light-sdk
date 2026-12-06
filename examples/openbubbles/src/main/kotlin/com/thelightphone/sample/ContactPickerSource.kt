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
    data class Multiple(val addresses: List<ContactAddress>) : ContactSelection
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

    suspend fun select(contact: LightContacts.Contact): ContactSelection {
        return try {
            val details = loadDetails(contact.id) ?: return ContactSelection.Unavailable
            val addresses = (details.phones + details.emails).mapNotNull {
                val value = it.value.trim().takeIf(String::isNotEmpty) ?: return@mapNotNull null
                ContactAddress(value, it.label.trim())
            }.groupBy { it.value }.values.map { duplicates ->
                duplicates.firstOrNull { it.label.isNotEmpty() } ?: duplicates.first()
            }
            when (addresses.size) {
                0 -> ContactSelection.NoAddress
                1 -> ContactSelection.Single(addresses.single())
                else -> ContactSelection.Multiple(addresses)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            ContactSelection.Unavailable
        }
    }
}
