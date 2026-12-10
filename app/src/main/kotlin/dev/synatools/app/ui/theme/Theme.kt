package dev.synatools.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// Graphite tray / dark silver palette.
val BgDark = Color(0xFF090B0E)
val SurfaceDark = Color(0xFF171B20)
val SurfaceVariantDark = Color(0xFF252B32)
val PrimaryNeon = Color(0xFF4D9BFF)
val PrimaryBlue = Color(0xFF2878D0)
val AccentPurple = Color(0xFF7C4DFF)
val SuccessGreen = Color(0xFF55C58A)
val WarningOrange = Color(0xFFFFB74D)
val ErrorRed = Color(0xFFFF6262)
val TextPrimary = Color(0xFFE6E9ED)
val TextSecondary = Color(0xFF9AA3AD)
val TraySilver = Color(0xFF59616A)

private val DarkColorScheme = darkColorScheme(
  primary = PrimaryNeon,
  onPrimary = Color(0xFF07111F),
  primaryContainer = PrimaryBlue,
  onPrimaryContainer = Color.White,
  secondary = TraySilver,
  onSecondary = Color.White,
  background = BgDark,
  onBackground = TextPrimary,
  surface = SurfaceDark,
  onSurface = TextPrimary,
  surfaceVariant = SurfaceVariantDark,
  onSurfaceVariant = TextSecondary,
  error = ErrorRed,
  onError = Color.Black
)

@Composable
fun SynaToolsTheme(content: @Composable () -> Unit) {
  MaterialTheme(
    colorScheme = DarkColorScheme,
    typography = Typography(),
    content = content
  )
}
