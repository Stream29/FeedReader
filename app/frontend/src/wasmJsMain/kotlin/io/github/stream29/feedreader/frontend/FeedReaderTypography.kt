package io.github.stream29.feedreader.frontend

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp
import io.github.stream29.feedreader.frontend.resources.Res
import io.github.stream29.feedreader.frontend.resources.noto_sans_sc
import io.github.stream29.feedreader.shared.ReaderTheme
import org.jetbrains.compose.resources.ExperimentalResourceApi
import org.jetbrains.compose.resources.Font
import org.jetbrains.compose.resources.preloadFont

// Match the paper and accent colors of the offline DOM article.
private val lightReaderColors = lightColorScheme(
    primary = Color(0xFF3574F0), onPrimary = Color.White,
    primaryContainer = Color(0xFFD4E2FF), onPrimaryContainer = Color(0xFF1F2328),
    background = Color.White, surface = Color(0xFFF7F8FA),
    onBackground = Color(0xFF1F2328), onSurface = Color(0xFF1F2328), onSurfaceVariant = Color(0xFF59636E),
    surfaceContainerLow = Color(0xFFF0F1F4), surfaceContainer = Color(0xFFEBECF0),
    surfaceContainerHighest = Color(0xFFE2E4E9), outlineVariant = Color(0xFFD3D5DB),
)

private val darkReaderColors = darkColorScheme(
    primary = Color(0xFF3574F0), onPrimary = Color.White,
    primaryContainer = Color(0xFF2E436E), onPrimaryContainer = Color(0xFFDFE1E5),
    background = Color(0xFF1E1F22), surface = Color(0xFF2B2D30),
    onBackground = Color(0xFFDFE1E5), onSurface = Color(0xFFDFE1E5), onSurfaceVariant = Color(0xFF9DA0A8),
    surfaceContainerLow = Color(0xFF25262A), surfaceContainer = Color(0xFF2B2D30),
    surfaceContainerHighest = Color(0xFF393B40), outlineVariant = Color(0xFF393B40),
)

@Composable
fun FeedReaderTypography(): Typography {
    val font = Font(Res.font.noto_sans_sc)
    return remember(font) {
        val family = FontFamily(font)
        val base = Typography()
        Typography(
            displayLarge = base.displayLarge.copy(fontFamily = family),
            displayMedium = base.displayMedium.copy(fontFamily = family),
            displaySmall = base.displaySmall.copy(fontFamily = family),
            headlineLarge = base.headlineLarge.copy(fontFamily = family),
            headlineMedium = base.headlineMedium.copy(fontFamily = family),
            headlineSmall = base.headlineSmall.copy(fontFamily = family),
            titleLarge = base.titleLarge.copy(fontFamily = family),
            titleMedium = base.titleMedium.copy(fontFamily = family),
            titleSmall = base.titleSmall.copy(fontFamily = family, fontSize = 13.sp, lineHeight = 18.sp),
            bodyLarge = base.bodyLarge.copy(fontFamily = family),
            bodyMedium = base.bodyMedium.copy(fontFamily = family, fontSize = 13.sp, lineHeight = 18.sp),
            bodySmall = base.bodySmall.copy(fontFamily = family, lineHeight = 16.sp),
            labelLarge = base.labelLarge.copy(fontFamily = family),
            labelMedium = base.labelMedium.copy(fontFamily = family, letterSpacing = 0.sp),
            labelSmall = base.labelSmall.copy(fontFamily = family, lineHeight = 14.sp, letterSpacing = 0.sp),
        )
    }
}

@OptIn(ExperimentalResourceApi::class)
@Composable
fun FeedReaderTheme(theme: ReaderTheme, content: @Composable () -> Unit) {
    val dark = when (theme) {
        ReaderTheme.SYSTEM -> isSystemInDarkTheme()
        ReaderTheme.LIGHT -> false
        ReaderTheme.DARK -> true
    }
    val colors = if (dark) darkReaderColors else lightReaderColors
    // The Wasm fallback font has no CJK coverage. Do not draw text until Noto is ready.
    if (preloadFont(Res.font.noto_sans_sc).value == null) {
        MaterialTheme(colorScheme = colors) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        }
    } else {
        MaterialTheme(colorScheme = colors, typography = FeedReaderTypography(), content = content)
    }
}
