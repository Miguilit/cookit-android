package be.cookit.pos.android.ui

import android.app.Activity
import android.Manifest
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.Build
import android.os.PowerManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import com.google.android.gms.common.moduleinstall.ModuleInstall
import com.google.android.gms.common.moduleinstall.ModuleInstallClient
import com.google.android.gms.common.moduleinstall.ModuleInstallRequest
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScanner
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import be.cookit.pos.android.BuildConfig
import be.cookit.pos.android.data.PosNotificationItem
import be.cookit.pos.android.data.fiscal.FiscalAgentRuntimeState
import be.cookit.pos.android.data.fiscal.FiscalAgentRuntimeStateStore
import be.cookit.pos.android.domain.*
import be.cookit.pos.android.ui.theme.*
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private tailrec fun Context.findCookitActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findCookitActivity()
    else -> null
}

private fun waitForGoogleCodeScannerModule(
    moduleClient: ModuleInstallClient,
    scanner: GmsBarcodeScanner,
    remainingChecks: Int,
    onReady: () -> Unit,
    onFailure: (Throwable?) -> Unit
) {
    moduleClient.areModulesAvailable(scanner)
        .addOnSuccessListener { availability ->
            if (availability.areModulesAvailable()) {
                onReady()
            } else if (remainingChecks <= 0) {
                onFailure(null)
            } else {
                Handler(Looper.getMainLooper()).postDelayed({
                    waitForGoogleCodeScannerModule(
                        moduleClient = moduleClient,
                        scanner = scanner,
                        remainingChecks = remainingChecks - 1,
                        onReady = onReady,
                        onFailure = onFailure
                    )
                }, 500L)
            }
        }
        .addOnFailureListener { error -> onFailure(error) }
}

private fun ensureGoogleCodeScannerReady(
    context: Context,
    scanner: GmsBarcodeScanner,
    onPreparing: () -> Unit,
    onReady: () -> Unit,
    onFailure: (Throwable?) -> Unit
) {
    val moduleClient = ModuleInstall.getClient(context)
    moduleClient.areModulesAvailable(scanner)
        .addOnSuccessListener { availability ->
            if (availability.areModulesAvailable()) {
                onReady()
                return@addOnSuccessListener
            }

            onPreparing()
            val request = ModuleInstallRequest.newBuilder()
                .addApi(scanner)
                .build()

            moduleClient.installModules(request)
                .addOnSuccessListener { response ->
                    if (response.areModulesAlreadyInstalled()) {
                        onReady()
                    } else {
                        waitForGoogleCodeScannerModule(
                            moduleClient = moduleClient,
                            scanner = scanner,
                            remainingChecks = 60,
                            onReady = onReady,
                            onFailure = onFailure
                        )
                    }
                }
                .addOnFailureListener { error -> onFailure(error) }
        }
        .addOnFailureListener { error ->
            // Some certified devices can launch the scanner even when ModuleInstall availability fails.
            Log.w("CookitCustomerQr", "Unable to query Google Code Scanner module", error)
            onReady()
        }
}

private fun roundedCashTotalForUi(amount: Double): Double {
    val cents = kotlin.math.round(amount * 100.0).toInt()
    val remainder = ((cents % 5) + 5) % 5
    val roundedCents = when (remainder) {
        0 -> cents
        1, 2 -> cents - remainder
        else -> cents + (5 - remainder)
    }
    return roundedCents / 100.0
}

private enum class Screen(val label: String) {
    DASHBOARD("Accueil"),
    POS("POS"),
    ORDERS("Commandes"),
    KDS("Cuisine"),
    DELIVERY("Livraison"),
    CASH("Caisse"),
    FISCALITY("Fiscality"),
    SETTINGS("Réglages")
}

private fun screenLabel(screen: Screen, t: UiStrings): String = when (screen) {
    Screen.DASHBOARD -> t.home
    Screen.POS -> t.pos
    Screen.ORDERS -> t.orders
    Screen.KDS -> t.kitchen
    Screen.DELIVERY -> t.delivery
    Screen.CASH -> t.cash
    Screen.FISCALITY -> t.fiscality
    Screen.SETTINGS -> t.settings
}

private fun allowedTabletScreens(state: PosUiState): List<Screen> = buildList {
    val policy = state.policy
    add(Screen.DASHBOARD)
    if (policy.canUsePos) add(Screen.POS)
    add(Screen.ORDERS)
    if (policy.canViewKds) add(Screen.KDS)
    if (policy.canViewDelivery) add(Screen.DELIVERY)
    if (policy.canUsePos) add(Screen.CASH)
    val fiscalAvailable =
        state.fiscalAgentConfigured ||
        state.fdmSettings.configured ||
        state.fiscalIdentity != null
    if ((policy.canManageSettings || policy.canViewCashRegisterReports) && fiscalAvailable) add(Screen.FISCALITY)
    add(Screen.SETTINGS)
}

private fun defaultScreen(policy: NativePolicy): Screen = when {
    policy.canUsePos -> Screen.POS
    policy.canViewKds -> Screen.KDS
    policy.canViewDelivery -> Screen.DELIVERY
    else -> Screen.ORDERS
}

private fun mobileScreens(policy: NativePolicy): List<Screen> = buildList {
    if (policy.canUsePos) add(Screen.POS)
    add(Screen.ORDERS)
    if (!policy.canUsePos && policy.canViewKds) add(Screen.KDS)
    if (!policy.canUsePos && policy.canViewDelivery) add(Screen.DELIVERY)
    if (policy.canUsePos) add(Screen.CASH)
    add(Screen.SETTINGS)
}.distinct()

private fun fiscalAgentAgeLabel(epochMs: Long?): String {
    if (epochMs == null) return "—"
    val ageSeconds = ((System.currentTimeMillis() - epochMs).coerceAtLeast(0L) / 1_000L)
    return when {
        ageSeconds < 2L -> "<2s"
        ageSeconds < 60L -> "${ageSeconds}s"
        ageSeconds < 3_600L -> "${ageSeconds / 60L}m"
        else -> "${ageSeconds / 3_600L}h"
    }
}

private fun fiscalRetryLabel(epochMs: Long?): String {
    if (epochMs == null) return "—"
    val remainingSeconds = ((epochMs - System.currentTimeMillis()).coerceAtLeast(0L) / 1_000L)
    return when {
        remainingSeconds <= 1L -> "0s"
        remainingSeconds < 60L -> "${remainingSeconds}s"
        else -> "${remainingSeconds / 60L}m ${remainingSeconds % 60L}s"
    }
}

@Composable
fun CookitApp(
    vm: CookitPosViewModel = viewModel(),
    pushNavigation:
        be.cookit.pos.android.data.PushNavigationRequest? = null,
    onPushNavigationConsumed: () -> Unit = {}
) {
    val state by vm.ui.collectAsState()
    val t = strings(state.language)

    if (!state.authenticated) {
        LoginScreen(
            loading = state.loading,
            error = state.error,
            onLogin = vm::login,
        )
        return
    }

    var screen by remember(state.user.role, state.policy) { mutableStateOf(defaultScreen(state.policy)) }

    /*
     * A native FCM tap may arrive before cold-start authentication
     * has completed. Keep the request pending in MainActivity until
     * the POS is authenticated, then reuse the same navigation
     * semantics as the in-app notification center.
     */
    androidx.compose.runtime.LaunchedEffect(
        pushNavigation?.action,
        pushNavigation?.notificationId,
        pushNavigation?.orderId,
        pushNavigation?.tableId,
        pushNavigation?.waiterRequestId,
        state.authenticated
    ) {
        val request =
            pushNavigation
                ?: return@LaunchedEffect

        if (!state.authenticated) {
            return@LaunchedEffect
        }

        when {
            request.action.equals(
                "open_order",
                ignoreCase = true
            ) &&
                request.orderId != null -> {

                request.notificationId
                    ?.let(vm::markNotificationRead)

                screen = Screen.POS

                vm.openOrderForPosById(
                    request.orderId
                )

                onPushNavigationConsumed()
            }

            request.action.equals(
                "open_waiter_request",
                ignoreCase = true
            ) -> {
                request.notificationId
                    ?.let(vm::markNotificationRead)

                val focused =
                    vm.focusWaiterTable(
                        request.tableId
                    )

                if (focused) {
                    screen = Screen.POS
                }

                onPushNavigationConsumed()
            }

            else -> {
                onPushNavigationConsumed()
            }
        }
    }
    val widthDp = LocalConfiguration.current.screenWidthDp
    val tablet = widthDp >= 840

    if (tablet) {
        Row(Modifier.fillMaxSize().background(CookitCanvas)) {
            SideNavigation(screen = screen, state = state, t = t, onSelect = { screen = it })
            Column(Modifier.weight(1f).fillMaxHeight().navigationBarsPadding()) {
                TopBar(
                    state = state,
                    t = t,
                    onNotifications = vm::openNotificationCenter
                )
                ScreenContent(screen, state, vm, t, onNavigate = { screen = it })
            }
        }
    } else {
        Scaffold(
            topBar = {
                TopBar(
                    state = state,
                    t = t,
                    onNotifications = vm::openNotificationCenter,
                    compact = true
                )
            },
            bottomBar = {
                NavigationBar(containerColor = CookitSurface) {
                    mobileScreens(state.policy).forEach {
                        NavigationBarItem(
                            selected = screen == it,
                            onClick = { screen = it },
                            icon = { Icon(iconFor(it), contentDescription = null) },
                            label = { Text(screenLabel(it, t)) }
                        )
                    }
                }
            }
        ) { padding ->
            Box(
                Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .background(CookitCanvas)
            ) { ScreenContent(screen, state, vm, t, onNavigate = { screen = it }) }
        }
    }

    if (state.orderCancelDialogOpen) {
        OrderCancelDialog(
            state = state,
            t = t,
            onSelectReason = vm::selectOrderCancelReason,
            onReasonTextChange = vm::setOrderCancelReasonText,
            onConfirm = vm::confirmOrderCancel,
            onDismiss = vm::closeOrderCancel
        )
    }

    if (state.orderHistoryOpen) {
        OrderHistoryDialog(
            state = state,
            onReprint = vm::reprintOrderHistory,
            onFiscalPrint = vm::printFiscalHistoryDocument,
            onRefund = vm::openOrderRefund,
            onDismiss = vm::closeOrderHistory
        )
    }

    if (state.orderRefundDialogOpen) {
        OrderRefundDialog(
            state = state,
            onSelectPayment = vm::selectOrderRefundPayment,
            onSelectReason = vm::selectOrderRefundReason,
            onSelectType = vm::setOrderRefundType,
            onSelectPartialType = vm::setOrderRefundPartialType,
            onAmountChange = vm::setOrderRefundAmountText,
            onNotesChange = vm::setOrderRefundNotes,
            onConfirm = vm::confirmOrderRefund,
            onDismiss = vm::closeOrderRefund
        )
    }

    if (state.notificationCenterOpen) {
        NotificationCenterDialog(
            state = state,
            onRefresh = vm::refreshNotifications,
            onMarkRead = vm::markNotificationRead,
            onOpenOrder = { notification ->
                if (!notification.read) {
                    vm.markNotificationRead(notification.id)
                }

                vm.closeNotificationCenter()

                val order =
                    notification.orderId?.let { orderId ->
                        state.orders.firstOrNull {
                            it.id == orderId
                        }
                    }

                if (order != null) {
                    screen = Screen.POS
                    vm.openOrderForPos(order)
                } else {
                    screen = Screen.ORDERS
                }
            },
            onOpenWaiter = { notification ->
                if (!notification.read) {
                    vm.markNotificationRead(
                        notification.id
                    )
                }

                val focused =
                    vm.focusWaiterTable(
                        notification.tableId
                    )

                vm.closeNotificationCenter()

                if (focused) {
                    screen = Screen.POS
                }
            },
            onDismiss = vm::closeNotificationCenter
        )
    }
}

@Composable
private fun NotificationCenterDialog(
    state: PosUiState,
    onRefresh: () -> Unit,
    onMarkRead: (String) -> Unit,
    onOpenOrder: (PosNotificationItem) -> Unit,
    onOpenWaiter: (PosNotificationItem) -> Unit,
    onDismiss: () -> Unit
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false
        )
    ) {
        Card(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .widthIn(max = 760.dp)
                .heightIn(max = 720.dp),
            shape = RoundedCornerShape(28.dp),
            colors = CardDefaults.cardColors(
                containerColor = CookitSurface
            )
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        modifier = Modifier.size(44.dp),
                        shape = RoundedCornerShape(14.dp),
                        color = CookitSoftOrange
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                Icons.Default.Notifications,
                                contentDescription = null,
                                tint = CookitOrange
                            )
                        }
                    }

                    Spacer(Modifier.width(12.dp))

                    Column(
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            "Notifications",
                            fontSize = 22.sp,
                            fontWeight = FontWeight.Black,
                            color = CookitInk
                        )

                        Text(
                            when (state.notificationsUnread) {
                                0 -> "Aucune notification non lue"
                                1 -> "1 notification non lue"
                                else -> "${state.notificationsUnread} notifications non lues"
                            },
                            color = CookitMuted,
                            fontSize = 12.sp
                        )
                    }

                    IconButton(
                        onClick = onRefresh,
                        enabled = !state.notificationsBusy
                    ) {
                        Icon(
                            Icons.Default.Refresh,
                            contentDescription = "Actualiser"
                        )
                    }

                    IconButton(
                        onClick = onDismiss
                    ) {
                        Icon(
                            Icons.Default.Close,
                            contentDescription = "Fermer"
                        )
                    }
                }

                HorizontalDivider(
                    color = CookitLine
                )

                if (state.notificationsBusy) {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                state.notificationsError?.let { error ->
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.errorContainer
                    ) {
                        Text(
                            error,
                            modifier = Modifier.padding(12.dp),
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            fontSize = 12.sp
                        )
                    }
                }

                if (
                    state.notifications.isEmpty() &&
                    !state.notificationsBusy
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 220.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                Icons.Default.NotificationsNone,
                                contentDescription = null,
                                tint = CookitMuted,
                                modifier = Modifier.size(42.dp)
                            )

                            Text(
                                "Aucune notification",
                                fontWeight = FontWeight.Bold,
                                color = CookitInk
                            )

                            Text(
                                "Les nouvelles commandes et demandes opérationnelles apparaîtront ici.",
                                color = CookitMuted,
                                fontSize = 12.sp
                            )
                        }
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        items(
                            items = state.notifications,
                            key = { it.id }
                        ) { notification ->
                            val isOrder =
                                notification.orderId != null &&
                                    notification.action.equals(
                                        "open_order",
                                        ignoreCase = true
                                    )

                            val isWaiter =
                                notification.tableId != null &&
                                    (
                                        notification.eventKey
                                            ?.contains(
                                                "waiter",
                                                ignoreCase = true
                                            ) == true ||
                                            notification.action
                                                ?.equals(
                                                    "open_waiter_request",
                                                    ignoreCase = true
                                                ) == true
                                    )

                            val icon = when {
                                notification.eventKey
                                    ?.startsWith(
                                        "order.",
                                        ignoreCase = true
                                    ) == true ->
                                    Icons.Default.ReceiptLong

                                notification.eventKey
                                    ?.contains(
                                        "waiter",
                                        ignoreCase = true
                                    ) == true ->
                                    Icons.Default.NotificationsActive

                                else ->
                                    Icons.Default.Notifications
                            }

                            Surface(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        when {
                                            isOrder ->
                                                onOpenOrder(
                                                    notification
                                                )

                                            isWaiter ->
                                                onOpenWaiter(
                                                    notification
                                                )

                                            !notification.read ->
                                                onMarkRead(
                                                    notification.id
                                                )
                                        }
                                    },
                                shape = RoundedCornerShape(18.dp),
                                color = if (notification.read) {
                                    CookitSurface
                                } else {
                                    CookitSurfaceRaised
                                },
                                border = BorderStroke(
                                    1.dp,
                                    if (notification.read) {
                                        CookitLine
                                    } else {
                                        CookitOrange.copy(alpha = 0.55f)
                                    }
                                )
                            ) {
                                Row(
                                    modifier = Modifier.padding(14.dp),
                                    verticalAlignment = Alignment.Top
                                ) {
                                    Surface(
                                        modifier = Modifier.size(40.dp),
                                        shape = RoundedCornerShape(12.dp),
                                        color = if (notification.read) {
                                            CookitCanvas
                                        } else {
                                            CookitSoftOrange
                                        }
                                    ) {
                                        Box(
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                icon,
                                                contentDescription = null,
                                                tint = if (notification.read) {
                                                    CookitMuted
                                                } else {
                                                    CookitOrange
                                                }
                                            )
                                        }
                                    }

                                    Spacer(Modifier.width(12.dp))

                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                notification.title,
                                                modifier = Modifier.weight(1f),
                                                fontWeight = if (notification.read) {
                                                    FontWeight.SemiBold
                                                } else {
                                                    FontWeight.ExtraBold
                                                },
                                                color = CookitInk,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )

                                            if (!notification.read) {
                                                Spacer(Modifier.width(8.dp))

                                                Box(
                                                    modifier = Modifier
                                                        .size(8.dp)
                                                        .clip(RoundedCornerShape(8.dp))
                                                        .background(CookitOrange)
                                                )
                                            }
                                        }

                                        if (notification.body.isNotBlank()) {
                                            Text(
                                                notification.body,
                                                color = CookitMuted,
                                                fontSize = 12.sp,
                                                maxLines = 3,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }

                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            notification.source
                                                ?.takeIf { it.isNotBlank() }
                                                ?.let { source ->
                                                    Text(
                                                        source
                                                            .replace("_", " ")
                                                            .replaceFirstChar {
                                                                if (
                                                                    it.isLowerCase()
                                                                ) {
                                                                    it.titlecase()
                                                                } else {
                                                                    it.toString()
                                                                }
                                                            },
                                                        color = CookitMuted,
                                                        fontSize = 10.sp
                                                    )
                                                }

                                            notification.createdAt
                                                ?.takeIf { it.isNotBlank() }
                                                ?.let { createdAt ->
                                                    Text(
                                                        createdAt,
                                                        color = CookitMuted,
                                                        fontSize = 10.sp,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                }
                                        }
                                    }

                                    if (isOrder) {
                                        Spacer(Modifier.width(8.dp))

                                        Icon(
                                            Icons.Default.ChevronRight,
                                            contentDescription = "Ouvrir la commande",
                                            tint = CookitMuted
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                HorizontalDivider(
                    color = CookitLine
                )

                Text(
                    "Synchronisation automatique toutes les 8 secondes",
                    color = CookitMuted,
                    fontSize = 10.sp
                )
            }
        }
    }
}

@Composable
private fun LoginScreen(
    loading: Boolean,
    error: String?,
    onLogin: (String, String) -> Unit
) {
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }

    Box(
        modifier = Modifier.fillMaxSize().background(CookitCanvas),
        contentAlignment = Alignment.Center
    ) {
        Card(
            modifier = Modifier.widthIn(max = 460.dp).padding(24.dp),
            shape = RoundedCornerShape(28.dp),
            colors = CardDefaults.cardColors(containerColor = CookitSurface)
        ) {
            Column(Modifier.padding(30.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Surface(
                        modifier = Modifier.size(54.dp),
                        shape = RoundedCornerShape(18.dp),
                        color = CookitSurfaceRaised,
                        border = BorderStroke(1.dp, CookitLine)
                    ) {
                        Image(
                            painter = painterResource(be.cookit.pos.android.R.drawable.cookit_logo_mark),
                            contentDescription = "Cookit",
                            modifier = Modifier.fillMaxSize().padding(6.dp),
                            contentScale = ContentScale.Fit
                        )
                    }
                    Spacer(Modifier.width(14.dp))
                    Column {
                        Text("Cookit POS", fontSize = 26.sp, fontWeight = FontWeight.Black)
                    }
                }
                HorizontalDivider(color = CookitLine)
                OutlinedTextField(
                    value = email,
                    onValueChange = { email = it },
                    label = { Text("E-mail Cookit") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    enabled = !loading
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("Mot de passe") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    enabled = !loading
                )
                if (!error.isNullOrBlank()) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.errorContainer
                    ) {
                        Text(
                            error,
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            fontSize = 12.sp
                        )
                    }
                }
                Button(
                    onClick = { onLogin(email, password) },
                    modifier = Modifier.fillMaxWidth().height(54.dp),
                    shape = RoundedCornerShape(16.dp),
                    enabled = !loading
                ) {
                    if (loading) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = Color.White)
                        Spacer(Modifier.width(10.dp))
                    }
                    Text(if (loading) "Connexion…" else "Se connecter à Cookit", fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
private fun SideNavigation(screen: Screen, state: PosUiState, t: UiStrings, onSelect: (Screen) -> Unit) {
    val screens = allowedTabletScreens(state)
    val settings = Screen.SETTINGS
    val mainScreens = screens.filterNot { it == settings }

    Surface(
        modifier = Modifier.width(78.dp).fillMaxHeight(),
        color = CookitSidebar
    ) {
        Column(
            modifier = Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Surface(
                modifier = Modifier.size(44.dp),
                shape = RoundedCornerShape(14.dp),
                color = CookitSurfaceRaised,
                border = BorderStroke(1.dp, CookitLine)
            ) {
                Image(
                    painter = painterResource(be.cookit.pos.android.R.drawable.cookit_logo_mark),
                    contentDescription = "Cookit",
                    modifier = Modifier.fillMaxSize().padding(5.dp),
                    contentScale = ContentScale.Fit
                )
            }

            Spacer(Modifier.height(10.dp))

            mainScreens.forEach { item ->
                SideNavigationItem(
                    item = item,
                    selected = item == screen,
                    label = screenLabel(item, t),
                    onClick = { onSelect(item) }
                )
            }

            Spacer(Modifier.weight(1f))

            if (settings in screens) {
                SideNavigationItem(
                    item = settings,
                    selected = settings == screen,
                    label = screenLabel(settings, t),
                    onClick = { onSelect(settings) }
                )
            }
        }
    }
}

@Composable
private fun SideNavigationItem(
    item: Screen,
    selected: Boolean,
    label: String,
    onClick: () -> Unit
) {
    Column(
        modifier = Modifier
            .padding(horizontal = 6.dp, vertical = 2.dp)
            .clip(RoundedCornerShape(13.dp))
            .background(if (selected) CookitSoftAccent else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(vertical = 7.dp)
            .fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            iconFor(item),
            contentDescription = label,
            tint = if (selected) CookitAccent else Color(0xFFD1D7DD),
            modifier = Modifier.size(21.dp)
        )
        Spacer(Modifier.height(2.dp))
        Text(
            label,
            color = if (selected) CookitInk else CookitMuted,
            fontSize = 9.sp,
            maxLines = 1
        )
    }
}

private fun iconFor(screen: Screen) = when (screen) {
    Screen.DASHBOARD -> Icons.Default.Home
    Screen.POS -> Icons.Default.PointOfSale
    Screen.ORDERS -> Icons.Default.ReceiptLong
    Screen.KDS -> Icons.Default.SoupKitchen
    Screen.DELIVERY -> Icons.Default.DeliveryDining
    Screen.CASH -> Icons.Default.AccountBalanceWallet
    Screen.FISCALITY -> Icons.Default.Security
    Screen.SETTINGS -> Icons.Default.Settings
}

@Composable
private fun TopBar(
    state: PosUiState,
    t: UiStrings,
    onNotifications: () -> Unit,
    compact: Boolean = false
) {
    Surface(modifier = Modifier.statusBarsPadding(), color = CookitSidebar, contentColor = CookitInk, shadowElevation = 0.dp) {
        Row(
            modifier = Modifier.fillMaxWidth().height(if (compact) 60.dp else 64.dp).padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            RestaurantBrandMark(
                logoUrl = state.user.restaurantLogoUrl,
                restaurantName = state.user.restaurant,
                compact = compact
            )
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    state.user.restaurant,
                    fontWeight = FontWeight.ExtraBold,
                    fontSize = if (compact) 16.sp else 18.sp,
                    color = CookitInk
                )
                Text(
                    "${state.user.branch} • ${state.user.role.name.lowercase().replaceFirstChar { it.uppercase() }}${if (state.demoMode) " • Démo" else ""}",
                    color = CookitMuted,
                    fontSize = 11.sp
                )
            }
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = if (state.online) CookitSoftGreen else MaterialTheme.colorScheme.errorContainer
            ) {
                Row(
                    Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        Modifier.size(8.dp).clip(RoundedCornerShape(8.dp))
                            .background(if (state.online) CookitGreen else MaterialTheme.colorScheme.error)
                    )
                    Spacer(Modifier.width(7.dp))
                    Text(
                        if (state.online) t.online else t.offline,
                        color = if (state.online) CookitGreen else MaterialTheme.colorScheme.error,
                        fontWeight = FontWeight.Bold,
                        fontSize = 11.sp
                    )
                }
            }
            Spacer(Modifier.width(if (compact) 4.dp else 10.dp))
            IconButton(onClick = onNotifications) {
                BadgedBox(
                    badge = {
                        if (state.notificationsUnread > 0) {
                            Badge {
                                Text(
                                    if (state.notificationsUnread > 99) {
                                        "99+"
                                    } else {
                                        state.notificationsUnread.toString()
                                    }
                                )
                            }
                        }
                    }
                ) {
                    Icon(
                        Icons.Default.Notifications,
                        contentDescription = "Notifications"
                    )
                }
            }

            if (!compact) {
                Surface(
                    modifier = Modifier.size(38.dp),
                    shape = RoundedCornerShape(12.dp),
                    color = CookitSoftOrange
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            state.user.name.split(' ').mapNotNull { it.firstOrNull()?.toString() }.take(2).joinToString("").ifBlank { "C" },
                            color = CookitOrange,
                            fontWeight = FontWeight.Black
                        )
                    }
                }
            }
        }
    }
}


@Composable
private fun RestaurantBrandMark(
    logoUrl: String?,
    restaurantName: String,
    compact: Boolean
) {
    val bitmap by produceState<androidx.compose.ui.graphics.ImageBitmap?>(initialValue = null, logoUrl) {
        value = loadRemoteBitmap(logoUrl)
    }

    Surface(
        modifier = Modifier.size(if (compact) 36.dp else 40.dp),
        shape = RoundedCornerShape(12.dp),
        color = if (bitmap == null) CookitSoftOrange else CookitSurfaceRaised,
        border = BorderStroke(1.dp, CookitLine)
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap!!,
                contentDescription = restaurantName,
                modifier = Modifier.fillMaxSize().padding(4.dp),
                contentScale = ContentScale.Fit
            )
        } else {
            Box(contentAlignment = Alignment.Center) {
                Text(
                    restaurantName.trim().firstOrNull()?.uppercase() ?: "R",
                    color = CookitOrange,
                    fontWeight = FontWeight.Black,
                    fontSize = if (compact) 16.sp else 18.sp
                )
            }
        }
    }
}

