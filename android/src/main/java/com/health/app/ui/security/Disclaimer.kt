package com.health.app.ui.security

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.health.api.Notices
import com.health.app.R
import com.health.app.ui.components.AppCard
import com.health.app.ui.components.Backdrop

/**
 * The first-run notice ([Notices.DISCLAIMER]), shown once per person on whichever app they sign in
 * on first, while the server says so ([com.health.api.Me.showDisclaimer]); "Got it" tells it.
 */
@Composable
fun DisclaimerScreen(onGotIt: () -> Unit, text: String = Notices.DISCLAIMER, button: String = Notices.DISCLAIMER_BUTTON) {
    Backdrop {
        Box(Modifier.fillMaxSize().systemBarsPadding(), contentAlignment = Alignment.Center) {
            Column(
                Modifier.widthIn(max = 460.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                // The tile is the layers' middle two thirds (as a launcher shows it), its corners as the web icon's.
                Box(Modifier.size(84.dp).clip(RoundedCornerShape(19.dp))) {
                    Image(painterResource(R.drawable.ic_launcher_background), null, Modifier.fillMaxSize().scale(1.5f))
                    Image(painterResource(R.drawable.ic_launcher_foreground), null, Modifier.fillMaxSize().scale(1.5f))
                }
                AppCard(padding = 20.dp) {
                    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        Text("Before you start", style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
                        Text(text, style = MaterialTheme.typography.bodyLarge)
                        Button(onClick = onGotIt, modifier = Modifier.fillMaxWidth()) { Text(button, textAlign = TextAlign.Center) }
                    }
                }
            }
        }
    }
}
