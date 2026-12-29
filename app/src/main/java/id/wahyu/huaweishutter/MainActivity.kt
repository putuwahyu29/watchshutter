package id.wahyu.huaweishutter

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.core.view.WindowCompat
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.awd.watchshutter.R
import id.wahyu.huaweishutter.watch.WatchCard
import id.wahyu.huaweishutter.watch.WatchPage
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {

    private var themeMode = mutableStateOf(ThemeMode.SYSTEM)
    private var languageMode = mutableStateOf(LanguageMode.SYSTEM)

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        themeMode.value = Prefs(this).themeMode
        languageMode.value = Prefs(this).languageMode
        // Extra dari intent luar sengaja diabaikan: MainActivity
        // exported sebagai launcher, aplikasi lain tidak boleh
        // memicu kamera lewat extra apa pun.
        try {
        setContent {
            val dark = when (themeMode.value) {
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
            }
            SideEffect {
                val controller = WindowCompat.getInsetsController(window, window.decorView)
                controller.isAppearanceLightStatusBars = !dark
                controller.isAppearanceLightNavigationBars = !dark
            }
            MaterialTheme(
                colorScheme = if (dark) WatchShutterDarkScheme
                else WatchShutterLightScheme
            ) {
                HomeScreen(
                    themeMode = themeMode.value,
                    languageMode = languageMode.value,
                    onThemeChange = { mode ->
                        themeMode.value = mode
                        Prefs(this@MainActivity).themeMode = mode
                    },
                    onLanguageChange = { mode ->
                        if (mode != languageMode.value) {
                            languageMode.value = mode
                            Prefs(this@MainActivity).languageMode = mode
                            recreate()
                        }
                    }
                )
            }
        }
        } catch (e: Throwable) {
            val sw = java.io.StringWriter()
            e.printStackTrace(java.io.PrintWriter(sw))
            val tv = android.widget.TextView(this)
            tv.text = getString(R.string.error_opening_app_detail, sw.toString())
            tv.setPadding(48, 48, 48, 48)
            val scroll = android.widget.ScrollView(this)
            scroll.addView(tv)
            setContentView(scroll)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Extra kamera dari luar diabaikan (lihat onCreate).
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    themeMode: ThemeMode,
    languageMode: LanguageMode,
    onThemeChange: (ThemeMode) -> Unit,
    onLanguageChange: (LanguageMode) -> Unit
) {
    val context = LocalContext.current
    val prefs = remember { Prefs(context) }
    var accessibilityActive by remember {
        mutableStateOf(ShutterAccessibilityService.instance != null)
    }
    // Halaman aktif: 0 = Jam (pairing), 1 = Bantuan, 2 = Pengaturan.
    // rememberSaveable agar ganti bahasa (recreate) tidak melempar
    // pengguna ke halaman Jam.
    var pageIndex by rememberSaveable { mutableIntStateOf(0) }
    val page = when (pageIndex) {
        1 -> WatchPage.HELP
        2 -> WatchPage.SETTINGS
        else -> WatchPage.WATCH
    }

    var availableUpdate by remember {
        mutableStateOf<id.wahyu.huaweishutter.watch.ReleaseInfo?>(null)
    }

    LaunchedEffect(Unit) {
        val updatePrefs = context.getSharedPreferences("watchshutter_update_prefs", Context.MODE_PRIVATE)
        val lastCheck = updatePrefs.getLong("last_auto_check_ms", 0L)
        val now = System.currentTimeMillis()
        if (now - lastCheck >= id.wahyu.huaweishutter.watch.UpdateChecker.AUTO_CHECK_INTERVAL_MS) {
            updatePrefs.edit().putLong("last_auto_check_ms", now).apply()
            val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                id.wahyu.huaweishutter.watch.UpdateChecker.checkLatest(com.awd.watchshutter.BuildConfig.VERSION_NAME)
            }
            if (result is id.wahyu.huaweishutter.watch.UpdateCheckResult.UpdateAvailable) {
                availableUpdate = result.latest
            }
        }
    }

    val updateRelease = availableUpdate
    if (updateRelease != null) {
        val rel = updateRelease
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { availableUpdate = null },
            title = {
                Text(stringResource(R.string.update_dialog_title, rel.tagName))
            },
            text = {
                Text(
                    buildString {
                        append(
                            stringResource(
                                R.string.update_dialog_body,
                                rel.tagName,
                                com.awd.watchshutter.BuildConfig.VERSION_NAME
                            )
                        )
                        if (rel.notes.isNotBlank()) {
                            append("\n\n")
                            append(rel.notes.take(400))
                        }
                    }
                )
            },
            confirmButton = {
                androidx.compose.material3.Button(
                    onClick = {
                        runCatching {
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW, android.net.Uri.parse(rel.preferredUrl))
                            )
                        }
                        availableUpdate = null
                    }
                ) {
                    Text(stringResource(R.string.update_download_btn))
                }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { availableUpdate = null }) {
                    Text(stringResource(R.string.update_later_btn))
                }
            }
        )
    }

    LaunchedEffect(Unit) {
        while (true) {
            accessibilityActive = ShutterAccessibilityService.instance != null
            delay(1000)
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            stringResource(R.string.app_name),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            stringResource(R.string.app_tagline),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = page == WatchPage.WATCH,
                    onClick = { pageIndex = 0 },
                    icon = {
                        Icon(Icons.Filled.Refresh, contentDescription = null)
                    },
                    label = { Text(stringResource(R.string.nav_watch)) }
                )
                NavigationBarItem(
                    selected = page == WatchPage.HELP,
                    onClick = { pageIndex = 1 },
                    icon = {
                        Icon(Icons.Filled.Info, contentDescription = null)
                    },
                    label = { Text(stringResource(R.string.nav_help)) }
                )
                NavigationBarItem(
                    selected = page == WatchPage.SETTINGS,
                    onClick = { pageIndex = 2 },
                    icon = {
                        Icon(Icons.Filled.Settings, contentDescription = null)
                    },
                    label = { Text(stringResource(R.string.settings)) }
                )
            }
        }
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 20.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            Spacer(Modifier.height(4.dp))
            WatchCard(
                page = page,
                onNavigateToWatch = { pageIndex = 0 },
                accessibilityActive = accessibilityActive,
                themeMode = themeMode,
                languageMode = languageMode,
                onThemeChange = onThemeChange,
                onLanguageChange = onLanguageChange,
                onTesJepret = {
                    ShutterAccessibilityService.instance
                        ?.handleEvent(RemoteEvent.TAKE_PICTURE)
                        ?: StockCamera.open(context, prefs)
                }
            )
            Spacer(Modifier.height(20.dp))
        }
    }
}