@Composable
private fun ScreenContent(
    screen: Screen,
    state: PosUiState,
    vm: CookitPosViewModel,
    t: UiStrings,
    onNavigate: (Screen) -> Unit
) {
    when (screen) {
        Screen.POS -> PosScreen(
            state = state,
            vm = vm,
            t = t,
            categories = state.categories,
            products = state.products,
            inboundCount = state.unreadInbound,
            inboundOrders = state.orders.filter { it.unread },
            onReadInbound = vm::markInboundRead
        )
        Screen.ORDERS -> OrdersScreen(
            state = state,
            onOpen = vm::openOrderForPos,
            onHistory = vm::openOrderHistory,
            onCreateKot = vm::createKotForOrder,
            onCancelOrder = vm::openOrderCancel,
            t = t
        )
        Screen.CASH -> CashScreen(state, vm, t)
        Screen.DASHBOARD -> DashboardScreen(state, vm, t)
        Screen.KDS -> KdsScreen(state, t, vm::advanceKitchenTicket)
        Screen.DELIVERY -> DeliveryScreen(state, vm, t)
        Screen.FISCALITY -> FiscalityScreen(state, vm)
        Screen.SETTINGS -> SettingsScreen(
            state,
            vm,
            t,
            onRefresh = vm::refresh,
            onLogout = vm::logout,
            onOpenFiscality = { onNavigate(Screen.FISCALITY) }
        )
    }
}

@Composable
private fun InboundBanner(count: Int, orders: List<PosOrder>, onRead: () -> Unit) {
    if (count <= 0) return
    val preview = orders.take(2).joinToString(" • ") { "${it.channel} ${it.code}" }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = CookitSurfaceRaised,
        border = BorderStroke(1.dp, CookitOrange.copy(alpha = 0.55f))
    ) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Surface(shape = RoundedCornerShape(12.dp), color = CookitOrange) {
                Icon(Icons.Default.NotificationsActive, null, tint = Color.White, modifier = Modifier.padding(9.dp))
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    if (count == 1) "1 nouvelle commande" else "$count nouvelles commandes",
                    fontWeight = FontWeight.ExtraBold
                )
                Text(preview.ifBlank { "Nouvelle commande externe" }, color = CookitMuted, fontSize = 12.sp)
            }
            TextButton(onClick = onRead) { Text("Vu") }
        }
    }
}

@Composable
private fun PosScreen(
    state: PosUiState,
    vm: CookitPosViewModel,
    t: UiStrings,
    categories: List<Category>,
    products: List<Product>,
    inboundCount: Int,
    inboundOrders: List<PosOrder>,
    onReadInbound: () -> Unit
) {
    val initialCategory = categories.firstOrNull()?.id ?: 0L
    var selectedCategory by remember(categories) { mutableLongStateOf(initialCategory) }
    val cart = state.draftCart
    val orderType = state.draftOrderType
    val selectedTableId = state.draftTableId
    val config = LocalConfiguration.current
    val wide = config.screenWidthDp >= 900

    Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        InboundBanner(inboundCount, inboundOrders, onReadInbound)

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(state.openedOrderCode ?: t.newOrder, fontWeight = FontWeight.Black, fontSize = 22.sp, color = CookitInk)
            if (state.resumedRemoteOrderId != null || state.pendingRemoteOrderId != null) {
                Spacer(Modifier.width(10.dp))
                OutlinedButton(onClick = vm::startNewOrder, enabled = !state.orderLoadBusy) {
                    Icon(Icons.Default.Add, null)
                    Spacer(Modifier.width(6.dp))
                    Text(t.newOrder, fontWeight = FontWeight.Bold)
                }
            }
            Spacer(Modifier.weight(1f))
            OrderTypeChip(t.dineIn, orderType == OrderType.DINE_IN) { vm.setDraftOrderType(OrderType.DINE_IN) }
            OrderTypeChip(t.takeaway, orderType == OrderType.TAKEAWAY) { vm.setDraftOrderType(OrderType.TAKEAWAY) }
            OrderTypeChip(t.deliveryType, orderType == OrderType.DELIVERY) {
                vm.setDraftOrderType(OrderType.DELIVERY)
                vm.openDeliveryDetails()
            }
            if (state.deliveryDetailsOpen) {
                DeliveryOrderDialog(state = state, vm = vm, t = t)
            }
        }

        if (orderType == OrderType.DINE_IN && state.tables.isNotEmpty()) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(state.tables.filter { it.available || it.id == selectedTableId }) { table ->
                    FilterChip(
                        selected = selectedTableId == table.id,
                        onClick = { vm.selectDraftTable(table.id) },
                        label = { Text("${t.chooseTable} ${table.label}") }
                    )
                }
            }
        }

        if (state.checkoutMessage == "cash_required") {
            Text(t.openCashFirst, color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Bold)
        } else if (state.checkoutMessage == "table_required") {
            Text("${t.chooseTable}: ${t.selectionRequired}", color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Bold)
        }

        if (!state.checkoutError.isNullOrBlank() && !state.paymentSheetOpen) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.errorContainer
            ) {
                Text(
                    state.checkoutError,
                    modifier = Modifier.padding(12.dp),
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }

        state.openedOrderCode?.let { code ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Default.ReceiptLong, null, tint = CookitOrange)
                Spacer(Modifier.width(8.dp))
                Text("Commande $code", fontWeight = FontWeight.Black)
                Spacer(Modifier.width(10.dp))
                Text(
                    String.format(Locale.FRANCE, "%.2f €", state.resumedRemoteOrderTotal ?: cart.sumOf { it.total }),
                    color = CookitGreen,
                    fontWeight = FontWeight.Black
                )
                Spacer(Modifier.weight(1f))
                TextButton(onClick = vm::refreshOpenedOrder, enabled = !state.orderLoadBusy) {
                    Icon(Icons.Default.Refresh, null)
                    Spacer(Modifier.width(4.dp))
                    Text(t.refresh)
                }
                TextButton(onClick = vm::startNewOrder, enabled = !state.orderLoadBusy) {
                    Icon(Icons.Default.Add, null)
                    Spacer(Modifier.width(4.dp))
                    Text(t.newOrder)
                }
            }
        }
        if (wide) {
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ProductPane(
                    modifier = Modifier.weight(1.72f),
                    categories = categories,
                    products = products,
                    selectedCategory = selectedCategory,
                    onCategory = { selectedCategory = it },
                    onAdd = vm::addProduct,
                    t = t,
                    modifiersEnabled = state.certificationCapabilities.modifiers
                )
                CartPane(
                    modifier = Modifier.weight(0.86f),
                    cart = cart,
                    t = t,
                    busy = state.checkoutBusy || state.commercialBusy,
                    tableLabel = state.tables.firstOrNull { it.id == selectedTableId }?.label,
                    canonicalTotal = state.resumedRemoteOrderTotal,
                    commercialSnapshot = state.commercialSnapshot,
                    commercialEnabled = state.certificationCapabilities.commercialToolsAvailable,
                    locked = state.resumedRemoteOrderId != null,
                    onPlus = vm::incrementProduct,
                    onMinus = vm::decrementProduct,
                    onCommercialTools = vm::openCommercialTools,
                    onSendKitchen = vm::sendDraftToKitchen,
                    onBillingTools = vm::openBillingTools,
                    onCheckout = {
                        val billing = state.billingContext
                        if (billing != null && (billing.splitBills.isNotEmpty() || billing.groupOrders.size > 1)) vm.openBillingTools()
                        else vm.requestCheckout()
                    }
                )
            }
        } else {
            Box(Modifier.fillMaxSize()) {
                val showMobileCartBar = cart.isNotEmpty() || ((state.resumedRemoteOrderTotal ?: 0.0) > 0.0 && state.resumedRemoteOrderId != null)
                ProductPane(
                    modifier = Modifier.fillMaxSize().padding(bottom = if (!showMobileCartBar) 0.dp else 84.dp),
                    categories = categories,
                    products = products,
                    selectedCategory = selectedCategory,
                    onCategory = { selectedCategory = it },
                    onAdd = vm::addProduct,
                    t = t,
                    modifiersEnabled = state.certificationCapabilities.modifiers
                )
                if (showMobileCartBar) {
                    MobileCartBar(
                        modifier = Modifier.align(Alignment.BottomCenter),
                        cart = cart,
                        t = t,
                        busy = state.checkoutBusy || state.commercialBusy,
                        canonicalTotal = state.resumedRemoteOrderTotal,
                        commercialEnabled = state.certificationCapabilities.commercialToolsAvailable,
                        locked = state.resumedRemoteOrderId != null,
                        onCommercialTools = vm::openCommercialTools,
                        onSendKitchen = vm::sendDraftToKitchen,
                        onBillingTools = vm::openBillingTools,
                        onCheckout = {
                            val billing = state.billingContext
                            if (billing != null && (billing.splitBills.isNotEmpty() || billing.groupOrders.size > 1)) vm.openBillingTools()
                            else vm.requestCheckout()
                        }
                    )
                }
            }
        }
    }

    if (state.paymentSheetOpen) {
        PaymentMethodDialog(
            state = state,
            t = t,
            onDismiss = vm::dismissPaymentSheet,
            onConfirm = vm::confirmPayment
        )
    }

    if (state.modifierDialogOpen) {
        ModifierSelectionDialog(
            state = state,
            t = t,
            onDismiss = vm::dismissModifierDialog,
            onToggle = vm::toggleModifier,
            onConfirm = vm::confirmModifierSelection
        )
    }

    if (state.choiceDialogOpen) {
        ChoiceMenuSelectionDialog(
            state = state,
            t = t,
            onDismiss = vm::dismissChoiceMenuDialog,
            onToggle = vm::toggleChoiceMenuOption,
            onConfirm = vm::confirmChoiceMenuSelection
        )
    }

    if (state.commercialSheetOpen) {
        CommercialToolsDialog(
            state = state,
            vm = vm,
            t = t
        )
    }

    if (state.billingSheetOpen) {
        BillingToolsDialog(
            state = state,
            onDismiss = vm::dismissBillingTools,
            onSplitEqual = vm::splitBillEqual,
            onSplitCustom = vm::splitBillCustom,
            onSplitItems = vm::splitBillItems,
            onCancelSplit = vm::cancelSplitBill,
            onPaySplit = vm::paySplitBill,
            onMergeTables = vm::mergeBillingTables,
            onUnmergeTables = vm::unmergeBillingTables,
            onPayGroup = vm::payMergedGroup
        )
    }
}

@Composable
private fun PaymentMethodDialog(
    state: PosUiState,
    t: UiStrings,
    onDismiss: () -> Unit,
    onConfirm: (PosPaymentMethod, Double?) -> Unit
) {
    var selected by remember(state.paymentSheetOpen) { mutableStateOf(PosPaymentMethod.CASH) }
    val total = state.resumedRemoteOrderTotal?.takeIf {
        (state.resumedRemoteOrderId != null || state.pendingRemoteOrderId != null) && it > 0
    } ?: state.draftCart.sumOf { it.total }
    val roundedCashTotal = roundedCashTotalForUi(total)
    val cashRounding = kotlin.math.round((roundedCashTotal - total) * 100.0) / 100.0
    var tenderedText by remember(state.paymentSheetOpen, total) {
        mutableStateOf(String.format(Locale.US, "%.2f", roundedCashTotal))
    }
    val tendered = tenderedText.replace(',', '.').toDoubleOrNull()
    val change = if (selected == PosPaymentMethod.CASH && tendered != null) {
        (tendered - roundedCashTotal).coerceAtLeast(0.0)
    } else 0.0
    val cashValid = selected != PosPaymentMethod.CASH || ((tendered ?: 0.0) + 0.0001 >= roundedCashTotal)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(t.paymentTitle, fontWeight = FontWeight.Black) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(t.total, color = CookitMuted)
                    Spacer(Modifier.weight(1f))
                    Text(
                        String.format(Locale.FRANCE, "%.2f €", total),
                        fontSize = 24.sp,
                        fontWeight = FontWeight.Black,
                        color = CookitGreen
                    )
                }

                if (state.resumedRemoteOrderId != null || state.pendingRemoteOrderId != null) {
                    Surface(shape = RoundedCornerShape(12.dp), color = CookitSoftOrange) {
                        Text(
                            state.openedOrderCode?.let { "${t.pendingOrder} $it" } ?: t.pendingOrder,
                            Modifier.padding(10.dp),
                            color = CookitOrange,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                PaymentChoice(
                    selected = selected == PosPaymentMethod.CASH,
                    icon = Icons.Default.Payments,
                    title = t.cashPayment,
                    subtitle = t.cashPaymentHelp
                ) { selected = PosPaymentMethod.CASH }

                PaymentChoice(
                    selected = selected == PosPaymentMethod.CARD_TERMINAL,
                    icon = Icons.Default.CreditCard,
                    title = t.cardTerminalPayment,
                    subtitle = t.terminalHelp
                ) { selected = PosPaymentMethod.CARD_TERMINAL }

                if (selected == PosPaymentMethod.CASH) {
                    Row(Modifier.fillMaxWidth()) {
                        Text(t.cashRoundedTotal, color = CookitMuted)
                        Spacer(Modifier.weight(1f))
                        Text(
                            String.format(Locale.FRANCE, "%.2f €", roundedCashTotal),
                            fontWeight = FontWeight.Black
                        )
                    }
                    if (kotlin.math.abs(cashRounding) >= 0.005) {
                        Row(Modifier.fillMaxWidth()) {
                            Text(t.cashRounding, color = CookitMuted)
                            Spacer(Modifier.weight(1f))
                            Text(
                                String.format(Locale.FRANCE, "%+.2f €", cashRounding),
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                    OutlinedTextField(
                        value = tenderedText,
                        onValueChange = { tenderedText = it.filter { ch -> ch.isDigit() || ch == '.' || ch == ',' } },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(t.amountReceived) },
                        singleLine = true
                    )
                    Row(Modifier.fillMaxWidth()) {
                        Text(t.changeDue, color = CookitMuted)
                        Spacer(Modifier.weight(1f))
                        Text(
                            String.format(Locale.FRANCE, "%.2f €", change),
                            color = if (cashValid) CookitGreen else MaterialTheme.colorScheme.error,
                            fontWeight = FontWeight.Black
                        )
                    }
                } else {
                    Text(t.terminalConfirmHelp, color = CookitMuted, fontSize = 12.sp)
                }

                state.checkoutError?.let { error ->
                    val message = if (error == "total_updated") t.totalUpdated else error
                    Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.errorContainer) {
                        Text(
                            message,
                            Modifier.padding(10.dp),
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(selected, if (selected == PosPaymentMethod.CASH) tendered else null) },
                enabled = !state.checkoutBusy && cashValid
            ) {
                if (state.checkoutBusy) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Color.White)
                    Spacer(Modifier.width(8.dp))
                }
                Text(if (state.pendingRemoteOrderId != null || state.resumedRemoteOrderId != null) t.retryPayment else t.confirmPayment)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !state.checkoutBusy) { Text(t.cancel) }
        }
    )
}

@Composable
private fun PaymentChoice(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        color = if (selected) CookitSoftAccent else CookitSurface,
        border = BorderStroke(1.dp, if (selected) CookitAccent else CookitLine)
    ) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, tint = if (selected) CookitAccent else CookitMuted)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(title, fontWeight = FontWeight.ExtraBold)
                Text(subtitle, color = CookitMuted, fontSize = 12.sp)
            }
            if (selected) Icon(Icons.Default.CheckCircle, null, tint = CookitAccent)
        }
    }
}

@Composable
private fun BillingToolsDialog(
    state: PosUiState,
    onDismiss: () -> Unit,
    onSplitEqual: (Int) -> Unit,
    onSplitCustom: (List<Double>) -> Unit,
    onSplitItems: (Map<Long, Int>) -> Unit,
    onCancelSplit: () -> Unit,
    onPaySplit: (Long, PosPaymentMethod) -> Unit,
    onMergeTables: (List<Long>) -> Unit,
    onUnmergeTables: (List<Long>) -> Unit,
    onPayGroup: (PosPaymentMethod, Double?) -> Unit
) {
    val context = state.billingContext
    var equalParts by remember(context?.orderId) { mutableIntStateOf(2) }
    var customAmounts by remember(context?.orderId) { mutableStateOf("") }
    val selectedItems = remember(context?.orderId) { mutableStateMapOf<Long, Int>() }
    val selectedTables = remember(context?.orderId) { mutableStateMapOf<Long, Boolean>() }
    var groupMethod by remember(context?.orderId) { mutableStateOf(PosPaymentMethod.CASH) }
    var groupTenderedText by remember(context?.orderId, context?.groupAmountDue) {
        mutableStateOf(String.format(Locale.US, "%.2f", context?.groupAmountDue ?: 0.0))
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.9f)
                .fillMaxHeight(0.9f)
                .widthIn(max = 980.dp),
            shape = RoundedCornerShape(22.dp),
            color = CookitSurface,
            shadowElevation = 0.dp
        ) {
            Column(Modifier.fillMaxSize().padding(22.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.CallSplit, null, tint = CookitOrange)
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Text("Addition • Split & Merge", fontSize = 24.sp, fontWeight = FontWeight.Black)
                        context?.let {
                            Text(
                                "Commande #${it.orderNumber} • ${String.format(Locale.FRANCE, "%.2f €", it.amountDue)} restant",
                                color = CookitMuted,
                                fontSize = 12.sp
                            )
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    IconButton(onClick = onDismiss, enabled = !state.billingBusy) {
                        Icon(Icons.Default.Close, contentDescription = null)
                    }
                }

                HorizontalDivider(Modifier.padding(vertical = 12.dp), color = CookitLine)

                if (state.billingBusy && context == null) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                    return@Column
                }

                state.billingError?.let { error ->
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.errorContainer
                    ) {
                        Text(
                            error,
                            Modifier.padding(12.dp),
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                }

                if (context == null) {
                    Text("Données d’addition indisponibles.", color = CookitMuted)
                    return@Column
                }

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        BillingMetric("Total", context.total, Modifier.weight(1f))
                        BillingMetric("Déjà payé", context.amountPaid, Modifier.weight(1f))
                        BillingMetric("Reste dû", context.amountDue, Modifier.weight(1f), emphasize = true)
                        if (context.groupOrders.size > 1) {
                            BillingMetric("Groupe", context.groupAmountDue, Modifier.weight(1f), emphasize = true)
                        }
                    }

                    if (context.splitBills.isNotEmpty()) {
                        BillingSection("Parts existantes") {
                            context.splitBills.forEach { bill ->
                                Surface(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(14.dp),
                                    color = CookitCanvas,
                                    border = BorderStroke(1.dp, CookitLine)
                                ) {
                                    Row(
                                        Modifier.padding(12.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(Modifier.weight(1f)) {
                                            Text(bill.label, fontWeight = FontWeight.Bold)
                                            Text(
                                                "${String.format(Locale.FRANCE, "%.2f €", bill.amountDue)} restant • ${bill.status}",
                                                color = CookitMuted,
                                                fontSize = 12.sp
                                            )
                                        }
                                        if (bill.amountDue > 0.0001) {
                                            OutlinedButton(
                                                onClick = { onPaySplit(bill.id, PosPaymentMethod.CASH) },
                                                enabled = !state.billingBusy
                                            ) { Text("Espèces") }
                                            Spacer(Modifier.width(6.dp))
                                            Button(
                                                onClick = { onPaySplit(bill.id, PosPaymentMethod.CARD_TERMINAL) },
                                                enabled = !state.billingBusy
                                            ) { Text("Carte") }
                                        } else {
                                            Text("PAYÉ", color = CookitGreen, fontWeight = FontWeight.Black)
                                        }
                                    }
                                }
                            }
                            OutlinedButton(
                                onClick = onCancelSplit,
                                enabled = !state.billingBusy,
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)
                            ) {
                                Icon(Icons.Default.Undo, null)
                                Spacer(Modifier.width(6.dp))
                                Text("Annuler la division")
                            }
                        }
                    }

                    if (context.capabilities.splitEqual) {
                        BillingSection("Division égale") {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                FilledTonalIconButton(
                                    onClick = { equalParts = (equalParts - 1).coerceAtLeast(2) },
                                    enabled = !state.billingBusy
                                ) { Icon(Icons.Default.Remove, null) }
                                Text(
                                    "$equalParts parts",
                                    modifier = Modifier.padding(horizontal = 18.dp),
                                    fontWeight = FontWeight.Black,
                                    fontSize = 18.sp
                                )
                                FilledTonalIconButton(
                                    onClick = { equalParts = (equalParts + 1).coerceAtMost(20) },
                                    enabled = !state.billingBusy
                                ) { Icon(Icons.Default.Add, null) }
                                Spacer(Modifier.weight(1f))
                                Button(
                                    onClick = { onSplitEqual(equalParts) },
                                    enabled = !state.billingBusy
                                ) {
                                    Text("Diviser")
                                }
                            }
                        }
                    }

                    if (context.capabilities.splitCustom) {
                        BillingSection("Division par montants") {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                OutlinedTextField(
                                    value = customAmounts,
                                    onValueChange = { customAmounts = it },
                                    modifier = Modifier.weight(1f),
                                    label = { Text("Montants séparés par virgule") },
                                    placeholder = { Text("20, 20, 25") },
                                    singleLine = true
                                )
                                Spacer(Modifier.width(10.dp))
                                Button(
                                    onClick = {
                                        onSplitCustom(parseSplitAmounts(customAmounts))
                                    },
                                    enabled = !state.billingBusy
                                ) { Text("Créer les parts") }
                            }
                        }
                    }

                    if (context.capabilities.splitItems && context.items.isNotEmpty()) {
                        BillingSection("Division par articles") {
                            context.items.forEach { line ->
                                val selectedQty = selectedItems[line.orderItemId] ?: 0
                                Row(
                                    Modifier.fillMaxWidth().padding(vertical = 3.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Checkbox(
                                        checked = selectedQty > 0,
                                        onCheckedChange = { checked ->
                                            if (checked) selectedItems[line.orderItemId] = line.quantity
                                            else selectedItems.remove(line.orderItemId)
                                        },
                                        enabled = !state.billingBusy
                                    )
                                    Column(Modifier.weight(1f)) {
                                        Text(line.name, fontWeight = FontWeight.Bold)
                                        Text(
                                            "${line.quantity} × ${String.format(Locale.FRANCE, "%.2f €", line.unitPrice)}",
                                            color = CookitMuted,
                                            fontSize = 11.sp
                                        )
                                    }
                                    if (selectedQty > 0 && line.quantity > 1) {
                                        FilledTonalIconButton(
                                            onClick = {
                                                val next = selectedQty - 1
                                                if (next <= 0) selectedItems.remove(line.orderItemId)
                                                else selectedItems[line.orderItemId] = next
                                            },
                                            enabled = !state.billingBusy
                                        ) { Icon(Icons.Default.Remove, null) }
                                        Text("$selectedQty", Modifier.padding(horizontal = 6.dp), fontWeight = FontWeight.Black)
                                        FilledTonalIconButton(
                                            onClick = { selectedItems[line.orderItemId] = (selectedQty + 1).coerceAtMost(line.quantity) },
                                            enabled = !state.billingBusy
                                        ) { Icon(Icons.Default.Add, null) }
                                    }
                                }
                            }
                            Button(
                                onClick = { onSplitItems(selectedItems.toMap()) },
                                enabled = !state.billingBusy && selectedItems.isNotEmpty()
                            ) {
                                Icon(Icons.Default.Restaurant, null)
                                Spacer(Modifier.width(6.dp))
                                Text("Créer une part avec la sélection")
                            }
                        }
                    }

                    if (context.capabilities.mergeTables && context.tableId != null) {
                        BillingSection("Fusion de tables") {
                            if (context.sessionTables.size > 1) {
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    context.sessionTables.forEach { table ->
                                        AssistChip(
                                            onClick = {},
                                            label = { Text(table.label) },
                                            leadingIcon = { Icon(Icons.Default.TableRestaurant, null, Modifier.size(16.dp)) }
                                        )
                                    }
                                }
                                OutlinedButton(
                                    onClick = {
                                        val remove = context.sessionTables
                                            .filter { it.id != context.tableId }
                                            .map { it.id }
                                        onUnmergeTables(remove)
                                    },
                                    enabled = !state.billingBusy
                                ) {
                                    Icon(Icons.Default.CallSplit, null)
                                    Spacer(Modifier.width(6.dp))
                                    Text("Dissocier les tables")
                                }
                            }

                            context.mergeCandidates
                                .filter { !it.alreadyMerged }
                                .forEach { candidate ->
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Checkbox(
                                            checked = selectedTables[candidate.tableId] == true,
                                            onCheckedChange = { checked -> selectedTables[candidate.tableId] = checked },
                                            enabled = !state.billingBusy
                                        )
                                        Column(Modifier.weight(1f)) {
                                            Text(candidate.label, fontWeight = FontWeight.Bold)
                                            Text(
                                                "${candidate.orderIds.size} commande(s) • ${String.format(Locale.FRANCE, "%.2f €", candidate.amountDue)} restant",
                                                color = CookitMuted,
                                                fontSize = 11.sp
                                            )
                                        }
                                    }
                                }

                            Button(
                                onClick = {
                                    onMergeTables(
                                        selectedTables.filterValues { it }.keys.toList()
                                    )
                                },
                                enabled = !state.billingBusy && selectedTables.any { it.value }
                            ) {
                                Icon(Icons.Default.MergeType, null)
                                Spacer(Modifier.width(6.dp))
                                Text("Fusionner les tables sélectionnées")
                            }
                        }
                    }

                    if (context.groupOrders.size > 1 && context.groupAmountDue > 0.0001) {
                        BillingSection("Paiement groupé") {
                            context.groupOrders.forEach { row ->
                                Row(Modifier.fillMaxWidth()) {
                                    Text(
                                        listOfNotNull(row.tableLabel, "#${row.orderNumber}").joinToString(" • "),
                                        modifier = Modifier.weight(1f),
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(String.format(Locale.FRANCE, "%.2f €", row.amountDue))
                                }
                            }
                            HorizontalDivider(color = CookitLine)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                FilterChip(
                                    selected = groupMethod == PosPaymentMethod.CASH,
                                    onClick = { groupMethod = PosPaymentMethod.CASH },
                                    label = { Text("Espèces") },
                                    leadingIcon = { Icon(Icons.Default.Payments, null) }
                                )
                                Spacer(Modifier.width(8.dp))
                                FilterChip(
                                    selected = groupMethod == PosPaymentMethod.CARD_TERMINAL,
                                    onClick = { groupMethod = PosPaymentMethod.CARD_TERMINAL },
                                    label = { Text("Carte / terminal") },
                                    leadingIcon = { Icon(Icons.Default.CreditCard, null) }
                                )
                            }
                            if (groupMethod == PosPaymentMethod.CASH) {
                                OutlinedTextField(
                                    value = groupTenderedText,
                                    onValueChange = { groupTenderedText = it.filter { ch -> ch.isDigit() || ch == '.' || ch == ',' } },
                                    label = { Text("Montant reçu") },
                                    singleLine = true
                                )
                                val tendered = groupTenderedText.replace(',', '.').toDoubleOrNull() ?: 0.0
                                Text(
                                    "Monnaie : ${String.format(Locale.FRANCE, "%.2f €", (tendered - context.groupAmountDue).coerceAtLeast(0.0))}",
                                    fontWeight = FontWeight.Bold,
                                    color = CookitGreen
                                )
                            }
                            Button(
                                onClick = {
                                    val tendered = if (groupMethod == PosPaymentMethod.CASH) {
                                        groupTenderedText.replace(',', '.').toDoubleOrNull()
                                    } else null
                                    onPayGroup(groupMethod, tendered)
                                },
                                enabled = !state.billingBusy
                            ) {
                                Icon(Icons.Default.Payments, null)
                                Spacer(Modifier.width(6.dp))
                                Text("Encaisser le groupe • ${String.format(Locale.FRANCE, "%.2f €", context.groupAmountDue)}")
                            }
                        }
                    }
                }

                if (state.billingBusy) {
                    LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 10.dp))
                }
            }
        }
    }
}

