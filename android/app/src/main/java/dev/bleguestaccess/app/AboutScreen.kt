package dev.bleguestaccess.app

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

/**
 * The privacy policy on the web. App stores require this link; set it before
 * the app is uploaded.
 */
private val privacyPolicy: String? = null

/**
 * Explains the app and what happens to the user's data. It must work without
 * an internet connection, so the text is part of the app.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AboutScreen(onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.about_title)) },
                actions = {
                    IconButton(onClick = onClose) {
                        Icon(painterResource(R.drawable.close), stringResource(R.string.done))
                    }
                })
        }
    ) { padding ->
        Box(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(padding),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                Modifier.widthIn(max = 640.dp).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Section {
                    Paragraph(stringResource(R.string.about_app))
                    HorizontalDivider()
                    Detail(
                        stringResource(R.string.version),
                        "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                }
                Section(stringResource(R.string.privacy_title)) {
                    Paragraph(stringResource(R.string.privacy_developer))
                    HorizontalDivider()
                    Paragraph(stringResource(R.string.privacy_house))
                    HorizontalDivider()
                    Paragraph(stringResource(R.string.privacy_broadcasts))
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                        HorizontalDivider()
                        Paragraph(stringResource(R.string.privacy_location))
                    }
                    HorizontalDivider()
                    Paragraph(stringResource(R.string.privacy_host))
                    HorizontalDivider()
                    Paragraph(stringResource(R.string.privacy_camera))
                    if (privacyPolicy != null) {
                        val links = LocalUriHandler.current
                        TextButton(onClick = { links.openUri(privacyPolicy) }) {
                            Text(stringResource(R.string.privacy_policy))
                        }
                    }
                }
                Section(stringResource(R.string.licences_title)) {
                    Paragraph(stringResource(R.string.licences))
                }
            }
        }
    }
}

@Composable
private fun Paragraph(text: String) = Text(text, Modifier.padding(vertical = 8.dp))
