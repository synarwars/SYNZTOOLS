package dev.synatools.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import dev.synatools.app.ui.theme.PrimaryNeon
import dev.synatools.app.ui.theme.SurfaceDark
import dev.synatools.app.ui.theme.TextSecondary

private data class XFeature(
  val title: String,
  val description: String,
  val state: String
)

private val catsmokerFeatures = listOf(
  XFeature("Gaming profiles", "Per-game performance presets and reversible session settings.", "Backend integration pending"),
  XFeature("Performance overlay", "FPS, CPU, memory, thermal and power telemetry.", "Backend integration pending"),
  XFeature("Crosshair overlay", "On-screen reticle selection and placement.", "Backend integration pending"),
  XFeature("Display tuning", "Supported resolution, density and refresh-rate controls.", "Capability checks required"),
  XFeature("Game configuration", "Per-title configuration editor with backup and restore.", "Backend integration pending"),
  XFeature("Network tools", "Gaming DNS and optional per-app network controls.", "Permission and backend review required")
)

@Composable
fun XScreen(
  contentPadding: PaddingValues = PaddingValues(16.dp)
) {
  Column(
    modifier = Modifier
      .fillMaxWidth()
      .verticalScroll(rememberScrollState())
      .padding(contentPadding),
    verticalArrangement = Arrangement.spacedBy(12.dp)
  ) {
    Text("X", style = MaterialTheme.typography.headlineLarge, color = Color.White)
    Text("CATSMOKER", style = MaterialTheme.typography.titleMedium, color = PrimaryNeon)
    Text(
      "Gaming workspace for per-game controls, overlays and device tuning.",
      style = MaterialTheme.typography.bodyMedium,
      color = TextSecondary
    )
    Surface(color = SurfaceDark, shape = MaterialTheme.shapes.medium) {
      Text(
        "Feature reference imported. Each control will be enabled only after its SynaTools backend, access checks and restore path are connected.",
        modifier = Modifier.padding(14.dp),
        style = MaterialTheme.typography.bodySmall,
        color = TextSecondary
      )
    }
    catsmokerFeatures.forEach { feature ->
      Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = SurfaceDark)
      ) {
        Column(
          modifier = Modifier.padding(16.dp),
          verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
          Text(feature.title, style = MaterialTheme.typography.titleMedium, color = Color.White)
          Text(feature.description, style = MaterialTheme.typography.bodyMedium, color = TextSecondary)
          Text(feature.state, style = MaterialTheme.typography.labelSmall, color = PrimaryNeon)
        }
      }
    }
  }
}