@Composable
private fun BillingMetric(label: String, amount: Double, modifier: Modifier = Modifier, emphasize: Boolean = false) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(14.dp),
        color = if (emphasize) CookitSoftOrange else CookitCanvas
    ) {
        Column(Modifier.padding(12.dp)) {
            Text(label, color = CookitMuted, fontSize = 11.sp)
            Text(
                String.format(Locale.FRANCE, "%.2f €", amount),
                fontWeight = FontWeight.Black,
                fontSize = 18.sp,
                color = if (emphasize) CookitOrange else CookitInk
            )
        }
    }
}

@Composable
private fun BillingSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = CookitSurfaceRaised,
        border = BorderStroke(1.dp, CookitLine)
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, fontSize = 17.sp, fontWeight = FontWeight.Black)
            this.content()
        }
    }
}

@Composable
private fun MobileCartBar(
    modifier: Modifier,
    cart: List<CartLine>,
    t: UiStrings,
    busy: Boolean,
    canonicalTotal: Double? = null,
    commercialEnabled: Boolean = false,
    locked: Boolean = false,
    onCommercialTools: () -> Unit,
    onSendKitchen: () -> Unit,
    onBillingTools: () -> Unit,
    onCheckout: () -> Unit
) {
    val lineTotal = cart.sumOf { it.total }
    val total = canonicalTotal?.takeIf { it >= 0.0 } ?: lineTotal
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = CookitSurface,
        shadowElevation = 0.dp,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, CookitLine)
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text("${cart.sumOf { it.quantity }} articles", color = CookitMuted, fontSize = 12.sp)
                Text(String.format(Locale.FRANCE, "%.2f €", total), fontSize = 18.sp, fontWeight = FontWeight.Black)
            }
            if (commercialEnabled) {
                FilledTonalIconButton(
                    onClick = onCommercialTools,
                    enabled = !busy
                ) {
                    Icon(Icons.Default.LocalOffer, contentDescription = t.commercialTools)
                }
                Spacer(Modifier.width(8.dp))
            }
            if (!locked) {
                OutlinedButton(onClick = onSendKitchen, enabled = !busy && cart.isNotEmpty(), shape = RoundedCornerShape(14.dp)) {
                    Icon(Icons.Default.SoupKitchen, null)
                    Spacer(Modifier.width(6.dp))
                    Text("KOT", fontWeight = FontWeight.Black)
                }
                Spacer(Modifier.width(8.dp))
            } else {
                OutlinedButton(onClick = onBillingTools, enabled = !busy, shape = RoundedCornerShape(14.dp)) {
                    Icon(Icons.Default.CallSplit, null)
                    Spacer(Modifier.width(6.dp))
                    Text("Split / Merge", fontWeight = FontWeight.Black)
                }
                Spacer(Modifier.width(8.dp))
            }
            Button(onClick = onCheckout, enabled = !busy && (cart.isNotEmpty() || total > 0), shape = RoundedCornerShape(14.dp)) {
                if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Color.White)
                else Icon(Icons.Default.Payments, null)
                Spacer(Modifier.width(8.dp))
                Text(t.checkout, fontWeight = FontWeight.Black)
            }
        }
    }
}

@Composable
private fun OrderTypeChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Surface(
        modifier = Modifier.clickable(onClick = onClick),
        shape = RoundedCornerShape(11.dp),
        color = if (selected) CookitSoftAccent else CookitSurface,
        border = BorderStroke(1.dp, if (selected) CookitAccent else CookitLine)
    ) {
        Text(
            label,
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp),
            color = if (selected) CookitAccent else CookitMuted,
            fontWeight = FontWeight.Bold,
            fontSize = 11.sp
        )
    }
}

@Composable
private fun ProductPane(
    modifier: Modifier,
    categories: List<Category>,
    products: List<Product>,
    selectedCategory: Long,
    onCategory: (Long) -> Unit,
    onAdd: (Product) -> Unit,
    t: UiStrings,
    modifiersEnabled: Boolean
) {
    Column(modifier) {
        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(categories) { category ->
                FilterChip(
                    selected = category.id == selectedCategory,
                    onClick = { onCategory(category.id) },
                    label = { Text("${category.emoji} ${category.name}", fontSize = 11.sp, fontWeight = FontWeight.SemiBold) },
                    shape = RoundedCornerShape(11.dp),
                    colors = FilterChipDefaults.filterChipColors(
                        containerColor = CookitSurface,
                        labelColor = CookitMuted,
                        selectedContainerColor = CookitSoftAccent,
                        selectedLabelColor = CookitAccent
                    )
                )
            }
        }
        Spacer(Modifier.height(9.dp))

        val visibleProducts = products.filter {
            selectedCategory == 0L || it.categoryId == selectedCategory
        }
        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = 160.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(bottom = 22.dp)
        ) {
            items(visibleProducts, key = { it.id }) { product ->
                ProductCard(
                    product = product,
                    onAdd = onAdd,
                    t = t,
                    modifiersEnabled = modifiersEnabled
                )
            }
        }
    }
}

@Composable
private fun ProductCard(
    product: Product,
    onAdd: (Product) -> Unit,
    t: UiStrings,
    modifiersEnabled: Boolean
) {
    val isChoiceMenu =
        product.requiresConfiguration &&
            product.commercialType.equals(
                "COMPOSITE_MENU",
                ignoreCase = true
            ) &&
            product.compositionType.equals(
                "CHOICE_MENU",
                ignoreCase = true
            )

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .height(206.dp)
            .clickable { onAdd(product) },
        shape = RoundedCornerShape(15.dp),
        colors = CardDefaults.cardColors(containerColor = CookitSurface),
        border = BorderStroke(1.dp, CookitLine)
    ) {
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxWidth().height(126.dp)) {
                ProductImage(
                    product = product,
                    modifier = Modifier.fillMaxSize()
                )
                Surface(
                    modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
                    shape = RoundedCornerShape(30.dp),
                    color = CookitAccent
                ) {
                    Icon(
                        Icons.Default.Add,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.padding(6.dp).size(16.dp)
                    )
                }
                if (
                    isChoiceMenu ||
                    (modifiersEnabled && product.hasModifiers)
                ) {
                    Surface(
                        modifier = Modifier.align(Alignment.BottomStart).padding(8.dp),
                        shape = RoundedCornerShape(999.dp),
                        color = CookitSurfaceRaised.copy(alpha = 0.96f),
                        border = BorderStroke(1.dp, CookitLine)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Default.Tune, null, tint = CookitAccent, modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(t.optionsAvailable, fontWeight = FontWeight.Bold, fontSize = 10.sp)
                        }
                    }
                }
            }
            Column(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 12.dp, vertical = 8.dp)) {
                Text(
                    product.name,
                    fontWeight = FontWeight.ExtraBold,
                    fontSize = 15.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.weight(1f))
                Text(
                    String.format(Locale.FRANCE, "%.2f €", product.price),
                    color = CookitInk,
                    fontWeight = FontWeight.Black,
                    fontSize = 17.sp
                )
            }
        }
    }
}

private suspend fun loadRemoteBitmap(url: String?): androidx.compose.ui.graphics.ImageBitmap? {
    if (url.isNullOrBlank()) return null
    return withContext(Dispatchers.IO) {
        runCatching {
            val connection = URL(url).openConnection().apply {
                connectTimeout = 5000
                readTimeout = 8000
                setRequestProperty("User-Agent", "CookitPOS-Android")
            }
            connection.getInputStream().use { BitmapFactory.decodeStream(it)?.asImageBitmap() }
        }.getOrNull()
    }
}

@Composable
private fun ProductImage(product: Product, modifier: Modifier = Modifier.size(62.dp)) {
    val bitmap by produceState<androidx.compose.ui.graphics.ImageBitmap?>(initialValue = null, product.imageUrl) {
        value = loadRemoteBitmap(product.imageUrl)
    }

    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(0.dp),
        color = CookitCanvas
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap!!,
                contentDescription = product.name,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop
            )
        } else {
            Box(contentAlignment = Alignment.Center) { Text(product.emoji, fontSize = 26.sp) }
        }
    }
}

@Composable
private fun ChoiceMenuSelectionDialog(
    state: PosUiState,
    t: UiStrings,
    onDismiss: () -> Unit,
    onToggle: (Long, Long) -> Unit,
    onConfirm: () -> Unit
) {
    val product = state.choiceProduct ?: return
    val composition = product.composition
    val groups = composition?.groups.orEmpty()

    val selectedDelta = groups.sumOf { group ->
        val selectedIds =
            state.selectedChoiceOptionIds[
                group.id
            ].orEmpty()

        group.options
            .filter { it.id in selectedIds }
            .sumOf { it.priceDelta }
    }

    val configuredTotal =
        product.price + selectedDelta

    val validSelection =
        composition != null &&
            composition.isActive &&
            groups.isNotEmpty() &&
            groups.all { group ->
                val selectedIds =
                    state.selectedChoiceOptionIds[
                        group.id
                    ].orEmpty()

                val validIds =
                    selectedIds.filter { optionId ->
                        group.options.any { option ->
                            option.id == optionId &&
                                option.available
                        }
                    }

                validIds.size == selectedIds.size &&
                    validIds.size >= group.minSelect &&
                    validIds.size <= group.maxSelect
            }

    Dialog(
        onDismissRequest = onDismiss,
        properties =
            DialogProperties(
                usePlatformDefaultWidth = false
            )
    ) {
        Card(
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .widthIn(max = 680.dp),
            shape = RoundedCornerShape(26.dp),
            colors =
                CardDefaults.cardColors(
                    containerColor = CookitSurface
                )
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                verticalArrangement =
                    Arrangement.spacedBy(14.dp)
            ) {
                Row(
                    verticalAlignment =
                        Alignment.CenterVertically
                ) {
                    Column(
                        Modifier.weight(1f)
                    ) {
                        Text(
                            t.chooseOptions,
                            fontSize = 22.sp,
                            fontWeight =
                                FontWeight.Black
                        )
                        Text(
                            product.name,
                            color = CookitMuted,
                            fontWeight =
                                FontWeight.SemiBold
                        )
                    }

                    IconButton(
                        onClick = onDismiss
                    ) {
                        Icon(
                            Icons.Default.Close,
                            contentDescription = null
                        )
                    }
                }

                if (
                    composition == null ||
                    !composition.isActive ||
                    groups.isEmpty()
                ) {
                    Text(
                        t.optionsLoadFailed,
                        color =
                            MaterialTheme
                                .colorScheme
                                .error,
                        fontWeight =
                            FontWeight.SemiBold
                    )
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 500.dp)
                            .verticalScroll(
                                rememberScrollState()
                            ),
                        verticalArrangement =
                            Arrangement.spacedBy(18.dp)
                    ) {
                        groups.forEach { group ->
                            val selectedIds =
                                state
                                    .selectedChoiceOptionIds[
                                        group.id
                                    ]
                                    .orEmpty()

                            Column(
                                verticalArrangement =
                                    Arrangement.spacedBy(
                                        8.dp
                                    )
                            ) {
                                Row(
                                    modifier =
                                        Modifier.fillMaxWidth(),
                                    verticalAlignment =
                                        Alignment.CenterVertically
                                ) {
                                    Text(
                                        group.name,
                                        fontWeight =
                                            FontWeight.Black,
                                        fontSize = 16.sp,
                                        modifier =
                                            Modifier.weight(1f)
                                    )

                                    Surface(
                                        shape =
                                            RoundedCornerShape(
                                                999.dp
                                            ),
                                        color =
                                            if (
                                                selectedIds.size >=
                                                group.minSelect &&
                                                selectedIds.size <=
                                                group.maxSelect
                                            ) {
                                                CookitSoftAccent
                                            } else {
                                                CookitSoftOrange
                                            }
                                    ) {
                                        Text(
                                            "${selectedIds.size}/${group.maxSelect}",
                                            modifier =
                                                Modifier.padding(
                                                    horizontal =
                                                        8.dp,
                                                    vertical =
                                                        3.dp
                                                ),
                                            color =
                                                if (
                                                    selectedIds.size >=
                                                    group.minSelect &&
                                                    selectedIds.size <=
                                                    group.maxSelect
                                                ) {
                                                    CookitAccent
                                                } else {
                                                    CookitOrange
                                                },
                                            fontWeight =
                                                FontWeight.Bold,
                                            fontSize = 11.sp
                                        )
                                    }

                                    if (
                                        group.minSelect > 0
                                    ) {
                                        Spacer(
                                            Modifier.width(6.dp)
                                        )
                                        Surface(
                                            shape =
                                                RoundedCornerShape(
                                                    999.dp
                                                ),
                                            color =
                                                CookitSoftOrange
                                        ) {
                                            Text(
                                                t.requiredOption,
                                                modifier =
                                                    Modifier.padding(
                                                        horizontal =
                                                            8.dp,
                                                        vertical =
                                                            3.dp
                                                    ),
                                                color =
                                                    CookitOrange,
                                                fontWeight =
                                                    FontWeight.Bold,
                                                fontSize = 11.sp
                                            )
                                        }
                                    }
                                }

                                group.options.forEach {
                                    option ->

                                    val selected =
                                        option.id in
                                            selectedIds

                                    val capacityAvailable =
                                        group.maxSelect == 1 ||
                                            selected ||
                                            selectedIds.size <
                                                group.maxSelect

                                    val enabled =
                                        option.available &&
                                            capacityAvailable

                                    Surface(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable(
                                                enabled =
                                                    enabled
                                            ) {
                                                onToggle(
                                                    group.id,
                                                    option.id
                                                )
                                            },
                                        shape =
                                            RoundedCornerShape(
                                                15.dp
                                            ),
                                        color =
                                            if (selected) {
                                                CookitSoftOrange
                                            } else {
                                                CookitCanvas
                                            },
                                        border =
                                            BorderStroke(
                                                1.dp,
                                                if (selected) {
                                                    CookitOrange
                                                } else {
                                                    CookitLine
                                                }
                                            )
                                    ) {
                                        Row(
                                            modifier =
                                                Modifier.padding(
                                                    horizontal =
                                                        12.dp,
                                                    vertical =
                                                        10.dp
                                                ),
                                            verticalAlignment =
                                                Alignment
                                                    .CenterVertically
                                        ) {
                                            if (
                                                group.maxSelect ==
                                                1
                                            ) {
                                                RadioButton(
                                                    selected =
                                                        selected,
                                                    onClick = {
                                                        if (
                                                            enabled
                                                        ) {
                                                            onToggle(
                                                                group.id,
                                                                option.id
                                                            )
                                                        }
                                                    },
                                                    enabled =
                                                        enabled
                                                )
                                            } else {
                                                Checkbox(
                                                    checked =
                                                        selected,
                                                    onCheckedChange = {
                                                        if (
                                                            enabled
                                                        ) {
                                                            onToggle(
                                                                group.id,
                                                                option.id
                                                            )
                                                        }
                                                    },
                                                    enabled =
                                                        enabled
                                                )
                                            }

                                            Spacer(
                                                Modifier.width(6.dp)
                                            )

                                            Column(
                                                Modifier.weight(1f)
                                            ) {
                                                Text(
                                                    option.name,
                                                    color =
                                                        if (
                                                            option.available
                                                        ) {
                                                            CookitInk
                                                        } else {
                                                            CookitMuted
                                                        },
                                                    fontWeight =
                                                        FontWeight
                                                            .SemiBold
                                                )

                                                if (
                                                    !option.available
                                                ) {
                                                    Text(
                                                        t.offline,
                                                        color =
                                                            CookitMuted,
                                                        fontSize =
                                                            10.sp
                                                    )
                                                }
                                            }

                                            Text(
                                                if (
                                                    option.priceDelta >
                                                    0.0001
                                                ) {
                                                    String.format(
                                                        Locale.FRANCE,
                                                        "+%.2f €",
                                                        option.priceDelta
                                                    )
                                                } else {
                                                    t.included
                                                },
                                                color =
                                                    if (
                                                        option.priceDelta >
                                                        0.0001
                                                    ) {
                                                        CookitGreen
                                                    } else {
                                                        CookitMuted
                                                    },
                                                fontWeight =
                                                    FontWeight.Bold
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    Surface(
                        modifier =
                            Modifier.fillMaxWidth(),
                        shape =
                            RoundedCornerShape(16.dp),
                        color = CookitCanvas,
                        border =
                            BorderStroke(
                                1.dp,
                                CookitLine
                            )
                    ) {
                        Row(
                            modifier =
                                Modifier.padding(
                                    horizontal = 14.dp,
                                    vertical = 12.dp
                                ),
                            verticalAlignment =
                                Alignment.CenterVertically
                        ) {
                            Text(
                                t.total,
                                color = CookitMuted,
                                fontWeight =
                                    FontWeight.SemiBold,
                                modifier =
                                    Modifier.weight(1f)
                            )

                            Text(
                                String.format(
                                    Locale.FRANCE,
                                    "%.2f €",
                                    configuredTotal
                                ),
                                color = CookitGreen,
                                fontSize = 20.sp,
                                fontWeight =
                                    FontWeight.Black
                            )
                        }
                    }
                }

                state.choiceError?.let { error ->
                    val message =
                        when (error) {
                            "required" ->
                                t.modifierRequired

                            "configuration_unavailable" ->
                                t.optionsLoadFailed

                            else ->
                                t.optionsLoadFailed
                        }

                    Text(
                        message,
                        color =
                            MaterialTheme
                                .colorScheme
                                .error,
                        fontWeight =
                            FontWeight.SemiBold
                    )
                }

                Row(
                    modifier =
                        Modifier.fillMaxWidth(),
                    horizontalArrangement =
                        Arrangement.spacedBy(
                            10.dp,
                            Alignment.End
                        )
                ) {
                    TextButton(
                        onClick = onDismiss
                    ) {
                        Text(t.cancel)
                    }

                    Button(
                        onClick = onConfirm,
                        enabled = validSelection
                    ) {
                        Icon(
                            Icons.Default.AddShoppingCart,
                            contentDescription = null,
                            modifier =
                                Modifier.size(18.dp)
                        )
                        Spacer(
                            Modifier.width(7.dp)
                        )
                        Text(
                            t.confirmOptions,
                            fontWeight =
                                FontWeight.Black
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ModifierSelectionDialog(
    state: PosUiState,
    t: UiStrings,
    onDismiss: () -> Unit,
    onToggle: (Long, Long) -> Unit,
    onConfirm: () -> Unit
) {
    val product = state.modifierProduct ?: return
    Dialog(
        onDismissRequest = { if (!state.modifierBusy) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Card(
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .widthIn(max = 640.dp),
            shape = RoundedCornerShape(26.dp),
            colors = CardDefaults.cardColors(containerColor = CookitSurface)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(t.chooseOptions, fontSize = 22.sp, fontWeight = FontWeight.Black)
                        Text(product.name, color = CookitMuted, fontWeight = FontWeight.SemiBold)
                    }
                    IconButton(onClick = onDismiss, enabled = !state.modifierBusy) {
                        Icon(Icons.Default.Close, contentDescription = t.close)
                    }
                }

                when {
                    state.modifierBusy -> {
                        Box(
                            Modifier.fillMaxWidth().height(160.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator()
                        }
                    }

                    state.modifierGroups.isEmpty() -> {
                        if (state.modifierError == null) {
                            Text(t.optionsLoadFailed, color = MaterialTheme.colorScheme.error)
                        }
                    }

                    else -> {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 520.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            state.modifierGroups.forEach { group ->
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            group.name,
                                            fontWeight = FontWeight.Black,
                                            fontSize = 16.sp,
                                            modifier = Modifier.weight(1f)
                                        )
                                        if (group.required) {
                                            Surface(
                                                shape = RoundedCornerShape(999.dp),
                                                color = CookitSoftOrange
                                            ) {
                                                Text(
                                                    t.requiredOption,
                                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                                    color = CookitOrange,
                                                    fontWeight = FontWeight.Bold,
                                                    fontSize = 11.sp
                                                )
                                            }
                                        }
                                    }

                                    group.options.forEach { option ->
                                        val selected = option.id in state.selectedModifierIds
                                        Surface(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clickable(enabled = !state.modifierBusy && option.available) {
                                                    onToggle(group.id, option.id)
                                                },
                                            shape = RoundedCornerShape(15.dp),
                                            color = if (selected) CookitSoftOrange else CookitCanvas,
                                            border = BorderStroke(
                                                1.dp,
                                                if (selected) CookitOrange else CookitLine
                                            )
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                if (group.allowMultiple) {
                                                    Checkbox(
                                                        checked = selected,
                                                        onCheckedChange = { onToggle(group.id, option.id) },
                                                        enabled = !state.modifierBusy && option.available
                                                    )
                                                } else {
                                                    RadioButton(
                                                        selected = selected,
                                                        onClick = { onToggle(group.id, option.id) },
                                                        enabled = !state.modifierBusy && option.available
                                                    )
                                                }
                                                Spacer(Modifier.width(6.dp))
                                                Text(
                                                    option.name,
                                                    modifier = Modifier.weight(1f),
                                                    fontWeight = FontWeight.SemiBold
                                                )
                                                Text(
                                                    if (option.price > 0.0001) {
                                                        String.format(Locale.FRANCE, "+%.2f €", option.price)
                                                    } else {
                                                        t.included
                                                    },
                                                    color = if (option.price > 0.0001) CookitGreen else CookitMuted,
                                                    fontWeight = FontWeight.Bold
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                state.modifierError?.let { error ->
                    val message = when (error) {
                        "required" -> t.modifierRequired
                        "session_expired" -> t.sessionExpired
                        else -> t.optionsLoadFailed
                    }
                    Text(
                        message,
                        color = MaterialTheme.colorScheme.error,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End)
                ) {
                    TextButton(onClick = onDismiss, enabled = !state.modifierBusy) {
                        Text(t.cancel)
                    }
                    Button(
                        onClick = onConfirm,
                        enabled = !state.modifierBusy && state.modifierGroups.isNotEmpty()
                    ) {
                        Text(t.confirmOptions, fontWeight = FontWeight.Black)
                    }
                }
            }
        }
    }
}

@Composable
private fun CartPane(
    modifier: Modifier,
    cart: List<CartLine>,
    t: UiStrings,
    busy: Boolean,
    tableLabel: String?,
    canonicalTotal: Double? = null,
    commercialSnapshot: CommercialSnapshot? = null,
    commercialEnabled: Boolean = false,
    locked: Boolean = false,
    onPlus: (String) -> Unit,
    onMinus: (String) -> Unit,
    onCommercialTools: () -> Unit,
    onSendKitchen: () -> Unit,
    onBillingTools: () -> Unit,
    onCheckout: () -> Unit
) {
    Card(
        modifier = modifier.fillMaxHeight(),
        shape = RoundedCornerShape(15.dp),
        colors = CardDefaults.cardColors(containerColor = CookitSurface),
        border = BorderStroke(1.dp, CookitLine)
    ) {
        Column(Modifier.fillMaxSize().padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(t.cart, fontSize = 20.sp, fontWeight = FontWeight.Black)
                Spacer(Modifier.weight(1f))
                if (!tableLabel.isNullOrBlank()) {
                    Surface(shape = RoundedCornerShape(12.dp), color = CookitCanvas) {
                        Text(tableLabel, Modifier.padding(horizontal = 10.dp, vertical = 6.dp), fontWeight = FontWeight.Bold)
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            if (cart.isEmpty()) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Text(t.emptyCart, color = CookitMuted)
                }
            } else {
                LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(cart, key = { it.stableKey }) { line ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(line.product.name, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f, fill = false))
                                    if (line.freeItem) {
                                        Spacer(Modifier.width(8.dp))
                                        Surface(
                                            shape = RoundedCornerShape(999.dp),
                                            color = CookitSoftOrange
                                        ) {
                                            Text(
                                                t.freeItem,
                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                                color = CookitOrange,
                                                fontWeight = FontWeight.Black,
                                                fontSize = 11.sp
                                            )
                                        }
                                    }
                                }
                                if (
                                    line.compositionSelection
                                        .isNotEmpty()
                                ) {
                                    Spacer(
                                        Modifier.height(3.dp)
                                    )

                                    line.compositionSelection
                                        .sortedBy {
                                            it.groupId
                                        }
                                        .forEach {
                                            selectedGroup ->

                                            val group =
                                                line.product
                                                    .composition
                                                    ?.groups
                                                    ?.firstOrNull {
                                                        it.id ==
                                                            selectedGroup
                                                                .groupId
                                                    }

                                            val selectedNames =
                                                selectedGroup
                                                    .optionIds
                                                    .distinct()
                                                    .sorted()
                                                    .map {
                                                        optionId ->

                                                        group
                                                            ?.options
                                                            ?.firstOrNull {
                                                                it.id ==
                                                                    optionId
                                                            }
                                                            ?.name
                                                            ?: "#$optionId"
                                                    }

                                            if (
                                                selectedNames
                                                    .isNotEmpty()
                                            ) {
                                                Text(
                                                    "${
                                                        group
                                                            ?.name
                                                            ?: "Options"
                                                    }: ${
                                                        selectedNames
                                                            .joinToString(
                                                                ", "
                                                            )
                                                    }",
                                                    color =
                                                        CookitMuted,
                                                    fontSize =
                                                        12.sp,
                                                    fontWeight =
                                                        FontWeight
                                                            .SemiBold,
                                                    maxLines = 2,
                                                    overflow =
                                                        TextOverflow
                                                            .Ellipsis
                                                )
                                            }
                                        }
                                }

                                if (line.modifiers.isNotEmpty()) {
                                    Spacer(Modifier.height(3.dp))
                                    line.modifiers.forEach { modifier ->
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                "• ${modifier.name}",
                                                color = CookitMuted,
                                                fontSize = 12.sp,
                                                modifier = Modifier.weight(1f)
                                            )
                                            Text(
                                                if (modifier.price > 0.0001) {
                                                    String.format(Locale.FRANCE, "+%.2f €", modifier.price)
                                                } else {
                                                    t.included
                                                },
                                                color = CookitMuted,
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.SemiBold
                                            )
                                        }
                                    }
                                }
                                Text(
                                    String.format(Locale.FRANCE, "%.2f €", line.total),
                                    color = if (line.freeItem) CookitOrange else CookitGreen,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            if (!line.freeItem) {
                                FilledTonalIconButton(
                                    onClick = { onMinus(line.stableKey) },
                                    enabled = !locked,
                                    modifier = Modifier.size(34.dp)
                                ) { Icon(Icons.Default.Remove, null, modifier = Modifier.size(17.dp)) }
                                Text("${line.quantity}", Modifier.padding(horizontal = 7.dp), fontWeight = FontWeight.Black)
                                FilledTonalIconButton(
                                    onClick = { onPlus(line.stableKey) },
                                    enabled = !locked,
                                    modifier = Modifier.size(34.dp)
                                ) { Icon(Icons.Default.Add, null, modifier = Modifier.size(17.dp)) }
                            } else {
                                Text("×${line.quantity}", Modifier.padding(horizontal = 8.dp), fontWeight = FontWeight.Black, color = CookitOrange)
                            }
                        }
                        HorizontalDivider(color = CookitLine)
                    }
                }
            }

            val localSubtotal = cart.sumOf { it.total }
            val authoritativeSubtotal = commercialSnapshot?.totals?.subTotal?.takeIf { it >= 0.0 }
            val subtotal = authoritativeSubtotal ?: localSubtotal
            val displayTotal = canonicalTotal?.takeIf { it >= 0.0 }
                ?: commercialSnapshot?.totals?.grandTotal?.takeIf { it >= 0.0 }
                ?: subtotal

            SummaryLine(t.subtotal, subtotal)
            commercialSnapshot?.discount?.amount?.takeIf { it > 0.0001 }?.let {
                SummaryLine(t.manualDiscount, -it, muted = true)
            }
            commercialSnapshot?.loyalty?.discountAmount?.takeIf { it > 0.0001 }?.let {
                SummaryLine(t.loyaltyPoints, -it, muted = true)
            }
            commercialSnapshot?.tip?.amount?.takeIf { it > 0.0001 }?.let {
                SummaryLine(t.tipLabel, it, muted = true)
            }
            if (!locked) {
                val vatIncluded = cart.sumOf { line ->
                    val rate = line.product.vatRate
                    if (rate != null && rate > 0.0) {
                        line.total * rate / (100.0 + rate)
                    } else {
                        0.0
                    }
                }
                SummaryLine(t.vatIncluded, vatIncluded, muted = true)
            }
            HorizontalDivider(Modifier.padding(vertical = 8.dp), color = CookitLine)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(t.total, fontSize = 18.sp, fontWeight = FontWeight.Black)
                Spacer(Modifier.weight(1f))
                Text(
                    String.format(Locale.FRANCE, "%.2f €", displayTotal),
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Black,
                    color = CookitInk
                )
            }
            Spacer(Modifier.height(12.dp))
            if (commercialEnabled) {
                OutlinedButton(
                    onClick = onCommercialTools,
                    enabled = !busy && cart.isNotEmpty(),
                    modifier = Modifier.fillMaxWidth().height(44.dp),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Icon(Icons.Default.LocalOffer, null)
                    Spacer(Modifier.width(8.dp))
                    Text(t.commercialTools, fontWeight = FontWeight.Black)
                }
                Spacer(Modifier.height(8.dp))
            }
            if (!locked) {
                OutlinedButton(
                    onClick = onSendKitchen,
                    enabled = cart.isNotEmpty() && !busy,
                    modifier = Modifier.fillMaxWidth().height(44.dp),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Icon(Icons.Default.SoupKitchen, null)
                    Spacer(Modifier.width(8.dp))
                    Text(t.sendToKitchen, fontWeight = FontWeight.Black)
                }
                Spacer(Modifier.height(8.dp))
            } else {
                OutlinedButton(
                    onClick = onBillingTools,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().height(44.dp),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Icon(Icons.Default.CallSplit, null)
                    Spacer(Modifier.width(8.dp))
                    Text("Diviser / Fusionner", fontWeight = FontWeight.Black)
                }
                Spacer(Modifier.height(8.dp))
            }
            Button(
                onClick = onCheckout,
                enabled = !busy && (cart.isNotEmpty() || displayTotal > 0),
                modifier = Modifier.fillMaxWidth().height(50.dp),
                shape = RoundedCornerShape(14.dp)
            ) {
                if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Color.White)
                else Icon(Icons.Default.Payments, null)
                Spacer(Modifier.width(8.dp))
                Text(t.checkout, fontWeight = FontWeight.Black)
            }
        }
    }
}

@Composable
private fun SummaryLine(label: String, amount: Double, muted: Boolean = false) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Text(label, color = if (muted) CookitMuted else CookitInk)
        Spacer(Modifier.weight(1f))
        Text(
            String.format(Locale.FRANCE, "%.2f €", amount),
            color = if (muted) CookitMuted else CookitInk,
            fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
private fun CustomerIdentitySection(
    state: PosUiState,
    vm: CookitPosViewModel,
    t: UiStrings,
    loyalty: LoyaltySummary?
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findCookitActivity() }
    val scanner = remember(activity) {
        activity?.let { host ->
            val options = GmsBarcodeScannerOptions.Builder()
                .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
                .enableAutoZoom()
                .build()
            GmsBarcodeScanning.getClient(host, options)
        }
    }
    var scannerPreparing by remember { mutableStateOf(false) }
    val attached = state.selectedCustomer ?: loyalty?.customer?.let { customer ->
        PosCustomer(
            id = customer.id,
            name = customer.name,
            phone = customer.phone
        )
    }
    val errorText = state.customerLookupError?.let { raw ->
        when (raw) {
            "session_expired" -> t.sessionExpired
            "customer_search_min" -> t.customerSearchMin
            "customer_not_found" -> t.noCustomersFound
            "customer_qr_invalid" -> t.customerQrInvalid
            "customer_locked_by_loyalty" -> t.customerLockedByLoyalty
            else -> raw
        }
    }

    CommercialSection(title = t.customerBenefits) {
        if (attached != null) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = CookitSoftGreen,
                border = BorderStroke(1.dp, CookitGreen.copy(alpha = 0.22f))
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(shape = RoundedCornerShape(12.dp), color = Color.White) {
                        Icon(
                            Icons.Default.Person,
                            contentDescription = null,
                            tint = CookitGreen,
                            modifier = Modifier.padding(9.dp)
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            attached.name.ifBlank { "#${attached.id}" },
                            fontWeight = FontWeight.Black,
                            color = CookitInk
                        )
                        attached.phone.takeIf { it.isNotBlank() }?.let {
                            Text(it, color = CookitMuted, fontSize = 12.sp)
                        }
                        attached.email.takeIf { it.isNotBlank() }?.let {
                            Text(it, color = CookitMuted, fontSize = 12.sp)
                        }
                    }
                    loyalty?.points?.takeIf { it.enabled }?.let { points ->
                        Surface(shape = RoundedCornerShape(10.dp), color = Color.White) {
                            Text(
                                "${points.availablePoints} pts",
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                                color = CookitGreen,
                                fontWeight = FontWeight.Black,
                                fontSize = 12.sp
                            )
                        }
                    }
                }
            }
        } else {
            Text(t.scanCustomerQrHelp, color = CookitMuted, fontSize = 13.sp)
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    val currentScanner = scanner
                    if (currentScanner == null) {
                        vm.reportCustomerScanFailure(t.customerQrScannerUnavailable)
                    } else {
                        ensureGoogleCodeScannerReady(
                            context = context,
                            scanner = currentScanner,
                            onPreparing = { scannerPreparing = true },
                            onReady = {
                                scannerPreparing = false
                                currentScanner.startScan()
                                    .addOnSuccessListener { barcode ->
                                        val raw = barcode.rawValue.orEmpty()
                                        if (raw.isBlank()) {
                                            vm.reportCustomerScanFailure(t.customerQrInvalid)
                                        } else {
                                            vm.resolveCustomerQr(raw)
                                        }
                                    }
                                    .addOnCanceledListener { scannerPreparing = false }
                                    .addOnFailureListener { error ->
                                        scannerPreparing = false
                                        Log.e("CookitCustomerQr", "Google Code Scanner failed", error)
                                        vm.reportCustomerScanFailure(t.customerQrScannerUnavailable)
                                    }
                            },
                            onFailure = { error ->
                                scannerPreparing = false
                                if (error != null) {
                                    Log.e("CookitCustomerQr", "Unable to prepare Google Code Scanner", error)
                                }
                                vm.reportCustomerScanFailure(t.customerQrScannerUnavailable)
                            }
                        )
                    }
                },
                enabled = !state.customerLookupBusy && !state.commercialBusy && !scannerPreparing,
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Default.QrCodeScanner, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text(if (scannerPreparing) t.customerQrScannerPreparing else t.scanCustomerQr, fontWeight = FontWeight.Bold)
            }
            if (attached != null) {
                OutlinedButton(
                    onClick = vm::clearSelectedCustomer,
                    enabled = !state.customerLookupBusy && !state.commercialBusy,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.PersonOff, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text(t.removeCustomer, fontWeight = FontWeight.Bold)
                }
            }
        }

        OutlinedTextField(
            value = state.customerSearchQuery,
            onValueChange = vm::updateCustomerSearchQuery,
            modifier = Modifier.fillMaxWidth(),
            label = { Text(t.searchCustomer) },
            placeholder = { Text(t.searchCustomerHint) },
            singleLine = true,
            enabled = !state.customerLookupBusy && !state.commercialBusy,
            trailingIcon = {
                IconButton(
                    onClick = vm::searchCustomers,
                    enabled = !state.customerLookupBusy && state.customerSearchQuery.trim().length >= 2
                ) {
                    Icon(Icons.Default.Search, contentDescription = t.searchCustomer)
                }
            }
        )

        if (state.customerLookupBusy) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }

        errorText?.let { message ->
            Text(
                message,
                color = MaterialTheme.colorScheme.error,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold
            )
        }

        state.customerSearchResults.forEach { customer ->
            Surface(
                onClick = { vm.selectCustomer(customer) },
                enabled = !state.customerLookupBusy && !state.commercialBusy,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = CookitCanvas,
                border = BorderStroke(1.dp, CookitLine)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Default.PersonSearch, contentDescription = null, tint = CookitOrange)
                    Spacer(Modifier.width(9.dp))
                    Column(Modifier.weight(1f)) {
                        Text(customer.name.ifBlank { "#${customer.id}" }, fontWeight = FontWeight.Bold)
                        val secondary = listOf(customer.phone, customer.email)
                            .filter { it.isNotBlank() }
                            .joinToString(" • ")
                        if (secondary.isNotBlank()) {
                            Text(secondary, color = CookitMuted, fontSize = 12.sp)
                        }
                    }
                    Icon(Icons.Default.ChevronRight, contentDescription = null, tint = CookitMuted)
                }
            }
        }

        if (attached == null) {
            HorizontalDivider(color = CookitLine)
            Text(t.customerBenefitsHint, color = CookitMuted, fontSize = 12.sp)
            OutlinedTextField(
                value = state.deliveryCustomerName,
                onValueChange = vm::updateDeliveryCustomerName,
                modifier = Modifier.fillMaxWidth(),
                label = { Text(t.customerName) },
                singleLine = true,
                enabled = !state.commercialBusy
            )
            OutlinedTextField(
                value = state.deliveryCustomerPhone,
                onValueChange = vm::updateDeliveryCustomerPhone,
                modifier = Modifier.fillMaxWidth(),
                label = { Text(t.customerPhone) },
                singleLine = true,
                enabled = !state.commercialBusy
            )
        }
    }
}