/** Skema warna Material 3 WatchShutter: teal-biru, terang dan gelap. */
private val WatchShutterLightScheme = lightColorScheme(
    primary = Color(0xFF00696D),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFF9CF1F4),
    onPrimaryContainer = Color(0xFF002021),
    secondary = Color(0xFF4A6264),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFCCE8EA),
    onSecondaryContainer = Color(0xFF051F21),
    tertiary = Color(0xFF4C5C92),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFDCE1FF),
    onTertiaryContainer = Color(0xFF04164B),
    background = Color(0xFFF5FAFA),
    onBackground = Color(0xFF171D1E),
    surface = Color(0xFFF5FAFA),
    onSurface = Color(0xFF171D1E),
    surfaceVariant = Color(0xFFDAE4E5),
    onSurfaceVariant = Color(0xFF3F4849),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFEFF5F5),
    surfaceContainer = Color(0xFFE9F0F0),
    surfaceContainerHigh = Color(0xFFE3EAEA),
    surfaceContainerHighest = Color(0xFFDEE4E5),
    outline = Color(0xFF6F797A),
    outlineVariant = Color(0xFFBFC8C9),
    error = Color(0xFFBA1A1A),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
    inverseSurface = Color(0xFF2B3132),
    inverseOnSurface = Color(0xFFECF2F2)
)

private val WatchShutterDarkScheme = darkColorScheme(
    primary = Color(0xFF80D4D8),
    onPrimary = Color(0xFF003739),
    primaryContainer = Color(0xFF004F52),
    onPrimaryContainer = Color(0xFF9CF1F4),
    secondary = Color(0xFFB0CCCE),
    onSecondary = Color(0xFF1B3436),
    secondaryContainer = Color(0xFF324B4D),
    onSecondaryContainer = Color(0xFFCCE8EA),
    tertiary = Color(0xFFB4C5FF),
    onTertiary = Color(0xFF1C2D61),
    tertiaryContainer = Color(0xFF334479),
    onTertiaryContainer = Color(0xFFDCE1FF),
    background = Color(0xFF0E1516),
    onBackground = Color(0xFFDEE4E5),
    surface = Color(0xFF0E1516),
    onSurface = Color(0xFFDEE4E5),
    surfaceVariant = Color(0xFF3F4849),
    onSurfaceVariant = Color(0xFFBFC8C9),
    surfaceContainerLowest = Color(0xFF090F10),
    surfaceContainerLow = Color(0xFF171D1E),
    surfaceContainer = Color(0xFF1B2122),
    surfaceContainerHigh = Color(0xFF252B2C),
    surfaceContainerHighest = Color(0xFF303637),
    outline = Color(0xFF899394),
    outlineVariant = Color(0xFF3F4849),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
    inverseSurface = Color(0xFFDEE4E5),
    inverseOnSurface = Color(0xFF2B3132)
)
