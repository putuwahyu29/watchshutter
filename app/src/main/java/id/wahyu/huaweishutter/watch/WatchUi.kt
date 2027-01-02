package id.wahyu.huaweishutter.watch

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.ParcelUuid
import android.os.PowerManager
import android.provider.Settings
import android.net.http.SslError
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.core.content.ContextCompat
import id.wahyu.huaweishutter.CrashApp
import id.wahyu.huaweishutter.AccountIdHelper
import id.wahyu.huaweishutter.CaptureKind
import id.wahyu.huaweishutter.Prefs
import com.awd.watchshutter.R
import id.wahyu.huaweishutter.LanguageMode
import id.wahyu.huaweishutter.ThemeMode
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import id.wahyu.huaweishutter.StockCamera
import kotlinx.coroutines.delay

data class FoundWatch(
    val name: String,
    val address: String,
    val type: Int,
    val bonded: Boolean,
    val source: String
)

/** Izin wajib untuk scan & koneksi Bluetooth sesuai versi Android. */
private fun coreBluetoothPermissions(): Array<String> =
    if (Build.VERSION.SDK_INT >= 31) {
        arrayOf(
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN
        )
    } else {
        arrayOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
    }

/** Izin yang diminta sekaligus (mencakup notifikasi opsional di Android 13+). */
fun requiredBluetoothPermissions(): Array<String> =
    coreBluetoothPermissions() + if (Build.VERSION.SDK_INT >= 33) {
        arrayOf(Manifest.permission.POST_NOTIFICATIONS)
    } else {
        emptyArray()
    }

fun hasBluetoothPermissions(context: Context): Boolean =
    coreBluetoothPermissions().all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }

private fun isBatteryUnrestricted(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    return pm?.isIgnoringBatteryOptimizations(context.packageName) == true
}

/** Tiga halaman aplikasi, dipilih lewat NavigationBar bawah. */
enum class WatchPage { WATCH, HELP, SETTINGS }

/**
 * Isi layar utama dua halaman: halaman Jam khusus pairing (preview,
 * status, alur langkah, Tes Jepret) dan halaman Pengaturan (tema,
 * bahasa, account ID, kalibrasi, reset pairing, crash tersembunyi).
 * State koneksi/scan tinggal di sini dan di service, jadi pindah
 * halaman tidak mengganggu koneksi yang sedang berjalan.
 */