@Composable
private fun CommercialToolsDialog(
    state: PosUiState,
    vm: CookitPosViewModel,
    t: UiStrings
) {
    val hasRemoteOrder = state.resumedRemoteOrderId != null || state.pendingRemoteOrderId != null
    val capabilities = state.certificationCapabilities
    val commercial = state.commercialSnapshot
    val loyalty = state.loyaltySummary
    val customer = loyalty?.customer

    var discountType by remember(state.commercialSheetOpen, commercial?.discount?.type) {
        mutableStateOf(commercial?.discount?.type?.takeIf { it == "fixed" || it == "percent" } ?: "fixed")
    }
    var discountText by remember(state.commercialSheetOpen, commercial?.discount?.value) {
        mutableStateOf(
            commercial?.discount?.value
                ?.takeIf { it > 0.0 }
                ?.let { String.format(Locale.US, "%.2f", it) }
                ?: ""
        )
    }
    val lineDiscountCandidates = state.draftCart.filter { line ->
        line.remoteLineId != null && !line.freeItem
    }
    var selectedLineId by remember(
        state.commercialSheetOpen,
        lineDiscountCandidates.mapNotNull { it.remoteLineId }
    ) {
        mutableStateOf(lineDiscountCandidates.firstOrNull()?.remoteLineId)
    }
    var lineDiscountType by remember(state.commercialSheetOpen) { mutableStateOf("percent") }
    var lineDiscountText by remember(state.commercialSheetOpen) { mutableStateOf("50") }

    val selectedLine = lineDiscountCandidates.firstOrNull {
        it.remoteLineId == selectedLineId
    }
    val selectedLineAdjustment = commercial?.lineAdjustments?.firstOrNull {
        it.orderItemId == selectedLineId
    }
    var lineDiscountQuantity by remember(state.commercialSheetOpen, selectedLineId) {
        mutableIntStateOf(1)
    }

    LaunchedEffect(
        selectedLineId,
        selectedLine?.quantity,
        selectedLineAdjustment?.id,
        selectedLineAdjustment?.appliedQuantity
    ) {
        val maxQuantity = selectedLine?.quantity?.coerceAtLeast(1) ?: 1
        lineDiscountQuantity = (selectedLineAdjustment?.appliedQuantity ?: 1)
            .coerceIn(1, maxQuantity)

        selectedLineAdjustment?.let { adjustment ->
            adjustment.type
                .takeIf { it == "fixed" || it == "percent" }
                ?.let { lineDiscountType = it }

            adjustment.value
                .takeIf { it > 0.0 }
                ?.let { lineDiscountText = String.format(Locale.US, "%.2f", it) }
        }
    }

    var tipText by remember(state.commercialSheetOpen, commercial?.tip?.amount) {
        mutableStateOf(
            commercial?.tip?.amount
                ?.takeIf { it > 0.0 }
                ?.let { String.format(Locale.US, "%.2f", it) }
                ?: ""
        )
    }
    var tipNote by remember(state.commercialSheetOpen, commercial?.tip?.note) {
        mutableStateOf(commercial?.tip?.note.orEmpty())
    }
    var pointsText by remember(state.commercialSheetOpen, loyalty?.points?.availablePoints) {
        mutableStateOf("")
    }

    val discountValue = discountText.replace(',', '.').toDoubleOrNull()
    val lineDiscountValue = lineDiscountText.replace(',', '.').toDoubleOrNull()
    val tipValue = tipText.replace(',', '.').toDoubleOrNull()
    val pointsValue = pointsText.toIntOrNull()
    val loyaltyOrder = loyalty?.order
    val hasManualDiscount = (commercial?.discount?.amount ?: loyaltyOrder?.manualDiscountAmount ?: 0.0) > 0.0001
    val hasLoyaltyPoints = (commercial?.loyalty?.pointsRedeemed ?: loyaltyOrder?.loyaltyPointsRedeemed ?: 0) > 0

    Dialog(
        onDismissRequest = vm::dismissCommercialTools,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .widthIn(max = 920.dp)
                .heightIn(max = 760.dp),
            shape = RoundedCornerShape(28.dp),
            color = CookitSurfaceRaised,
            contentColor = CookitInk,
            border = BorderStroke(1.dp, CookitLine),
            shadowElevation = 0.dp
        ) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 18.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(shape = RoundedCornerShape(14.dp), color = CookitSoftOrange) {
                        Icon(
                            Icons.Default.LocalOffer,
                            null,
                            tint = CookitOrange,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(t.commercialTools, fontSize = 24.sp, fontWeight = FontWeight.Black)
                        Text(t.commercialToolsHelp, color = CookitMuted, fontSize = 13.sp)
                    }
                    IconButton(onClick = vm::dismissCommercialTools, enabled = !state.commercialBusy) {
                        Icon(Icons.Default.Close, contentDescription = t.close)
                    }
                }
                HorizontalDivider(color = CookitLine)

                Column(
                    Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(22.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    state.commercialError?.let { raw ->
                        val message = when (raw) {
                            "table_required" -> "${t.chooseTable}: ${t.selectionRequired}"
                            "delivery_required" -> t.deliveryRequired
                            "session_expired" -> t.sessionExpired
                            else -> raw
                        }
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            color = MaterialTheme.colorScheme.errorContainer,
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Text(
                                message,
                                modifier = Modifier.padding(12.dp),
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                    state.commercialMessage?.let { key ->
                        val message = when (key) {
                            "order_prepared" -> t.orderPrepared
                            "discount_applied" -> t.discountApplied
                            "discount_cleared" -> t.discountCleared
                            "line_discount_applied" -> t.lineDiscountApplied
                            "line_discount_cleared" -> t.lineDiscountCleared
                            "tip_applied" -> t.tipApplied
                            "points_applied" -> t.pointsApplied
                            "points_removed" -> t.pointsRemoved
                            "reward_applied" -> t.rewardApplied
                            else -> key
                        }
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            color = CookitSoftGreen,
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Text(
                                message,
                                modifier = Modifier.padding(12.dp),
                                color = CookitGreen,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }

                    CustomerIdentitySection(state = state, vm = vm, t = t, loyalty = loyalty)

                    if (!hasRemoteOrder) {
                        CommercialSection(title = t.prepareOrder) {
                            Text(t.prepareOrderHelp, color = CookitMuted, fontSize = 13.sp)
                            Button(
                                onClick = vm::prepareCommercialDraft,
                                enabled = !state.commercialBusy && state.draftCart.isNotEmpty(),
                                modifier = Modifier.fillMaxWidth().height(52.dp),
                                shape = RoundedCornerShape(16.dp)
                            ) {
                                if (state.commercialBusy) {
                                    CircularProgressIndicator(Modifier.size(18.dp), color = Color.White, strokeWidth = 2.dp)
                                } else {
                                    Icon(Icons.Default.CloudUpload, null)
                                }
                                Spacer(Modifier.width(8.dp))
                                Text(t.prepareOrder, fontWeight = FontWeight.Black)
                            }
                        }
                    } else {
                        if (capabilities.manualDiscount) {
                            CommercialSection(title = t.manualDiscount) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    FilterChip(
                                        selected = discountType == "fixed",
                                        onClick = { discountType = "fixed" },
                                        label = { Text(t.discountFixed) },
                                        enabled = !state.commercialBusy
                                    )
                                    FilterChip(
                                        selected = discountType == "percent",
                                        onClick = { discountType = "percent" },
                                        label = { Text(t.discountPercent) },
                                        enabled = !state.commercialBusy
                                    )
                                }
                                OutlinedTextField(
                                    value = discountText,
                                    onValueChange = { discountText = it },
                                    modifier = Modifier.fillMaxWidth(),
                                    label = { Text(t.discountValue) },
                                    singleLine = true,
                                    enabled = !state.commercialBusy && !hasLoyaltyPoints
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        onClick = { vm.applyManualDiscount(discountType, discountValue ?: 0.0) },
                                        enabled = !state.commercialBusy && !hasLoyaltyPoints &&
                                            (discountValue ?: 0.0) > 0.0 &&
                                            (discountType != "percent" || (discountValue ?: 0.0) <= 100.0),
                                        modifier = Modifier.weight(1f)
                                    ) { Text(t.applyAdjustment, fontWeight = FontWeight.Bold) }
                                    OutlinedButton(
                                        onClick = vm::clearManualDiscount,
                                        enabled = !state.commercialBusy && (commercial?.discount?.amount ?: 0.0) > 0.0001,
                                        modifier = Modifier.weight(1f)
                                    ) { Text(t.removeAdjustment, fontWeight = FontWeight.Bold) }
                                }
                                if (hasLoyaltyPoints) {
                                    Text(t.loyaltyPoints, color = CookitMuted, fontSize = 12.sp)
                                }
                            }
                        }

                        if (capabilities.manualDiscount && lineDiscountCandidates.isNotEmpty()) {
                            CommercialSection(title = t.lineDiscount) {
                                Text(t.lineDiscountHelp, color = CookitMuted, fontSize = 13.sp)

                                Text(t.chooseLine, color = CookitMuted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                lineDiscountCandidates.forEach { line ->
                                    val lineId = line.remoteLineId ?: return@forEach
                                    val normalTotal = line.configuredUnitPrice * line.quantity
                                    val effectiveTotal = line.total
                                    FilterChip(
                                        selected = selectedLineId == lineId,
                                        onClick = { selectedLineId = lineId },
                                        enabled = !state.commercialBusy,
                                        label = {
                                            Text(
                                                buildString {
                                                    append(line.product.name)
                                                    append(" • ")
                                                    append(line.quantity)
                                                    append("× • ")
                                                    append(String.format(Locale.FRANCE, "%.2f €", effectiveTotal))
                                                    if (kotlin.math.abs(normalTotal - effectiveTotal) > 0.004) {
                                                        append(" / ")
                                                        append(String.format(Locale.FRANCE, "%.2f €", normalTotal))
                                                    }
                                                }
                                            )
                                        },
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }

                                selectedLine?.takeIf { it.quantity > 1 }?.let { line ->
                                    Text(
                                        t.lineDiscountUnits,
                                        color = CookitMuted,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        OutlinedButton(
                                            onClick = {
                                                lineDiscountQuantity =
                                                    (lineDiscountQuantity - 1).coerceAtLeast(1)
                                            },
                                            enabled = !state.commercialBusy && lineDiscountQuantity > 1,
                                            contentPadding = PaddingValues(horizontal = 12.dp)
                                        ) {
                                            Icon(Icons.Default.Remove, contentDescription = null)
                                        }

                                        Surface(
                                            shape = RoundedCornerShape(12.dp),
                                            color = CookitSurface,
                                            border = BorderStroke(1.dp, CookitLine)
                                        ) {
                                            Text(
                                                "$lineDiscountQuantity / ${line.quantity}",
                                                modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
                                                fontWeight = FontWeight.Black
                                            )
                                        }

                                        OutlinedButton(
                                            onClick = {
                                                lineDiscountQuantity =
                                                    (lineDiscountQuantity + 1).coerceAtMost(line.quantity)
                                            },
                                            enabled = !state.commercialBusy && lineDiscountQuantity < line.quantity,
                                            contentPadding = PaddingValues(horizontal = 12.dp)
                                        ) {
                                            Icon(Icons.Default.Add, contentDescription = null)
                                        }

                                        TextButton(
                                            onClick = { lineDiscountQuantity = line.quantity },
                                            enabled = !state.commercialBusy && lineDiscountQuantity != line.quantity
                                        ) {
                                            Text(t.lineDiscountAllUnits, fontWeight = FontWeight.Bold)
                                        }
                                    }
                                }

                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    FilterChip(
                                        selected = lineDiscountType == "fixed",
                                        onClick = { lineDiscountType = "fixed" },
                                        label = { Text(t.discountFixed) },
                                        enabled = !state.commercialBusy
                                    )
                                    FilterChip(
                                        selected = lineDiscountType == "percent",
                                        onClick = { lineDiscountType = "percent" },
                                        label = { Text(t.discountPercent) },
                                        enabled = !state.commercialBusy
                                    )
                                }

                                OutlinedTextField(
                                    value = lineDiscountText,
                                    onValueChange = { lineDiscountText = it },
                                    modifier = Modifier.fillMaxWidth(),
                                    label = { Text(t.discountValue) },
                                    singleLine = true,
                                    enabled = !state.commercialBusy
                                )

                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        onClick = {
                                            selectedLineId?.let { lineId ->
                                                vm.applyLineDiscount(
                                                    lineId,
                                                    lineDiscountType,
                                                    lineDiscountValue ?: 0.0,
                                                    lineDiscountQuantity
                                                )
                                            }
                                        },
                                        enabled = !state.commercialBusy &&
                                            selectedLineId != null &&
                                            (lineDiscountValue ?: 0.0) > 0.0 &&
                                            lineDiscountQuantity >= 1 &&
                                            lineDiscountQuantity <= (selectedLine?.quantity ?: 1) &&
                                            (lineDiscountType != "percent" || (lineDiscountValue ?: 0.0) <= 100.0),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text(t.applyAdjustment, fontWeight = FontWeight.Bold)
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            selectedLineId?.let(vm::clearLineDiscount)
                                        },
                                        enabled = !state.commercialBusy && selectedLineId != null,
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text(t.removeAdjustment, fontWeight = FontWeight.Bold)
                                    }
                                }
                            }
                        }

                        if (capabilities.tip) {
                            CommercialSection(title = t.tipLabel) {
                                OutlinedTextField(
                                    value = tipText,
                                    onValueChange = { tipText = it },
                                    modifier = Modifier.fillMaxWidth(),
                                    label = { Text(t.tipAmount) },
                                    singleLine = true,
                                    enabled = !state.commercialBusy
                                )
                                OutlinedTextField(
                                    value = tipNote,
                                    onValueChange = { tipNote = it.take(500) },
                                    modifier = Modifier.fillMaxWidth(),
                                    label = { Text(t.tipNote) },
                                    maxLines = 2,
                                    enabled = !state.commercialBusy
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        onClick = { vm.applyTip(tipValue ?: 0.0, tipNote.takeIf { it.isNotBlank() }) },
                                        enabled = !state.commercialBusy && tipValue != null && tipValue >= 0.0,
                                        modifier = Modifier.weight(1f)
                                    ) { Text(t.applyAdjustment, fontWeight = FontWeight.Bold) }
                                    OutlinedButton(
                                        onClick = vm::clearTip,
                                        enabled = !state.commercialBusy && (commercial?.tip?.amount ?: 0.0) > 0.0001,
                                        modifier = Modifier.weight(1f)
                                    ) { Text(t.removeAdjustment, fontWeight = FontWeight.Bold) }
                                }
                            }
                        }

                        if (capabilities.loyaltyPoints) {
                            CommercialSection(title = t.loyaltyPoints) {
                                val points = loyalty?.points
                                if (customer == null || points == null || !points.enabled) {
                                    Text(t.customerRequired, color = CookitMuted)
                                } else {
                                    Row(Modifier.fillMaxWidth()) {
                                        Text(t.pointsAvailable, color = CookitMuted)
                                        Spacer(Modifier.weight(1f))
                                        Text("${points.availablePoints}", fontWeight = FontWeight.Black, color = CookitGreen)
                                    }
                                    Row(Modifier.fillMaxWidth()) {
                                        Text(t.discountValue, color = CookitMuted)
                                        Spacer(Modifier.weight(1f))
                                        Text(String.format(Locale.FRANCE, "%.2f €", points.maxDiscount), fontWeight = FontWeight.Bold)
                                    }
                                    if ((loyaltyOrder?.loyaltyPointsRedeemed ?: 0) > 0) {
                                        Surface(shape = RoundedCornerShape(12.dp), color = CookitSoftOrange) {
                                            Text(
                                                "${loyaltyOrder?.loyaltyPointsRedeemed ?: 0} ${t.loyaltyPoints.lowercase()} • ${String.format(Locale.FRANCE, "%.2f €", loyaltyOrder?.loyaltyDiscountAmount ?: 0.0)}",
                                                modifier = Modifier.padding(10.dp),
                                                color = CookitOrange,
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                        OutlinedButton(
                                            onClick = vm::removeLoyaltyPoints,
                                            enabled = !state.commercialBusy,
                                            modifier = Modifier.fillMaxWidth()
                                        ) { Text(t.removePoints, fontWeight = FontWeight.Bold) }
                                    } else {
                                        OutlinedTextField(
                                            value = pointsText,
                                            onValueChange = { value -> pointsText = value.filter { char -> char.isDigit() } },
                                            modifier = Modifier.fillMaxWidth(),
                                            label = { Text(t.pointsToUse) },
                                            supportingText = {
                                                Text("Min ${points.minRedeemPoints} • max ${points.availablePoints}")
                                            },
                                            singleLine = true,
                                            enabled = !state.commercialBusy && !hasManualDiscount
                                        )
                                        Button(
                                            onClick = { vm.redeemLoyaltyPoints(pointsValue ?: 0) },
                                            enabled = !state.commercialBusy && !hasManualDiscount &&
                                                (pointsValue ?: 0) >= points.minRedeemPoints &&
                                                (pointsValue ?: 0) <= points.availablePoints &&
                                                (points.pointsRequired <= 0 || (pointsValue ?: 0) <= points.pointsRequired),
                                            modifier = Modifier.fillMaxWidth()
                                        ) { Text(t.usePoints, fontWeight = FontWeight.Bold) }
                                    }
                                }
                            }
                        }

                        if (capabilities.stampRewards) {
                            CommercialSection(title = t.stampRewards) {
                                val rules = loyalty?.stampRules.orEmpty()
                                if (customer == null || loyalty?.stampsEnabled != true) {
                                    Text(t.customerRequired, color = CookitMuted)
                                } else if (rules.isEmpty()) {
                                    Text(t.loyaltyUnavailable, color = CookitMuted)
                                } else {
                                    rules.forEach { rule ->
                                        Surface(
                                            modifier = Modifier.fillMaxWidth(),
                                            shape = RoundedCornerShape(14.dp),
                                            color = CookitCanvas,
                                            border = BorderStroke(1.dp, CookitLine)
                                        ) {
                                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                                Text(
                                                    rule.rewardMenuItemName.ifBlank { rule.menuItemName },
                                                    fontWeight = FontWeight.Black
                                                )
                                                Text(
                                                    "${t.stampsAvailable}: ${rule.availableStamps}/${rule.stampsRequired}",
                                                    color = CookitMuted,
                                                    fontSize = 12.sp
                                                )
                                                if (rule.redeemedQuantity > 0) {
                                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                                        Icon(Icons.Default.CardGiftcard, null, tint = CookitOrange)
                                                        Spacer(Modifier.width(6.dp))
                                                        Text("${t.freeItem} • ${t.alreadyRedeemed}", color = CookitOrange, fontWeight = FontWeight.Bold)
                                                    }
                                                } else {
                                                    Button(
                                                        onClick = { vm.redeemStampReward(rule.ruleId) },
                                                        enabled = !state.commercialBusy && rule.canRedeem && rule.redeemableQuantity > 0,
                                                        modifier = Modifier.fillMaxWidth()
                                                    ) {
                                                        Icon(Icons.Default.CardGiftcard, null)
                                                        Spacer(Modifier.width(6.dp))
                                                        Text(t.redeemReward, fontWeight = FontWeight.Bold)
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        commercial?.let { snapshot ->
                            CommercialSection(title = t.total) {
                                SummaryLine(t.subtotal, snapshot.totals.subTotal)
                                snapshot.discount.amount.takeIf { it > 0.0001 }?.let { SummaryLine(t.manualDiscount, -it, muted = true) }
                                snapshot.loyalty.discountAmount.takeIf { it > 0.0001 }?.let { SummaryLine(t.loyaltyPoints, -it, muted = true) }
                                snapshot.tip.amount.takeIf { it > 0.0001 }?.let { SummaryLine(t.tipLabel, it, muted = true) }
                                HorizontalDivider(color = CookitLine)
                                SummaryLine(t.total, snapshot.totals.grandTotal)
                            }
                        }

                    }
                }

                HorizontalDivider(color = CookitLine)
                Row(
                    Modifier.fillMaxWidth().padding(16.dp),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = vm::dismissCommercialTools, enabled = !state.commercialBusy) {
                        Text(t.close, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

@Composable
private fun CommercialSection(
    title: String,
    content: @Composable ColumnScope.() -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = CookitSurfaceRaised,
        border = BorderStroke(1.dp, CookitLine)
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, fontSize = 17.sp, fontWeight = FontWeight.Black)
            content()
        }
    }
}

@Composable
private fun DeliveryOrderDialog(
    state: PosUiState,
    vm: CookitPosViewModel,
    t: UiStrings
) {
    androidx.compose.ui.window.Dialog(onDismissRequest = vm::dismissDeliveryDetails) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = CookitSurface),
            shape = RoundedCornerShape(24.dp)
        ) {
            Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(t.deliveryDetails, fontSize = 24.sp, fontWeight = FontWeight.Black)
                OutlinedTextField(
                    value = state.deliveryCustomerName,
                    onValueChange = vm::updateDeliveryCustomerName,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(t.customerName) },
                    singleLine = true
                )
                OutlinedTextField(
                    value = state.deliveryCustomerPhone,
                    onValueChange = vm::updateDeliveryCustomerPhone,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(t.customerPhone) },
                    singleLine = true
                )
                OutlinedTextField(
                    value = state.deliveryAddress,
                    onValueChange = vm::updateDeliveryAddress,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(t.deliveryAddressLabel) },
                    minLines = 2
                )
                OutlinedTextField(
                    value = state.deliveryFeeText,
                    onValueChange = vm::updateDeliveryFee,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(t.deliveryFeeLabel) },
                    singleLine = true
                )

                Text(t.deliveryDriver, fontWeight = FontWeight.Bold)
                if (state.deliveryConfigBusy) {
                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                } else if (state.deliveryExecutives.isEmpty()) {
                    Text(t.noDeliveryDrivers, color = CookitMuted)
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        state.deliveryExecutives.forEach { executive ->
                            val selected = executive.id == state.deliveryExecutiveId
                            OutlinedButton(
                                onClick = { vm.selectDeliveryExecutive(executive.id) },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(12.dp),
                                border = BorderStroke(1.dp, if (selected) CookitOrange else CookitLine)
                            ) {
                                Text(
                                    executive.name,
                                    color = if (selected) CookitOrange else CookitInk,
                                    fontWeight = if (selected) FontWeight.Black else FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }

                state.deliveryConfigError?.let { error ->
                    Text(
                        if (error == "required") t.deliveryRequired else t.deliveryLoadFailed,
                        color = MaterialTheme.colorScheme.error,
                        fontSize = 12.sp
                    )
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = vm::dismissDeliveryDetails) { Text(t.cancel) }
                    Spacer(Modifier.width(8.dp))
                    Button(
                        onClick = vm::confirmDeliveryDetails,
                        enabled = !state.deliveryConfigBusy && state.deliveryExecutives.isNotEmpty()
                    ) { Text(t.save, fontWeight = FontWeight.Bold) }
                }
            }
        }
    }
}

