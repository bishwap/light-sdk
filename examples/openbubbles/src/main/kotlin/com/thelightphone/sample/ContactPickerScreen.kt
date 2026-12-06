package com.thelightphone.sample

import android.Manifest
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.checkPermission
import com.thelightphone.sdk.rememberPermissionRequestLauncher
import com.thelightphone.sdk.shared.asKotlinResult
import com.thelightphone.sdk.textentry.LightTextEditResult
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightBottomBar
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightLazyScrollView
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.launch

private const val CONTACTS_PERMISSION = Manifest.permission.READ_CONTACTS

internal sealed interface ContactPickerResult {
    data object Manual : ContactPickerResult
    data class Address(val value: String) : ContactPickerResult
}

internal class ContactPickerScreen(sealedActivity: SealedLightActivity) :
    SimpleLightScreen<ContactPickerResult>(sealedActivity) {

    private val source = ContactPickerSource(
        checkAccess = { checkPermission(CONTACTS_PERMISSION).asKotlinResult.getOrThrow().permissionResult },
        loadContacts = { lightContext.contacts.load(limit = -1).contacts },
        loadDetails = { lightContext.contacts.loadDetails(it) },
    )
    private var showCount by mutableIntStateOf(0)
    private var retryCount by mutableIntStateOf(0)
    private var directory by mutableStateOf<ContactDirectory>(ContactDirectory.Loading)
    private var active = false
    private var prompted = false
    private var query by mutableStateOf("")
    private var detailStatus by mutableStateOf<String?>(null)
    private var loadingDetails by mutableStateOf(false)

    override fun willShow() {
        active = true
        showCount++
    }

    override fun willHide() {
        active = false
    }

    @Composable
    override fun Content() {
        val launcher = rememberPermissionRequestLauncher(CONTACTS_PERMISSION)
        val scope = rememberCoroutineScope()

        LaunchedEffect(showCount, retryCount, launcher) {
            if (directory is ContactDirectory.Ready) return@LaunchedEffect
            directory = source.load()
            if (active && directory == ContactDirectory.PermissionDenied && !prompted && launcher != null) {
                prompted = true
                launcher.launch()
            }
        }

        PickerLayout("Choose contact", onBack = { goBack() }) {
            val state = directory
            val contacts = (state as? ContactDirectory.Ready)?.contacts.orEmpty()
            val matches = remember(contacts, query) {
                contacts.filter { it.name.contains(query, ignoreCase = true) }
            }
            val status = when (state) {
                ContactDirectory.Loading -> "Loading contacts…"
                ContactDirectory.PermissionDenied -> "Contacts access is needed to choose a saved recipient."
                ContactDirectory.Unavailable -> "Couldn’t load contacts. Try again or enter a recipient manually."
                is ContactDirectory.Ready -> when {
                    contacts.isEmpty() -> "No saved contacts."
                    matches.isEmpty() -> "No contacts match “$query”."
                    else -> null
                }
            }
            if (status != null) {
                PickerStatus(status)
            }
            detailStatus?.let { PickerStatus(it) }
            LightLazyScrollView(
                modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 1f.gridUnitsAsDp()),
                uniformItemHeightGridUnits = 3f,
            ) {
                items(matches.size) { index ->
                    val contact = matches[index]
                    RecipientRow(contact.name, singleLine = true, enabled = !loadingDetails) {
                        if (!loadingDetails) {
                            loadingDetails = true
                            detailStatus = "Loading recipient…"
                            scope.launch {
                                val selection = source.select(contact, contacts)
                                loadingDetails = false
                                detailStatus = null
                                if (!active) return@launch
                                when (selection) {
                                    ContactSelection.NoAddress ->
                                        detailStatus = "No phone number or email for ${contact.name}."
                                    ContactSelection.Unavailable ->
                                        detailStatus = "Couldn’t load this contact. Try again or choose another."
                                    is ContactSelection.Single -> goBack(ContactPickerResult.Address(selection.address.value))
                                    is ContactSelection.Choose -> navigateTo(
                                        { ContactAddressPickerScreen(it, contact.name, selection.addresses) },
                                    ) { address -> goBack(ContactPickerResult.Address(address)) }
                                }
                            }
                        }
                    }
                }
            }
            LightBottomBar(
                items = buildList {
                    add(LightBarButton.Text("ENTER MANUALLY", onClick = { goBack(ContactPickerResult.Manual) }))
                    when (state) {
                        ContactDirectory.PermissionDenied -> add(
                            LightBarButton.Text("RETRY", onClick = {
                                if (launcher != null) launcher.launch() else retryCount++
                            }),
                        )
                        ContactDirectory.Unavailable -> add(LightBarButton.Text("RETRY", onClick = { retryCount++ }))
                        is ContactDirectory.Ready -> if (contacts.isNotEmpty()) {
                            add(LightBarButton.Text("SEARCH", enabled = !loadingDetails, onClick = ::search))
                        }
                        ContactDirectory.Loading -> Unit
                    }
                },
            )
        }
    }

    private fun search() {
        editText(title = "Search contacts", text = query, singleLine = true, submitLabel = "SEARCH") {
            if (it is LightTextEditResult.Submitted) {
                query = it.text.trim()
                detailStatus = null
            }
        }
    }
}

private class ContactAddressPickerScreen(
    sealedActivity: SealedLightActivity,
    private val name: String,
    private val addresses: List<ContactAddress>,
) : SimpleLightScreen<String>(sealedActivity) {

    @Composable
    override fun Content() {
        PickerLayout(name, onBack = { goBack() }) {
            PickerStatus(if (addresses.size == 1) "Confirm this recipient." else "Choose a phone number or email.")
            LightScrollView(
                modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 1f.gridUnitsAsDp()),
            ) {
                addresses.forEach { address ->
                    RecipientRow(address.value, detail = address.label) { goBack(address.value) }
                }
            }
        }
    }
}

@Composable
private fun PickerLayout(title: String, onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val themeColors by LightThemeController.colors.collectAsState()
    LightTheme(colors = themeColors) {
        Column(modifier = Modifier.fillMaxSize().background(LightThemeTokens.colors.background)) {
            LightTopBar(
                leftButton = LightBarButton.LightIcon(icon = LightIcons.BACK, onClick = onBack),
                center = LightTopBarCenter.Text(title),
                modifier = Modifier.padding(bottom = 1f.gridUnitsAsDp()),
            )
            content()
        }
    }
}

@Composable
private fun PickerStatus(text: String) {
    LightText(
        text = text,
        variant = LightTextVariant.Detail,
        modifier = Modifier.padding(horizontal = 1f.gridUnitsAsDp(), vertical = 0.5f.gridUnitsAsDp()),
    )
}

@Composable
internal fun RecipientRow(
    text: String,
    detail: String = "",
    singleLine: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth()
            .then(if (singleLine) Modifier.height(3f.gridUnitsAsDp()) else Modifier.heightIn(min = 3f.gridUnitsAsDp()))
            .lightClickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 0.5f.gridUnitsAsDp()),
    ) {
        LightText(
            text = text,
            variant = LightTextVariant.Copy,
            maxLines = if (singleLine) 1 else Int.MAX_VALUE,
            overflow = if (singleLine) TextOverflow.Ellipsis else TextOverflow.Clip,
        )
        if (detail.isNotEmpty()) {
            LightText(text = detail, variant = LightTextVariant.Detail, lighten = true)
        }
    }
}