@SuppressLint("MissingPermission")
@Composable
fun WatchCard(
    page: WatchPage,
    onNavigateToWatch: () -> Unit,
    accessibilityActive: Boolean,
    themeMode: ThemeMode,
    languageMode: LanguageMode,
    onThemeChange: (ThemeMode) -> Unit,
    onLanguageChange: (LanguageMode) -> Unit,
    onTesJepret: () -> Unit
) {
    val context = LocalContext.current
    val prefs = remember { WatchPrefs(context) }
    val state by WatchConnection.state.collectAsState()
    val statusText by WatchConnection.statusText.collectAsState()
    val deviceLabel by WatchConnection.deviceLabel.collectAsState()

    var accountId by remember { mutableStateOf(prefs.accountId) }
    // Account ID yang sudah tersimpan (bukan draf ketikan). Alur bertahap
    // dan tombol Hubungkan hanya aktif setelah ini terisi.
    var savedAccountId by remember { mutableStateOf(prefs.accountId) }
    val accountReady = savedAccountId.isNotBlank()
    var selected by remember {
        mutableStateOf<FoundWatch?>(
            if (prefs.lastAddress.isNotBlank()) {
                FoundWatch(
                    prefs.lastName.ifBlank { context.getString(R.string.last_watch) },
                    prefs.lastAddress, BluetoothDevice.DEVICE_TYPE_UNKNOWN,
                    bonded = false, source = "terakhir"
                )
            } else null
        )
    }
    var scanning by remember { mutableStateOf(false) }
    var showPicker by remember { mutableStateOf(false) }
    var permissionTick by remember { mutableIntStateOf(0) }
    var batteryOk by remember { mutableStateOf(isBatteryUnrestricted(context)) }
    val cameraPrefs = remember { Prefs(context) }
    val cameraPackage = remember { StockCamera.detectPackage(context) ?: "" }
    var captureKind by remember { mutableStateOf(cameraPrefs.captureKind) }
    var timerSeconds by remember { mutableIntStateOf(cameraPrefs.timerSeconds) }
    var burstCount by remember { mutableIntStateOf(cameraPrefs.burstCount) }
    var shutterX by remember { mutableFloatStateOf(cameraPrefs.shutterXFor(cameraPackage)) }
    var shutterY by remember { mutableFloatStateOf(cameraPrefs.shutterYFor(cameraPackage)) }
    val found = remember { mutableStateListOf<FoundWatch>() }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissionTick++ }

    val connected = state == WatchConnState.CONNECTED
    val busy = state == WatchConnState.CONNECTING ||
        state == WatchConnState.BONDING ||
        state == WatchConnState.AUTHENTICATING ||
        state == WatchConnState.INITIALIZING ||
        state == WatchConnState.RECONNECTING

    // Status baterai bisa berubah setelah pengguna kembali dari pengaturan.
    LaunchedEffect(Unit) {
        while (true) {
            batteryOk = isBatteryUnrestricted(context)
            delay(1000)
        }
    }

    fun upsert(watch: FoundWatch) {
        val idx = found.indexOfFirst { it.address == watch.address }
        if (idx >= 0) {
            val old = found[idx]
            found[idx] = watch.copy(
                name = if (watch.name.isBlank() || watch.name == watch.address) old.name else watch.name,
                bonded = old.bonded || watch.bonded
            )
        } else {
            found.add(watch)
        }
    }

    fun refreshBonded() {
        val adapter = bluetoothAdapter(context) ?: return
        runCatching {
            adapter.bondedDevices?.forEach { dev ->
                upsert(
                    FoundWatch(
                        dev.name ?: dev.address, dev.address, dev.type,
                        bonded = true, source = "ter-pairing"
                    )
                )
            }
        }
    }

    fun connectTo(watch: FoundWatch) {
        // Langkah 1 dulu: tanpa Account ID tersimpan, koneksi tidak dimulai.
        if (savedAccountId.isBlank()) return
        if (!hasBluetoothPermissions(context)) {
            permissionLauncher.launch(requiredBluetoothPermissions())
            return
        }
        selected = watch
        showPicker = false
        scanning = false
        WatchConnection.clearLog()
        WatchConnectionService.connect(context, watch.address, watch.name, WatchTransport.AUTO)
    }

    fun openPicker() {
        if (!hasBluetoothPermissions(context)) {
            permissionLauncher.launch(requiredBluetoothPermissions())
            return
        }
        showPicker = true
        refreshBonded()
        scanning = true
    }

    var showHuaweiLogin by remember { mutableStateOf(false) }
    var loginMessage by remember { mutableStateOf("") }
    var resetPairingMessage by remember { mutableStateOf("") }
    var showAccountId by remember { mutableStateOf(false) }

    fun saveAccountId(continueFlow: Boolean): Boolean {
        val cleaned = accountId.filter { it.isDigit() }.take(20)
        if (cleaned.isNotEmpty() && cleaned.length !in 6..20) {
            loginMessage = context.getString(R.string.account_id_invalid)
            return false
        }
        val wasReady = savedAccountId.isNotBlank()
        if (!prefs.trySetAccountId(cleaned)) {
            loginMessage = context.getString(R.string.secure_save_failed)
            return false
        }
        accountId = cleaned
        savedAccountId = cleaned
        loginMessage = if (cleaned.isNotEmpty()) context.getString(R.string.account_auto_found) else ""
        if (continueFlow && !wasReady && cleaned.isNotBlank() && !connected && !busy) {
            // Langkah 1 selesai -> arahkan ke langkah 2 saja. Jam TIDAK
            // disambungkan sendiri: pengguna mengetuk Hubungkan Jam saat
            // ingin memakai. Bila belum ada jam terakhir, pemilih jam
            // dibuka; memilih jam di sana adalah tindakan pengguna.
            if (selected == null) openPicker()
        }
        return true
    }

    // Tidak ada auto-connect saat aplikasi dibuka: jam hanya terhubung
    // saat pengguna mengetuk Hubungkan Jam. Jam terakhir tetap diingat
    // (selected di atas) supaya tombol itu langsung menyambung ke jam
    // tersebut tanpa pilih ulang.

    // Hentikan scan setelah 12 detik di main thread Compose (tanpa Thread terpisah).
    LaunchedEffect(scanning) {
        if (scanning) {
            delay(12_000)
            scanning = false
        }
    }

    // Scan BLE (filter service FE86) + discovery Classic.
    DisposableEffect(scanning) {
        if (!scanning) return@DisposableEffect onDispose { }
        val adapter = bluetoothAdapter(context)
        val scanner = adapter?.bluetoothLeScanner
        val scanCallback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val dev = result.device
                upsert(
                    FoundWatch(
                        dev.name ?: result.scanRecord?.deviceName ?: dev.address,
                        dev.address, dev.type, bonded = false, source = "scan BLE"
                    )
                )
            }
        }
        val discoveryReceiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                if (intent.action != BluetoothDevice.ACTION_FOUND) return
                val dev: BluetoothDevice? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                }
                dev?.let {
                    upsert(
                        FoundWatch(
                            it.name ?: it.address, it.address, it.type,
                            bonded = it.bondState == BluetoothDevice.BOND_BONDED,
                            source = "scan Classic"
                        )
                    )
                }
            }
        }
        runCatching {
            val filters = listOf(
                ScanFilter.Builder()
                    .setServiceUuid(ParcelUuid(HuaweiUuids.BLE_SERVICE))
                    .build(),
                ScanFilter.Builder()
                    .setServiceUuid(ParcelUuid(HuaweiUuids.HONOR_SERVICE))
                    .build()
            )
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
            scanner?.startScan(filters, settings, scanCallback)
        }
        runCatching {
            val intentFilter = IntentFilter(BluetoothDevice.ACTION_FOUND)
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(discoveryReceiver, intentFilter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.registerReceiver(discoveryReceiver, intentFilter)
            }
            adapter?.startDiscovery()
        }
        onDispose {
            runCatching { scanner?.stopScan(scanCallback) }
            runCatching { adapter?.cancelDiscovery() }
            runCatching { context.unregisterReceiver(discoveryReceiver) }
        }
    }

    val watchName = deviceLabel.ifBlank { selected?.name ?: prefs.lastName }
    val statusTitle: String
    val statusColor: Color
    when {
        connected -> {
            statusTitle = if (watchName.isNotBlank()) stringResource(R.string.status_connected_to, watchName) else stringResource(R.string.status_connected)
            statusColor = MaterialTheme.colorScheme.primary
        }
        state == WatchConnState.RECONNECTING -> {
            statusTitle = stringResource(R.string.status_reconnecting)
            statusColor = MaterialTheme.colorScheme.tertiary
        }
        busy -> {
            statusTitle = stringResource(R.string.status_connecting)
            statusColor = MaterialTheme.colorScheme.tertiary
        }
        state == WatchConnState.ERROR -> {
            statusTitle = stringResource(R.string.status_failed)
            statusColor = MaterialTheme.colorScheme.error
        }
        else -> {
            statusTitle = stringResource(R.string.status_disconnected)
            statusColor = MaterialTheme.colorScheme.outline
        }
    }

    // Catatan crash hanya dibaca untuk ditampilkan di dalam Pengaturan,
    // tidak pernah di halaman awal.
    var crashText by remember {
        mutableStateOf(
            runCatching {
                val f = java.io.File(context.filesDir, CrashApp.CRASH_FILE)
                if (f.exists()) f.readText().take(3000) else ""
            }.getOrDefault("")
        )
    }

    val step2Done = connected
    val step3Done = accessibilityActive && batteryOk
    val allReady = accountReady && step2Done && step3Done

    if (showHuaweiLogin) {
        HuaweiLoginDialog(
            onDismiss = { showHuaweiLogin = false },
            onFound = { foundId ->
                showHuaweiLogin = false
                accountId = foundId
                loginMessage = context.getString(R.string.account_auto_found)
                if (savedAccountId.isBlank()) onNavigateToWatch()
                saveAccountId(continueFlow = true)
            }
        )
    }

    Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {

      if (page == WatchPage.WATCH) {
        if (!allReady) {
            val topStepsDone = listOf(accountReady, step2Done, step3Done).count { it }
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    stringResource(R.string.steps_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.tertiaryContainer
                ) {
                    Text(
                        "$topStepsDone/3",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                    )
                }
            }
        }
        // --- Langkah 1 (setup): Account ID, tampil di atas bila kosong ---
        AnimatedVisibility(visible = !accountReady) {
            Card(
                shape = RoundedCornerShape(28.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer
                ),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    Modifier.padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        StepBadge(number = 1, done = false, active = true)
                        Text(
                            stringResource(R.string.step1_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                    Text(
                        stringResource(R.string.step1_desc),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                    Button(
                        onClick = { loginMessage = ""; showHuaweiLogin = true },
                        shape = CircleShape,
                        modifier = Modifier.fillMaxWidth().height(54.dp)
                    ) {
                        Text(
                            stringResource(R.string.account_auto_button),
                            style = MaterialTheme.typography.titleMedium
                        )
                    }
                    Text(
                        stringResource(R.string.account_auto_privacy),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                    if (loginMessage.isNotBlank()) {
                        Text(
                            loginMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                    OutlinedTextField(
                        value = accountId,
                        onValueChange = { input ->
                            accountId = input.filter { it.isDigit() }.take(20)
                        },
                        label = { Text(stringResource(R.string.account_id_label)) },
                        shape = RoundedCornerShape(16.dp),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        stringResource(R.string.account_id_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                    Button(
                        onClick = { saveAccountId(continueFlow = true) },
                        enabled = accountId.isNotBlank(),
                        shape = CircleShape,
                        modifier = Modifier.fillMaxWidth().height(54.dp)
                    ) {
                        Text(
                            stringResource(R.string.save_continue),
                            style = MaterialTheme.typography.titleMedium
                        )
                    }
                }
            }
        }

        // --- Hero: preview jam + status + tombol utama (Langkah 2) ---
        Card(
            shape = RoundedCornerShape(28.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow
            ),
            elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                Modifier.padding(horizontal = 24.dp, vertical = 28.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                WatchPreview(
                    connected = connected,
                    busy = busy,
                    error = state == WatchConnState.ERROR,
                    shape = watchShapeFor(watchName)
                )

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(
                            Modifier
                                .size(10.dp)
                                .background(statusColor, CircleShape)
                        )
                        Text(
                            statusTitle,
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center
                        )
                    }
                    when {
                        connected -> Text(
                            stringResource(R.string.status_connected_hint),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                        state == WatchConnState.ERROR && statusText.isNotBlank() -> {
                            val errorLogs by WatchConnection.protocolLog.collectAsState()
                            val errorLinkParams by WatchConnection.linkParams.collectAsState()
                            val shareTitle = stringResource(R.string.diagnostics_share)
                            Text(
                                statusText,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                textAlign = TextAlign.Center
                            )
                            if (errorLogs.isNotEmpty()) {
                                TextButton(
                                    onClick = {
                                        shareDiagnosticLog(
                                            context, shareTitle, watchName, errorLinkParams, errorLogs
                                        )
                                    }
                                ) {
                                    Text(shareTitle)
                                }
                            }
                        }
                        watchName.isNotBlank() -> Text(
                            watchName,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                    }
                }

                if (connected || busy) {
                    OutlinedButton(
                        onClick = { WatchConnectionService.disconnect(context) },
                        shape = CircleShape,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(60.dp)
                    ) {
                        Icon(Icons.Filled.Close, contentDescription = null, Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            stringResource(R.string.disconnect),
                            style = MaterialTheme.typography.titleMedium
                        )
                    }
                } else {
                    Button(
                        onClick = {
                            val watch = selected
                            if (watch != null && !showPicker) connectTo(watch) else openPicker()
                        },
                        enabled = accountReady,
                        shape = CircleShape,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(60.dp)
                    ) {
                        Icon(Icons.Filled.Search, contentDescription = null, Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            stringResource(R.string.connect_watch),
                            style = MaterialTheme.typography.titleMedium
                        )
                    }
                    if (!accountReady) {
                        Text(
                            stringResource(R.string.fill_account_first),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                    } else if (selected != null && !showPicker) {
                        Text(
                            stringResource(R.string.auto_connect_note),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                        TextButton(onClick = { openPicker() }) {
                            Icon(Icons.Filled.Refresh, contentDescription = null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.change_watch))
                        }
                    }
                }

                AnimatedVisibility(visible = showPicker && !connected && !busy) {
                    Surface(
                        shape = RoundedCornerShape(24.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                stringResource(R.string.choose_watch),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            if (scanning) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                                    Text(
                                        stringResource(R.string.searching_watches),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            val watches = found.sortedWith(
                                compareByDescending<FoundWatch> { it.bonded }
                                    .thenBy { it.name.lowercase() }
                            )
                            if (watches.isEmpty() && !scanning) {
                                Text(
                                    stringResource(R.string.watch_not_found),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            watches.forEach { watch ->
                                Surface(
                                    shape = RoundedCornerShape(20.dp),
                                    color = MaterialTheme.colorScheme.surface,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { connectTo(watch) }
                                ) {
                                    Row(
                                        Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                                    ) {
                                        Box(
                                            Modifier
                                                .size(44.dp)
                                                .background(
                                                    MaterialTheme.colorScheme.primaryContainer,
                                                    CircleShape
                                                ),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                watch.name.take(1).uppercase(),
                                                style = MaterialTheme.typography.titleMedium,
                                                fontWeight = FontWeight.Bold,
                                                color = MaterialTheme.colorScheme.onPrimaryContainer
                                            )
                                        }
                                        Column(Modifier.weight(1f)) {
                                            Text(
                                                watch.name,
                                                style = MaterialTheme.typography.titleSmall,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            if (watch.bonded) {
                                                Text(
                                                    stringResource(R.string.watch_paired),
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                        }
                                        if (selected?.address == watch.address) {
                                            Icon(
                                                Icons.Filled.Check,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.primary
                                            )
                                        }
                                    }
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (!scanning) {
                                    TextButton(onClick = { refreshBonded(); scanning = true }) {
                                        Icon(Icons.Filled.Refresh, contentDescription = null, Modifier.size(18.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text(stringResource(R.string.search_again))
                                    }
                                }
                                TextButton(onClick = { showPicker = false; scanning = false }) {
                                    Text(stringResource(R.string.cancel))
                                }
                            }
                        }
                    }
                }
            }
        }

        // --- Alur 3 langkah: Account ID -> hubungkan jam -> siap foto.
        //     Bila semua siap, menyusut jadi ringkasan centang. ---
        Card(
            shape = RoundedCornerShape(28.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow
            ),
            elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                if (allReady) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(
                            Modifier
                                .size(44.dp)
                                .background(
                                    MaterialTheme.colorScheme.primaryContainer,
                                    CircleShape
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                Icons.Filled.Check,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(24.dp)
                            )
                        }
                        Column(Modifier.weight(1f)) {
                            Text(
                                stringResource(R.string.ready_to_shoot),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                stringResource(R.string.status_connected_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            repeat(3) {
                                Box(
                                    Modifier
                                        .size(26.dp)
                                        .background(
                                            MaterialTheme.colorScheme.primaryContainer,
                                            CircleShape
                                        ),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        Icons.Filled.Check,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }
                } else {
                    val stepsDone = listOf(accountReady, step2Done, step3Done).count { it }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            stringResource(R.string.steps_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.tertiaryContainer
                        ) {
                            Text(
                                "$stepsDone/3",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                            )
                        }
                    }

                    StepRow(
                        number = 1,
                        done = accountReady,
                        active = !accountReady,
                        title = stringResource(R.string.step1_title),
                        desc = stringResource(
                            if (accountReady) R.string.check_account_id
                            else R.string.step1_desc
                        )
                    )
                    StepRow(
                        number = 2,
                        done = step2Done,
                        active = accountReady && !step2Done,
                        title = stringResource(R.string.step2_title),
                        desc = stringResource(
                            when {
                                step2Done -> R.string.status_connected
                                !accountReady -> R.string.fill_account_first
                                else -> R.string.step2_desc
                            }
                        )
                    )
                    StepRow(
                        number = 3,
                        done = step3Done,
                        active = step2Done && !step3Done,
                        title = stringResource(R.string.step3_title),
                        desc = stringResource(R.string.step3_desc)
                    )
                    // Rincian langkah 3: aksesibilitas + baterai.
                    Column(
                        Modifier.padding(start = 52.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        ChecklistRow(
                            ok = accessibilityActive,
                            label = stringResource(R.string.check_accessibility),
                            actionLabel = stringResource(R.string.action_enable),
                            onAction = {
                                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                            }
                        )
                        ChecklistRow(
                            ok = batteryOk,
                            label = stringResource(R.string.check_battery),
                            actionLabel = stringResource(R.string.action_set),
                            onAction = {
                                runCatching {
                                    context.startActivity(
                                        Intent(
                                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                            Uri.parse("package:${context.packageName}")
                                        )
                                    )
                                }.onFailure {
                                    runCatching {
                                        context.startActivity(
                                            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                                        )
                                    }
                                }
                            }
                        )
                    }
                }
            }
        }

      } // akhir halaman Jam

      if (page == WatchPage.SETTINGS) {
        // --- Halaman Pengaturan: tema, bahasa, account ID, kalibrasi,
        //     reset pairing, dan laporan crash tersembunyi di bawah ---
        Card(
            shape = RoundedCornerShape(28.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow
            ),
            elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Box(
                        Modifier
                            .size(44.dp)
                            .background(
                                MaterialTheme.colorScheme.secondaryContainer,
                                CircleShape
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            Icons.Filled.Settings,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    Column(Modifier.weight(1f)) {
                        Text(
                            stringResource(R.string.settings),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            stringResource(R.string.settings_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                AnimatedVisibility(visible = true) {
                    Column(
                        Modifier.padding(start = 20.dp, end = 20.dp, bottom = 20.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        Text(
                            stringResource(R.string.appearance_title),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            stringResource(R.string.theme_title),
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(
                                selected = themeMode == ThemeMode.SYSTEM,
                                onClick = { onThemeChange(ThemeMode.SYSTEM) },
                                label = { Text(stringResource(R.string.theme_system)) }
                            )
                            FilterChip(
                                selected = themeMode == ThemeMode.LIGHT,
                                onClick = { onThemeChange(ThemeMode.LIGHT) },
                                label = { Text(stringResource(R.string.theme_light)) }
                            )
                            FilterChip(
                                selected = themeMode == ThemeMode.DARK,
                                onClick = { onThemeChange(ThemeMode.DARK) },
                                label = { Text(stringResource(R.string.theme_dark)) }
                            )
                        }
                        Text(
                            stringResource(R.string.language_title),
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(
                                selected = languageMode == LanguageMode.SYSTEM,
                                onClick = { onLanguageChange(LanguageMode.SYSTEM) },
                                label = { Text(stringResource(R.string.language_system)) }
                            )
                            FilterChip(
                                selected = languageMode == LanguageMode.INDONESIAN,
                                onClick = { onLanguageChange(LanguageMode.INDONESIAN) },
                                label = { Text(stringResource(R.string.language_indonesian)) }
                            )
                            FilterChip(
                                selected = languageMode == LanguageMode.ENGLISH,
                                onClick = { onLanguageChange(LanguageMode.ENGLISH) },
                                label = { Text(stringResource(R.string.language_english)) }
                            )
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                        FilledTonalButton(
                            onClick = { loginMessage = ""; showHuaweiLogin = true },
                            shape = CircleShape,
                            modifier = Modifier.fillMaxWidth().height(52.dp)
                        ) {
                            Text(stringResource(R.string.account_auto_button))
                        }
                        Text(
                            stringResource(R.string.account_auto_privacy),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (loginMessage.isNotBlank()) {
                            Text(
                                loginMessage,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        OutlinedTextField(
                            value = accountId,
                            onValueChange = { input ->
                                accountId = input.filter { it.isDigit() }.take(20)
                            },
                            label = { Text(stringResource(R.string.account_id_label)) },
                            shape = RoundedCornerShape(16.dp),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            visualTransformation = if (showAccountId) {
                                VisualTransformation.None
                            } else {
                                PasswordVisualTransformation()
                            },
                            trailingIcon = {
                                TextButton(onClick = { showAccountId = !showAccountId }) {
                                    Text(
                                        stringResource(
                                            if (showAccountId) R.string.account_hide
                                            else R.string.account_show
                                        )
                                    )
                                }
                            },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text(
                            stringResource(R.string.account_id_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Button(
                            onClick = {
                                val wasBlank = savedAccountId.isBlank()
                                val ok = saveAccountId(continueFlow = true)
                                // Bila sebelumnya kosong dan berhasil disimpan,
                                // kembali ke halaman Jam agar alur pairing lanjut.
                                if (ok && wasBlank && savedAccountId.isNotBlank()) {
                                    onNavigateToWatch()
                                }
                            },
                            shape = CircleShape,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(52.dp)
                        ) {
                            Icon(Icons.Filled.Check, contentDescription = null, Modifier.size(20.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.save))
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                        Text(
                            stringResource(R.string.capture_title),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            stringResource(R.string.capture_mode),
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(
                                selected = captureKind == CaptureKind.PHOTO,
                                onClick = {
                                    captureKind = CaptureKind.PHOTO
                                    cameraPrefs.captureKind = CaptureKind.PHOTO
                                },
                                label = { Text(stringResource(R.string.capture_photo)) }
                            )
                            FilterChip(
                                selected = captureKind == CaptureKind.VIDEO,
                                onClick = {
                                    captureKind = CaptureKind.VIDEO
                                    cameraPrefs.captureKind = CaptureKind.VIDEO
                                },
                                label = { Text(stringResource(R.string.capture_video)) }
                            )
                        }
                        Text(
                            stringResource(R.string.capture_video_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            stringResource(R.string.timer_title),
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(0, 3, 5, 10).forEach { seconds ->
                                FilterChip(
                                    selected = timerSeconds == seconds,
                                    onClick = {
                                        timerSeconds = seconds
                                        cameraPrefs.timerSeconds = seconds
                                    },
                                    label = {
                                        Text(
                                            if (seconds == 0) {
                                                stringResource(R.string.timer_off)
                                            } else {
                                                stringResource(R.string.timer_seconds, seconds)
                                            }
                                        )
                                    }
                                )
                            }
                        }
                        Text(
                            stringResource(R.string.burst_title),
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(1, 3, 5).forEach { count ->
                                FilterChip(
                                    selected = burstCount == count,
                                    enabled = captureKind == CaptureKind.PHOTO,
                                    onClick = {
                                        burstCount = count
                                        cameraPrefs.burstCount = count
                                    },
                                    label = { Text(stringResource(R.string.burst_count, count)) }
                                )
                            }
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                        Text(
                            stringResource(R.string.calibration_title),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            stringResource(R.string.calibration_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        CalibrationSlider(
                            label = stringResource(R.string.calibration_horizontal, shutterX.toInt()),
                            value = shutterX,
                            valueRange = 20f..80f,
                            onValueChange = {
                                shutterX = it
                                cameraPrefs.setShutterFor(cameraPackage, shutterX, shutterY)
                            }
                        )
                        CalibrationSlider(
                            label = stringResource(R.string.calibration_vertical, shutterY.toInt()),
                            value = shutterY,
                            valueRange = 60f..98f,
                            onValueChange = {
                                shutterY = it
                                cameraPrefs.setShutterFor(cameraPackage, shutterX, shutterY)
                            }
                        )
                        FilledTonalButton(
                            onClick = {
                                cameraPrefs.resetShutterFor(cameraPackage)
                                shutterX = cameraPrefs.shutterXFor(cameraPackage)
                                shutterY = cameraPrefs.shutterYFor(cameraPackage)
                            },
                            shape = CircleShape,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Filled.Refresh, contentDescription = null, Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.calibration_reset))
                        }

                        selected?.let { watch ->
                            OutlinedButton(
                                onClick = {
                                    WatchConnectionService.disconnect(context)
                                    prefs.resetPairing(watch.address)
                                    resetPairingMessage = context.getString(R.string.reset_pairing_done)
                                },
                                shape = CircleShape,
                                modifier = Modifier.fillMaxWidth()
                            ) { Text(stringResource(R.string.reset_pairing)) }
                            if (resetPairingMessage.isNotBlank()) {
                                Text(
                                    resetPairingMessage,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }

                        // Laporan crash: hanya di sini, di dalam Pengaturan.
                        if (crashText.isNotBlank()) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Box(
                                    Modifier
                                        .size(36.dp)
                                        .background(
                                            MaterialTheme.colorScheme.errorContainer,
                                            CircleShape
                                        ),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        Icons.Filled.Warning,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onErrorContainer,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                                Text(
                                    stringResource(R.string.crash_last),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    crashText,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(12.dp)
                                )
                            }
                            OutlinedButton(
                                onClick = {
                                    runCatching {
                                        java.io.File(context.filesDir, CrashApp.CRASH_FILE).delete()
                                    }
                                    crashText = ""
                                },
                                shape = CircleShape,
                                modifier = Modifier.fillMaxWidth()
                            ) { Text(stringResource(R.string.delete_crash)) }
                        }
                    }
                }
            }
        }

        ProtocolDiagnosticsCard()
        UpdateCheckCard()
        AboutAppCard()

      } // akhir halaman Pengaturan

      if (page == WatchPage.HELP) {
        HelpContent()
      } // akhir halaman Bantuan

      if (page == WatchPage.WATCH) {
        FilledTonalButton(
            onClick = onTesJepret,
            shape = CircleShape,
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp)
        ) {
            CameraGlyph(
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.size(24.dp)
            )
            Spacer(Modifier.width(10.dp))
            Text(
                stringResource(R.string.test_shutter),
                style = MaterialTheme.typography.titleMedium
            )
        }
      } // akhir Tes Jepret (halaman Jam)
    }
}

/** Satu langkah bernomor di halaman Bantuan. */
@Composable
private fun HelpStep(number: Int, textRes: Int) {
    Row(
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        StepBadge(number = number, done = false, active = true)
        Text(
            stringResource(textRes),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(top = 8.dp)
        )
    }
}

/** Kartu panduan di halaman Bantuan. */
@Composable
private fun HelpCard(
    titleRes: Int,
    content: @Composable () -> Unit
) {
    Card(
        shape = RoundedCornerShape(28.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                stringResource(titleRes),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            content()
        }
    }
}

/**
 * Halaman Bantuan: cara menghubungkan jam, cara mendapatkan Account ID,
 * cara mengaktifkan aksesibilitas termasuk membuka blokir "Pengaturan
 * terbatas" lewat Info aplikasi > titik tiga > Izinkan pengaturan
 * terbatas, dan tips. Ada tombol pintas ke Info aplikasi dan ke
 * pengaturan Aksesibilitas.
 */
@Composable
private fun HelpContent() {
    val context = LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                stringResource(R.string.help_title),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold
            )
            Text(
                stringResource(R.string.help_desc),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        HelpCard(R.string.help_connect_title) {
            HelpStep(1, R.string.help_connect_1)
            HelpStep(2, R.string.help_connect_2)
            HelpStep(3, R.string.help_connect_3)
            HelpStep(4, R.string.help_connect_4)
            HelpStep(5, R.string.help_connect_5)
            Text(
                stringResource(R.string.help_connect_gated),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                stringResource(R.string.help_connect_auto),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        HelpCard(R.string.help_account_title) {
            HelpStep(1, R.string.help_account_1)
            HelpStep(2, R.string.help_account_2)
            HelpStep(3, R.string.help_account_3)
            HelpStep(4, R.string.help_account_4)
            Text(
                stringResource(R.string.help_account_edit),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        HelpCard(R.string.help_access_title) {
            Text(
                stringResource(R.string.help_access_intro),
                style = MaterialTheme.typography.bodyLarge
            )
            Text(
                stringResource(R.string.help_access_blocked_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary
            )
            HelpStep(1, R.string.help_access_1)
            HelpStep(2, R.string.help_access_2)
            HelpStep(3, R.string.help_access_3)
            HelpStep(4, R.string.help_access_4)
            Button(
                onClick = {
                    runCatching {
                        context.startActivity(
                            Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.parse("package:${context.packageName}")
                            )
                        )
                    }
                },
                shape = CircleShape,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
            ) {
                Text(
                    stringResource(R.string.help_open_app_info),
                    style = MaterialTheme.typography.titleMedium
                )
            }
            OutlinedButton(
                onClick = {
                    runCatching {
                        context.startActivity(
                            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                        )
                    }
                },
                shape = CircleShape,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
            ) {
                Text(
                    stringResource(R.string.help_open_accessibility),
                    style = MaterialTheme.typography.titleMedium
                )
            }
        }

        HelpCard(R.string.help_tips_title) {
            HelpStep(1, R.string.help_tip_battery)
            HelpStep(2, R.string.help_tip_camera)
            HelpStep(3, R.string.help_tip_calibration)
        }
    }
}

/** Bentuk jam mengikuti kategori perangkat dari namanya. */
private enum class WatchShape { ROUND, SQUIRCLE, BAND }

private fun watchShapeFor(watchName: String): WatchShape {
    val name = watchName.lowercase()
    return when {
        // Band dicek dulu: "Honor Band", "Huawei Band" (pill sempit).
        "band" in name -> WatchShape.BAND
        // Watch Fit: persegi rounded (squircle) lebih lebar.
        "fit" in name -> WatchShape.SQUIRCLE
        // GT / Watch / Ultimate / D2 / Honor Watch dan bawaan: bundar.
        else -> WatchShape.ROUND
    }
}

/**
 * Preview jam tangan. Bentuk badan+layar+strap mengikuti kategori jam
 * terpilih/terhubung. Di dalam layar jam HANYA tombol kamera besar dan
 * titik status kecil — nama jam dan status tampil di bawah preview.
 */
@Composable
private fun WatchPreview(
    connected: Boolean,
    busy: Boolean,
    error: Boolean,
    shape: WatchShape
) {
    val scheme = MaterialTheme.colorScheme
    val screenTop by animateColorAsState(
        targetValue = when {
            connected -> scheme.primary
            busy -> scheme.secondary
            error -> scheme.errorContainer
            else -> scheme.surfaceVariant
        },
        label = "watchScreenTop"
    )
    val screenBottom by animateColorAsState(
        targetValue = when {
            connected -> scheme.tertiary
            busy -> scheme.primary
            error -> scheme.surfaceVariant
            else -> scheme.surfaceContainerHighest
        },
        label = "watchScreenBottom"
    )
    val strapColor = scheme.secondaryContainer
    val bodyColor = scheme.inverseSurface

    // Dimensi per bentuk, dianimasikan agar pergantian jam terasa halus.
    val bodyWidth by animateDpAsState(
        targetValue = when (shape) {
            WatchShape.ROUND -> 198.dp
            WatchShape.SQUIRCLE -> 208.dp
            WatchShape.BAND -> 118.dp
        },
        label = "watchBodyWidth"
    )
    val bodyHeight by animateDpAsState(
        targetValue = when (shape) {
            WatchShape.ROUND -> 198.dp
            WatchShape.SQUIRCLE -> 188.dp
            WatchShape.BAND -> 232.dp
        },
        label = "watchBodyHeight"
    )
    val bodyRadius by animateDpAsState(
        targetValue = when (shape) {
            WatchShape.ROUND -> 99.dp
            WatchShape.SQUIRCLE -> 54.dp
            WatchShape.BAND -> 59.dp
        },
        label = "watchBodyRadius"
    )
    val strapWidth by animateDpAsState(
        targetValue = when (shape) {
            WatchShape.ROUND -> 78.dp
            WatchShape.SQUIRCLE -> 94.dp
            WatchShape.BAND -> 62.dp
        },
        label = "watchStrapWidth"
    )
    val strapHeight by animateDpAsState(
        targetValue = if (shape == WatchShape.BAND) 34.dp else 42.dp,
        label = "watchStrapHeight"
    )
    val bodyShape = RoundedCornerShape(bodyRadius)
    val screenShape = RoundedCornerShape((bodyRadius - 13.dp).coerceAtLeast(0.dp))
    val cameraButtonSize = if (shape == WatchShape.BAND) 54.dp else 64.dp

    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        // Strap atas
        Box(
            Modifier
                .width(strapWidth)
                .height(strapHeight)
                .clip(RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
                .background(strapColor),
            contentAlignment = Alignment.Center
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                repeat(3) {
                    Box(
                        Modifier
                            .size(7.dp)
                            .background(scheme.surfaceContainerLow, CircleShape)
                    )
                }
            }
        }

        // Badan jam
        Box(contentAlignment = Alignment.Center) {
            if (busy && shape == WatchShape.ROUND) {
                CircularProgressIndicator(
                    modifier = Modifier.size(bodyWidth + 16.dp),
                    strokeWidth = 4.dp,
                    color = scheme.primary
                )
            }
            Box(
                Modifier
                    .width(bodyWidth)
                    .height(bodyHeight)
                    .shadow(12.dp, bodyShape)
                    .background(bodyColor, bodyShape)
                    .border(2.dp, scheme.outlineVariant, bodyShape),
                contentAlignment = Alignment.Center
            ) {
                // Crown/tombol samping (band tidak punya)
                if (shape != WatchShape.BAND) {
                    Box(
                        Modifier
                            .align(Alignment.CenterEnd)
                            .offset(x = 5.dp)
                            .width(9.dp)
                            .height(36.dp)
                            .clip(RoundedCornerShape(5.dp))
                            .background(bodyColor)
                    )
                }
                // Layar jam: hanya titik status kecil + tombol kamera besar.
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(bodyHeight)
                        .padding(13.dp)
                        .clip(screenShape)
                        .background(Brush.linearGradient(listOf(screenTop, screenBottom))),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 16.dp)
                            .size(9.dp)
                            .background(
                                when {
                                    connected -> Color(0xFF69F0AE)
                                    busy -> scheme.tertiary
                                    error -> scheme.error
                                    else -> scheme.outline
                                },
                                CircleShape
                            )
                    )
                    Box(
                        Modifier
                            .size(cameraButtonSize)
                            .shadow(if (connected) 8.dp else 0.dp, CircleShape)
                            .background(
                                if (connected || busy) scheme.surface
                                else scheme.surface.copy(alpha = 0.55f),
                                CircleShape
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        CameraGlyph(
                            color = if (connected || busy) scheme.primary
                            else scheme.onSurfaceVariant,
                            modifier = Modifier.size(cameraButtonSize * 0.52f)
                        )
                    }
                }
            }
        }

        // Strap bawah
        Box(
            Modifier
                .width(strapWidth)
                .height(strapHeight)
                .clip(RoundedCornerShape(bottomStart = 20.dp, bottomEnd = 20.dp))
                .background(strapColor)
        )
    }
}

/** Lencana nomor langkah: centang bila selesai, nomor bila belum. */
@Composable
private fun StepBadge(number: Int, done: Boolean, active: Boolean) {
    val scheme = MaterialTheme.colorScheme
    Box(
        Modifier
            .size(40.dp)
            .background(
                when {
                    done -> scheme.primaryContainer
                    active -> scheme.primary
                    else -> scheme.surfaceContainerHighest
                },
                CircleShape
            ),
        contentAlignment = Alignment.Center
    ) {
        if (done) {
            Icon(
                Icons.Filled.Check,
                contentDescription = null,
                tint = scheme.onPrimaryContainer,
                modifier = Modifier.size(22.dp)
            )
        } else {
            Text(
                number.toString(),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = if (active) scheme.onPrimary else scheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun StepRow(
    number: Int,
    done: Boolean,
    active: Boolean,
    title: String,
    desc: String
) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        StepBadge(number = number, done = done, active = active)
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                color = if (done || active) MaterialTheme.colorScheme.onSurface
                else MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                desc,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** Ikon kamera sederhana (material-icons-core tidak punya ikon kamera). */
@Composable
private fun CameraGlyph(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        // Tonjolan atas kamera
        drawRoundRect(
            color = color,
            topLeft = Offset(w * 0.34f, h * 0.10f),
            size = Size(w * 0.32f, h * 0.18f),
            cornerRadius = CornerRadius(w * 0.06f, w * 0.06f)
        )
        // Badan kamera
        drawRoundRect(
            color = color,
            topLeft = Offset(w * 0.06f, h * 0.24f),
            size = Size(w * 0.88f, h * 0.62f),
            cornerRadius = CornerRadius(w * 0.14f, w * 0.14f)
        )
        // Lensa
        drawCircle(
            color = Color.White.copy(alpha = 0.92f),
            radius = w * 0.19f,
            center = Offset(w * 0.50f, h * 0.55f)
        )
        drawCircle(
            color = color,
            radius = w * 0.11f,
            center = Offset(w * 0.50f, h * 0.55f)
        )
        drawCircle(
            color = Color.White.copy(alpha = 0.92f),
            radius = w * 0.04f,
            center = Offset(w * 0.46f, h * 0.50f)
        )
    }
}

@Composable
private fun CalibrationSlider(
    label: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit
) {
    Column {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Slider(value = value, onValueChange = onValueChange, valueRange = valueRange)
    }
}

@Composable
private fun ChecklistRow(
    ok: Boolean,
    label: String,
    actionLabel: String,
    onAction: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Box(
            Modifier
                .size(44.dp)
                .background(
                    if (ok) scheme.primaryContainer else scheme.tertiaryContainer,
                    CircleShape
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                if (ok) Icons.Filled.Check else Icons.Filled.Warning,
                contentDescription = null,
                tint = if (ok) scheme.onPrimaryContainer else scheme.onTertiaryContainer,
                modifier = Modifier.size(22.dp)
            )
        }
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.titleSmall)
            Text(
                stringResource(if (ok) R.string.status_ready else R.string.status_not_ready),
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant
            )
        }
        if (!ok) {
            FilledTonalButton(onClick = onAction, shape = CircleShape) {
                Text(actionLabel)
            }
        }
    }
}

/** Host Huawei yang cookie sesinya dibaca untuk Account ID. */
private val HUAWEI_COOKIE_HOSTS = listOf(
    "cloud.huawei.com",
    "huawei.com",
    "id5.cloud.huawei.com",
    "www.huawei.com",
    "hwid5.vmall.com",
    "vmall.com"
)

private fun isHuaweiHost(host: String?): Boolean {
    if (host.isNullOrBlank()) return false
    val h = host.lowercase()
    return h == "huawei.com" || h.endsWith(".huawei.com") ||
        h == "vmall.com" || h.endsWith(".vmall.com")
}

/** Halaman cloud Huawei di luar login/auth = login sudah selesai. */
private fun looksLikeLoggedInPage(url: String?): Boolean {
    val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
    if (uri.host?.lowercase() != "cloud.huawei.com") return false
    val path = (uri.path ?: "").lowercase()
    return !path.contains("login") && !path.contains("oauth") &&
        !path.contains("auth")
}

/**
 * Baca header cookie semua host Huawei. CookieManager membaca dari
 * sisi aplikasi, jadi cookie HttpOnly pun terbaca (berbeda dari
 * JavaScript). Nilai cookie tidak pernah ditampilkan/di-log; yang
 * diambil hanya Account ID, diagnostik hanya nama cookie.
 */
private fun readHuaweiCookieHeaders(): List<String?> {
    val manager = runCatching { CookieManager.getInstance() }.getOrNull()
        ?: return emptyList()
    runCatching { manager.flush() }
    return HUAWEI_COOKIE_HOSTS.map { host ->
        runCatching { manager.getCookie("https://$host/") }.getOrNull()
    }
}

/**
 * Hapus total sesi WebView login: cookie, cache, history, form data,
 * dan WebStorage, supaya sesi login Huawei tidak tertinggal.
 * [onDone] dipanggil di main thread setelah cookie terhapus.
 */
private fun purgeHuaweiWebSession(webView: WebView?, onDone: (() -> Unit)? = null) {
    runCatching {
        webView?.stopLoading()
        webView?.clearHistory()
        webView?.clearCache(true)
        webView?.clearFormData()
    }
    runCatching { WebStorage.getInstance().deleteAllData() }
    val manager = runCatching { CookieManager.getInstance() }.getOrNull()
    if (manager == null) {
        onDone?.invoke()
        return
    }
    runCatching { manager.removeSessionCookies(null) }
    val removed = runCatching {
        manager.removeAllCookies {
            runCatching { manager.flush() }
            // Callback cookie belum tentu di main thread.
            if (webView != null) webView.post { onDone?.invoke() }
            else onDone?.invoke()
        }
    }.isSuccess
    if (!removed) onDone?.invoke()
}

/**
 * Dialog login Huawei: WebView hanya memuat domain Huawei.
 * Pengguna login sendiri di halaman Huawei; cookie sesi dipantau
 * terus selama dialog terbuka (tanpa batas waktu menyerah) dan
 * begitu Account ID ketemu, sesi dibersihkan lalu dialog tertutup.
 * Tombol manual memaksa baca cookie saat itu juga dan menampilkan
 * diagnostik nama cookie (tanpa nilai) bila belum ketemu.
 */
@Composable
private fun HuaweiLoginDialog(
    onDismiss: () -> Unit,
    onFound: (String) -> Unit
) {
    var finished by remember { mutableStateOf(false) }
    // Cookie baru dibaca setelah sesi lama selesai dibersihkan,
    // supaya ID lama tidak tertangkap sebelum halaman login dimuat.
    var sessionReady by remember { mutableStateOf(false) }
    var loginDetected by remember { mutableStateOf(false) }
    var diagnosticNames by remember { mutableStateOf<List<String>?>(null) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    fun finish(foundId: String?) {
        if (finished) return
        finished = true
        purgeHuaweiWebSession(webViewRef) {
            if (foundId != null) onFound(foundId) else onDismiss()
        }
    }

    fun tryTakeId(manual: Boolean) {
        if (finished || !sessionReady) return
        val headers = readHuaweiCookieHeaders()
        val foundId = AccountIdHelper.extractFromCookieHeaders(headers)
        if (foundId != null) {
            finish(foundId)
        } else if (manual) {
            diagnosticNames = AccountIdHelper.cookieNames(headers)
        }
    }

    // Pantau cookie berkala selama dialog terbuka (login bisa
    // berpindah halaman tanpa onPageFinished terakhir yang jelas).
    // Tidak ada batas waktu: pengguna yang menentukan kapan selesai.
    LaunchedEffect(Unit) {
        while (!finished) {
            tryTakeId(manual = false)
            if (!finished) delay(1000)
        }
    }

    Dialog(
        onDismissRequest = { finish(null) },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surface,
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
        ) {
            Column(
                Modifier
                    .padding(20.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    stringResource(R.string.account_auto_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    stringResource(R.string.account_auto_waiting),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    stringResource(
                        if (loginDetected) R.string.account_auto_status_detected
                        else R.string.account_auto_status_waiting
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    stringResource(R.string.account_auto_privacy),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                AndroidView(
                    factory = { ctx ->
                        WebView(ctx).apply {
                            webViewRef = this
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.allowFileAccess = false
                            settings.allowContentAccess = false
                            @Suppress("DEPRECATION")
                            settings.allowFileAccessFromFileURLs = false
                            @Suppress("DEPRECATION")
                            settings.allowUniversalAccessFromFileURLs = false
                            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                            settings.setSupportMultipleWindows(false)
                            settings.javaScriptCanOpenWindowsAutomatically = false
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                settings.safeBrowsingEnabled = true
                            }
                            runCatching {
                                val cookies = CookieManager.getInstance()
                                cookies.setAcceptCookie(true)
                                // Login berjalan antar-subdomain Huawei,
                                // cookie pihak ketiga tidak diperlukan.
                                cookies.setAcceptThirdPartyCookies(this, false)
                            }
                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(
                                    view: WebView?,
                                    request: WebResourceRequest?
                                ): Boolean {
                                    // Hanya https domain Huawei yang boleh dimuat.
                                    val url = request?.url
                                    return url == null ||
                                        !url.scheme.equals("https", ignoreCase = true) ||
                                        !isHuaweiHost(url.host)
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    if (looksLikeLoggedInPage(url)) {
                                        loginDetected = true
                                    }
                                    tryTakeId(manual = false)
                                }

                                override fun doUpdateVisitedHistory(
                                    view: WebView?,
                                    url: String?,
                                    isReload: Boolean
                                ) {
                                    if (looksLikeLoggedInPage(url)) {
                                        loginDetected = true
                                    }
                                }

                                override fun onReceivedSslError(
                                    view: WebView?,
                                    handler: SslErrorHandler?,
                                    error: SslError?
                                ) {
                                    // Tidak pernah melanjutkan koneksi
                                    // dengan sertifikat bermasalah.
                                    handler?.cancel()
                                }
                            }
                            // Bersihkan sisa sesi lama dulu, baru buka
                            // halaman login, supaya ID yang terbaca
                            // pasti dari login kali ini.
                            purgeHuaweiWebSession(this) {
                                sessionReady = true
                                if (!finished) loadUrl("https://cloud.huawei.com/")
                            }
                        }
                    },
                    onRelease = { webView ->
                        // Jaring pengaman: sesi tidak tertinggal walau
                        // dialog hilang tanpa lewat finish().
                        purgeHuaweiWebSession(webView)
                        runCatching { webView.destroy() }
                        if (webViewRef === webView) webViewRef = null
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(440.dp)
                        .clip(RoundedCornerShape(16.dp))
                )
                diagnosticNames?.let { names ->
                    Text(
                        stringResource(
                            R.string.account_auto_cookie_names,
                            names.joinToString(", ").ifBlank {
                                stringResource(R.string.account_auto_cookie_none)
                            }
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                Button(
                    onClick = { tryTakeId(manual = true) },
                    shape = CircleShape,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(stringResource(R.string.account_auto_get_id))
                }
                OutlinedButton(
                    onClick = { finish(null) },
                    shape = CircleShape,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(stringResource(R.string.close))
                }
            }
        }
    }
}