private fun localizedOrderStatus(raw: String, t: UiStrings): String {
    return when (raw.trim().lowercase(Locale.ROOT)) {
        "paid" -> t.paid
        "delivered", "livré", "livree", "livrée", "geleverd", "geliefert" -> t.statusDelivered
        "in_kitchen", "en cuisine", "in kitchen", "in keuken", "in küche" -> t.statusInKitchen
        "food_ready", "ready", "prêt", "prete", "prête", "klaar", "bereit" -> t.statusReady
        "preparing", "cooking", "en préparation", "in bereiding", "in zubereitung" -> t.statusPreparing
        "placed", "received", "reçue", "ontvangen", "eingegangen" -> t.statusPlaced
        "confirmed", "confirmée", "bevestigd", "bestätigt" -> t.statusConfirmed
        "canceled", "cancelled", "annulée", "geannuleerd", "storniert" -> t.statusCancelled
        "billed", "facturée", "gefactureerd", "abgerechnet" -> t.statusBilled
        else -> raw.replace('_', ' ').replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.getDefault()) else it.toString() }
    }
}

private fun localizedRelativeAge(minutes: Int, t: UiStrings): String = when {
    minutes < 1 -> t.justNow
    minutes < 60 -> t.minutesAgo.replace("{n}", minutes.toString())
    minutes < 1440 -> t.hoursAgo.replace("{n}", (minutes / 60).toString())
    else -> t.daysAgo.replace("{n}", (minutes / 1440).toString())
}

private fun dashboardChange(value: Double, suffix: String): String {
    val sign = if (value > 0.0) "+" else ""
    return "$sign${String.format(Locale.FRANCE, "%.1f", value)}% $suffix"
}

@Composable
private fun OrdersScreen(
    state: PosUiState,
    onOpen: (PosOrder) -> Unit,
    onHistory: (PosOrder) -> Unit,
    onCreateKot: (PosOrder) -> Unit,
    onCancelOrder: (PosOrder) -> Unit,
    t: UiStrings
) {
    Column(Modifier.fillMaxSize().padding(20.dp)) {
        Text(t.orders, fontSize = 28.sp, fontWeight = FontWeight.Black, color = CookitInk)
        Text(t.ordersHelp, color = CookitMuted)

        state.orderLoadError?.let { error ->
            Spacer(Modifier.height(8.dp))
            Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.errorContainer) {
                Text(
                    when (error) {
                        "kot_create_failed" -> t.kotCreateFailed
                        "permission_denied" -> t.cancelOrderFailed
                        "cancel_not_allowed" -> t.cancelOrderHelp
                        else -> error
                    },
                    Modifier.padding(10.dp),
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
            }
        }

        Spacer(Modifier.height(16.dp))
        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(state.orders, key = { it.id }) { order ->
                val settlement = order.settlementStatus.lowercase(Locale.ROOT)
                val paid = settlement in setOf("paid", "refunded", "completed")
                val cancelled = settlement in setOf("cancelled", "canceled") || order.remoteStatus.lowercase(Locale.ROOT) in setOf("cancelled", "canceled")
                val hasKot = state.kots.any { it.orderId == order.id }
                val kotBusy = order.id in state.orderKotBusyIds
                val operational = order.remoteStatus.lowercase(Locale.ROOT)
                val canCancel = state.policy.canUpdateOrders &&
                    !paid && !cancelled &&
                    operational in setOf("placed", "draft")

                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = !state.orderLoadBusy) {
                            if (paid || cancelled) onHistory(order) else onOpen(order)
                        },
                    colors = CardDefaults.cardColors(containerColor = CookitSurface),
                    shape = RoundedCornerShape(18.dp),
                    border = BorderStroke(1.dp, CookitLine)
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (order.unread) {
                            Box(
                                Modifier.size(10.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(CookitOrange)
                            )
                            Spacer(Modifier.width(10.dp))
                        }
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(order.code, fontWeight = FontWeight.Black)
                                Spacer(Modifier.width(8.dp))
                                Text(order.channel, color = CookitOrange, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                                order.table?.let {
                                    Spacer(Modifier.width(8.dp))
                                    Text(it, color = CookitMuted, fontSize = 12.sp)
                                }
                            }
                            Text(
                                "${order.customer} • ${localizedRelativeAge(order.minutesAgo, t)}",
                                color = CookitMuted,
                                fontSize = 12.sp
                            )
                            if (FiscalUiAccess.canOpenOrderDetails(paid, cancelled, state.policy.canViewCashRegisterReports)) {
                                Spacer(Modifier.height(8.dp))
                                OutlinedButton(
                                    onClick = { onHistory(order) },
                                    shape = RoundedCornerShape(12.dp)
                                ) {
                                    Icon(Icons.Default.ReceiptLong, null)
                                    Spacer(Modifier.width(6.dp))
                                    Text(orderHistoryStrings(state.language).details, fontWeight = FontWeight.Bold)
                                }
                            }
                            if ((!cancelled && !hasKot) || canCancel) {
                                Spacer(Modifier.height(8.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (!cancelled && !hasKot) {
                                        OutlinedButton(
                                            onClick = { onCreateKot(order) },
                                            enabled = !kotBusy,
                                            shape = RoundedCornerShape(12.dp)
                                        ) {
                                            if (kotBusy) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                                            else Text(t.createKot, fontWeight = FontWeight.Bold)
                                        }
                                    }
                                    if (canCancel) {
                                        OutlinedButton(
                                            onClick = { onCancelOrder(order) },
                                            enabled = !state.orderCancelBusy,
                                            shape = RoundedCornerShape(12.dp)
                                        ) {
                                            Icon(Icons.Default.Cancel, null)
                                            Spacer(Modifier.width(6.dp))
                                            Text(t.cancelOrder, fontWeight = FontWeight.Bold)
                                        }
                                    }
                                }
                            }
                        }

                        Column(horizontalAlignment = Alignment.End) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Surface(shape = RoundedCornerShape(10.dp), color = CookitSoftGreen) {
                                    Text(
                                        localizedOrderStatus(order.status, t),
                                        Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                        color = CookitGreen,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 11.sp
                                    )
                                }
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (paid) CookitSoftGreen else CookitSoftOrange
                                ) {
                                    Text(
                                        if (paid) t.paid else settlement.replace('_', ' ').uppercase(Locale.getDefault()),
                                        Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                        color = if (paid) CookitGreen else CookitOrange,
                                        fontWeight = FontWeight.Black,
                                        fontSize = 10.sp
                                    )
                                }
                            }
                            Spacer(Modifier.height(7.dp))
                            Text(String.format(Locale.FRANCE, "%.2f €", order.total), fontWeight = FontWeight.Black)
                        }
                    }
                }
            }
        }
    }
}


