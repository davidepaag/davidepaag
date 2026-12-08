// Occhiali AI - pannello dell'assistente (pulsante "Chiedi", cervello, impostazioni)

package com.meta.wearable.dat.externalsampleapps.cameraaccess.assistant

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val Accent = Color(0xFF4F8CFF)
private val Panel = Color(0xCC111111)

@Composable
fun AssistantPanel(
    state: AssistantState,
    enabled: Boolean,
    onAsk: () -> Unit,
    onBrainChange: (String) -> Unit,
    onSaveSettings: (String, String) -> Unit,
    onDismissError: () -> Unit,
    modifier: Modifier = Modifier,
) {
  var showSettings by remember { mutableStateOf(!state.isConfigured) }

  Column(
      modifier =
          modifier
              .fillMaxWidth()
              .padding(horizontal = 16.dp)
              .clip(RoundedCornerShape(20.dp))
              .background(Panel)
              .padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Text(
          text = "Occhiali AI · ${state.status.label}",
          color = Color.White,
          fontWeight = FontWeight.SemiBold,
          modifier = Modifier.weight(1f),
      )
      Icon(
          imageVector = Icons.Filled.Settings,
          contentDescription = "Impostazioni",
          tint = Color.White,
          modifier = Modifier.size(24.dp).clickable { showSettings = true },
      )
    }

    // Interruttore del cervello
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      BrainChip("AI locale", state.brain == "locale") { onBrainChange("locale") }
      BrainChip("Claude", state.brain == "claude") { onBrainChange("claude") }
    }

    if (state.question.isNotBlank()) {
      Text(text = "Tu: ${state.question}", color = Color(0xFFBBBBBB), fontSize = 14.sp)
    }
    if (state.answer.isNotBlank()) {
      Text(text = state.answer, color = Color.White, fontSize = 16.sp)
    }
    state.error?.let {
      Text(
          text = it,
          color = Color(0xFFFF8A80),
          fontSize = 14.sp,
          modifier = Modifier.clickable { onDismissError() },
      )
    }

    // Pulsante grande "Chiedi"
    val canAsk = enabled && !state.isBusy
    Box(
        modifier =
            Modifier.fillMaxWidth()
                .height(56.dp)
                .clip(RoundedCornerShape(28.dp))
                .background(if (canAsk) Accent else Color(0xFF444444))
                .clickable(enabled = canAsk) { onAsk() },
        contentAlignment = Alignment.Center,
    ) {
      if (state.isBusy) {
        CircularProgressIndicator(color = Color.White, modifier = Modifier.size(28.dp))
      } else {
        Row(verticalAlignment = Alignment.CenterVertically) {
          Icon(Icons.Filled.Mic, contentDescription = null, tint = Color.White)
          Text(
              text = if (enabled) "  Chiedi" else "  Avvia l'anteprima",
              color = Color.White,
              fontWeight = FontWeight.Bold,
              fontSize = 18.sp,
          )
        }
      }
    }
  }

  if (showSettings) {
    var server by remember { mutableStateOf(state.server) }
    var token by remember { mutableStateOf(state.token) }
    AlertDialog(
        onDismissRequest = { showSettings = false },
        title = { Text("Collegamento al PC") },
        text = {
          Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Li trovi nella finestra del server sul PC.")
            OutlinedTextField(
                value = server,
                onValueChange = { server = it },
                label = { Text("Indirizzo (es. 192.168.1.20:8191)") },
                singleLine = true,
            )
            OutlinedTextField(
                value = token,
                onValueChange = { token = it },
                label = { Text("Password") },
                singleLine = true,
            )
          }
        },
        confirmButton = {
          TextButton(
              onClick = {
                onSaveSettings(server, token)
                showSettings = false
              },
          ) {
            Text("Salva")
          }
        },
        dismissButton = { TextButton(onClick = { showSettings = false }) { Text("Annulla") } },
    )
  }
}

@Composable
private fun BrainChip(label: String, selected: Boolean, onClick: () -> Unit) {
  Box(
      modifier =
          Modifier.clip(RoundedCornerShape(16.dp))
              .background(if (selected) Accent else Color(0xFF333333))
              .clickable { onClick() }
              .padding(horizontal = 14.dp, vertical = 6.dp),
  ) {
    Text(text = label, color = Color.White, fontSize = 14.sp)
  }
}
