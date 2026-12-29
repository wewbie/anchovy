package com.anchovy.agent

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.anchovy.agent.En
import com.anchovy.agent.Language
import com.anchovy.agent.LanguageState
import com.anchovy.agent.SettingsStore
import com.anchovy.agent.Strings
import com.anchovy.agent.ui.ChatScreen
import com.anchovy.agent.ui.MemoryScreen
import com.anchovy.agent.ui.SettingsScreen

class MainActivity : ComponentActivity() {

    private val requestNotifications =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* optional permission */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Before the first frame, so the screens never flash up in the wrong language.
        LanguageState.set(Language.from(SettingsStore.load(applicationContext).language))
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        setContent {
            val language by LanguageState.current.collectAsState()
            // Everything the user reads comes from here; the strings are plain values, so a change redraws at once.
            CompositionLocalProvider(LocalStrings provides language.strings) {
                AnchovyTheme {
                    var showSettings by rememberSaveable { mutableStateOf(false) }
                    var showMemory by rememberSaveable { mutableStateOf(false) }
                    if (showMemory) {
                        MemoryScreen(onBack = { showMemory = false })
                    } else if (showSettings) {
                        SettingsScreen(onBack = { showSettings = false }, onOpenMemory = { showMemory = true })
                    } else {
                        ChatScreen(onOpenSettings = { showSettings = true })
                    }
                }
            }
        }
    }
}

/** The wording of the screens, in the language chosen in the settings. */
val LocalStrings = staticCompositionLocalOf { En }

// Deep-sea navy for the back, silver-sand for the belly: the anchovy's own colours.
private val Navy = Color(0xFF1C3A5E)
private val NavyDeep = Color(0xFF0D2540)
private val Sand = Color(0xFFF7F4EC)

private val LightScheme = lightColorScheme(
    primary = Navy,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD4E3F7),
    onPrimaryContainer = NavyDeep,
    secondary = Color(0xFF3F6670),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFD3E8EC),
    onSecondaryContainer = Color(0xFF0B2A31),
    tertiary = Color(0xFFB0552F),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFFFDBCC),
    onTertiaryContainer = Color(0xFF3E0A00),
    background = Sand,
    onBackground = Color(0xFF1B1C1E),
    surface = Sand,
    onSurface = Color(0xFF1B1C1E),
    surfaceVariant = Color(0xFFE7E2D5),
    onSurfaceVariant = Color(0xFF494F58),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFFBF9F3),
    surfaceContainer = Color(0xFFF1EDE2),
    surfaceContainerHigh = Color(0xFFEBE7DA),
    surfaceContainerHighest = Color(0xFFE4DFD2),
    outline = Color(0xFF89909A),
    outlineVariant = Color(0xFFD3CEC0),
)

private val DarkScheme = darkColorScheme(
    primary = Color(0xFFA9C7EA),
    onPrimary = Color(0xFF0E2A47),
    primaryContainer = Color(0xFF27507F),
    onPrimaryContainer = Color(0xFFD4E3F7),
    secondary = Color(0xFFB1CCD2),
    onSecondary = Color(0xFF12363D),
    secondaryContainer = Color(0xFF2E4C54),
    onSecondaryContainer = Color(0xFFD3E8EC),
    tertiary = Color(0xFFFFB59A),
    onTertiary = Color(0xFF551F06),
    tertiaryContainer = Color(0xFF78361A),
    onTertiaryContainer = Color(0xFFFFDBCC),
    background = Color(0xFF101519),
    onBackground = Color(0xFFE3E5E8),
    surface = Color(0xFF12171B),
    onSurface = Color(0xFFE3E5E8),
    surfaceVariant = Color(0xFF2B3138),
    onSurfaceVariant = Color(0xFFC0C7CF),
    surfaceContainerLowest = Color(0xFF0C1014),
    surfaceContainerLow = Color(0xFF1A1F24),
    surfaceContainer = Color(0xFF1E2328),
    surfaceContainerHigh = Color(0xFF282E33),
    surfaceContainerHighest = Color(0xFF33393F),
    outline = Color(0xFF6A727C),
    outlineVariant = Color(0xFF3B4249),
)

private val AnchovyShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(18.dp),
    large = RoundedCornerShape(26.dp),
    extraLarge = RoundedCornerShape(34.dp),
)

private val AnchovyTypography = Typography().let { base ->
    base.copy(
        displaySmall = base.displaySmall.copy(fontWeight = FontWeight.SemiBold, letterSpacing = (-0.5).sp),
        headlineLarge = base.headlineLarge.copy(fontWeight = FontWeight.SemiBold, letterSpacing = (-0.5).sp),
        headlineMedium = base.headlineMedium.copy(fontWeight = FontWeight.SemiBold, letterSpacing = (-0.25).sp),
        headlineSmall = base.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
        titleLarge = base.titleLarge.copy(fontWeight = FontWeight.SemiBold),
        titleMedium = base.titleMedium.copy(fontWeight = FontWeight.SemiBold),
        labelLarge = base.labelLarge.copy(fontWeight = FontWeight.SemiBold),
    )
}

@Composable
fun AnchovyTheme(content: @Composable () -> Unit) {
    val scheme = if (isSystemInDarkTheme()) DarkScheme else LightScheme
    MaterialTheme(
        colorScheme = scheme,
        shapes = AnchovyShapes,
        typography = AnchovyTypography,
        content = content,
    )
}