@Composable
private fun OrderHistoryDialog(
    state: PosUiState,
    onReprint: (String, Long?) -> Unit,
    onFiscalPrint: (Long, Boolean) -> Unit,
    onRefund: () -> Unit,
    onDismiss: () -> Unit
) {
    val hs = orderHistoryStrings(state.language)
    val detail = state.orderHistoryDetail
    Dialog(
        onDismissRequest = { if (!state.orderHistoryPrintBusy) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(0.88f).fillMaxHeight(0.88f),
            shape = RoundedCornerShape(24.dp),
            color = CookitSurfaceRaised,
            contentColor = CookitInk,
            border = BorderStroke(1.dp, CookitLine)
        ) {
            Column(Modifier.fillMaxSize().padding(22.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.ReceiptLong, null, tint = CookitOrange)
                    Spacer(Modifier.width(10.dp))
                    Text(hs.orderDetails, fontSize = 24.sp, fontWeight = FontWeight.Black)
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = onDismiss, enabled = !state.orderHistoryPrintBusy) { Text(hs.close) }
                }
                HorizontalDivider(color = CookitLine)
                Spacer(Modifier.height(12.dp))

                when {
                    state.orderHistoryBusy -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                    state.orderHistoryError != null -> Text(state.orderHistoryError, color = MaterialTheme.colorScheme.error)
                    detail == null -> Text("—", color = CookitMuted)
                    else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        item {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(detail.code, fontSize = 22.sp, fontWeight = FontWeight.Black)
                                    Text(listOfNotNull(detail.customer, detail.table).joinToString(" • "), color = CookitMuted)
                                    Text("${detail.operationalStatus} • ${detail.settlementStatus}", color = CookitMuted, fontSize = 12.sp)
                                }
                                Text(String.format(Locale.FRANCE, "%.2f €", detail.total), fontSize = 24.sp, fontWeight = FontWeight.Black)
                            }
                        }
                        item {
                            Card(colors = CardDefaults.cardColors(containerColor = CookitCanvas), shape = RoundedCornerShape(16.dp)) {
                                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(hs.items, fontWeight = FontWeight.Black)
                                    detail.items.forEach { item ->
                                        Row(Modifier.fillMaxWidth()) {
                                            Text("${item.quantity}× ${item.name}", Modifier.weight(1f))
                                            Text(String.format(Locale.FRANCE, "%.2f €", item.amount), fontWeight = FontWeight.Bold)
                                        }
                                    }
                                    HorizontalDivider(color = CookitLine)
                                    Row(Modifier.fillMaxWidth()) { Text(hs.subtotal, Modifier.weight(1f)); Text(String.format(Locale.FRANCE, "%.2f €", detail.subtotal)) }
                                    val discounts = detail.discount + detail.loyaltyDiscount + detail.stampDiscount
                                    if (discounts > 0.0) Row(Modifier.fillMaxWidth()) { Text(hs.discounts, Modifier.weight(1f)); Text(String.format(Locale.FRANCE, "-%.2f €", discounts)) }
                                    if (detail.tip > 0.0) Row(Modifier.fillMaxWidth()) { Text(hs.tip, Modifier.weight(1f)); Text(String.format(Locale.FRANCE, "%.2f €", detail.tip)) }
                                    if (detail.tax > 0.0) Row(Modifier.fillMaxWidth()) { Text(hs.vat, Modifier.weight(1f)); Text(String.format(Locale.FRANCE, "%.2f €", detail.tax)) }
                                    Row(Modifier.fillMaxWidth()) { Text(hs.paidAmount, Modifier.weight(1f), fontWeight = FontWeight.Bold); Text(String.format(Locale.FRANCE, "%.2f €", detail.amountPaid), fontWeight = FontWeight.Bold) }
                                }
                            }
                        }
                        item {
                            val rs = refundStrings(state.language)
                            Text(hs.payments, fontWeight = FontWeight.Black, fontSize = 18.sp)
                            if (detail.payments.isEmpty()) Text(hs.noPayments, color = CookitMuted)
                            detail.payments.forEach { payment ->
                                Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                                    Row(Modifier.fillMaxWidth()) {
                                        Text(payment.method.replace('_', ' ').uppercase(Locale.getDefault()), Modifier.weight(1f))
                                        Text(String.format(Locale.FRANCE, "%.2f €", payment.amount), fontWeight = FontWeight.Bold)
                                    }
                                    if (payment.refundedAmount > 0.0) {
                                        Text(
                                            "${rs.refunded}: ${String.format(Locale.FRANCE, "%.2f €", payment.refundedAmount)}",
                                            color = CookitGreen,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                    if (payment.wasteAmount > 0.0) {
                                        Text(
                                            "${rs.writtenOff}: ${String.format(Locale.FRANCE, "%.2f €", payment.wasteAmount)}",
                                            color = CookitMuted,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }
                            }
                            if (FiscalUiAccess.isTerminalOrder(detail.settlementStatus, detail.operationalStatus) && state.policy.canRefundPayments && detail.payments.isNotEmpty()) {
                                Spacer(Modifier.height(8.dp))
                                OutlinedButton(
                                    onClick = onRefund,
                                    enabled = !state.orderHistoryBusy && !state.orderHistoryPrintBusy,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Icon(Icons.Default.Undo, null)
                                    Spacer(Modifier.width(8.dp))
                                    Text(rs.refund)
                                }
                            }
                            state.orderRefundMessage?.let { message ->
                                Spacer(Modifier.height(6.dp))
                                val text = when (message) {
                                    "refund_processed" -> rs.processed
                                    "waste_processed" -> rs.wasteProcessed
                                    "permission_denied" -> rs.notAllowed
                                    else -> message
                                }
                                Text(text, color = CookitGreen, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                            }
                        }
                        detail.fiscal?.let { fiscal ->
                            item {
                                Card(colors = CardDefaults.cardColors(containerColor = CookitSoftGreen), shape = RoundedCornerShape(14.dp)) {
                                    Column(Modifier.padding(12.dp)) {
                                        Text(hs.fiscalReceipt, fontWeight = FontWeight.Black)
                                        Text("TX ${fiscal.transactionId} • ${fiscal.status ?: "—"}")
                                        fiscal.receiptNumber?.let { Text("${hs.receiptNumber}: $it") }
                                        fiscal.providerReference?.let { Text(it, color = CookitMuted, fontSize = 11.sp) }
                                    }
                                }
                            }
                        }
                        item {
                            Text(hs.reprint, fontWeight = FontWeight.Black, fontSize = 18.sp)
                            val fiscalWords = when(state.language) {
                                AppLanguage.FR -> listOf("Vente","Commande","Imprimer original","COPIE fiscale","Documents fiscaux indisponibles","Original fiscal non disponible")
                                AppLanguage.NL -> listOf("Verkoop","Bestelling","Origineel afdrukken","Fiscale KOPIE","Fiscale documenten niet beschikbaar","Fiscaal origineel niet beschikbaar")
                                AppLanguage.DE -> listOf("Verkauf","Bestellung","Original drucken","Fiskalische KOPIE","Fiskaldokumente nicht verfügbar","Fiskalisches Original nicht verfügbar")
                                AppLanguage.EN -> listOf("Sale","Order","Print original","Fiscal COPY","Fiscal documents unavailable","Fiscal original unavailable")
                            }
                            val fiscalDocuments=state.orderHistoryFiscalDocuments
                            if (fiscalDocuments == null) {
                                Text(state.orderHistoryFiscalError ?: fiscalWords[4],color=CookitMuted,fontSize=12.sp)
                            } else if (fiscalDocuments.fiscalRequired) {
                                if (fiscalDocuments.documents.isEmpty()) Text(fiscalWords[5],color=CookitMuted)
                                for (document in fiscalDocuments.documents) {
                                    val kind=if(document.kind=="sale") fiscalWords[0] else fiscalWords[1]
                                    if (document.originalPrintAvailable) {
                                        Button(onClick={onFiscalPrint(document.id,false)},enabled=!state.orderHistoryPrintBusy,modifier=Modifier.fillMaxWidth()) {
                                            Icon(Icons.Default.Print,null); Spacer(Modifier.width(8.dp))
                                            Text(fiscalWords[2]+" • "+kind+" #"+(document.ticketNumber ?: document.id))
                                        }
                                    }
                                    if (document.copyReady) {
                                        OutlinedButton(onClick={onFiscalPrint(document.id,true)},enabled=!state.orderHistoryPrintBusy,modifier=Modifier.fillMaxWidth()) {
                                            Icon(Icons.Default.Print,null); Spacer(Modifier.width(8.dp))
                                            Text(fiscalWords[3]+" • "+kind+" #"+(document.ticketNumber ?: document.id))
                                        }
                                    }
                                    if (!document.originalPrintAvailable && !document.copyReady) {
                                        Text(fiscalWords[5]+" • "+kind,color=CookitMuted)
                                    }
                                }
                            } else if (FiscalUiAccess.isTerminalOrder(detail.settlementStatus, detail.operationalStatus)) {
                            Button(
                                onClick = { onReprint("summary", null) },
                                enabled = !state.orderHistoryPrintBusy,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(Icons.Default.Print, null); Spacer(Modifier.width(8.dp)); Text(hs.reprintSummary)
                            }
                            if (detail.splits.any { it.status.lowercase(Locale.ROOT) == "paid" }) {
                                Spacer(Modifier.height(8.dp))
                                OutlinedButton(
                                    onClick = { onReprint("individual", null) },
                                    enabled = !state.orderHistoryPrintBusy,
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text(hs.reprintAllSplits) }
                                detail.splits.filter { it.status.lowercase(Locale.ROOT) == "paid" }.forEach { split ->
                                    TextButton(
                                        onClick = { onReprint("single", split.id) },
                                        enabled = !state.orderHistoryPrintBusy,
                                        modifier = Modifier.fillMaxWidth()
                                    ) { Text("${hs.reprintSplit} • ${split.label} • ${String.format(Locale.FRANCE, "%.2f €", split.amount)}") }
                                }
                            }
                            }
                            state.orderHistoryFiscalPreview?.let { payload ->
                                Card(colors=CardDefaults.cardColors(containerColor=Color.White),modifier=Modifier.fillMaxWidth()) {
                                    Column(Modifier.padding(12.dp)) {
                                        for (block in payload.blocks) {
                                            if (block.type=="text") Text(block.value,color=Color.Black,fontSize=12.sp,fontFamily=androidx.compose.ui.text.font.FontFamily.Monospace)
                                            if (block.type=="qr") {
                                                val bitmap=remember(block.value) {
                                                    val matrix=com.google.zxing.qrcode.QRCodeWriter().encode(block.value,com.google.zxing.BarcodeFormat.QR_CODE,280,280)
                                                    val pixels=IntArray(matrix.width*matrix.height) { k -> if(matrix[k%matrix.width,k/matrix.width]) android.graphics.Color.BLACK else android.graphics.Color.WHITE }
                                                    android.graphics.Bitmap.createBitmap(pixels,matrix.width,matrix.height,android.graphics.Bitmap.Config.ARGB_8888)
                                                }
                                                Image(bitmap.asImageBitmap(),contentDescription="FDM QR",modifier=Modifier.size(140.dp).align(Alignment.CenterHorizontally))
                                            }
                                        }
                                    }
                                }
                            }
                            state.orderHistoryPrintMessage?.let { msg ->
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    when (msg) {
                                        "receipt_printed" -> hs.printed
                                        "receipt_print_failed", "receipt_empty" -> hs.printFailed
                                        else -> msg
                                    },
                                    color = if (msg == "receipt_printed") CookitGreen else MaterialTheme.colorScheme.error,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            if (state.orderHistoryPrintBusy) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                                    Spacer(Modifier.width(8.dp)); Text(hs.printing)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OrderRefundDialog(
    state: PosUiState,
    onSelectPayment: (Long) -> Unit,
    onSelectReason: (Long) -> Unit,
    onSelectType: (String) -> Unit,
    onSelectPartialType: (String) -> Unit,
    onAmountChange: (String) -> Unit,
    onNotesChange: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    val rs = refundStrings(state.language)
    val context = state.orderRefundContext
    val selectedPayment = context?.payments?.firstOrNull { it.id == state.orderRefundPaymentId }
    val selectedReason = context?.reasons?.firstOrNull { it.id == state.orderRefundReasonId }
    var reasonExpanded by remember(state.orderRefundDialogOpen, context?.orderId) { mutableStateOf(false) }

    fun blockerText(code: String): String = when (code) {
        "fiscal_correction_required" -> rs.fiscalBlocked
        "fiscal_full_refund_unsupported" -> rs.fiscalFullUnsupported
        "fiscal_partial_refund_not_supported" -> rs.fiscalPartialUnsupported
        "fiscal_refund_pending" -> rs.fiscalPending
        "fiscal_refund_failed" -> rs.fiscalFailed
        "loyalty_reversal_required" -> rs.loyaltyBlocked
        "loyalty_partial_refund_not_supported" -> rs.loyaltyPartialUnsupported
        "refund_already_processed" -> rs.alreadyProcessed
        "payment_required" -> rs.paymentRequired
        "refund_reason_required" -> rs.reasonRequired
        "refund_amount_invalid" -> rs.amountInvalid
        "refund_not_allowed", "permission_denied" -> rs.notAllowed
        else -> rs.notAllowed
    }

    val fullBlockers = selectedPayment?.fullRefundBlockers.orEmpty().filterNot {
        it == "fiscal_partial_refund_not_supported" ||
            it == "loyalty_partial_refund_not_supported"
    }
    val selectedBlockers = when (state.orderRefundType) {
        "full" -> fullBlockers
        "partial" -> selectedPayment?.partialRefundBlockers.orEmpty()
        "waste" -> selectedPayment?.blockers.orEmpty().filter { it == "refund_already_processed" }
        else -> selectedPayment?.blockers.orEmpty()
    }
    val fullFallbackEligible = selectedPayment?.let { payment ->
        !payment.hasProcessedRefund &&
            payment.amount > 0.0 &&
            payment.fiscalFullRefundSupported &&
            payment.loyaltyFullReversalSupported &&
            fullBlockers.isEmpty()
    } == true
    val operationAllowed = when (state.orderRefundType) {
        "full" -> selectedPayment?.canFullCustomerRefund == true || fullFallbackEligible
        "partial" -> selectedPayment?.canPartialCustomerRefund == true
        "waste" -> selectedPayment?.canWaste == true
        else -> false
    }
    val confirmEnabled = !state.orderRefundBusy &&
        selectedPayment != null &&
        selectedReason != null &&
        operationAllowed &&
        (state.orderRefundType != "partial" || state.orderRefundAmountText.toDoubleOrNull()?.let { it > 0.0 } == true)

    Dialog(
        onDismissRequest = { if (!state.orderRefundBusy) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(0.78f).fillMaxHeight(0.86f),
            shape = RoundedCornerShape(24.dp),
            color = CookitSurfaceRaised,
            contentColor = CookitInk,
            border = BorderStroke(1.dp, CookitLine)
        ) {
            Column(Modifier.fillMaxSize().padding(22.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Undo, contentDescription = null, tint = CookitOrange)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(rs.title, fontSize = 24.sp, fontWeight = FontWeight.Black)
                        context?.let { Text(it.orderNumber, color = CookitMuted, fontSize = 13.sp) }
                    }
                    TextButton(onClick = onDismiss, enabled = !state.orderRefundBusy) { Text(rs.close) }
                }
                HorizontalDivider(color = CookitLine)
                Spacer(Modifier.height(12.dp))

                when {
                    state.orderRefundBusy && context == null -> {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                    }
                    context == null -> {
                        Text(state.orderRefundError?.let(::blockerText) ?: rs.notAllowed, color = MaterialTheme.colorScheme.error)
                    }
                    else -> {
                        LazyColumn(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            item {
                                Surface(
                                    color = CookitCanvas,
                                    shape = RoundedCornerShape(14.dp)
                                ) {
                                    Text(rs.intro, Modifier.fillMaxWidth().padding(12.dp), color = CookitMuted, fontSize = 12.sp)
                                }
                            }

                            item {
                                Text(rs.payment, fontWeight = FontWeight.Black, fontSize = 17.sp)
                                Spacer(Modifier.height(6.dp))
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    context.payments.forEach { payment ->
                                        FilterChip(
                                            selected = state.orderRefundPaymentId == payment.id,
                                            onClick = { if (!state.orderRefundBusy) onSelectPayment(payment.id) },
                                            label = {
                                                Text(
                                                    "${payment.paymentMethod.replace('_', ' ').uppercase(Locale.getDefault())} • ${String.format(Locale.FRANCE, "%.2f €", payment.amount)}"
                                                )
                                            }
                                        )
                                    }
                                }
                                selectedBlockers.firstOrNull()?.let { blocker ->
                                    Spacer(Modifier.height(5.dp))
                                    Surface(
                                        shape = RoundedCornerShape(10.dp),
                                        color = MaterialTheme.colorScheme.errorContainer
                                    ) {
                                        Text(
                                            blockerText(blocker),
                                            Modifier.fillMaxWidth().padding(9.dp),
                                            color = MaterialTheme.colorScheme.onErrorContainer,
                                            fontSize = 12.sp
                                        )
                                    }
                                }
                                selectedPayment?.let { payment ->
                                    if (state.orderRefundType == "full" && payment.fiscalRefundStatus in setOf("queued", "claimed", "submitted")) {
                                        Spacer(Modifier.height(6.dp))
                                        Surface(
                                            shape = RoundedCornerShape(10.dp),
                                            color = CookitCanvas
                                        ) {
                                            Text(
                                                rs.fiscalPending,
                                                Modifier.fillMaxWidth().padding(9.dp),
                                                color = CookitMuted,
                                                fontSize = 12.sp
                                            )
                                        }
                                    }
                                }
                                selectedPayment?.let { payment ->
                                    val method = payment.paymentMethod.lowercase(Locale.ROOT)
                                    if (state.orderRefundType != "waste" && !method.contains("cash")) {
                                        Spacer(Modifier.height(6.dp))
                                        Surface(
                                            shape = RoundedCornerShape(10.dp),
                                            color = CookitCanvas
                                        ) {
                                            Text(
                                                rs.settlementHelp,
                                                Modifier.fillMaxWidth().padding(9.dp),
                                                color = CookitMuted,
                                                fontSize = 12.sp
                                            )
                                        }
                                    }
                                }
                            }

                            item {
                                Text(rs.refund, fontWeight = FontWeight.Black, fontSize = 17.sp)
                                Spacer(Modifier.height(6.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    listOf(
                                        "full" to rs.full,
                                        "partial" to rs.partial,
                                        "waste" to rs.waste
                                    ).forEach { (type, label) ->
                                        FilterChip(
                                            selected = state.orderRefundType == type,
                                            onClick = { if (!state.orderRefundBusy) onSelectType(type) },
                                            label = { Text(label) }
                                        )
                                    }
                                }
                                if (state.orderRefundType == "waste") {
                                    Spacer(Modifier.height(6.dp))
                                    Text(rs.wasteHelp, color = CookitMuted, fontSize = 12.sp)
                                }
                            }

                            if (state.orderRefundType == "partial") {
                                item {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        listOf(
                                            "half" to rs.half,
                                            "fixed" to rs.fixed,
                                            "custom" to rs.custom
                                        ).forEach { (type, label) ->
                                            FilterChip(
                                                selected = state.orderRefundPartialType == type,
                                                onClick = { if (!state.orderRefundBusy) onSelectPartialType(type) },
                                                label = { Text(label) }
                                            )
                                        }
                                    }
                                    Spacer(Modifier.height(8.dp))
                                    OutlinedTextField(
                                        value = state.orderRefundAmountText,
                                        onValueChange = onAmountChange,
                                        enabled = !state.orderRefundBusy && state.orderRefundPartialType != "half",
                                        modifier = Modifier.fillMaxWidth(),
                                        label = { Text(rs.amount) },
                                        singleLine = true,
                                        suffix = { Text("€") }
                                    )
                                }
                            }

                            item {
                                Text(rs.reason, fontWeight = FontWeight.Black, fontSize = 17.sp)
                                Spacer(Modifier.height(6.dp))
                                Box(Modifier.fillMaxWidth()) {
                                    OutlinedButton(
                                        onClick = { if (!state.orderRefundBusy) reasonExpanded = true },
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(selectedReason?.reason ?: rs.chooseReason, Modifier.weight(1f))
                                        Icon(Icons.Default.ArrowDropDown, null)
                                    }
                                    DropdownMenu(
                                        expanded = reasonExpanded,
                                        onDismissRequest = { reasonExpanded = false }
                                    ) {
                                        context.reasons.forEach { reason ->
                                            DropdownMenuItem(
                                                text = { Text(reason.reason) },
                                                onClick = {
                                                    onSelectReason(reason.id)
                                                    reasonExpanded = false
                                                }
                                            )
                                        }
                                    }
                                }
                                if (selectedReason == null) {
                                    Spacer(Modifier.height(4.dp))
                                    Text(rs.reasonRequired, color = CookitMuted, fontSize = 11.sp)
                                }
                            }

                            item {
                                OutlinedTextField(
                                    value = state.orderRefundNotes,
                                    onValueChange = onNotesChange,
                                    modifier = Modifier.fillMaxWidth(),
                                    enabled = !state.orderRefundBusy,
                                    label = { Text(rs.notes) },
                                    minLines = 2,
                                    maxLines = 4
                                )
                            }

                            state.orderRefundError?.let { error ->
                                item {
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = MaterialTheme.colorScheme.errorContainer
                                    ) {
                                        Text(
                                            blockerText(error),
                                            Modifier.fillMaxWidth().padding(10.dp),
                                            color = MaterialTheme.colorScheme.onErrorContainer,
                                            fontSize = 12.sp
                                        )
                                    }
                                }
                            }

                            item {
                                Button(
                                    onClick = onConfirm,
                                    enabled = confirmEnabled,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    if (state.orderRefundBusy) {
                                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                                        Spacer(Modifier.width(8.dp))
                                    }
                                    Text(rs.confirm)
                                }
                                Spacer(Modifier.height(6.dp))
                                TextButton(
                                    onClick = onDismiss,
                                    enabled = !state.orderRefundBusy,
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text(rs.close) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OrderCancelDialog(
    state: PosUiState,
    t: UiStrings,
    onSelectReason: (Long?) -> Unit,
    onReasonTextChange: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    val target = state.orderCancelTarget ?: return
    val hasReason = state.orderCancelReasonId != null || state.orderCancelReasonText.isNotBlank()

    AlertDialog(
        onDismissRequest = { if (!state.orderCancelBusy) onDismiss() },
        icon = { Icon(Icons.Default.Cancel, contentDescription = null) },
        title = { Text(t.cancelOrder, fontWeight = FontWeight.Black) },
        text = {
            Column(
                modifier = Modifier.widthIn(min = 360.dp, max = 620.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(target.code, fontWeight = FontWeight.ExtraBold, fontSize = 18.sp)
                Text(t.cancelOrderHelp, color = CookitMuted, fontSize = 13.sp)

                if (state.orderCancelBusy && state.orderCancelReasons.isEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                        Text(t.refresh, color = CookitMuted)
                    }
                } else {
                    Text(t.cancelReason, fontWeight = FontWeight.Bold)
                    state.orderCancelReasons.forEach { reason ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = !state.orderCancelBusy) { onSelectReason(reason.id) }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = state.orderCancelReasonId == reason.id,
                                onClick = { onSelectReason(reason.id) },
                                enabled = !state.orderCancelBusy
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(reason.reason)
                        }
                    }
                }

                OutlinedTextField(
                    value = state.orderCancelReasonText,
                    onValueChange = onReasonTextChange,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !state.orderCancelBusy,
                    label = { Text(t.otherCancelReason) },
                    minLines = 2,
                    maxLines = 4
                )

                state.orderCancelError?.let { error ->
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.errorContainer
                    ) {
                        Text(
                            if (error == "cancel_reason_required") t.cancelReasonRequired else error.ifBlank { t.cancelOrderFailed },
                            Modifier.fillMaxWidth().padding(10.dp),
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            fontSize = 12.sp
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                enabled = hasReason && !state.orderCancelBusy,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
            ) {
                if (state.orderCancelBusy) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = Color.White)
                    Spacer(Modifier.width(8.dp))
                }
                Text(t.confirmCancelOrder, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !state.orderCancelBusy) {
                Text(t.close)
            }
        }
    )
}

private fun relativeAge(minutes: Int): String = when {
    minutes < 1 -> "à l'instant"
    minutes < 60 -> "il y a $minutes min"
    minutes < 1440 -> "il y a ${minutes / 60} h"
    else -> "il y a ${minutes / 1440} j"
}

private fun parseSplitAmounts(raw: String): List<Double> {
    val chunks = if (';' in raw) raw.split(';') else raw.split(',')
    return chunks
        .mapNotNull { it.trim().replace(',', '.').toDoubleOrNull() }
        .filter { it > 0.0 }
}


@Composable
private fun KdsScreen(
    state: PosUiState,
    t: UiStrings,
    onAdvance: (KotTicket) -> Unit
) {
    val activeTickets = state.kots.filter {
        it.status.lowercase(Locale.ROOT) !in setOf("served", "cancelled", "canceled")
    }

    Column(Modifier.fillMaxSize().padding(20.dp)) {
        Text(t.kitchen, fontSize = 28.sp, fontWeight = FontWeight.Black, color = CookitInk)
        Text(t.kitchenFlowHelp, color = CookitMuted)
        state.kdsError?.let { error ->
            Spacer(Modifier.height(8.dp))
            Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.errorContainer) {
                Text(error, Modifier.padding(12.dp), color = MaterialTheme.colorScheme.onErrorContainer)
            }
        }
        Spacer(Modifier.height(16.dp))

        if (activeTickets.isEmpty()) {
            EmptyOperationalState(Icons.Default.SoupKitchen, t.noKitchenTickets)
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(300.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                items(activeTickets, key = { it.id }) { ticket ->
                    KotTicketCard(
                        ticket = ticket,
                        t = t,
                        busy = ticket.id in state.kdsBusyKotIds,
                        onAdvance = { onAdvance(ticket) }
                    )
                }
            }
        }
    }
}


@Composable
private fun KotTicketCard(
    ticket: KotTicket,
    t: UiStrings,
    busy: Boolean,
    onAdvance: () -> Unit
) {
    val step = when (ticket.status.lowercase(Locale.ROOT)) {
        "pending", "pending_confirmation" -> 0
        "in_kitchen", "cooking" -> 1
        "food_ready", "ready" -> 2
        "served" -> 3
        else -> 0
    }
    val nextLabel = when (step) {
        0 -> t.kitchenPreparing
        1 -> t.kitchenReady
        2 -> t.kitchenServed
        else -> null
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = CookitSurface),
        shape = RoundedCornerShape(20.dp),
        border = BorderStroke(1.dp, CookitLine)
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column {
                    Text("${ticket.orderCode} • KOT #${ticket.id}", fontSize = 18.sp, fontWeight = FontWeight.Black)
                    Text(
                        listOfNotNull(ticket.tableName, ticket.kitchenPlace).joinToString(" • ").ifBlank { "Cuisine" },
                        color = CookitMuted,
                        fontSize = 12.sp
                    )
                }
                Spacer(Modifier.weight(1f))
                Surface(shape = RoundedCornerShape(12.dp), color = CookitSoftOrange) {
                    Text(
                        when (step) {
                            0 -> t.kitchenReceived
                            1 -> t.kitchenPreparing
                            2 -> t.kitchenReady
                            else -> t.kitchenServed
                        },
                        Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        color = CookitOrange,
                        fontWeight = FontWeight.Bold,
                        fontSize = 11.sp
                    )
                }
            }

            ticket.items.forEach { item ->
                Row(Modifier.fillMaxWidth()) {
                    Text("${item.quantity}×", fontWeight = FontWeight.Black, color = CookitOrange)
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text(item.name, fontWeight = FontWeight.Bold)
                        item.note?.takeIf { it.isNotBlank() }?.let {
                            Text(it, color = CookitMuted, fontSize = 11.sp)
                        }
                    }
                }
            }

            if (nextLabel != null) {
                Button(
                    onClick = onAdvance,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Color.White)
                    else Icon(Icons.Default.ArrowForward, null)
                    Spacer(Modifier.width(8.dp))
                    Text("${t.nextStatus} $nextLabel", fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
private fun DeliveryScreen(state: PosUiState, vm: CookitPosViewModel, t: UiStrings) {
    androidx.compose.runtime.LaunchedEffect(Unit) { vm.refreshDeliveryOrders() }
    val executiveNames = state.deliveryExecutives.associate { it.id to it.name }

    Column(Modifier.fillMaxSize().padding(20.dp)) {
        Text(t.delivery, fontSize = 28.sp, fontWeight = FontWeight.Black, color = CookitInk)
        Text(t.deliveryFlowHelp, color = CookitMuted)
        Spacer(Modifier.height(16.dp))

        if (state.deliveryOrders.isEmpty()) {
            EmptyOperationalState(Icons.Default.DeliveryDining, t.noActiveDelivery)
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(300.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                items(state.deliveryOrders, key = { it.id }) { order ->
                    Card(
                        colors = CardDefaults.cardColors(containerColor = CookitSurface),
                        shape = RoundedCornerShape(20.dp),
                        border = BorderStroke(1.dp, CookitLine)
                    ) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(order.code, fontSize = 18.sp, fontWeight = FontWeight.Black)
                                Spacer(Modifier.weight(1f))
                                Surface(shape = RoundedCornerShape(12.dp), color = CookitSoftGreen) {
                                    Text(
                                        localizedOrderStatus(order.status, t),
                                        Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        color = CookitGreen,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                            Text(order.customer, fontWeight = FontWeight.SemiBold)
                            order.deliveryAddress?.let { Text(it, color = CookitMuted, maxLines = 3, overflow = TextOverflow.Ellipsis) }
                            order.deliveryExecutiveId?.let { id ->
                                Text("${t.deliveryDriver}: ${executiveNames[id] ?: "#$id"}", color = CookitMuted, fontSize = 12.sp)
                            }
                            HorizontalDivider(color = CookitLine)
                            Row(Modifier.fillMaxWidth()) {
                                Text(String.format(Locale.FRANCE, "%.2f €", order.total), fontWeight = FontWeight.Black, fontSize = 18.sp)
                                Spacer(Modifier.weight(1f))
                                if (order.deliveryFee > 0.0) {
                                    Text("${t.deliveryFeeLabel}: ${String.format(Locale.FRANCE, "%.2f €", order.deliveryFee)}", color = CookitMuted, fontSize = 12.sp)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}


@Composable
private fun OperationalOrderCard(order: PosOrder, accent: Color) {
    Card(
        colors = CardDefaults.cardColors(containerColor = CookitSurface),
        shape = RoundedCornerShape(20.dp),
        border = BorderStroke(1.dp, CookitLine)
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(order.code, fontSize = 18.sp, fontWeight = FontWeight.Black)
                Spacer(Modifier.weight(1f))
                Surface(shape = RoundedCornerShape(12.dp), color = accent.copy(alpha = 0.10f)) {
                    Text(
                        order.status,
                        Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        color = accent,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
            Text(order.channel, color = CookitOrange, fontWeight = FontWeight.Bold, fontSize = 12.sp)
            Text(
                buildString {
                    append(order.customer)
                    order.table?.let { append(" • "); append(it) }
                },
                color = CookitMuted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            HorizontalDivider(color = CookitLine)
            Text(
                String.format(Locale.FRANCE, "%.2f €", order.total),
                fontWeight = FontWeight.Black,
                fontSize = 18.sp
            )
        }
    }
}

@Composable
private fun EmptyOperationalState(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    message: String
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = CookitSurface),
        shape = RoundedCornerShape(22.dp)
    ) {
        Row(Modifier.padding(24.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, tint = CookitMuted)
            Spacer(Modifier.width(12.dp))
            Text(message, color = CookitMuted)
        }
    }
}

@Composable
private fun CashScreen(
    state: PosUiState,
    vm: CookitPosViewModel,
    t: UiStrings
) {
    PremiumCashRegisterScreen(
        state = state,
        vm = vm
    )
}

@Composable
private fun DashboardScreen(state: PosUiState, vm: CookitPosViewModel, t: UiStrings) {
    androidx.compose.runtime.LaunchedEffect(state.online, state.orders.size) {
        if (state.online) vm.refreshDashboard()
    }
    state.error
        ?.takeIf { it.startsWith("Dashboard —") }
        ?.let { dashboardError ->
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.errorContainer
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        dashboardError,
                        modifier = Modifier.weight(1f),
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(Modifier.width(12.dp))
                    OutlinedButton(onClick = { vm.refreshDashboard() }) {
                        Text(t.refresh)
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
        }

    val dashboard = state.dashboard
    val firstName = state.user.name.substringBefore(' ')

    Column(Modifier.fillMaxSize().padding(20.dp)) {
        Text("${t.greeting} $firstName", fontSize = 30.sp, fontWeight = FontWeight.Black, color = CookitInk)
        Text("${state.user.restaurant} • ${state.user.branch}", color = CookitMuted)
        Spacer(Modifier.height(18.dp))

        if (dashboard == null) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                MetricCard(t.dashboardTodayRevenue, String.format(Locale.FRANCE, "%.2f €", state.orders.sumOf { it.total }), "—", Icons.Default.TrendingUp, Modifier.weight(1f))
                MetricCard(t.dashboardTodayOrders, state.orders.size.toString(), "—", Icons.Default.ReceiptLong, Modifier.weight(1f))
            }
            return@Column
        }

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            MetricCard(t.dashboardTodayOrders, dashboard.todayOrders.toString(), dashboardChange(dashboard.todayOrdersChange, t.dashboardSinceYesterday), Icons.Default.ReceiptLong, Modifier.weight(1f))
            MetricCard(t.dashboardTodayRevenue, String.format(Locale.FRANCE, "%.2f €", dashboard.todayRevenue), dashboardChange(dashboard.todayRevenueChange, t.dashboardSinceYesterday), Icons.Default.TrendingUp, Modifier.weight(1f))
            MetricCard(t.dashboardTodayCustomers, dashboard.todayCustomers.toString(), dashboardChange(dashboard.todayCustomersChange, t.dashboardSinceYesterday), Icons.Default.ReceiptLong, Modifier.weight(1f))
            MetricCard(t.dashboardAverageRevenue, String.format(Locale.FRANCE, "%.2f €", dashboard.averageDailyRevenue), dashboardChange(dashboard.averageDailyRevenueChange, t.dashboardSincePreviousMonth), Icons.Default.Payments, Modifier.weight(1f))
        }

        Spacer(Modifier.height(16.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Card(
                modifier = Modifier.weight(2f),
                colors = CardDefaults.cardColors(containerColor = CookitSurface),
                shape = RoundedCornerShape(22.dp),
                border = BorderStroke(1.dp, CookitLine)
            ) {
                Column(Modifier.padding(18.dp)) {
                    Text(t.dashboardMonthlySales, color = CookitMuted, fontWeight = FontWeight.SemiBold)
                    Text(String.format(Locale.FRANCE, "%.2f €", dashboard.monthlyRevenue), fontSize = 24.sp, fontWeight = FontWeight.Black)
                    Text(dashboardChange(dashboard.monthlyRevenueChange, t.dashboardSincePreviousMonth), color = CookitGreen, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(14.dp))
                    DashboardSalesChart(dashboard.salesData)
                }
            }

            Card(
                modifier = Modifier.weight(1f),
                colors = CardDefaults.cardColors(containerColor = CookitSurface),
                shape = RoundedCornerShape(22.dp),
                border = BorderStroke(1.dp, CookitLine)
            ) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(t.dashboardTodayOrdersList, fontWeight = FontWeight.Black)
                    if (dashboard.todayOrdersList.isEmpty()) {
                        Text(t.dashboardWaitingOrder, color = CookitMuted)
                    } else {
                        dashboard.todayOrdersList.take(6).forEach { order ->
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(order.code, fontWeight = FontWeight.Bold)
                                    Text(localizedOrderStatus(order.status, t), color = CookitMuted, fontSize = 11.sp)
                                }
                                Text(String.format(Locale.FRANCE, "%.2f €", order.total), fontWeight = FontWeight.Black)
                            }
                            HorizontalDivider(color = CookitLine)
                        }
                    }
                }
            }
        }
    }
}


@Composable
private fun DashboardSalesChart(points: List<be.cookit.pos.android.domain.DashboardSalesPoint>) {
    if (points.isEmpty()) {
        Spacer(Modifier.height(190.dp))
        return
    }
    val totals = points.map { it.total }
    val min = totals.minOrNull() ?: 0.0
    val max = totals.maxOrNull() ?: 0.0
    val range = (max - min).takeIf { it > 0.0001 } ?: 1.0

    androidx.compose.foundation.Canvas(Modifier.fillMaxWidth().height(190.dp)) {
        val stepX = if (points.size <= 1) 0f else size.width / (points.size - 1).toFloat()
        for (grid in 0..4) {
            val y = size.height * grid / 4f
            drawLine(CookitLine, androidx.compose.ui.geometry.Offset(0f, y), androidx.compose.ui.geometry.Offset(size.width, y), strokeWidth = 1f)
        }
        val path = androidx.compose.ui.graphics.Path()
        points.forEachIndexed { index, point ->
            val x = if (points.size <= 1) size.width / 2f else index * stepX
            val ratio = ((point.total - min) / range).toFloat()
            val y = size.height - (ratio * (size.height * 0.82f)) - size.height * 0.09f
            if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(path, CookitOrange, style = androidx.compose.ui.graphics.drawscope.Stroke(width = 3f))
    }
    Row(Modifier.fillMaxWidth()) {
        Text(points.first().date, color = CookitMuted, fontSize = 10.sp)
        Spacer(Modifier.weight(1f))
        Text(points.last().date, color = CookitMuted, fontSize = 10.sp)
    }
}

@Composable
private fun MetricCard(
    title: String,
    value: String,
    note: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(containerColor = CookitSurface),
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, CookitLine)
    ) {
        Column(Modifier.padding(18.dp)) {
            Icon(icon, null, tint = CookitAccent)
            Spacer(Modifier.height(12.dp))
            Text(title, color = CookitMuted, fontSize = 12.sp)
            Text(value, fontWeight = FontWeight.Black, fontSize = 22.sp)
            Text(note, color = CookitGreen, fontWeight = FontWeight.Bold, fontSize = 12.sp)
        }
    }
}


@Composable
private fun SettingsScreen(
    state: PosUiState,
    vm: CookitPosViewModel,
    t: UiStrings,
    onRefresh: () -> Unit,
    onLogout: () -> Unit,
    onOpenFiscality: () -> Unit
) {
    var printerHost by remember(state.printerHost) { mutableStateOf(state.printerHost) }
    var printerPort by remember(state.printerPort) { mutableStateOf(state.printerPort.toString()) }
    var starIdentifier by remember(state.starIdentifier) { mutableStateOf(state.starIdentifier) }
    var starInterface by remember(state.starInterface) { mutableStateOf(state.starInterface) }
    val context = LocalContext.current
    var pendingPrinterAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val action = pendingPrinterAction
        pendingPrinterAction = null
        if (result.values.all { it }) action?.invoke()
    }

    fun permissionsFor(interfaceType: StarInterfaceType): Array<String> = when (interfaceType) {
        StarInterfaceType.LAN -> if (Build.VERSION.SDK_INT >= 37) arrayOf("android.permission.ACCESS_LOCAL_NETWORK") else emptyArray()
        StarInterfaceType.BLUETOOTH, StarInterfaceType.BLUETOOTH_LE -> if (Build.VERSION.SDK_INT >= 31) {
            arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        } else emptyArray()
        StarInterfaceType.USB -> emptyArray()
    }

    fun runWithPrinterPermissions(interfaceType: StarInterfaceType, action: () -> Unit) {
        val missing = permissionsFor(interfaceType).filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) action() else {
            pendingPrinterAction = action
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(t.settings, fontSize = 28.sp, fontWeight = FontWeight.Black, color = CookitInk)
        Text(if (state.demoMode) "Mode démo local" else t.settingsHelp, color = CookitMuted)

        Card(
            colors = CardDefaults.cardColors(containerColor = CookitSurface),
            shape = RoundedCornerShape(18.dp),
            border = BorderStroke(1.dp, CookitLine)
        ) {
            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Language, null, tint = CookitInk)
                    Spacer(Modifier.width(10.dp))
                    Text(t.language, fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AppLanguage.entries.forEach { language ->
                        FilterChip(
                            selected = state.language == language,
                            onClick = { vm.setLanguage(language) },
                            label = { Text(language.code.uppercase(Locale.ROOT)) }
                        )
                    }
                }
            }
        }

        SettingsRow(Icons.Default.Sync, t.synchronization, if (state.online) "API Cookit ${t.online.lowercase()}" else t.offline)
        SettingsRow(Icons.Default.Person, t.account, "${state.user.name} • ${state.user.role.name.lowercase()}")
        SettingsRow(Icons.Default.Security, t.permissions, "${state.policy.profile.name.lowercase()}")

        val fiscalUi = fiscalStrings(state.language)
        val fiscalAvailable =
            state.fiscalAgentConfigured ||
            state.fdmSettings.configured ||
            state.fiscalIdentity != null
        if (fiscalAvailable) Card(
            colors = CardDefaults.cardColors(containerColor = CookitSurface),
            shape = RoundedCornerShape(18.dp),
            border = BorderStroke(1.dp, CookitLine)
        ) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Security, null, tint = CookitInk)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(fiscalUi.summaryTitle, fontWeight = FontWeight.Bold)
                        Text(
                            state.fiscalAgentHealth,
                            color = fiscalHealthColor(state.fiscalAgentHealth),
                            fontSize = 12.sp
                        )
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    FiscalCompactMetric(
                        modifier = Modifier.weight(1f),
                        label = fiscalUi.agent,
                        value = if (state.fiscalAgentServiceRunning) fiscalUi.running else fiscalUi.stopped
                    )
                    FiscalCompactMetric(
                        modifier = Modifier.weight(1f),
                        label = fiscalUi.lastHeartbeat,
                        value = fiscalAgentAgeLabel(state.fiscalAgentLastHeartbeatEpochMs)
                    )
                    FiscalCompactMetric(
                        modifier = Modifier.weight(1f),
                        label = fiscalUi.pendingOutcomes,
                        value = state.fiscalAgentPendingOutcomes.toString()
                    )
                }
                if (state.policy.canManageSettings || state.policy.canViewCashRegisterReports) {
                    OutlinedButton(onClick = onOpenFiscality) {
                        Icon(Icons.Default.OpenInNew, null)
                        Spacer(Modifier.width(6.dp))
                        Text(fiscalUi.openCenter)
                    }
                }
            }
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = CookitSurface),
            shape = RoundedCornerShape(18.dp),
            border = BorderStroke(1.dp, CookitLine)
        ) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Print, null, tint = CookitInk)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(t.printers, fontWeight = FontWeight.Bold)
                        Text(
                            "ESC/POS universel ou StarIO10 natif — même stratégie que CookitPad",
                            color = CookitMuted,
                            fontSize = 12.sp
                        )
                    }
                    if (!state.policy.canManagePrinters) Icon(Icons.Default.Lock, null, tint = CookitMuted)
                }

                if (state.policy.canManagePrinters || state.demoMode) {
                    val hardwareUi =
                        hardwareSimulationStrings(
                            state.language
                        )

                    Text(
                        hardwareUi.hardwareMode,
                        fontWeight =
                            FontWeight.Bold,
                        fontSize =
                            12.sp
                    )

                    Row(
                        horizontalArrangement =
                            Arrangement.spacedBy(
                                8.dp
                            )
                    ) {
                        FilterChip(
                            selected =
                                state.hardwareMode ==
                                    be.cookit.pos.android.domain.HardwareMode.REAL,
                            onClick = {
                                vm.setHardwareMode(
                                    be.cookit.pos.android.domain.HardwareMode.REAL
                                )
                            },
                            label = {
                                Text(
                                    hardwareUi.realHardware
                                )
                            }
                        )

                        FilterChip(
                            selected =
                                state.hardwareMode ==
                                    be.cookit.pos.android.domain.HardwareMode.SIMULATED,
                            onClick = {
                                vm.setHardwareMode(
                                    be.cookit.pos.android.domain.HardwareMode.SIMULATED
                                )
                            },
                            label = {
                                Text(
                                    hardwareUi.simulation
                                )
                            }
                        )
                    }

                    Surface(
                        modifier =
                            Modifier.fillMaxWidth(),
                        shape =
                            RoundedCornerShape(
                                12.dp
                            ),
                        color =
                            if (
                                state.hardwareMode ==
                                be.cookit.pos.android.domain.HardwareMode.SIMULATED
                            ) {
                                CookitSoftOrange
                            } else {
                                CookitCanvas
                            },
                        border =
                            BorderStroke(
                                1.dp,
                                CookitLine
                            )
                    ) {
                        Column(
                            modifier =
                                Modifier.padding(
                                    12.dp
                                ),
                            verticalArrangement =
                                Arrangement.spacedBy(
                                    4.dp
                                )
                        ) {
                            if (
                                state.hardwareMode ==
                                be.cookit.pos.android.domain.HardwareMode.SIMULATED
                            ) {
                                Text(
                                    hardwareUi.simulationBadge,
                                    color =
                                        CookitOrange,
                                    fontWeight =
                                        FontWeight.Black,
                                    fontSize =
                                        12.sp
                                )
                            }

                            Text(
                                if (
                                    state.hardwareMode ==
                                    be.cookit.pos.android.domain.HardwareMode.SIMULATED
                                ) {
                                    hardwareUi.simulationHelp
                                } else {
                                    hardwareUi.realHelp
                                },
                                color =
                                    CookitMuted,
                                fontSize =
                                    12.sp
                            )
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = state.printerProvider == PrinterProviderType.ESC_POS,
                            onClick = { vm.setPrinterProvider(PrinterProviderType.ESC_POS) },
                            label = { Text("ESC/POS") }
                        )
                        FilterChip(
                            selected = state.printerProvider == PrinterProviderType.STAR,
                            onClick = { vm.setPrinterProvider(PrinterProviderType.STAR) },
                            label = { Text("Star Micronics") }
                        )
                    }

                    if (state.printerProvider == PrinterProviderType.ESC_POS) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = printerHost,
                                onValueChange = { printerHost = it },
                                label = { Text(t.printerHost) },
                                modifier = Modifier.weight(1f),
                                singleLine = true
                            )
                            OutlinedTextField(
                                value = printerPort,
                                onValueChange = { printerPort = it.filter(Char::isDigit).take(5) },
                                label = { Text(t.printerPort) },
                                modifier = Modifier.width(120.dp),
                                singleLine = true
                            )
                        }
                        OutlinedButton(onClick = { vm.savePrinter(printerHost, printerPort) }) {
                            Text("Enregistrer")
                        }
                    } else {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            StarInterfaceType.entries.forEach { interfaceType ->
                                FilterChip(
                                    selected = starInterface == interfaceType,
                                    onClick = {
                                        starInterface = interfaceType
                                        vm.saveStarPrinter(starIdentifier, starInterface)
                                    },
                                    label = {
                                        Text(
                                            when (interfaceType) {
                                                StarInterfaceType.LAN -> "LAN"
                                                StarInterfaceType.BLUETOOTH -> "Bluetooth"
                                                StarInterfaceType.BLUETOOTH_LE -> "Bluetooth LE"
                                                StarInterfaceType.USB -> "USB"
                                            }
                                        )
                                    }
                                )
                            }
                        }
                        OutlinedTextField(
                            value = starIdentifier,
                            onValueChange = { starIdentifier = it },
                            label = { Text("Identifiant Star (IP / MAC / nom / série USB)") },
                            supportingText = { Text("Ex. 192.168.1.40 ou adresse MAC") },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { vm.saveStarPrinter(starIdentifier, starInterface) }) {
                                Text("Enregistrer Star")
                            }
                            OutlinedButton(
                                onClick = {
                                    if (
                                        state.hardwareMode ==
                                        be.cookit.pos.android.domain.HardwareMode.SIMULATED
                                    ) {
                                        vm.discoverStarPrinters(
                                            starInterface
                                        )
                                    } else {
                                        runWithPrinterPermissions(
                                            starInterface
                                        ) {
                                            vm.discoverStarPrinters(
                                                starInterface
                                            )
                                        }
                                    }
                                },
                                enabled = !state.printerDiscoveryBusy
                            ) {
                                if (state.printerDiscoveryBusy) {
                                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                                    Spacer(Modifier.width(6.dp))
                                }
                                Text(if (state.printerDiscoveryBusy) "Recherche…" else "Rechercher")
                            }
                        }

                        if (state.discoveredPrinters.isNotEmpty()) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("Imprimantes Star détectées", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                                state.discoveredPrinters.forEach { printer ->
                                    Surface(
                                        modifier = Modifier.fillMaxWidth()
                                            .clip(RoundedCornerShape(12.dp))
                                            .clickable {
                                                starIdentifier = printer.identifier
                                                starInterface = printer.interfaceType
                                                vm.selectDiscoveredPrinter(printer)
                                            },
                                        color = CookitCanvas,
                                        border = BorderStroke(1.dp, CookitLine)
                                    ) {
                                        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                            Icon(Icons.Default.Print, null, tint = CookitOrange, modifier = Modifier.size(18.dp))
                                            Spacer(Modifier.width(8.dp))
                                            Column(Modifier.weight(1f)) {
                                                Text(printer.identifier, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                                                Text(printer.interfaceType.name.replace('_', ' '), color = CookitMuted, fontSize = 10.sp)
                                            }
                                            Icon(Icons.Default.ChevronRight, null, tint = CookitMuted)
                                        }
                                    }
                                }
                            }
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            if (state.printerProvider == PrinterProviderType.ESC_POS) {
                                vm.savePrinter(printerHost, printerPort)
                                vm.testPrinter()
                            } else {
                                vm.saveStarPrinter(
                                    starIdentifier,
                                    starInterface
                                )

                                if (
                                    state.hardwareMode ==
                                    be.cookit.pos.android.domain.HardwareMode.SIMULATED
                                ) {
                                    vm.testPrinter()
                                } else {
                                    runWithPrinterPermissions(
                                        starInterface
                                    ) {
                                        vm.testPrinter()
                                    }
                                }
                            }
                        }) {
                            Text(
                                if (state.printerProvider == PrinterProviderType.STAR)
                                    "Tester Star"
                                else t.testPrinter
                            )
                        }
                        OutlinedButton(
                            enabled = !state.drawerOpenBusy,
                            onClick = {
                            if (
                                state.printerProvider ==
                                PrinterProviderType.STAR
                            ) {
                                if (
                                    state.hardwareMode ==
                                    be.cookit.pos.android.domain.HardwareMode.SIMULATED
                                ) {
                                    vm.openDrawer()
                                } else {
                                    runWithPrinterPermissions(
                                        starInterface
                                    ) {
                                        vm.openDrawer()
                                    }
                                }
                            } else {
                                vm.openDrawer()
                            }
                        }) {
                            Icon(Icons.Default.PointOfSale, null)
                            Spacer(Modifier.width(6.dp))
                            Text(t.drawer)
                        }
                    }

                    state.drawerOpenMessage?.let { message ->
                        Text(
                            message,
                            color = if (state.drawerOpenError) MaterialTheme.colorScheme.error else CookitGreen,
                            fontSize = 12.sp
                        )
                    }

                    state.printerMessage
                        ?.let {
                            result ->

                            Text(
                                when (
                                    result
                                ) {
                                    "ok",
                                    "drawer_ok",
                                    "selected" ->
                                        t.printerReady

                                    "discovery_ok" ->
                                        "Imprimante(s) détectée(s)"

                                    "discovery_empty" ->
                                        "Aucune imprimante Star détectée"

                                    "simulation_enabled" ->
                                        hardwareUi.simulationEnabled

                                    "real_hardware_enabled" ->
                                        hardwareUi.realEnabled

                                    "simulated_discovery" ->
                                        hardwareUi.simulatedDiscovery

                                    "simulated_printer_ok" ->
                                        hardwareUi.simulatedPrinterOk

                                    "simulated_drawer_ok" ->
                                        hardwareUi.simulatedDrawerOk

                                    else ->
                                        t.printerFailed
                                },
                                color =
                                    if (
                                        result == "failed"
                                    ) {
                                        MaterialTheme
                                            .colorScheme
                                            .error
                                    } else {
                                        CookitGreen
                                    },
                                fontSize =
                                    12.sp
                            )
                        }

                    if (
                        state.hardwareSimulationPreview
                            != null
                    ) {
                        Row(
                            horizontalArrangement =
                                Arrangement.spacedBy(
                                    8.dp
                                )
                        ) {
                            Text(
                                hardwareUi.previewTitle,
                                modifier =
                                    Modifier.weight(
                                        1f
                                    ),
                                fontWeight =
                                    FontWeight.Bold,
                                fontSize =
                                    12.sp
                            )

                            TextButton(
                                onClick = {
                                    vm.clearHardwareSimulationPreview()
                                }
                            ) {
                                Text(
                                    hardwareUi.clearPreview
                                )
                            }
                        }
                    }

                    HorizontalDivider()

                    Row(
                        modifier =
                            Modifier.fillMaxWidth(),
                        verticalAlignment =
                            Alignment.CenterVertically
                    ) {
                        Text(
                            hardwareUi.historyTitle,
                            modifier =
                                Modifier.weight(
                                    1f
                                ),
                            fontWeight =
                                FontWeight.Bold,
                            fontSize =
                                13.sp
                        )

                        if (
                            state.hardwareSimulationEvents
                                .isNotEmpty()
                        ) {
                            TextButton(
                                onClick = {
                                    vm.clearHardwareSimulationHistory()
                                }
                            ) {
                                Text(
                                    hardwareUi.clearHistory
                                )
                            }
                        }
                    }

                    if (
                        state.hardwareSimulationEvents
                            .isEmpty()
                    ) {
                        Text(
                            hardwareUi.historyEmpty,
                            color =
                                CookitMuted,
                            fontSize =
                                12.sp
                        )
                    } else {
                        state.hardwareSimulationEvents
                            .takeLast(
                                10
                            )
                            .asReversed()
                            .forEach {
                                event ->

                                Surface(
                                    modifier =
                                        Modifier.fillMaxWidth(),
                                    shape =
                                        RoundedCornerShape(
                                            10.dp
                                        ),
                                    color =
                                        CookitCanvas
                                ) {
                                    Row(
                                        modifier =
                                            Modifier.padding(
                                                10.dp
                                            ),
                                        verticalAlignment =
                                            Alignment.CenterVertically
                                    ) {
                                        Column(
                                            modifier =
                                                Modifier.weight(
                                                    1f
                                                )
                                        ) {
                                            Text(
                                                hardwareSimulationEventLabel(
                                                    event,
                                                    hardwareUi
                                                ),
                                                fontWeight =
                                                    FontWeight.SemiBold,
                                                fontSize =
                                                    12.sp
                                            )

                                            hardwareSimulationEventDetail(
                                                event,
                                                hardwareUi
                                            )
                                                ?.let {
                                                    detail ->

                                                    Text(
                                                        detail,
                                                        color =
                                                            CookitMuted,
                                                        fontSize =
                                                            10.sp
                                                    )
                                                }
                                        }

                                        Text(
                                            java.text.SimpleDateFormat(
                                                "HH:mm:ss",
                                                java.util.Locale.getDefault()
                                            ).format(
                                                java.util.Date(
                                                    event.timestampEpochMs
                                                )
                                            ),
                                            color =
                                                CookitMuted,
                                            fontSize =
                                                10.sp
                                        )
                                    }
                                }
                            }
                    }
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(onClick = onRefresh, enabled = !state.demoMode && !state.loading) {
                Icon(Icons.Default.Refresh, null)
                Spacer(Modifier.width(6.dp))
                Text(t.refresh)
            }
            Button(onClick = onLogout) {
                Icon(Icons.Default.Logout, null)
                Spacer(Modifier.width(6.dp))
                Text(t.logout)
            }
        }
        if (!state.error.isNullOrBlank()) {
            Text(state.error, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
        }
    }
}

internal data class HardwareSimulationStrings(
    val hardwareMode: String,
    val realHardware: String,
    val simulation: String,
    val simulationBadge: String,
    val simulationHelp: String,
    val realHelp: String,
    val simulationEnabled: String,
    val realEnabled: String,
    val simulatedPrinterOk: String,
    val simulatedDrawerOk: String,
    val simulatedDiscovery: String,
    val historyTitle: String,
    val historyEmpty: String,
    val clearHistory: String,
    val previewTitle: String,
    val clearPreview: String,
    val viewPreview: String,
    val close: String,
    val virtualPrintReady: String,
    val eventMode: String,
    val eventPrinterTest: String,
    val eventDiscovery: String,
    val eventDrawer: String,
    val eventPrint: String,
    val simulatedResult: String
)

internal fun hardwareSimulationStrings(
    language: AppLanguage
): HardwareSimulationStrings =
    when (
        language
    ) {
        AppLanguage.NL ->
            HardwareSimulationStrings(
                hardwareMode = "Hardwaremodus",
                realHardware = "Echte hardware",
                simulation = "Simulatie",
                simulationBadge = "HARDWARE GESIMULEERD",
                simulationHelp = "Alleen printer en kassalade worden gesimuleerd. Kassa, rapporten en fiscale verwerking blijven echt.",
                realHelp = "Cookit communiceert rechtstreeks met de geconfigureerde printer en kassalade.",
                simulationEnabled = "Hardwaresimulatie geactiveerd.",
                realEnabled = "Echte hardware geactiveerd.",
                simulatedPrinterOk = "Virtuele printer reageert correct.",
                simulatedDrawerOk = "Virtuele kassalade geopend.",
                simulatedDiscovery = "Virtuele printerdetectie uitgevoerd.",
                historyTitle = "Simulatiegeschiedenis",
                historyEmpty = "Nog geen gesimuleerde hardwareactie.",
                clearHistory = "Geschiedenis wissen",
                previewTitle = "Virtueel afdrukvoorbeeld",
                clearPreview = "Voorbeeld wissen",
                viewPreview = "Voorbeeld bekijken",
                close = "Sluiten",
                virtualPrintReady = "Virtuele afdruk aangemaakt.",
                eventMode = "Hardwaremodus",
                eventPrinterTest = "Printertest",
                eventDiscovery = "Printerdetectie",
                eventDrawer = "Kassalade geopend",
                eventPrint = "Rapport afgedrukt",
                simulatedResult = "Gesimuleerd"
            )

        AppLanguage.EN ->
            HardwareSimulationStrings(
                hardwareMode = "Hardware mode",
                realHardware = "Real hardware",
                simulation = "Simulation",
                simulationBadge = "HARDWARE SIMULATED",
                simulationHelp = "Only the printer and cash drawer are simulated. Cash register, reports and fiscal processing remain real.",
                realHelp = "Cookit communicates directly with the configured printer and cash drawer.",
                simulationEnabled = "Hardware simulation enabled.",
                realEnabled = "Real hardware enabled.",
                simulatedPrinterOk = "Virtual printer responded successfully.",
                simulatedDrawerOk = "Virtual cash drawer opened.",
                simulatedDiscovery = "Virtual printer discovery completed.",
                historyTitle = "Simulation history",
                historyEmpty = "No simulated hardware action yet.",
                clearHistory = "Clear history",
                previewTitle = "Virtual print preview",
                clearPreview = "Clear preview",
                viewPreview = "View preview",
                close = "Close",
                virtualPrintReady = "Virtual print created.",
                eventMode = "Hardware mode",
                eventPrinterTest = "Printer test",
                eventDiscovery = "Printer discovery",
                eventDrawer = "Cash drawer opened",
                eventPrint = "Report printed",
                simulatedResult = "Simulated"
            )

        AppLanguage.DE ->
            HardwareSimulationStrings(
                hardwareMode = "Hardwaremodus",
                realHardware = "Echte Hardware",
                simulation = "Simulation",
                simulationBadge = "HARDWARE SIMULIERT",
                simulationHelp = "Nur Drucker und Kassenschublade werden simuliert. Kasse, Berichte und fiskalische Verarbeitung bleiben real.",
                realHelp = "Cookit kommuniziert direkt mit dem konfigurierten Drucker und der Kassenschublade.",
                simulationEnabled = "Hardwaresimulation aktiviert.",
                realEnabled = "Echte Hardware aktiviert.",
                simulatedPrinterOk = "Virtueller Drucker erfolgreich getestet.",
                simulatedDrawerOk = "Virtuelle Kassenschublade geöffnet.",
                simulatedDiscovery = "Virtuelle Druckersuche abgeschlossen.",
                historyTitle = "Simulationsverlauf",
                historyEmpty = "Noch keine simulierte Hardwareaktion.",
                clearHistory = "Verlauf löschen",
                previewTitle = "Virtuelle Druckvorschau",
                clearPreview = "Vorschau löschen",
                viewPreview = "Vorschau anzeigen",
                close = "Schließen",
                virtualPrintReady = "Virtueller Ausdruck erstellt.",
                eventMode = "Hardwaremodus",
                eventPrinterTest = "Druckertest",
                eventDiscovery = "Druckersuche",
                eventDrawer = "Kassenschublade geöffnet",
                eventPrint = "Bericht gedruckt",
                simulatedResult = "Simuliert"
            )

        else ->
            HardwareSimulationStrings(
                hardwareMode = "Mode matériel",
                realHardware = "Matériel réel",
                simulation = "Simulation",
                simulationBadge = "MATÉRIEL SIMULÉ",
                simulationHelp = "Seuls l’imprimante et le tiroir-caisse sont simulés. La caisse, les rapports et le traitement fiscal restent réels.",
                realHelp = "Cookit communique directement avec l’imprimante et le tiroir-caisse configurés.",
                simulationEnabled = "Simulation matérielle activée.",
                realEnabled = "Matériel réel activé.",
                simulatedPrinterOk = "Imprimante virtuelle opérationnelle.",
                simulatedDrawerOk = "Tiroir-caisse virtuel ouvert.",
                simulatedDiscovery = "Recherche virtuelle d’imprimante terminée.",
                historyTitle = "Historique de simulation",
                historyEmpty = "Aucune action matérielle simulée pour le moment.",
                clearHistory = "Effacer l’historique",
                previewTitle = "Aperçu d’impression virtuelle",
                clearPreview = "Effacer l’aperçu",
                viewPreview = "Voir l’aperçu",
                close = "Fermer",
                virtualPrintReady = "Impression virtuelle générée.",
                eventMode = "Mode matériel",
                eventPrinterTest = "Test imprimante",
                eventDiscovery = "Recherche imprimante",
                eventDrawer = "Ouverture du tiroir",
                eventPrint = "Impression rapport",
                simulatedResult = "Simulé"
            )
    }

internal fun hardwareSimulationEventLabel(
    event: be.cookit.pos.android.domain.HardwareSimulationEvent,
    strings: HardwareSimulationStrings
): String =
    when (
        event.action
    ) {
        "hardware_mode" ->
            strings.eventMode

        "printer_test" ->
            strings.eventPrinterTest

        "printer_discovery" ->
            strings.eventDiscovery

        "drawer_open" ->
            strings.eventDrawer

        "report_print" ->
            strings.eventPrint

        else ->
            strings.simulatedResult
    }

internal fun hardwareSimulationEventDetail(
    event: be.cookit.pos.android.domain.HardwareSimulationEvent,
    strings: HardwareSimulationStrings
): String? {
    val detail =
        event.detail
            ?.trim()
            ?.takeIf {
                it.isNotBlank()
            }
            ?: return null

    return when (
        event.action
    ) {
        "hardware_mode" ->
            when (
                detail
            ) {
                "SIMULATED" ->
                    strings.simulation

                "REAL" ->
                    strings.realHardware

                else ->
                    null
            }

        "printer_test",
        "drawer_open" ->
            when (
                detail
            ) {
                "ESC_POS" ->
                    "ESC/POS"

                "STAR" ->
                    "Star Micronics"

                else ->
                    null
            }

        "printer_discovery" ->
            detail
                .removePrefix(
                    "STAR:"
                )
                .replace(
                    '_',
                    ' '
                )
                .takeIf {
                    it.isNotBlank()
                }

        "report_print" -> {
            val parts =
                detail.split(
                    ":",
                    limit = 2
                )

            if (
                parts.size == 2
            ) {
                "${parts[0]} · #${parts[1]}"
            } else {
                null
            }
        }

        else ->
            null
    }
}

@Composable
private fun FiscalityScreen(
    state: PosUiState,
    vm: CookitPosViewModel
) {
    val fs = fiscalStrings(state.language)
    val context = LocalContext.current
    var fdmHost by remember(state.fdmSettings.host) { mutableStateOf(state.fdmSettings.host) }
    var fdmPort by remember(state.fdmSettings.port) { mutableStateOf(state.fdmSettings.port.toString()) }
    var fdmProvider by remember(state.fdmSettings.provider) { mutableStateOf(state.fdmSettings.provider) }
    val module2Mode = fdmProvider == be.cookit.pos.android.data.fiscal.FiscalFdmSettings.PROVIDER_MODULE2
    var module2Token by remember { mutableStateOf("") }
    var fiscalAgentDeviceId by remember(state.fiscalAgentDeviceHint) { mutableStateOf(state.fiscalAgentDeviceHint) }
    var fiscalAgentToken by remember { mutableStateOf("") }

    val cloudConnected = state.online && state.fiscalAgentHealth != FiscalAgentRuntimeState.HEALTH_OFFLINE
    val fdmConnected = state.fdmSettings.configured && if (state.fdmSettings.isModule2) {
        state.module2Status.connected
    } else {
        state.fdmReadiness.readyForFiscalization && state.fiscalAgentHealth != FiscalAgentRuntimeState.HEALTH_FDM_ERROR
    }
    val operational = state.fiscalAgentServiceRunning &&
        state.fiscalAgentHealth == FiscalAgentRuntimeState.HEALTH_CONNECTED
    val powerManager = remember(context) { context.getSystemService(PowerManager::class.java) }
    val batteryExempt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        powerManager.isIgnoringBatteryOptimizations(context.packageName)
    } else true

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(fs.centerTitle, fontSize = 28.sp, fontWeight = FontWeight.Black, color = CookitInk)
        Text("${state.user.branch} • ${fs.centerSubtitle}", color = CookitMuted)
        if (state.policy.canViewCashRegisterReports && !state.policy.canManageSettings) {
            Text(
                "Consultation fiscale uniquement • matériel: ${state.hardwareMode} • événements simulés: ${state.hardwareSimulationEvents.size}",
                color = CookitMuted,
                fontSize = 12.sp
            )
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = CookitSurface),
            shape = RoundedCornerShape(20.dp),
            border = BorderStroke(1.dp, CookitLine)
        ) {
            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = if (operational) CookitSoftGreen else CookitSoftOrange
                    ) {
                        Icon(
                            if (operational) Icons.Default.CheckCircle else Icons.Default.Warning,
                            contentDescription = null,
                            tint = if (operational) CookitGreen else CookitOrange,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text(
                            if (operational) fs.systemOperational else fs.systemAttention,
                            fontWeight = FontWeight.Black,
                            fontSize = 18.sp
                        )
                        Text(state.fiscalAgentHealth, color = fiscalHealthColor(state.fiscalAgentHealth), fontSize = 12.sp)
                    }
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    FiscalStatusTile(
                        modifier = Modifier.weight(1f),
                        label = fs.cloud,
                        value = if (cloudConnected) fs.connected else fs.offline,
                        good = cloudConnected
                    )
                    FiscalStatusTile(
                        modifier = Modifier.weight(1f),
                        label = fs.fdm,
                        value = if (fdmConnected) fs.connected else state.fiscalAgentHealth,
                        good = fdmConnected
                    )
                    FiscalStatusTile(
                        modifier = Modifier.weight(1f),
                        label = fs.agent,
                        value = if (state.fiscalAgentServiceRunning) fs.running else fs.stopped,
                        good = state.fiscalAgentServiceRunning
                    )
                    FiscalStatusTile(
                        modifier = Modifier.weight(1f),
                        label = fs.jobs,
                        value = state.fiscalAgentPendingOutcomes.toString(),
                        good = state.fiscalAgentPendingOutcomes == 0
                    )
                }
            }
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = CookitSurface),
            shape = RoundedCornerShape(20.dp),
            border = BorderStroke(1.dp, CookitLine)
        ) {
            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Security, null, tint = CookitInk)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(fs.fiscalAgent, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                        Text(
                            if (state.fiscalAgentConfigured) fs.deviceProvisioned else fs.deviceNotProvisioned,
                            color = if (state.fiscalAgentConfigured) CookitGreen else CookitMuted,
                            fontSize = 12.sp
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = fiscalHealthColor(state.fiscalAgentHealth).copy(alpha = 0.10f)
                    ) {
                        Text(
                            state.fiscalAgentHealth,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            color = fiscalHealthColor(state.fiscalAgentHealth),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    FiscalCompactMetric(Modifier.weight(1f), fs.lastHeartbeat, fiscalAgentAgeLabel(state.fiscalAgentLastHeartbeatEpochMs))
                    FiscalCompactMetric(Modifier.weight(1f), fs.lastPoll, fiscalAgentAgeLabel(state.fiscalAgentLastPollEpochMs))
                    FiscalCompactMetric(Modifier.weight(1f), fs.failures, state.fiscalAgentConsecutiveFailures.toString())
                    FiscalCompactMetric(Modifier.weight(1f), fs.watchdog, state.fiscalAgentWatchdogRestarts.toString())
                }

                if (state.fiscalAgentActiveJobId != null) {
                    Surface(shape = RoundedCornerShape(14.dp), color = CookitSoftOrange, contentColor = CookitInk) {
                        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.ReceiptLong, null, tint = CookitOrange)
                            Spacer(Modifier.width(8.dp))
                            Text("${fs.activeJob} #${state.fiscalAgentActiveJobId}", fontWeight = FontWeight.Bold)
                            Spacer(Modifier.weight(1f))
                            Text("${fs.phase}: ${state.fiscalAgentActiveJobPhase ?: "—"}", color = CookitMuted)
                        }
                    }
                }

                if (state.fiscalAgentRetryDisposition != null || state.fiscalAgentTerminalFailures > 0 || state.fiscalAgentManualHold) {
                    Text(fs.retryPolicy, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        FiscalCompactMetric(Modifier.weight(1f), fs.retryDisposition, state.fiscalAgentRetryDisposition ?: "—")
                        FiscalCompactMetric(Modifier.weight(1f), fs.retryAttempt, state.fiscalAgentRetryAttempt.toString())
                        FiscalCompactMetric(Modifier.weight(1f), fs.nextRetry, fiscalRetryLabel(state.fiscalAgentRetryAtEpochMs))
                        FiscalCompactMetric(Modifier.weight(1f), fs.terminalFailures, state.fiscalAgentTerminalFailures.toString())
                    }
                    if (state.fiscalAgentLastTerminalJobId != null) {
                        Text("${fs.lastTerminalJob}: #${state.fiscalAgentLastTerminalJobId}", color = CookitMuted, fontSize = 11.sp)
                    }
                }

                if (state.fiscalAgentManualHold) {
                    Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.errorContainer, contentColor = MaterialTheme.colorScheme.onErrorContainer) {
                        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.Warning, null, tint = MaterialTheme.colorScheme.error)
                                Spacer(Modifier.width(8.dp))
                                Text(fs.manualHoldTitle, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.error)
                            }
                            Text(fs.manualHoldMessage, color = CookitMuted, fontSize = 12.sp)
                            if (state.policy.canManageSettings && !state.demoMode) {
                                Button(onClick = vm::resumeFiscalAgentProcessing) { Text(fs.resumeProcessing) }
                            }
                        }
                    }
                }

                if (state.policy.canManageSettings && !state.demoMode) {
                    OutlinedTextField(
                        value = fiscalAgentDeviceId,
                        onValueChange = { fiscalAgentDeviceId = it.trim() },
                        label = { Text(fs.deviceId) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = fiscalAgentToken,
                        onValueChange = { fiscalAgentToken = it },
                        label = { Text(fs.deviceToken) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            vm.saveFiscalAgentCredentials(fiscalAgentDeviceId, fiscalAgentToken)
                            fiscalAgentToken = ""
                        }) { Text(fs.saveSecurely) }
                        OutlinedButton(onClick = vm::handshakeFiscalAgent, enabled = state.fiscalAgentConfigured) { Text(fs.handshake) }
                        OutlinedButton(onClick = vm::heartbeatFiscalAgent, enabled = state.fiscalAgentConfigured) { Text(fs.heartbeat) }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = vm::processNextFiscalAgentJob,
                            enabled = state.fiscalAgentConfigured && state.fdmReadiness.readyForFiscalization && !state.fiscalAgentBusy && !state.fiscalAgentAutoRunning
                        ) { Text(fs.processOneJob) }
                        if (state.fiscalAgentAutoRunning) {
                            Button(onClick = vm::stopFiscalAgentAuto) { Text(fs.stopAuto) }
                        } else {
                            Button(
                                onClick = vm::startFiscalAgentAuto,
                                enabled = state.fiscalAgentConfigured && state.fdmReadiness.readyForFiscalization && !state.fiscalAgentBusy
                            ) { Text(fs.startAuto) }
                        }
                        TextButton(onClick = vm::clearFiscalAgentCredentials, enabled = state.fiscalAgentConfigured) {
                            Text(fs.clearCredentials)
                        }
                    }
                }
            }
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = CookitSurface),
            shape = RoundedCornerShape(20.dp),
            border = BorderStroke(1.dp, CookitLine)
        ) {
            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Storage, null, tint = CookitInk)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(fs.fdm, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                        Text(
                            if (state.fdmSettings.configured) fs.configured else fs.notConfigured,
                            color = if (state.fdmSettings.configured) CookitGreen else CookitMuted,
                            fontSize = 12.sp
                        )
                    }
                    Text(
                        if (state.fdmSettings.isModule2) "Module2 • certification" else fs.productionMode,
                        color = if (state.fdmSettings.isModule2) CookitOrange else CookitGreen,
                        fontWeight = FontWeight.Bold,
                        fontSize = 11.sp
                    )
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    FiscalCompactMetric(Modifier.weight(1f), fs.provider, state.fdmSettings.provider)
                    FiscalCompactMetric(Modifier.weight(1f), fs.connection, if (fdmConnected) fs.connected else state.fiscalAgentHealth)
                    FiscalCompactMetric(Modifier.weight(1f), fs.pendingOutcomes, state.fiscalAgentPendingOutcomes.toString())
                    FiscalCompactMetric(Modifier.weight(1f), fs.lastReceipt, state.fiscalAgentLastReceipt ?: "—")
                }

                if (state.policy.canManageSettings) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = fdmProvider == be.cookit.pos.android.data.fiscal.FiscalFdmSettings.PROVIDER_CHECKBOX,
                            onClick = {
                                fdmProvider = be.cookit.pos.android.data.fiscal.FiscalFdmSettings.PROVIDER_CHECKBOX
                                if (fdmHost == "fdm.module2.be") fdmHost = ""
                                fdmPort = "443"
                            },
                            label = { Text("Checkbox") },
                            modifier = Modifier.weight(1f)
                        )
                        FilterChip(
                            selected = module2Mode,
                            onClick = {
                                fdmProvider = be.cookit.pos.android.data.fiscal.FiscalFdmSettings.PROVIDER_MODULE2
                                fdmHost = "fdm.module2.be"
                                fdmPort = "443"
                            },
                            label = { Text("Module2") },
                            leadingIcon = { Icon(Icons.Default.Api, null, Modifier.size(16.dp)) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                if (state.policy.canManageSettings) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = fdmHost,
                            onValueChange = { fdmHost = it.trim() },
                            label = { Text(fs.host) },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            enabled = true
                        )
                        OutlinedTextField(
                            value = fdmPort,
                            onValueChange = { fdmPort = it.filter(Char::isDigit).take(5) },
                            label = { Text(fs.port) },
                            modifier = Modifier.width(120.dp),
                            singleLine = true,
                            enabled = true
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { vm.saveFdmSettings(fdmHost, fdmPort, fdmProvider) }) { Text(fs.save) }
                        OutlinedButton(
                            onClick = { if (state.fdmSettings.isModule2) vm.testModule2Status() else vm.probeFdmConnectivity() },
                            enabled = !state.fdmProbeBusy && (!state.fdmSettings.isModule2 || state.module2TokenConfigured)
                        ) {
                            if (state.fdmProbeBusy) {
                                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(6.dp))
                            }
                            Text(fs.testConnection)
                        }
                    }
                }

                if (module2Mode && state.policy.canManageSettings) {
                    HorizontalDivider(color = CookitLine)
                    Text("Module2 simulator / FDM", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    OutlinedTextField(
                        value = module2Token,
                        onValueChange = { module2Token = it.trim() },
                        label = { Text("Bearer token") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedButton(
                            onClick = {
                                vm.saveModule2BearerToken(module2Token)
                                module2Token = ""
                            },
                            enabled = module2Token.isNotBlank()
                        ) { Text(fs.saveSecurely) }
                        TextButton(
                            onClick = vm::clearModule2BearerToken,
                            enabled = state.module2TokenConfigured
                        ) { Text(fs.clearCredentials) }
                        Text(
                            if (state.module2TokenConfigured) fs.configured else fs.notConfigured,
                            color = if (state.module2TokenConfigured) CookitGreen else CookitMuted,
                            fontSize = 11.sp
                        )
                    }
                }

                // Read-only Module2 status for authorized fiscal operators; credential fields
                // and all settings/agent control operations remain administrator-only.
                if (FiscalUiAccess.canReadModule2Status(
                        state.fdmSettings.isModule2, state.demoMode,
                        state.policy.canManageSettings, state.policy.canViewCashRegisterReports
                    )) {
                    if (!state.policy.canManageSettings) {
                        OutlinedButton(
                            onClick = vm::testModule2Status,
                            enabled = state.module2TokenConfigured && !state.fdmProbeBusy
                        ) {
                            if (state.fdmProbeBusy) {
                                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(6.dp))
                            }
                            Text(fs.testConnection)
                        }
                    }
                    OutlinedButton(
                        onClick = vm::exportModule2StatusEvidence,
                        enabled = state.module2TokenConfigured && !state.fdmProbeBusy
                    ) {
                        Icon(Icons.Default.Share, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Q100 / Q110 — ZIP")
                    }
                    state.module2EvidenceMessage?.let { Text(it, color = CookitMuted, fontSize = 11.sp) }
                    if (state.fdmProviderStatus.transportConnected) {
                        if (state.fdmProviderStatus.statusAvailable) {
                            val bufferLabel = state.fdmProviderStatus.bufferCapacityUsed?.let { value ->
                                if (value == value.toLong().toDouble()) "${value.toLong()}%" else String.format(Locale.US, "%.2f%%", value)
                            } ?: "—"
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                FiscalCompactMetric(Modifier.weight(1f), "FDM", state.fdmProviderStatus.fdmId ?: "—")
                                FiscalCompactMetric(Modifier.weight(1f), "Firmware", state.fdmProviderStatus.firmwareVersion ?: "—")
                                FiscalCompactMetric(Modifier.weight(1f), "Buffer", bufferLabel)
                                FiscalCompactMetric(Modifier.weight(1f), "Initialized", when (state.fdmProviderStatus.initialized) { true -> "Yes"; false -> "No"; null -> "—" })
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                FiscalCompactMetric(Modifier.weight(1f), "Warnings", state.fdmProviderStatus.warnings.size.toString())
                                FiscalCompactMetric(Modifier.weight(1f), "Errors", state.fdmProviderStatus.errors.size.toString())
                                FiscalCompactMetric(Modifier.weight(1f), "Schema", state.fdmProviderStatus.schemaVariant ?: "—")
                                FiscalCompactMetric(Modifier.weight(1f), "FDM time", state.fdmProviderStatus.fdmDateTime ?: "—")
                            }
                        }
                        Text(
                            buildString {
                                append(if (state.fdmProviderStatus.statusAvailable) "Module2 status OK" else "Module2 transport OK; status unavailable")
                                state.fdmProviderStatus.latencyMs?.let { append(" • ${it} ms") }
                            },
                            color = if (state.fdmProviderStatus.statusAvailable) CookitGreen else CookitOrange,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                        state.fdmProviderStatus.message?.takeIf { it.isNotBlank() }?.let { message ->
                            Text(message, color = CookitMuted, fontSize = 10.sp)
                        }
                        if (state.fdmProviderStatus.warnings.isNotEmpty()) {
                            Text("Warnings: ${state.fdmProviderStatus.warnings.joinToString(" | ")}", color = CookitOrange, fontSize = 10.sp)
                        }
                        if (state.fdmProviderStatus.errors.isNotEmpty()) {
                            Text("Errors: ${state.fdmProviderStatus.errors.joinToString(" | ")}", color = MaterialTheme.colorScheme.error, fontSize = 10.sp)
                        }
                        val q110Messages = state.fdmProviderStatus.q110Messages
                        if (q110Messages.keys.containsAll(listOf("EN","FR","NL","DE"))) {
                            Text("Q110 • EN / FR / NL / DE ✓", color = CookitGreen, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            for (language in listOf("EN","FR","NL","DE")) {
                                val group = q110Messages.getValue(language)
                                Text("$language • E ${group.errors.size} / W ${group.warnings.size} / I ${group.informations.size}", color = CookitMuted, fontSize = 10.sp)
                                for (warning in group.warnings) Text(warning.message, color = CookitOrange, fontSize = 10.sp)
                                for (error in group.errors) Text(error.message, color = MaterialTheme.colorScheme.error, fontSize = 10.sp)
                                for (info in group.informations) Text(info.message, color = CookitMuted, fontSize = 10.sp)
                            }
                        } else if (state.fdmSettings.isModule2 && state.fdmProviderStatus.statusAvailable) {
                            Text("Q110 • EN / FR / NL / DE —", color = CookitOrange, fontSize = 10.sp)
                        }
                    } else if (!state.module2Message.isNullOrBlank()) {
                        Text(state.module2Message, color = CookitMuted, fontSize = 11.sp)
                    }
                }

                if (state.fdmProbe.attempted) {
                    Text(
                        buildString {
                            append(if (state.fdmProbe.transportReady) fs.connected else fs.offline)
                            state.fdmProbe.httpStatus?.let { append(" • HTTP $it") }
                            if (state.fdmProbe.graphqlResponded) append(" • GraphQL")
                            state.fdmProbe.latencyMs?.let { append(" • ${it} ms") }
                        },
                        color = if (state.fdmProbe.transportReady) CookitGreen else MaterialTheme.colorScheme.error,
                        fontSize = 11.sp
                    )
                }

                if (state.policy.canManageSettings && !state.demoMode && state.fdmSettings.isModule2) {
                    HorizontalDivider(color = CookitLine)
                    Text("Pipeline fiscal automatique", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    Text(
                        "Cookit Cloud construit et fige le payload fiscal. L’agent Android transporte la requête canonique vers Module2 sans reconstruire les prix, TVA, remises ou moyens de paiement.",
                        color = CookitMuted,
                        fontSize = 10.sp
                    )
                }
            }
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = CookitSurface),
            shape = RoundedCornerShape(20.dp),
            border = BorderStroke(1.dp, CookitLine)
        ) {
            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.MonitorHeart, null, tint = CookitInk)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(fs.diagnostics, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                        Text(fs.recentActivity, color = CookitMuted, fontSize = 12.sp)
                    }
                    if (state.policy.canManageSettings && !state.demoMode) {
                        OutlinedButton(onClick = vm::exportFiscalDiagnostics) {
                            Icon(Icons.Default.Share, null, Modifier.size(17.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(fs.exportDiagnostic)
                        }
                    }
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    FiscalCompactMetric(Modifier.weight(1f), fs.health, state.fiscalAgentHealth)
                    FiscalCompactMetric(Modifier.weight(1f), fs.lastHeartbeat, fiscalAgentAgeLabel(state.fiscalAgentLastHeartbeatEpochMs))
                    FiscalCompactMetric(Modifier.weight(1f), fs.pendingOutcomes, state.fiscalAgentPendingOutcomes.toString())
                    FiscalCompactMetric(Modifier.weight(1f), fs.watchdog, state.fiscalAgentWatchdogRestarts.toString())
                }

                val exportMessage = when {
                    state.fiscalDiagnosticExportMessage == "exporting" -> fs.exporting
                    state.fiscalDiagnosticExportMessage == "export_ready" -> fs.exportReady
                    state.fiscalDiagnosticExportMessage == "history_cleared" -> fs.historyCleared
                    state.fiscalDiagnosticExportMessage?.startsWith("export_failed:") == true ->
                        "${fs.exportFailed}: ${state.fiscalDiagnosticExportMessage.substringAfter(':').take(120)}"
                    else -> null
                }
                exportMessage?.let { Text(it, color = CookitMuted, fontSize = 11.sp) }

                if (state.fiscalAgentDiagnostics.isEmpty()) {
                    Text(fs.noActivity, color = CookitMuted, fontSize = 12.sp)
                } else {
                    state.fiscalAgentDiagnostics.take(12).forEach { event ->
                        FiscalDiagnosticRow(event)
                    }
                }

                if (state.policy.canManageSettings && state.fiscalAgentDiagnostics.isNotEmpty()) {
                    TextButton(onClick = vm::clearFiscalDiagnostics) { Text(fs.clearHistory) }
                }
            }
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = CookitSurface),
            shape = RoundedCornerShape(20.dp),
            border = BorderStroke(1.dp, CookitLine)
        ) {
            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(fs.deviceResilience, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                FiscalResilienceRow(fs.autoStart, state.fiscalAgentAutoRunning, fs)
                FiscalResilienceRow(fs.backgroundExecution, state.fiscalAgentServiceRunning, fs)
                FiscalResilienceRow(fs.screenOffProtection, batteryExempt, fs)
                FiscalResilienceRow(fs.rebootRecovery, state.fiscalAgentAutoRunning, fs)
                FiscalResilienceRow(fs.durableJournal, state.fiscalLocalDbError == null, fs)
            }
        }

        val posStatusLabel =
            when (state.posMachineStatus) {
                "active" ->
                    fs.posAssigned

                "pending" ->
                    fs.posPendingApproval

                "declined" ->
                    fs.posDeclined

                "unassigned" ->
                    fs.posUnassigned

                else ->
                    fs.posUnavailable
            }

        Card(
            colors = CardDefaults.cardColors(containerColor = CookitSurface),
            shape = RoundedCornerShape(20.dp),
            border = BorderStroke(1.dp, CookitLine)
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(18.dp),
                verticalArrangement =
                    Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    fs.androidPosTitle,
                    fontWeight = FontWeight.Bold,
                    fontSize = 17.sp
                )

                Text(
                    fs.androidPosSubtitle,
                    color = CookitMuted,
                    fontSize = 12.sp
                )

                FiscalStatusTile(
                    modifier = Modifier.fillMaxWidth(),
                    label = fs.posAssignmentStatus,
                    value = posStatusLabel,
                    good =
                        state.posMachineStatus ==
                            "active"
                )

                state.posDeviceBindingError
                    ?.takeIf {
                        it.isNotBlank()
                    }
                    ?.let {
                        Text(
                            it,
                            color =
                                MaterialTheme
                                    .colorScheme
                                    .error,
                            fontSize = 11.sp
                        )
                    }

                if (
                    state.policy.canManageSettings
                    && !state.demoMode
                ) {
                    Row(
                        horizontalArrangement =
                            Arrangement.spacedBy(10.dp)
                    ) {
                        if (
                            state.posMachineStatus ==
                                "unassigned"
                        ) {
                            Button(
                                onClick =
                                    vm::assignCurrentPosDevice,
                                enabled =
                                    state.online
                                        && !state.posDeviceBindingBusy
                            ) {
                                Text(
                                    fs.assignThisPos
                                )
                            }
                        }

                        OutlinedButton(
                            onClick =
                                vm::refreshPosDeviceAssignment,
                            enabled =
                                state.online
                                    && !state.posDeviceBindingBusy
                        ) {
                            Text(
                                fs.refreshPosAssignment
                            )
                        }
                    }
                }
            }
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = CookitSurface),
            shape = RoundedCornerShape(20.dp),
            border = BorderStroke(1.dp, CookitLine)
        ) {
            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(fs.advanced, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                state.fiscalIdentity?.let { identity ->
                    FiscalAdvancedRow(fs.posDeviceId, identity.deviceId)
                    FiscalAdvancedRow(fs.runtimeId, identity.runtimeId)
                    FiscalAdvancedRow(fs.terminalId, identity.terminalId)
                }
                if (state.fiscalAgentConfigured) FiscalAdvancedRow(fs.deviceId, state.fiscalAgentDeviceHint)
                FiscalAdvancedRow(fs.provider, state.fdmSettings.provider)
            }
        }
    }
}

@Composable
private fun FiscalStatusTile(modifier: Modifier = Modifier, label: String, value: String, good: Boolean) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(14.dp),
        color = if (good) CookitSoftGreen else CookitSoftOrange,
        contentColor = CookitInk,
        border = BorderStroke(1.dp, if (good) CookitGreen.copy(alpha = 0.35f) else CookitOrange.copy(alpha = 0.45f))
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(label, color = CookitMuted, fontSize = 11.sp)
            Text(value, color = if (good) CookitGreen else CookitOrange, fontWeight = FontWeight.Bold, fontSize = 12.sp)
        }
    }
}

@Composable
private fun FiscalCompactMetric(modifier: Modifier = Modifier, label: String, value: String) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, color = CookitMuted, fontSize = 10.sp)
        Text(value, color = CookitInk, fontWeight = FontWeight.SemiBold, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun FiscalDiagnosticRow(event: be.cookit.pos.android.data.fiscal.FiscalAgentDiagnosticEntity) {
    val time = remember(event.createdAtEpochMs) {
        SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(event.createdAtEpochMs))
    }
    val color = fiscalHealthColor(event.health)
    Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), verticalAlignment = Alignment.Top) {
        Text(time, color = CookitMuted, fontSize = 10.sp, modifier = Modifier.width(62.dp))
        Surface(shape = RoundedCornerShape(9.dp), color = color.copy(alpha = 0.10f)) {
            Text(event.health, color = color, fontSize = 9.sp, modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp))
        }
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(
                buildString {
                    append(event.eventType)
                    event.jobId?.let { append(" • #$it") }
                    event.jobPhase?.let { append(" • $it") }
                },
                fontWeight = FontWeight.SemiBold,
                fontSize = 11.sp
            )
            event.message?.takeIf { it.isNotBlank() }?.let {
                Text(it.take(200), color = CookitMuted, fontSize = 10.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun FiscalResilienceRow(label: String, ok: Boolean, fs: FiscalUiStrings) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Icon(
            if (ok) Icons.Default.CheckCircle else Icons.Default.Cancel,
            contentDescription = null,
            tint = if (ok) CookitGreen else CookitMuted,
            modifier = Modifier.size(18.dp)
        )
        Spacer(Modifier.width(8.dp))
        Text(label, modifier = Modifier.weight(1f), fontSize = 12.sp)
        Text(if (ok) fs.enabled else fs.disabled, color = if (ok) CookitGreen else CookitMuted, fontSize = 11.sp)
    }
}

@Composable
private fun FiscalAdvancedRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = CookitMuted, fontSize = 11.sp, modifier = Modifier.width(120.dp))
        Text(value, color = CookitInk, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

private fun fiscalHealthColor(health: String): Color = when (health) {
    FiscalAgentRuntimeState.HEALTH_CONNECTED -> CookitGreen
    FiscalAgentRuntimeState.HEALTH_DEGRADED -> CookitOrange
    FiscalAgentRuntimeState.HEALTH_OFFLINE,
    FiscalAgentRuntimeState.HEALTH_FDM_ERROR,
    FiscalAgentRuntimeState.HEALTH_CONFIG_ERROR -> Color(0xFFB42318)
    else -> CookitMuted
}

@Composable
private fun SettingsRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    locked: Boolean = false
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = CookitSurface),
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, CookitLine)
    ) {
        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Surface(shape = RoundedCornerShape(14.dp), color = CookitCanvas) {
                Icon(icon, null, modifier = Modifier.padding(10.dp), tint = CookitInk)
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(title, fontWeight = FontWeight.Bold)
                Text(subtitle, color = CookitMuted, fontSize = 12.sp)
            }
            if (locked) Icon(Icons.Default.Lock, null, tint = CookitMuted)
            else Icon(Icons.Default.ChevronRight, null, tint = CookitMuted)
        }
    }
}

@Composable
private fun PlaceholderScreen(title: String, subtitle: String) {
    Box(Modifier.fillMaxSize().padding(20.dp)) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = CookitSurface),
            shape = RoundedCornerShape(24.dp)
        ) {
            Column(Modifier.padding(26.dp)) {
                Text(title, fontSize = 28.sp, fontWeight = FontWeight.Black)
                Text(subtitle, color = CookitMuted)
                Spacer(Modifier.height(16.dp))
                Text(
                    "Écran de parité préparé pour la vague suivante.",
                    color = CookitOrange,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}
