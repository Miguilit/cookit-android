package be.cookit.pos.android.ui

import android.app.Application
import android.content.Intent
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.core.content.FileProvider
import be.cookit.pos.android.BuildConfig
import be.cookit.pos.android.data.*
import be.cookit.pos.android.data.fiscal.*
import be.cookit.pos.android.domain.*
import be.cookit.pos.android.service.FiscalAgentServiceController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

private fun roundedCashTotal(amount: Double): Double {
    val cents = kotlin.math.round(amount * 100.0).toInt()
    val remainder = ((cents % 5) + 5) % 5
    val roundedCents = when (remainder) {
        0 -> cents
        1, 2 -> cents - remainder
        else -> cents + (5 - remainder)
    }
    return roundedCents / 100.0
}

private fun cashRoundingAmount(amount: Double): Double =
    kotlin.math.round((roundedCashTotal(amount) - amount) * 100.0) / 100.0

private inline fun <T> runCatchingPreservingCancellation(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Throwable) {
    Result.failure(error)
}

data class PosUiState(
    val authenticated: Boolean = false,
    val demoMode: Boolean = false,
    val loading: Boolean = false,
    val online: Boolean = false,
    val error: String? = null,
    val user: UserSession = UserSession(
        id = 0L,
        name = "",
        role = be.cookit.pos.android.domain.PosRole.CASHIER,
        restaurant = "",
        branch = ""
    ),
    val policy: NativePolicy = NativePolicy(
        profile = be.cookit.pos.android.domain.PosRole.CASHIER,
        cashSessionRequired = true,
        canManageSettings = false,
        canManagePrinters = false,
        canUsePos = false,
        canViewKds = false,
        canViewDelivery = false
    ),
    val categories: List<Category> = emptyList(),
    val products: List<Product> = emptyList(),
    val orders: List<PosOrder> = emptyList(),
    val tables: List<DiningTable> = emptyList(),
    val unreadInbound: Int = 0,

    // N1C: persistent operational notifications come from Laravel's
    // database notification channel. This state is intentionally
    // separate from unreadInbound, which remains the transient
    // new-order detector owned by the 2-second order polling loop.
    val notifications: List<PosNotificationItem> = emptyList(),
    val notificationsUnread: Int = 0,
    val notificationsBusy: Boolean = false,
    val notificationsError: String? = null,
    val notificationCenterOpen: Boolean = false,

    val lastSyncEpochMs: Long? = null,
    val language: AppLanguage = AppLanguage.FR,
    val cashRegisters: List<CashRegister> = emptyList(),
    val cashDenominations: List<CashDenomination> = emptyList(),
    val activeCashSession: CashSession? = null,
    val cashBusy: Boolean = false,
    val cashSummary: CashRegisterSummary? = null,
    val cashMovements: List<CashMovement> = emptyList(),
    val cashActionMessage: String? = null,
    val cashActionError: String? = null,
    val cashManagerBusy: Boolean = false,
    val cashReportBusy: Boolean = false,
    val cashReport: CashRegisterReport? = null,
    val cashReportError: String? = null,
    val cashReportPrintMessage: String? = null,
    val lastClosedCashSession: CashSession? = null,
    val checkoutBusy: Boolean = false,
    val checkoutMessage: String? = null,
    val checkoutError: String? = null,
    val checkoutNonce: Long = 0,
    val paymentSheetOpen: Boolean = false,
    val draftCart: List<CartLine> = emptyList(),
    val draftOrderType: OrderType = OrderType.DINE_IN,
    val draftTableId: Long? = null,
    val pendingRemoteOrderId: Long? = null,
    val resumedRemoteOrderId: Long? = null,
    val resumedRemoteOrderTotal: Double? = null,
    val openedOrderCode: String? = null,
    val orderLoadBusy: Boolean = false,
    val orderLoadError: String? = null,
    val orderCancelDialogOpen: Boolean = false,
    val orderCancelTarget: PosOrder? = null,
    val orderCancelReasons: List<be.cookit.pos.android.domain.OrderCancelReason> = emptyList(),
    val orderCancelReasonId: Long? = null,
    val orderCancelReasonText: String = "",
    val orderCancelBusy: Boolean = false,
    val orderCancelError: String? = null,
    val orderHistoryOpen: Boolean = false,
    val orderHistoryTarget: PosOrder? = null,
    val orderHistoryDetail: OrderHistoryDetail? = null,
    val orderHistoryFiscalDocuments: FiscalHistoryDocuments? = null,
    val orderHistoryFiscalError: String? = null,
    val orderHistoryFiscalPreview: FiscalPrintPayload? = null,
    val orderHistoryBusy: Boolean = false,
    val orderHistoryError: String? = null,
    val orderHistoryPrintBusy: Boolean = false,
    val orderHistoryPrintMessage: String? = null,
    val orderRefundDialogOpen: Boolean = false,
    val orderRefundContext: OrderRefundContext? = null,
    val orderRefundBusy: Boolean = false,
    val orderRefundError: String? = null,
    val orderRefundMessage: String? = null,
    val orderRefundPaymentId: Long? = null,
    val orderRefundReasonId: Long? = null,
    val orderRefundType: String = "full",
    val orderRefundPartialType: String = "half",
    val orderRefundAmountText: String = "",
    val orderRefundNotes: String = "",
    val certificationCapabilities: NativeCertificationCapabilities = NativeCertificationCapabilities(),
    val modifierDialogOpen: Boolean = false,
    val modifierBusy: Boolean = false,
    val modifierError: String? = null,
    val modifierProduct: Product? = null,
    val modifierGroups: List<NativeModifierGroup> = emptyList(),
    val selectedModifierIds: Set<Long> = emptySet(),
    val choiceDialogOpen: Boolean = false,
    val choiceError: String? = null,
    val choiceProduct: Product? = null,
    val selectedChoiceOptionIds: Map<Long, Set<Long>> = emptyMap(),
    val commercialSheetOpen: Boolean = false,
    val commercialBusy: Boolean = false,
    val commercialError: String? = null,
    val commercialMessage: String? = null,
    val commercialSnapshot: CommercialSnapshot? = null,
    val loyaltySummary: LoyaltySummary? = null,
    val selectedCustomer: PosCustomer? = null,
    val customerSearchQuery: String = "",
    val customerSearchResults: List<PosCustomer> = emptyList(),
    val customerLookupBusy: Boolean = false,
    val customerLookupError: String? = null,
    val kots: List<KotTicket> = emptyList(),
    val dashboard: be.cookit.pos.android.domain.DashboardSnapshot? = null,
    val deliveryExecutives: List<be.cookit.pos.android.domain.DeliveryExecutive> = emptyList(),
    val deliveryOrders: List<be.cookit.pos.android.domain.DeliveryOrderSummary> = emptyList(),
    val deliveryDetailsOpen: Boolean = false,
    val deliveryCustomerName: String = "",
    val deliveryCustomerPhone: String = "",
    val deliveryAddress: String = "",
    val deliveryExecutiveId: Long? = null,
    val deliveryFeeText: String = "0.00",
    val deliveryConfigBusy: Boolean = false,
    val deliveryConfigError: String? = null,
    val orderKotBusyIds: Set<Long> = emptySet(),
    val kdsBusyKotIds: Set<Long> = emptySet(),
    val kdsError: String? = null,
    val billingSheetOpen: Boolean = false,
    val billingBusy: Boolean = false,
    val billingError: String? = null,
    val billingContext: BillingContext? = null,
    val lastCashChange: Double? = null,
    val fiscalIdentity: FiscalRuntimeIdentity? = null,
    val posMachineId: Long? = null,
    val posMachinePublicId: String = "",
    val posMachineStatus: String = "",
    val posDeviceBindingBusy: Boolean = false,
    val posDeviceBindingError: String? = null,
    val fiscalLocalDbError: String? = null,
    val fiscalOutboxHealth: FiscalOutboxHealth = FiscalOutboxHealth(),
    val fiscalSyncMessage: String? = null,
    val fdmSettings: FiscalFdmSettings = FiscalFdmSettings(),
    val fdmReadiness: FiscalProviderReadiness = CheckboxFiscalProviderAdapter().readiness(FiscalFdmSettings()),
    val fdmMessage: String? = null,
    val fdmProbeBusy: Boolean = false,
    val fdmProbe: FdmConnectivityProbeResult = FdmConnectivityProbeResult(),
    val module2TokenConfigured: Boolean = false,
    val module2StatusBusy: Boolean = false,
    val module2Status: Module2StatusResult = Module2StatusResult(),
    val fdmProviderStatus: FiscalProviderStatus = FiscalProviderStatus(),
    val module2Message: String? = null,
    val module2EvidenceMessage: String? = null,
    val fiscalAgentConfigured: Boolean = false,
    val fiscalAgentDeviceHint: String = "",
    val fiscalAgentMessage: String? = null,
    val fiscalAgentBusy: Boolean = false,
    val fiscalAgentAutoRunning: Boolean = false,
    val fiscalAgentServiceRunning: Boolean = false,
    val fiscalAgentProcessedJobs: Int = 0,
    val fiscalAgentLastJobId: Long? = null,
    val fiscalAgentLastReceipt: String? = null,
    val fiscalAgentHealth: String = FiscalAgentRuntimeState.HEALTH_STOPPED,
    val fiscalAgentServiceStartedEpochMs: Long? = null,
    val fiscalAgentLastLoopTickEpochMs: Long? = null,
    val fiscalAgentLastHeartbeatEpochMs: Long? = null,
    val fiscalAgentLastPollEpochMs: Long? = null,
    val fiscalAgentLastPollAttemptEpochMs: Long? = null,
    val fiscalAgentLastSuccessEpochMs: Long? = null,
    val fiscalAgentLastErrorEpochMs: Long? = null,
    val fiscalAgentLastError: String? = null,
    val fiscalAgentConsecutiveFailures: Int = 0,
    val fiscalAgentWatchdogRestarts: Int = 0,
    val fiscalAgentWakeLockHeld: Boolean = false,
    val fiscalAgentPendingOutcomes: Int = 0,
    val fiscalAgentActiveJobId: Long? = null,
    val fiscalAgentActiveJobPhase: String? = null,
    val fiscalAgentRetryDisposition: String? = null,
    val fiscalAgentRetryAtEpochMs: Long? = null,
    val fiscalAgentRetryAttempt: Int = 0,
    val fiscalAgentTerminalFailures: Int = 0,
    val fiscalAgentLastTerminalJobId: Long? = null,
    val fiscalAgentManualHold: Boolean = false,
    val fiscalAgentDiagnostics: List<FiscalAgentDiagnosticEntity> = emptyList(),
    val fiscalDiagnosticExportMessage: String? = null,
    val printerProvider: PrinterProviderType = PrinterProviderType.ESC_POS,
    val printerHost: String = "",
    val printerPort: Int = 9100,
    val starIdentifier: String = "",
    val starInterface: StarInterfaceType = StarInterfaceType.LAN,
    val discoveredPrinters: List<DiscoveredPrinter> = emptyList(),
    val printerDiscoveryBusy: Boolean = false,
    val printerMessage: String? = null,
    val drawerOpenBusy: Boolean = false,
    val drawerOpenMessage: String? = null,
    val drawerOpenError: Boolean = false,
    val hardwareMode: HardwareMode = HardwareMode.REAL,
    val hardwareSimulationEvents: List<HardwareSimulationEvent> = emptyList(),
    val hardwareSimulationPreview: String? = null
)

class CookitPosViewModel(application: Application) : AndroidViewModel(application) {
    private val api = CookitHttpClient()
    private val sessionStore = SessionStore(application)
    private val pushRegistrationManager =
        be.cookit.pos.android.data.PushRegistrationManager(
            application,
            api
        )
    private val offlineBootstrapStore = OfflineBootstrapStore(application)
    private val draftStore = DraftOrderStore(application)
    private val printerStore = PrinterSettingsStore(application)
    private val nativeMutationOperationStore = NativeMutationOperationStore(application)
    private val modifierGroupCache = mutableMapOf<String, List<NativeModifierGroup>>()
    private val localDatabase = CookitLocalDatabase.get(application)
    private val fiscalRuntimeRepository = FiscalRuntimeRepository(localDatabase.fiscalRuntimeDao())
    private val fiscalOutboxRepository = FiscalOutboxRepository(localDatabase.fiscalOutboxDao())
    private val fiscalCloudClient = FiscalCloudClient()
    private val fiscalSyncEngine = FiscalSyncEngine(fiscalOutboxRepository, fiscalCloudClient)
    private val fdmSettingsStore = FiscalFdmSettingsStore(application)
    private val initialFdmSettings = fdmSettingsStore.load()
    private val fdmGraphqlClient = FdmGraphqlClient()
    private val module2CredentialStore =
        Module2CredentialStore(application)
    private val module2StatusClient =
        Module2StatusClient(application)
    private val fdmRuntime = FiscalFdmRuntime(
        client = fdmGraphqlClient,
        module2Client = module2StatusClient,
        module2CredentialStore = module2CredentialStore
    )
    private val fdmConnectivityProbe = FdmConnectivityProbe()
    private val fiscalAgentCredentialStore = FiscalAgentCredentialStore(application)
    private val fiscalAgentRuntimeStateStore = FiscalAgentRuntimeStateStore(application)
    private val fiscalAgentDiagnosticDao = localDatabase.fiscalAgentDiagnosticDao()
    private val fiscalDiagnosticExporter = FiscalDiagnosticExporter(
        application,
        fiscalAgentDiagnosticDao,
        fiscalRuntimeRepository,
        fiscalAgentRuntimeStateStore,
        fdmSettingsStore
    )
    private val storedFiscalAgentRuntimeState = fiscalAgentRuntimeStateStore.load()
    private val fiscalAgentClient = FiscalAgentClient()
    private val fiscalAgentRunner = FiscalAgentRunner(fiscalAgentClient, fdmRuntime, localDatabase.fiscalAgentOutcomeDao())
    private val drawerOpenPrefs = application.getSharedPreferences(
        "cookit.m131.drawer-open.v1", android.content.Context.MODE_PRIVATE
    )
    private val printerService = EscPosPrinterService()
    private val starPrinterService = StarPrinterService(application)
    private val starDiscoveryService = StarDiscoveryService(application)
    private var persistedDraft = draftStore.load()

    private val _ui = MutableStateFlow(
        PosUiState(
            language = sessionStore.language(),
            draftOrderType = persistedDraft.orderType,
            draftTableId = persistedDraft.tableId,
            pendingRemoteOrderId = persistedDraft.pendingOrderId,
            fdmSettings = initialFdmSettings,
            fdmReadiness = fdmRuntime.readiness(initialFdmSettings),
            module2TokenConfigured = module2CredentialStore.configured(),
            fiscalAgentConfigured = fiscalAgentCredentialStore.configured(),
            fiscalAgentDeviceHint = fiscalAgentCredentialStore.deviceHint(),
            fiscalAgentAutoRunning = storedFiscalAgentRuntimeState.autoEnabled,
            fiscalAgentServiceRunning = storedFiscalAgentRuntimeState.serviceRunning,
            fiscalAgentBusy = storedFiscalAgentRuntimeState.serviceBusy,
            fiscalAgentMessage = storedFiscalAgentRuntimeState.lastMessage,
            fiscalAgentProcessedJobs = storedFiscalAgentRuntimeState.processedJobs,
            fiscalAgentLastJobId = storedFiscalAgentRuntimeState.lastJobId,
            fiscalAgentLastReceipt = storedFiscalAgentRuntimeState.lastReceipt,
            fiscalAgentHealth = storedFiscalAgentRuntimeState.health,
            fiscalAgentServiceStartedEpochMs = storedFiscalAgentRuntimeState.serviceStartedEpochMs,
            fiscalAgentLastLoopTickEpochMs = storedFiscalAgentRuntimeState.lastLoopTickEpochMs,
            fiscalAgentLastHeartbeatEpochMs = storedFiscalAgentRuntimeState.lastHeartbeatEpochMs,
            fiscalAgentLastPollEpochMs = storedFiscalAgentRuntimeState.lastPollEpochMs,
            fiscalAgentLastPollAttemptEpochMs = storedFiscalAgentRuntimeState.lastPollAttemptEpochMs,
            fiscalAgentLastSuccessEpochMs = storedFiscalAgentRuntimeState.lastSuccessEpochMs,
            fiscalAgentLastErrorEpochMs = storedFiscalAgentRuntimeState.lastErrorEpochMs,
            fiscalAgentLastError = storedFiscalAgentRuntimeState.lastError,
            fiscalAgentConsecutiveFailures = storedFiscalAgentRuntimeState.consecutiveFailures,
            fiscalAgentWatchdogRestarts = storedFiscalAgentRuntimeState.watchdogRestarts,
            fiscalAgentWakeLockHeld = storedFiscalAgentRuntimeState.wakeLockHeld,
            fiscalAgentPendingOutcomes = storedFiscalAgentRuntimeState.pendingOutcomeCount,
            fiscalAgentActiveJobId = storedFiscalAgentRuntimeState.activeJobId,
            fiscalAgentActiveJobPhase = storedFiscalAgentRuntimeState.activeJobPhase,
            fiscalAgentRetryDisposition = storedFiscalAgentRuntimeState.retryDisposition,
            fiscalAgentRetryAtEpochMs = storedFiscalAgentRuntimeState.retryAtEpochMs,
            fiscalAgentRetryAttempt = storedFiscalAgentRuntimeState.retryAttempt,
            fiscalAgentTerminalFailures = storedFiscalAgentRuntimeState.terminalFailures,
            fiscalAgentLastTerminalJobId = storedFiscalAgentRuntimeState.lastTerminalJobId,
            fiscalAgentManualHold = storedFiscalAgentRuntimeState.manualHold,
            printerProvider = printerStore.provider(),
            printerHost = printerStore.host(),
            printerPort = printerStore.port(),
            starIdentifier = printerStore.starIdentifier(),
            starInterface = printerStore.starInterface(),
            hardwareMode = printerStore.hardwareMode(),
            hardwareSimulationEvents =
                printerStore.simulationEvents(),
            hardwareSimulationPreview =
                printerStore.lastSimulationPreview()
        )
    )
    val ui: StateFlow<PosUiState> = _ui.asStateFlow()

    private var token: String? = null
    private var pollingJob: Job? = null
    private var notificationPollingJob: Job? = null
    private var fiscalSyncJob: Job? = null
    private var fiscalAgentStateMirrorJob: Job? = null
    private val knownOrderIds = linkedSetOf<Long>()
    private val knownNotificationIds = linkedSetOf<String>()
    private var notificationFeedPrimed = false
    private val tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 80)

    init {
        api.languageCode = sessionStore.language().code
        startFiscalAgentStateMirror()
        viewModelScope.launch { initializeFiscalRuntime() }

        val restoredToken = sessionStore.token()
        val restoredEmail = sessionStore.email()

        if (
            !restoredToken.isNullOrBlank() &&
            !restoredEmail.isNullOrBlank()
        ) {
            token = restoredToken

            _ui.update {
                it.copy(
                    loading = true,
                    error = null
                )
            }

            viewModelScope.launch {
                bootstrap(restoredEmail)
            }
        } else if (
            !restoredToken.isNullOrBlank() ||
            !restoredEmail.isNullOrBlank()
        ) {
            /*
             * Incomplete legacy session: never keep a half-valid identity.
             * A normal login will recreate token + email atomically.
             */
            sessionStore.clearSession()
        }
    }

    fun login(email: String, password: String) {
        if (email.isBlank() || password.isBlank()) {
            _ui.update { it.copy(error = "E-mail et mot de passe requis.") }
            return
        }
        viewModelScope.launch {
            _ui.update { it.copy(loading = true, error = null) }
            runCatching {
                val newToken = api.login(email, password)
                token = newToken
                sessionStore.save(newToken, email.trim())

                knownOrderIds.clear()
                knownNotificationIds.clear()
                notificationFeedPrimed = false

                bootstrap(email.trim())
            }.onFailure { throwable ->
                token = null
                sessionStore.clearSession()
                _ui.update { it.copy(authenticated = false, loading = false, online = false, error = readableError(throwable)) }
            }
        }
    }

    fun logout() {
        pollingJob?.cancel()
        notificationPollingJob?.cancel()
        fiscalSyncJob?.cancel()
        token = null
        knownOrderIds.clear()
        knownNotificationIds.clear()
        notificationFeedPrimed = false
        sessionStore.clearSession()
        offlineBootstrapStore.clear()
        draftStore.clear()
        persistedDraft = PersistedDraft()
        _ui.update {
            PosUiState(
                language = it.language,
                fiscalIdentity = it.fiscalIdentity,
                fiscalLocalDbError = it.fiscalLocalDbError,
                fiscalOutboxHealth = it.fiscalOutboxHealth,
                fiscalSyncMessage = it.fiscalSyncMessage,
                fdmSettings = it.fdmSettings,
                fdmReadiness = it.fdmReadiness,
                fdmMessage = it.fdmMessage,
                fdmProbe = it.fdmProbe,
                fiscalAgentConfigured = it.fiscalAgentConfigured,
                fiscalAgentDeviceHint = it.fiscalAgentDeviceHint,
                fiscalAgentMessage = it.fiscalAgentMessage,
                fiscalAgentBusy = it.fiscalAgentBusy,
                fiscalAgentAutoRunning = it.fiscalAgentAutoRunning,
                fiscalAgentServiceRunning = it.fiscalAgentServiceRunning,
                fiscalAgentProcessedJobs = it.fiscalAgentProcessedJobs,
                fiscalAgentLastJobId = it.fiscalAgentLastJobId,
                fiscalAgentLastReceipt = it.fiscalAgentLastReceipt,
                printerProvider = it.printerProvider,
                printerHost = it.printerHost,
                printerPort = it.printerPort,
                starIdentifier = it.starIdentifier,
                starInterface = it.starInterface,
                hardwareMode = it.hardwareMode,
                hardwareSimulationEvents =
                    it.hardwareSimulationEvents,
                hardwareSimulationPreview =
                    it.hardwareSimulationPreview
            )
        }
    }

    fun setLanguage(language: AppLanguage) {
        sessionStore.saveLanguage(language)
        api.languageCode = language.code
        modifierGroupCache.clear()
        _ui.update { it.copy(language = language) }
        if (token != null) refresh()
    }

    fun saveFdmSettings(host: String, portText: String, provider: String) {
        val selectedProvider = when (provider) {
            FiscalFdmSettings.PROVIDER_MODULE2 -> FiscalFdmSettings.PROVIDER_MODULE2
            else -> FiscalFdmSettings.PROVIDER_CHECKBOX
        }
        val module2Selected = selectedProvider == FiscalFdmSettings.PROVIDER_MODULE2
        val port = portText.toIntOrNull()?.coerceIn(1, 65535) ?: 443
        val normalizedHost = if (module2Selected && host.isBlank()) {
            "fdm.module2.be"
        } else {
            host.trim()
        }
        val settings = FiscalFdmSettings(
            provider = selectedProvider,
            host = normalizedHost,
            port = port,
            path = if (module2Selected) "/graphql/" else "/graphql",
            useTls = true
        )
        val readiness = fdmRuntime.readiness(settings)
        val previousSettings = _ui.value.fdmSettings
        val runtimeBeforeSave = fiscalAgentRuntimeStateStore.load()
        val mustStopAuto = runtimeBeforeSave.autoEnabled &&
            (previousSettings.provider != settings.provider || !readiness.readyForFiscalization)
        if (mustStopAuto) {
            FiscalAgentServiceController.stop(getApplication())
        }

        fdmSettingsStore.save(settings)
        _ui.update {
            it.copy(
                fdmSettings = settings,
                fdmReadiness = readiness,
                fdmMessage = when {
                    !settings.configured -> null
                    settings.isModule2 && !module2CredentialStore.configured() -> "module2_token_required"
                    settings.isModule2 -> "module2_status_ready_for_test"
                    else -> "transport_configured_mapping_gated"
                },
                module2TokenConfigured = module2CredentialStore.configured(),
                module2Message = null,
                module2Status = if (module2Selected) it.module2Status else Module2StatusResult(),
                fdmProviderStatus = if (module2Selected) it.fdmProviderStatus else FiscalProviderStatus(),
                fiscalAgentAutoRunning = if (mustStopAuto) false else it.fiscalAgentAutoRunning,
                fiscalAgentServiceRunning = if (mustStopAuto) false else it.fiscalAgentServiceRunning,
                fiscalAgentBusy = if (mustStopAuto) false else it.fiscalAgentBusy,
                fiscalAgentMessage = if (mustStopAuto) "auto_stopped_provider_change" else it.fiscalAgentMessage
            )
        }
    }

    fun saveModule2BearerToken(token: String) {
        if (!_ui.value.policy.canManageSettings || _ui.value.demoMode) return
        runCatching { module2CredentialStore.saveBearerToken(token) }
            .onSuccess {
                _ui.update { it.copy(module2TokenConfigured = true, module2Message = "module2_token_saved") }
            }
            .onFailure { error ->
                _ui.update { it.copy(module2Message = "module2_token_save_failed:${error.message.orEmpty()}") }
            }
    }

    fun clearModule2BearerToken() {
        if (!_ui.value.policy.canManageSettings) return
        module2CredentialStore.clear()
        _ui.update {
            it.copy(
                module2TokenConfigured = false,
                module2Status = Module2StatusResult(),
                fdmProviderStatus = FiscalProviderStatus(),
                module2Message = "module2_token_cleared"
            )
        }
    }

    fun testModule2Status() {
        val state = _ui.value
        if (!FiscalUiAccess.canReadModule2Status(
                state.fdmSettings.isModule2, state.demoMode,
                state.policy.canManageSettings, state.policy.canViewCashRegisterReports
            )) return
        val settings = state.fdmSettings
        if (!settings.isModule2 || !settings.configured) {
            _ui.update { it.copy(module2Message = "module2_not_configured") }
            return
        }
        val token = module2CredentialStore.loadBearerToken()
        if (token.isNullOrBlank()) {
            _ui.update { it.copy(module2TokenConfigured = false, module2Message = "module2_token_required") }
            return
        }

        viewModelScope.launch {
            _ui.update { it.copy(module2StatusBusy = true, fdmProbeBusy = true, module2Message = "module2_status_running") }
            try {
                val result = module2StatusClient.status(settings, token)
                val probe = FdmConnectivityProbeResult(
                    endpoint = result.endpoint,
                    attempted = true,
                    tlsConnected = result.connected,
                    httpStatus = result.httpStatus,
                    graphqlResponded = result.connected,
                    latencyMs = result.latencyMs,
                    message = result.message
                )
                _ui.update {
                    it.copy(
                        module2StatusBusy = false,
                        fdmProbeBusy = false,
                        module2Status = result,
                        fdmProviderStatus = result.normalized(),
                        fdmProbe = probe,
                        module2Message = when {
                            result.statusAvailable -> "module2_status_ok"
                            result.connected -> "module2_transport_ok_status_unavailable:${result.message.orEmpty()}"
                            else -> "module2_status_failed:${result.message.orEmpty()}"
                        },
                        fdmMessage = if (result.connected) "probe_reachable" else "probe_failed"
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                val message = error.message.orEmpty().ifBlank { error::class.java.simpleName }
                _ui.update {
                    it.copy(
                        module2StatusBusy = false,
                        fdmProbeBusy = false,
                        module2Status = Module2StatusResult(message = message),
                        fdmProviderStatus = FiscalProviderStatus(
                            provider = FiscalFdmSettings.PROVIDER_MODULE2,
                            message = message
                        ),
                        fdmProbe = FdmConnectivityProbeResult(
                            endpoint = settings.endpoint.orEmpty(),
                            attempted = true,
                            message = message
                        ),
                        module2Message = "module2_status_failed:$message",
                        fdmMessage = "probe_failed"
                    )
                }
            }
        }
    }

    /**
     * Intentionally does not send a GraphQL fiscal mutation. This exposes the permanent provider
     * boundary to the UI while the certified Checkbox signSale input mapping remains unavailable.
     */
    fun probeFdmConnectivity() {
        val settings = _ui.value.fdmSettings
        viewModelScope.launch {
            _ui.update { it.copy(fdmProbeBusy = true, fdmMessage = "probe_running") }
            val result = fdmConnectivityProbe.probe(settings)
            _ui.update {
                it.copy(
                    fdmProbeBusy = false,
                    fdmProbe = result,
                    fdmMessage = if (result.transportReady) "probe_reachable" else "probe_failed"
                )
            }
        }
    }

    fun saveFiscalAgentCredentials(deviceId: String, deviceToken: String) {
        if (!_ui.value.policy.canManageSettings || _ui.value.demoMode) {
            _ui.update { it.copy(fiscalAgentMessage = "forbidden") }
            return
        }
        val credentials = FiscalAgentCredentials(deviceId.trim(), deviceToken)
        if (!credentials.configured) {
            _ui.update { it.copy(fiscalAgentMessage = "credentials_incomplete") }
            return
        }
        runCatching { fiscalAgentCredentialStore.save(credentials) }
            .onSuccess {
                _ui.update {
                    it.copy(
                        fiscalAgentConfigured = true,
                        fiscalAgentDeviceHint = credentials.deviceId,
                        fiscalAgentMessage = "credentials_saved"
                    )
                }
            }
            .onFailure { error ->
                _ui.update { it.copy(fiscalAgentMessage = error.message ?: "credentials_failed") }
            }
    }

    fun clearFiscalAgentCredentials() {
        if (!_ui.value.policy.canManageSettings) return
        FiscalAgentServiceController.stop(getApplication())
        fiscalAgentCredentialStore.clear()
        fiscalAgentRuntimeStateStore.clear()
        _ui.update {
            it.copy(
                fiscalAgentConfigured = false,
                fiscalAgentDeviceHint = "",
                fiscalAgentMessage = "credentials_cleared",
                fiscalAgentBusy = false,
                fiscalAgentAutoRunning = false,
                fiscalAgentServiceRunning = false,
                fiscalAgentProcessedJobs = 0,
                fiscalAgentLastJobId = null,
                fiscalAgentLastReceipt = null,
                fiscalAgentHealth = FiscalAgentRuntimeState.HEALTH_STOPPED,
                fiscalAgentServiceStartedEpochMs = null,
                fiscalAgentLastLoopTickEpochMs = null,
                fiscalAgentLastHeartbeatEpochMs = null,
                fiscalAgentLastPollEpochMs = null,
                fiscalAgentLastPollAttemptEpochMs = null,
                fiscalAgentLastSuccessEpochMs = null,
                fiscalAgentLastErrorEpochMs = null,
                fiscalAgentLastError = null,
                fiscalAgentConsecutiveFailures = 0,
                fiscalAgentWatchdogRestarts = 0,
                fiscalAgentWakeLockHeld = false,
                fiscalAgentPendingOutcomes = 0,
                fiscalAgentActiveJobId = null,
                fiscalAgentActiveJobPhase = null,
                fiscalAgentRetryDisposition = null,
                fiscalAgentRetryAtEpochMs = null,
                fiscalAgentRetryAttempt = 0,
                fiscalAgentTerminalFailures = 0,
                fiscalAgentLastTerminalJobId = null,
                fiscalAgentManualHold = false
            )
        }
    }

    fun handshakeFiscalAgent() {
        if (!_ui.value.policy.canManageSettings || _ui.value.demoMode) {
            _ui.update { it.copy(fiscalAgentMessage = "forbidden") }
            return
        }
        val credentials = fiscalAgentCredentialStore.load()
        val identity = _ui.value.fiscalIdentity
        if (credentials == null || identity == null) {
            _ui.update { it.copy(fiscalAgentMessage = "credentials_or_identity_missing") }
            return
        }
        viewModelScope.launch {
            _ui.update { it.copy(fiscalAgentMessage = "handshake_running") }
            runCatching {
                fiscalAgentClient.handshake(
                    credentials,
                    fiscalAgentClient.defaultHandshakePayload(identity, _ui.value.fdmSettings)
                )
            }.onSuccess {
                _ui.update { it.copy(fiscalAgentMessage = "handshake_ok") }
            }.onFailure { error ->
                _ui.update { it.copy(fiscalAgentMessage = "handshake_failed:${error.message.orEmpty()}") }
            }
        }
    }

    fun heartbeatFiscalAgent() {
        if (!_ui.value.policy.canManageSettings || _ui.value.demoMode) {
            _ui.update { it.copy(fiscalAgentMessage = "forbidden") }
            return
        }
        val credentials = fiscalAgentCredentialStore.load()
        val identity = _ui.value.fiscalIdentity
        if (credentials == null || identity == null) {
            _ui.update { it.copy(fiscalAgentMessage = "credentials_or_identity_missing") }
            return
        }
        viewModelScope.launch {
            _ui.update { it.copy(fiscalAgentMessage = "heartbeat_running") }
            val payload = fiscalAgentClient.defaultHeartbeatPayload(identity, _ui.value.fdmSettings)
            runCatching { fiscalAgentClient.heartbeat(credentials, payload) }
                .onSuccess { _ui.update { it.copy(fiscalAgentMessage = "heartbeat_ok") } }
                .onFailure { error ->
                    _ui.update { it.copy(fiscalAgentMessage = "heartbeat_failed:${error.message.orEmpty()}") }
                }
        }
    }

    fun processNextFiscalAgentJob() {
        if (_ui.value.fiscalAgentAutoRunning || _ui.value.fiscalAgentBusy) return
        if (!canRunFiscalAgent()) return
        viewModelScope.launch { processFiscalAgentIteration(auto = false) }
    }

    fun startFiscalAgentAuto() {
        if (_ui.value.fiscalAgentAutoRunning) return
        if (!canRunFiscalAgent()) return

        FiscalAgentServiceController.start(getApplication())
        val persisted = fiscalAgentRuntimeStateStore.load()
        _ui.update {
            it.copy(
                fiscalAgentAutoRunning = true,
                fiscalAgentServiceRunning = persisted.serviceRunning,
                fiscalAgentMessage = "auto_started"
            )
        }
    }

    fun stopFiscalAgentAuto() {
        FiscalAgentServiceController.stop(getApplication())
        _ui.update {
            it.copy(
                fiscalAgentAutoRunning = false,
                fiscalAgentServiceRunning = false,
                fiscalAgentBusy = false,
                fiscalAgentMessage = "auto_stopped"
            )
        }
    }

    fun resumeFiscalAgentProcessing() {
        if (!_ui.value.policy.canManageSettings || _ui.value.demoMode) return
        val before = fiscalAgentRuntimeStateStore.load()
        if (!before.manualHold) return
        fiscalAgentRuntimeStateStore.clearManualHold()
        viewModelScope.launch {
            runCatching {
                FiscalAgentDiagnosticLogger(fiscalAgentDiagnosticDao, fiscalAgentRuntimeStateStore).record(
                    eventType = FiscalAgentDiagnosticLogger.EVENT_MANUAL_RESUME,
                    health = FiscalAgentRuntimeState.HEALTH_STARTING,
                    jobId = before.activeJobId,
                    jobPhase = FiscalAgentRuntimeStateStore.PHASE_MANUAL_HOLD,
                    provider = _ui.value.fdmSettings.provider,
                    runtimeId = _ui.value.fiscalIdentity?.runtimeId,
                    message = "manual_resume"
                )
            }
        }
        if (fiscalAgentRuntimeStateStore.load().autoEnabled) {
            FiscalAgentServiceController.resumeIfEnabled(getApplication())
        }
        _ui.update { it.copy(fiscalAgentMessage = "manual_resume") }
    }

    private fun maybeResumeFiscalAgentAuto() {
        if (!fiscalAgentRuntimeStateStore.load().autoEnabled) return
        if (!_ui.value.authenticated || _ui.value.demoMode) return
        if (!_ui.value.policy.canManageSettings) return
        if (!fiscalAgentCredentialStore.configured()) return
        val identity = _ui.value.fiscalIdentity ?: return
        if (identity.restaurantId == null || identity.branchId == null) return
        if (!canRunFiscalAgent()) return

        FiscalAgentServiceController.resumeIfEnabled(getApplication())
        _ui.update { it.copy(fiscalAgentAutoRunning = true, fiscalAgentMessage = "auto_resumed") }
    }

    private fun startFiscalAgentStateMirror() {
        if (fiscalAgentStateMirrorJob?.isActive == true) return
        fiscalAgentStateMirrorJob = viewModelScope.launch {
            while (isActive) {
                val persisted = fiscalAgentRuntimeStateStore.load()
                val diagnostics = try {
                    fiscalAgentDiagnosticDao.latest(60)
                } catch (_: Throwable) {
                    _ui.value.fiscalAgentDiagnostics
                }
                _ui.update { current ->
                    current.copy(
                        fiscalAgentAutoRunning = persisted.autoEnabled,
                        fiscalAgentServiceRunning = persisted.serviceRunning,
                        fiscalAgentBusy = if (persisted.autoEnabled) persisted.serviceBusy else current.fiscalAgentBusy,
                        fiscalAgentProcessedJobs = persisted.processedJobs,
                        fiscalAgentLastJobId = persisted.lastJobId,
                        fiscalAgentLastReceipt = persisted.lastReceipt,
                        fiscalAgentHealth = persisted.health,
                        fiscalAgentServiceStartedEpochMs = persisted.serviceStartedEpochMs,
                        fiscalAgentLastLoopTickEpochMs = persisted.lastLoopTickEpochMs,
                        fiscalAgentLastHeartbeatEpochMs = persisted.lastHeartbeatEpochMs,
                        fiscalAgentLastPollEpochMs = persisted.lastPollEpochMs,
                        fiscalAgentLastPollAttemptEpochMs = persisted.lastPollAttemptEpochMs,
                        fiscalAgentLastSuccessEpochMs = persisted.lastSuccessEpochMs,
                        fiscalAgentLastErrorEpochMs = persisted.lastErrorEpochMs,
                        fiscalAgentLastError = persisted.lastError,
                        fiscalAgentConsecutiveFailures = persisted.consecutiveFailures,
                        fiscalAgentWatchdogRestarts = persisted.watchdogRestarts,
                        fiscalAgentWakeLockHeld = persisted.wakeLockHeld,
                        fiscalAgentPendingOutcomes = persisted.pendingOutcomeCount,
                        fiscalAgentActiveJobId = persisted.activeJobId,
                        fiscalAgentActiveJobPhase = persisted.activeJobPhase,
                        fiscalAgentRetryDisposition = persisted.retryDisposition,
                        fiscalAgentRetryAtEpochMs = persisted.retryAtEpochMs,
                        fiscalAgentRetryAttempt = persisted.retryAttempt,
                        fiscalAgentTerminalFailures = persisted.terminalFailures,
                        fiscalAgentLastTerminalJobId = persisted.lastTerminalJobId,
                        fiscalAgentManualHold = persisted.manualHold,
                        fiscalAgentDiagnostics = diagnostics,
                        fiscalAgentMessage = if (persisted.autoEnabled || persisted.serviceRunning) {
                            persisted.lastMessage ?: current.fiscalAgentMessage
                        } else {
                            current.fiscalAgentMessage
                        }
                    )
                }
                delay(1_000L)
            }
        }
    }

    fun exportModule2StatusEvidence() {
        val state = _ui.value
        if (!FiscalUiAccess.canReadModule2Status(
                state.fdmSettings.isModule2, state.demoMode,
                state.policy.canManageSettings, state.policy.canViewCashRegisterReports
            ) || state.fdmProbeBusy) return
        val bearer = module2CredentialStore.loadBearerToken()
        if (bearer.isNullOrBlank()) {
            _ui.update { it.copy(module2EvidenceMessage = "Module2: token not configured") }
            return
        }
        viewModelScope.launch {
            _ui.update { it.copy(fdmProbeBusy = true, module2EvidenceMessage = "Q100/Q110…") }
            try {
                val file = module2StatusClient.exportStatusEvidence(state.fdmSettings, bearer)
                val app = getApplication<Application>()
                val uri = FileProvider.getUriForFile(app, "${BuildConfig.APPLICATION_ID}.fileprovider", file)
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = "application/zip"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                app.startActivity(Intent.createChooser(share, "Q100 / Q110").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
                _ui.update { it.copy(module2EvidenceMessage = "Q100 / Q110 ✓ — ZIP") }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                _ui.update { it.copy(module2EvidenceMessage = "Q100 / Q110 — Export failed") }
            } finally {
                _ui.update { it.copy(fdmProbeBusy = false) }
            }
        }
    }

    fun exportFiscalDiagnostics() {
        if (!_ui.value.policy.canManageSettings || _ui.value.demoMode) {
            _ui.update { it.copy(fiscalDiagnosticExportMessage = "forbidden") }
            return
        }
        viewModelScope.launch {
            _ui.update { it.copy(fiscalDiagnosticExportMessage = "exporting") }
            runCatching {
                withContext(Dispatchers.IO) { fiscalDiagnosticExporter.export() }
            }.onSuccess { file ->
                val app = getApplication<Application>()
                val uri = FileProvider.getUriForFile(
                    app,
                    "${BuildConfig.APPLICATION_ID}.fileprovider",
                    file
                )
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "application/json"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                val chooser = Intent.createChooser(intent, fiscalStrings(_ui.value.language).exportDiagnostic).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                app.startActivity(chooser)
                _ui.update { it.copy(fiscalDiagnosticExportMessage = "export_ready") }
            }.onFailure { error ->
                _ui.update { it.copy(fiscalDiagnosticExportMessage = "export_failed:${error.message.orEmpty().take(160)}") }
            }
        }
    }

    fun clearFiscalDiagnostics() {
        if (!_ui.value.policy.canManageSettings || _ui.value.demoMode) return
        viewModelScope.launch {
            runCatching { fiscalAgentDiagnosticDao.clear() }
            _ui.update { it.copy(fiscalAgentDiagnostics = emptyList(), fiscalDiagnosticExportMessage = "history_cleared") }
        }
    }

    private fun canRunFiscalAgent(): Boolean {
        if (!_ui.value.policy.canManageSettings || _ui.value.demoMode) {
            _ui.update { it.copy(fiscalAgentMessage = "forbidden") }
            return false
        }
        val credentials = fiscalAgentCredentialStore.load()
        val identity = _ui.value.fiscalIdentity
        if (credentials == null || identity == null || identity.restaurantId == null || identity.branchId == null) {
            _ui.update { it.copy(fiscalAgentMessage = "credentials_or_identity_missing") }
            return false
        }

        val settings = _ui.value.fdmSettings
        val readiness = fdmRuntime.readiness(settings)
        if (!readiness.readyForFiscalization) {
            _ui.update {
                it.copy(
                    fdmReadiness = readiness,
                    fiscalAgentMessage = "agent_provider_gated:${readiness.reason.orEmpty()}"
                )
            }
            return false
        }
        return true
    }

    private suspend fun processFiscalAgentIteration(auto: Boolean): FiscalAgentRunResult? {
        val credentials = fiscalAgentCredentialStore.load()
        val identity = _ui.value.fiscalIdentity
        if (credentials == null || identity == null) {
            _ui.update {
                it.copy(
                    fiscalAgentBusy = false,
                    fiscalAgentMessage = "credentials_or_identity_missing"
                )
            }
            return null
        }

        _ui.update {
            it.copy(
                fiscalAgentBusy = true,
                fiscalAgentMessage = if (auto) "auto_polling" else "job_polling"
            )
        }

        return runCatchingPreservingCancellation {
            fiscalAgentRunner.processNext(credentials, identity, _ui.value.fdmSettings)
        }.fold(
            onSuccess = { result ->
                if (!result.processed) {
                    _ui.update { it.copy(fiscalAgentBusy = false, fiscalAgentMessage = "job_idle") }
                } else {
                    val persisted = fiscalAgentRuntimeStateStore.recordProcessed(
                        jobId = result.jobId,
                        receiptNumber = result.receiptNumber
                    )
                    _ui.update {
                        it.copy(
                            fiscalAgentBusy = false,
                            fiscalAgentProcessedJobs = persisted.processedJobs,
                            fiscalAgentLastJobId = persisted.lastJobId,
                            fiscalAgentLastReceipt = persisted.lastReceipt,
                            fiscalAgentMessage = "job_ok:${result.jobId}:${result.receiptNumber.orEmpty()}:${result.duplicate}:${result.replayedFromLocalJournal}"
                        )
                    }
                }
                result
            },
            onFailure = { error ->
                _ui.update {
                    it.copy(
                        fiscalAgentBusy = false,
                        fiscalAgentMessage = "job_failed:${error.message.orEmpty().take(220)}"
                    )
                }
                null
            }
        )
    }

    private fun refreshHardwareSimulationState() {
        _ui.update {
            it.copy(
                hardwareMode =
                    printerStore.hardwareMode(),
                hardwareSimulationEvents =
                    printerStore.simulationEvents(),
                hardwareSimulationPreview =
                    printerStore.lastSimulationPreview()
            )
        }
    }

    private fun recordHardwareSimulationEvent(
        action: String,
        detail: String? = null,
        previewText: String? = null
    ) {
        printerStore.appendSimulationEvent(
            action =
                action,
            result =
                "simulated",
            detail =
                detail,
            previewText =
                previewText
        )

        refreshHardwareSimulationState()
    }

    fun setHardwareMode(
        mode: HardwareMode
    ) {
        printerStore.saveHardwareMode(
            mode
        )

        printerStore.appendSimulationEvent(
            action =
                "hardware_mode",
            result =
                "changed",
            detail =
                mode.name
        )

        refreshHardwareSimulationState()

        _ui.update {
            it.copy(
                printerMessage =
                    if (
                        mode ==
                        HardwareMode.SIMULATED
                    ) {
                        "simulation_enabled"
                    } else {
                        "real_hardware_enabled"
                    }
            )
        }
    }

    fun clearHardwareSimulationHistory() {
        printerStore.clearSimulationHistory()

        refreshHardwareSimulationState()
    }

    fun clearHardwareSimulationPreview() {
        printerStore.clearSimulationPreview()

        refreshHardwareSimulationState()
    }

    fun setPrinterProvider(provider: PrinterProviderType) {
        printerStore.saveProvider(provider)
        _ui.update { it.copy(printerProvider = provider, printerMessage = null) }
    }

    fun savePrinter(host: String, portText: String) {
        val port = portText.toIntOrNull()?.coerceIn(1, 65535) ?: 9100
        printerStore.saveEscPos(host, port)
        _ui.update { it.copy(printerHost = host.trim(), printerPort = port, printerMessage = null) }
    }

    fun saveStarPrinter(identifier: String, interfaceType: StarInterfaceType) {
        printerStore.saveStar(identifier, interfaceType)
        _ui.update {
            it.copy(
                starIdentifier = identifier.trim(),
                starInterface = interfaceType,
                printerMessage = null
            )
        }
    }

    fun discoverStarPrinters(interfaceType: StarInterfaceType) {
        val state =
            _ui.value

        if (
            state.hardwareMode ==
            HardwareMode.SIMULATED
        ) {
            recordHardwareSimulationEvent(
                action =
                    "printer_discovery",
                detail =
                    "STAR:${interfaceType.name}"
            )

            _ui.update {
                it.copy(
                    printerDiscoveryBusy =
                        false,
                    discoveredPrinters =
                        emptyList(),
                    printerMessage =
                        "simulated_discovery"
                )
            }

            return
        }

        viewModelScope.launch {
            _ui.update { it.copy(printerDiscoveryBusy = true, discoveredPrinters = emptyList(), printerMessage = null) }
            runCatching { starDiscoveryService.discover(interfaceType) }
                .onSuccess { printers ->
                    _ui.update {
                        it.copy(
                            printerDiscoveryBusy = false,
                            discoveredPrinters = printers,
                            printerMessage = if (printers.isEmpty()) "discovery_empty" else "discovery_ok"
                        )
                    }
                }
                .onFailure {
                    _ui.update { it.copy(printerDiscoveryBusy = false, printerMessage = "failed") }
                }
        }
    }

    fun selectDiscoveredPrinter(printer: DiscoveredPrinter) {
        saveStarPrinter(printer.identifier, printer.interfaceType)
        _ui.update { it.copy(printerMessage = "selected") }
    }

    fun testPrinter() {
        val state =
            _ui.value

        if (
            state.hardwareMode ==
            HardwareMode.SIMULATED
        ) {
            recordHardwareSimulationEvent(
                action =
                    "printer_test",
                detail =
                    state.printerProvider.name
            )

            _ui.update {
                it.copy(
                    printerMessage =
                        "simulated_printer_ok"
                )
            }

            return
        }

        viewModelScope.launch {
            val ok =
                when (
                    state.printerProvider
                ) {
                    PrinterProviderType.ESC_POS ->
                        runCatching {
                            printerService.test(
                                state.printerHost,
                                state.printerPort
                            )
                        }.getOrDefault(
                            false
                        )

                    PrinterProviderType.STAR ->
                        runCatching {
                            starPrinterService.test(
                                state.starIdentifier,
                                state.starInterface
                            )
                        }.getOrDefault(
                            false
                        )
                }

            _ui.update {
                it.copy(
                    printerMessage =
                        if (
                            ok
                        ) {
                            "ok"
                        } else {
                            "failed"
                        }
                )
            }
        }
    }

    /**
     * M131 permanent manual drawer-opening workflow. Not an impression/test pulse.
     * A durable UUID survives network failure or process restart; repeats of the
     * same pending user action never create a second fiscal transaction.
     * A physical pulse is possible only AFTER a one-use server claim. If claim
     * times out or the app dies, it is NOT retried automatically.
     */
    fun openDrawer() {
        val state = _ui.value
        if (state.drawerOpenBusy) return

        val session = state.activeCashSession
        val deviceId = state.fiscalIdentity?.deviceId?.trim().orEmpty()
        val currentToken = token
        val operatorId = state.user.id
        val machineId = state.posMachineId
        if (session?.status?.lowercase() != "open" ||
            state.user.restaurantId == null || state.user.restaurantId <= 0 ||
            state.user.branchId == null || state.user.branchId <= 0 ||
            deviceId.isBlank() || operatorId <= 0 || machineId == null ||
            machineId <= 0 || currentToken.isNullOrBlank()) {
            _ui.update {
                it.copy(
                    drawerOpenMessage = "Session ouverte et terminal MultiPOS actif requis.",
                    drawerOpenError = true,
                    printerMessage = "failed"
                )
            }
            return
        }

        // SIMULATED uses the EXISTING device simulator, but only after
        // actual FDM fiscalization and the one-use server claim below.
        if (state.hardwareMode !in setOf(HardwareMode.REAL, HardwareMode.SIMULATED)) {
            _ui.update { it.copy(drawerOpenMessage = "Mode matériel non reconnu.", drawerOpenError = true) }
            return
        }

        // Persist before the first POST. If its response is lost, replay the
        // SAME UUID rather than minting another fiscal event.
        val scope = listOf(
            state.user.restaurantId, state.user.branchId, operatorId,
            session.id, machineId, deviceId
        ).joinToString(":")
        val existingScope = drawerOpenPrefs.getString("scope", "")
        val storedId = drawerOpenPrefs.getString("client_request_id", "")
        val validStoredId = storedId?.takeIf { value ->
            value.isNotBlank() &&
                runCatching { java.util.UUID.fromString(value) }.isSuccess
        }
        val clientRequestId = if (existingScope == scope) {
            validStoredId ?: java.util.UUID.randomUUID().toString()
        } else {
            java.util.UUID.randomUUID().toString()
        }
        val persisted = drawerOpenPrefs.edit()
            .putString("scope", scope)
            .putString("client_request_id", clientRequestId)
            .commit()
        if (!persisted) {
            _ui.update {
                it.copy(drawerOpenMessage = "Journal local M131 indisponible.", drawerOpenError = true)
            }
            return
        }

        _ui.update {
            it.copy(
                drawerOpenBusy = true,
                drawerOpenMessage = "Fiscalisation de l'ouverture en cours…",
                drawerOpenError = false,
                printerMessage = null
            )
        }

        viewModelScope.launch {
            var claimAcquired = false
            try {
                api.bindNativeDeviceId(deviceId)
                var fiscal = api.requestFiscalDrawerOpen(currentToken, clientRequestId)

                // No claim until the cloud ledger reports the REAL FDM ACK.
                var checks = 0
                while (checks < 45 &&
                    !(fiscal.status == "fiscal_queued" &&
                      fiscal.fiscalStatus == "fiscalized" &&
                      !fiscal.fiscalizedAt.isNullOrBlank())) {
                    if (fiscal.status in setOf(
                            "pulse_succeeded", "pulse_failed", "pulse_uncertain", "pulse_simulated"
                        ) || fiscal.fiscalStatus in setOf(
                            "failed", "rejected", "cancelled"
                        )) {
                        // A confirmed terminal request is NEVER replayed. The
                        // next explicit click may start a fresh business action.
                        if (drawerOpenPrefs.getString("scope", "") == scope) {
                            drawerOpenPrefs.edit().clear().commit()
                        }
                        throw IllegalStateException(
                            "Action fiscale terminée ou rejetée. Aucune ouverture n'a été relancée."
                        )
                    }
                    if (fiscal.status == "pulse_claimed") {
                        throw IllegalStateException(
                            "Autorisation déjà consommée. Vérifiez le tiroir avant toute nouvelle demande."
                        )
                    }
                    delay(2_000L)
                    fiscal = api.fiscalDrawerOpenStatus(currentToken, fiscal.requestId)
                    checks++
                }
                if (fiscal.status != "fiscal_queued" ||
                    fiscal.fiscalStatus != "fiscalized" ||
                    fiscal.fiscalizedAt.isNullOrBlank()) {
                    throw IllegalStateException(
                        "Le FDM n'a pas confirmé l'ouverture. Demande conservée pour reprise."
                    )
                }

                // NEVER retry this POST after a timeout: the claim can already
                // have been consumed remotely, even when its response is lost.
                val claim = api.claimFiscalDrawerPulse(currentToken, fiscal.requestId)
                claimAcquired = true
                // Once claimed, a restart must never automatically redo a pulse.
                if (drawerOpenPrefs.getString("scope", "") == scope) {
                    drawerOpenPrefs.edit().clear().commit()
                }

                // Complete/report the claimed action despite ViewModel cancellation.
                // The existing simulator is a separate, auditable outcome. Never
                // send a physical ESC/POS/Star pulse while hardwareMode=SIMULATED.
                val result = withContext(NonCancellable) {
                    val simulated = state.hardwareMode == HardwareMode.SIMULATED
                    val pulsed = runCatching {
                        if (simulated) {
                            recordHardwareSimulationEvent(
                                action = "drawer_open",
                                detail = "M131 FDM ACK; request=" + fiscal.requestId
                            )
                            true
                        } else {
                            when (state.printerProvider) {
                                PrinterProviderType.ESC_POS -> printerService.pulseDrawer(
                                    state.printerHost, state.printerPort
                                )
                                PrinterProviderType.STAR -> starPrinterService.pulseDrawer(
                                    state.starIdentifier, state.starInterface
                                )
                            }
                        }
                    }.getOrDefault(false)
                    val outcome = when {
                        simulated && pulsed -> "simulated"
                        pulsed -> "succeeded"
                        else -> "uncertain"
                    }
                    val reported = runCatching {
                        api.reportFiscalDrawerPulse(
                            currentToken, claim.requestId, claim.claimToken, outcome
                        )
                    }.isSuccess
                    Triple(pulsed, reported, outcome)
                }
                _ui.update {
                    it.copy(
                        drawerOpenMessage = when {
                            !result.second -> "Pulse tenté ; compte rendu serveur non confirmé. Vérification manuelle requise."
                            result.third == "simulated" -> "FDM confirmé ; impulsion enregistrée dans le simulateur Cookit (pas de tiroir physique)."
                            result.first -> "Ouverture du tiroir fiscalisée et enregistrée."
                            else -> "Impulsion incertaine ; aucune nouvelle ouverture automatique."
                        },
                        drawerOpenError = !result.first || !result.second,
                        printerMessage = if (result.first && result.second) "drawer_ok" else "failed"
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // Before claim: keep UUID for safe idempotent replay.
                // After an ambiguous claim: never issue another claim/pulse.
                if (claimAcquired && drawerOpenPrefs.getString("scope", "") == scope) {
                    drawerOpenPrefs.edit().clear().commit()
                }
                _ui.update {
                    it.copy(
                        drawerOpenMessage = error.message
                            ?: "Fiscalisation indisponible. Le tiroir reste verrouillé.",
                        drawerOpenError = true,
                        printerMessage = "failed"
                    )
                }
            } finally {
                _ui.update { it.copy(drawerOpenBusy = false) }
            }
        }
    }

    fun refreshPosDeviceAssignment() {
        val currentToken =
            token
                ?: return

        val state =
            _ui.value

        val identity =
            state.fiscalIdentity

        val branchId =
            state.user.branchId
                ?.takeIf { it > 0L }
                ?: identity
                    ?.branchId
                    ?.takeIf { it > 0L }

        if (
            branchId == null
            || identity == null
            || identity.deviceId.isBlank()
        ) {
            _ui.update {
                it.copy(
                    posMachineStatus = "unavailable",
                    posDeviceBindingBusy = false,
                    posDeviceBindingError =
                        "POS binding scope unavailable: branch=${state.user.branchId}, fiscalBranch=${identity?.branchId}"
                )
            }
            return
        }

        val userBranchId =
            state.user.branchId
                ?.takeIf { it > 0L }

        val fiscalBranchId =
            identity.branchId
                ?.takeIf { it > 0L }

        if (
            userBranchId != null
            && fiscalBranchId != null
            && userBranchId != fiscalBranchId
        ) {
            _ui.update {
                it.copy(
                    posMachineStatus = "unavailable",
                    posDeviceBindingBusy = false,
                    posDeviceBindingError =
                        "POS binding scope mismatch: session=$userBranchId fiscal=$fiscalBranchId"
                )
            }
            return
        }

        viewModelScope.launch {
            _ui.update {
                it.copy(
                    posDeviceBindingBusy = true,
                    posDeviceBindingError = null
                )
            }

            runCatchingPreservingCancellation {
                api.checkNativePosDevice(
                    token = currentToken,
                    branchId = branchId,
                    deviceId = identity.deviceId
                )
            }
                .onSuccess { checked ->
                    val machine =
                        checked.machine

                    _ui.update {
                        it.copy(
                            posMachineId =
                                machine?.id,
                            posMachinePublicId =
                                machine?.publicId.orEmpty(),
                            posMachineStatus =
                                machine
                                    ?.status
                                    ?.takeIf {
                                        value ->
                                        value.isNotBlank()
                                    }
                                    ?: "unassigned",
                            posDeviceBindingBusy = false,
                            posDeviceBindingError = null
                        )
                    }
                }
                .onFailure { error ->
                    _ui.update {
                        it.copy(
                            posMachineId = null,
                            posMachinePublicId = "",
                            posMachineStatus = "unavailable",
                            posDeviceBindingBusy = false,
                            posDeviceBindingError =
                                readableError(error)
                        )
                    }
                }
        }
    }

    fun assignCurrentPosDevice() {
        val state =
            _ui.value

        if (
            !state.policy.canManageSettings
            || state.demoMode
            || !state.online
            || state.posMachineStatus != "unassigned"
        ) {
            return
        }

        val currentToken =
            token
                ?: return

        val branchId =
            state.user.branchId
                ?: return

        val identity =
            state.fiscalIdentity
                ?: return

        if (
            branchId <= 0L
            || identity.deviceId.isBlank()
        ) {
            return
        }

        viewModelScope.launch {
            _ui.update {
                it.copy(
                    posDeviceBindingBusy = true,
                    posDeviceBindingError = null
                )
            }

            runCatchingPreservingCancellation {
                val checked =
                    api.checkNativePosDevice(
                        token = currentToken,
                        branchId = branchId,
                        deviceId = identity.deviceId
                    )

                checked.machine
                    ?: api.registerNativePosDevice(
                        token = currentToken,
                        branchId = branchId,
                        deviceId = identity.deviceId,
                        runtimeId = identity.runtimeId,
                        terminalId = identity.terminalId,
                        alias =
                            "Cookit Android ${Build.MODEL}"
                                .take(255),
                        deviceMetadata =
                            nativePosDeviceMetadata()
                    )
            }
                .onSuccess { machine ->
                    _ui.update {
                        it.copy(
                            posMachineId = machine.id,
                            posMachinePublicId = machine.publicId,
                            posMachineStatus =
                                machine.status.ifBlank {
                                    "unavailable"
                                },
                            posDeviceBindingBusy = false,
                            posDeviceBindingError = null
                        )
                    }
                }
                .onFailure { error ->
                    _ui.update {
                        it.copy(
                            posDeviceBindingBusy = false,
                            posDeviceBindingError =
                                readableError(error)
                        )
                    }
                }
        }
    }

    private fun nativePosDeviceMetadata(): JSONObject =
        JSONObject()
            .put(
                "manufacturer",
                Build.MANUFACTURER
            )
            .put(
                "brand",
                Build.BRAND
            )
            .put(
                "model",
                Build.MODEL
            )
            .put(
                "device",
                Build.DEVICE
            )
            .put(
                "sdk_int",
                Build.VERSION.SDK_INT
            )
            .put(
                "os_release",
                Build.VERSION.RELEASE
            )
            .put(
                "app_version",
                BuildConfig.VERSION_NAME
            )
            .put(
                "app_version_code",
                BuildConfig.VERSION_CODE
            )
            .put(
                "runtime_type",
                "android_pos"
            )

    fun refresh() {
        val currentToken = token ?: return
        val email = sessionStore.email() ?: "user@cookit.be"
        viewModelScope.launch {
            _ui.update { it.copy(loading = true, error = null) }
            runCatching { refreshLiveData(currentToken, email, primeOrders = true) }
                .onFailure { error -> _ui.update { it.copy(loading = false, online = false, error = readableError(error)) } }
        }
    }

    fun markInboundRead() {
        _ui.update { state ->
            state.copy(
                unreadInbound = 0,
                orders = state.orders.map { it.copy(unread = false) }
            )
        }
    }

    fun openNotificationCenter() {
        _ui.update {
            it.copy(
                notificationCenterOpen = true,
                notificationsError = null
            )
        }
        refreshNotifications()
    }

    fun closeNotificationCenter() {
        _ui.update {
            it.copy(notificationCenterOpen = false)
        }
    }

    fun refreshNotifications() {
        val currentToken = token ?: return

        viewModelScope.launch {
            _ui.update {
                it.copy(
                    notificationsBusy = true,
                    notificationsError = null
                )
            }

            runCatching {
                api.notifications(
                    currentToken,
                    _ui.value.user.branchId
                )
            }.onSuccess { page ->
                applyNotifications(page)
                _ui.update {
                    it.copy(
                        notificationsBusy = false,
                        notificationsError = null
                    )
                }
            }.onFailure { error ->
                _ui.update {
                    it.copy(
                        notificationsBusy = false,
                        notificationsError = readableError(error)
                    )
                }
            }
        }
    }

    fun markNotificationRead(notificationId: String) {
        val currentToken = token ?: return
        if (notificationId.isBlank()) return

        viewModelScope.launch {
            runCatching {
                api.markNotificationRead(
                    currentToken,
                    notificationId
                )
            }.onSuccess {
                _ui.update { state ->
                    val wasUnread =
                        state.notifications.any { notification ->
                            notification.id == notificationId &&
                                !notification.read
                        }

                    val updated =
                        state.notifications.map { notification ->
                            if (notification.id == notificationId) {
                                notification.copy(read = true)
                            } else {
                                notification
                            }
                        }

                    state.copy(
                        notifications = updated,
                        notificationsUnread =
                            if (wasUnread) {
                                (state.notificationsUnread - 1)
                                    .coerceAtLeast(0)
                            } else {
                                state.notificationsUnread
                            },
                        notificationsError = null
                    )
                }
            }.onFailure { error ->
                _ui.update {
                    it.copy(
                        notificationsError = readableError(error)
                    )
                }
            }
        }
    }

    private fun applyNotifications(
        page: PosNotificationPage
    ) {
        _ui.update {
            it.copy(
                notifications = page.items,
                notificationsUnread =
                    page.unreadCount.coerceAtLeast(0)
            )
        }
    }

    fun focusWaiterTable(
        tableId: Long?
    ): Boolean {
        val resolvedTableId =
            tableId ?: return false

        val state = _ui.value

        if (
            state.tables.none {
                it.id == resolvedTableId
            }
        ) {
            return false
        }

        val conflictingDraft =
            state.draftCart.isNotEmpty() &&
                (
                    state.draftOrderType !=
                        OrderType.DINE_IN ||
                        state.draftTableId !=
                        resolvedTableId
                )

        if (conflictingDraft) {
            return false
        }

        _ui.update {
            it.copy(
                draftOrderType = OrderType.DINE_IN,
                draftTableId = resolvedTableId,
                error = null
            )
        }

        persistCurrentDraft()

        return true
    }

    fun addProduct(product: Product) {
        if (guardPendingOrderEdit()) return

        val state = _ui.value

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

        if (isChoiceMenu) {
            openChoiceMenuConfigurator(product)
            return
        }

        if (!state.certificationCapabilities.modifiers || !product.hasModifiers) {
            addConfiguredProduct(product, emptyList())
            return
        }

        val currentToken = token ?: run {
            _ui.update {
                it.copy(
                    modifierDialogOpen = true,
                    modifierBusy = false,
                    modifierError = "session_expired",
                    modifierProduct = product,
                    modifierGroups = emptyList(),
                    selectedModifierIds = emptySet()
                )
            }
            return
        }

        _ui.update {
            it.copy(
                modifierDialogOpen = true,
                modifierBusy = true,
                modifierError = null,
                modifierProduct = product,
                modifierGroups = emptyList(),
                selectedModifierIds = emptySet()
            )
        }

        viewModelScope.launch {
            val orderType = _ui.value.draftOrderType
            val cacheKey = modifierCacheKey(product.id, orderType)
            runCatchingPreservingCancellation {
                modifierGroupCache[cacheKey]
                    ?: api.modifierGroups(currentToken, product.id, orderType)
                        .also { modifierGroupCache[cacheKey] = it }
            }.onSuccess { groups ->
                if (groups.isEmpty()) {
                    _ui.update {
                        it.copy(
                            modifierDialogOpen = false,
                            modifierBusy = false,
                            modifierError = null,
                            modifierProduct = null,
                            modifierGroups = emptyList(),
                            selectedModifierIds = emptySet()
                        )
                    }
                    addConfiguredProduct(product, emptyList())
                    return@onSuccess
                }

                val preselected = buildSet {
                    groups.forEach { group ->
                        val selected = group.options.filter { it.available && it.preselected }
                        if (group.allowMultiple) {
                            addAll(selected.map { it.id })
                        } else {
                            selected.firstOrNull()?.let { add(it.id) }
                        }
                    }
                }

                _ui.update {
                    it.copy(
                        modifierDialogOpen = true,
                        modifierBusy = false,
                        modifierError = null,
                        modifierProduct = product,
                        modifierGroups = groups,
                        selectedModifierIds = preselected
                    )
                }
            }.onFailure { error ->
                _ui.update {
                    it.copy(
                        modifierBusy = false,
                        modifierError = readableError(error)
                    )
                }
            }
        }
    }

    fun dismissModifierDialog() {
        if (_ui.value.modifierBusy) return
        _ui.update {
            it.copy(
                modifierDialogOpen = false,
                modifierBusy = false,
                modifierError = null,
                modifierProduct = null,
                modifierGroups = emptyList(),
                selectedModifierIds = emptySet()
            )
        }
    }

    fun toggleModifier(groupId: Long, optionId: Long) {
        val state = _ui.value
        val group = state.modifierGroups.firstOrNull { it.id == groupId } ?: return
        val option = group.options.firstOrNull { it.id == optionId && it.available } ?: return
        val next = state.selectedModifierIds.toMutableSet()

        if (group.allowMultiple) {
            if (!next.add(option.id)) next.remove(option.id)
        } else {
            val wasSelected = option.id in next
            val groupOptionIds = group.options.map { it.id }.toSet()
            next.removeAll(groupOptionIds)
            if (!wasSelected || group.required) next.add(option.id)
        }

        _ui.update {
            it.copy(
                selectedModifierIds = next,
                modifierError = null
            )
        }
    }

    fun confirmModifierSelection() {
        val state = _ui.value
        if (state.modifierBusy) return
        val product = state.modifierProduct ?: return

        val missingRequired = state.modifierGroups.any { group ->
            group.required && group.options.none { option -> option.id in state.selectedModifierIds }
        }
        if (missingRequired) {
            _ui.update { it.copy(modifierError = "required") }
            return
        }

        val selected = state.modifierGroups
            .flatMap { group ->
                group.options
                    .filter { option -> option.available && option.id in state.selectedModifierIds }
                    .map { option ->
                        SelectedModifier(
                            id = option.id,
                            groupId = group.id,
                            name = option.name,
                            price = option.price
                        )
                    }
            }
            .distinctBy { it.id }

        addConfiguredProduct(product, selected)
        _ui.update {
            it.copy(
                modifierDialogOpen = false,
                modifierBusy = false,
                modifierError = null,
                modifierProduct = null,
                modifierGroups = emptyList(),
                selectedModifierIds = emptySet()
            )
        }
    }

    private fun openChoiceMenuConfigurator(
        product: Product
    ) {
        val composition = product.composition

        if (
            composition == null ||
            !composition.isActive ||
            !composition.type.equals(
                "CHOICE_MENU",
                ignoreCase = true
            ) ||
            composition.groups.isEmpty()
        ) {
            _ui.update {
                it.copy(
                    choiceDialogOpen = true,
                    choiceError = "configuration_unavailable",
                    choiceProduct = product,
                    selectedChoiceOptionIds = emptyMap()
                )
            }
            return
        }

        val preselected = buildMap<Long, Set<Long>> {
            composition.groups.forEach { group ->
                val availableOptions =
                    group.options.filter { it.available }

                if (
                    group.minSelect == 1 &&
                    group.maxSelect == 1 &&
                    availableOptions.size == 1
                ) {
                    put(
                        group.id,
                        setOf(availableOptions.first().id)
                    )
                }
            }
        }

        _ui.update {
            it.copy(
                choiceDialogOpen = true,
                choiceError = null,
                choiceProduct = product,
                selectedChoiceOptionIds = preselected
            )
        }
    }

    fun dismissChoiceMenuDialog() {
        _ui.update {
            it.copy(
                choiceDialogOpen = false,
                choiceError = null,
                choiceProduct = null,
                selectedChoiceOptionIds = emptyMap()
            )
        }
    }

    fun toggleChoiceMenuOption(
        groupId: Long,
        optionId: Long
    ) {
        val state = _ui.value
        val product = state.choiceProduct ?: return
        val composition = product.composition ?: return

        val group =
            composition.groups.firstOrNull {
                it.id == groupId
            } ?: return

        val option =
            group.options.firstOrNull {
                it.id == optionId && it.available
            } ?: return

        if (group.maxSelect <= 0) return

        val next =
            state.selectedChoiceOptionIds
                .mapValues { (_, value) ->
                    value.toMutableSet()
                }
                .toMutableMap()

        val selected =
            next.getOrPut(group.id) {
                mutableSetOf()
            }

        if (group.maxSelect == 1) {
            if (option.id in selected) {
                if (group.minSelect == 0) {
                    selected.clear()
                }
            } else {
                selected.clear()
                selected.add(option.id)
            }
        } else {
            if (option.id in selected) {
                selected.remove(option.id)
            } else if (selected.size < group.maxSelect) {
                selected.add(option.id)
            }
        }

        if (selected.isEmpty()) {
            next.remove(group.id)
        }

        _ui.update {
            it.copy(
                selectedChoiceOptionIds =
                    next.mapValues { (_, value) ->
                        value.toSet()
                    },
                choiceError = null
            )
        }
    }

    fun confirmChoiceMenuSelection() {
        val state = _ui.value
        val product = state.choiceProduct ?: return
        val composition = product.composition

        if (
            composition == null ||
            !composition.isActive ||
            !composition.type.equals(
                "CHOICE_MENU",
                ignoreCase = true
            )
        ) {
            _ui.update {
                it.copy(
                    choiceError = "configuration_unavailable"
                )
            }
            return
        }

        val invalidGroup =
            composition.groups.firstOrNull { group ->
                val selectedIds =
                    state.selectedChoiceOptionIds[
                        group.id
                    ].orEmpty()

                val validSelectedIds =
                    selectedIds.filter { optionId ->
                        group.options.any { option ->
                            option.id == optionId &&
                                option.available
                        }
                    }

                validSelectedIds.size != selectedIds.size ||
                    validSelectedIds.size < group.minSelect ||
                    validSelectedIds.size > group.maxSelect
            }

        if (invalidGroup != null) {
            _ui.update {
                it.copy(
                    choiceError = "required"
                )
            }
            return
        }

        val selection =
            composition.groups
                .sortedWith(
                    compareBy<ChoiceMenuGroup> {
                        it.sortOrder
                    }.thenBy {
                        it.id
                    }
                )
                .mapNotNull { group ->
                    val optionIds =
                        state.selectedChoiceOptionIds[
                            group.id
                        ]
                            .orEmpty()
                            .distinct()
                            .sorted()

                    if (optionIds.isEmpty()) {
                        null
                    } else {
                        ChoiceMenuSelectionGroup(
                            groupId = group.id,
                            optionIds = optionIds
                        )
                    }
                }

        addConfiguredChoiceProduct(
            product = product,
            selection = selection
        )

        _ui.update {
            it.copy(
                choiceDialogOpen = false,
                choiceError = null,
                choiceProduct = null,
                selectedChoiceOptionIds = emptyMap()
            )
        }
    }

    fun incrementProduct(lineKey: String) {
        if (guardPendingOrderEdit()) return
        val next = _ui.value.draftCart.map {
            if (it.stableKey == lineKey) it.copy(quantity = it.quantity + 1) else it
        }
        updateDraft(cart = next)
    }

    fun decrementProduct(lineKey: String) {
        if (guardPendingOrderEdit()) return
        val next = _ui.value.draftCart.mapNotNull {
            if (it.stableKey != lineKey) it
            else if (it.quantity <= 1) null
            else it.copy(quantity = it.quantity - 1)
        }
        updateDraft(cart = next)
    }

    fun setDraftOrderType(type: OrderType) {
        if (guardPendingOrderEdit()) return
        val tableId = if (type == OrderType.DINE_IN) _ui.value.draftTableId else null
        modifierGroupCache.clear()
        _ui.update {
            it.copy(
                modifierDialogOpen = false,
                modifierBusy = false,
                modifierError = null,
                modifierProduct = null,
                modifierGroups = emptyList(),
                selectedModifierIds = emptySet(),
                choiceDialogOpen = false,
                choiceError = null,
                choiceProduct = null,
                selectedChoiceOptionIds = emptyMap()
            )
        }
        updateDraft(orderType = type, tableId = tableId)
    }

    fun selectDraftTable(tableId: Long?) {
        if (guardPendingOrderEdit()) return
        updateDraft(tableId = tableId)
    }

    private fun guardPendingOrderEdit(): Boolean {
        val state = _ui.value
        if (state.resumedRemoteOrderId != null) {
            _ui.update {
                it.copy(
                    checkoutError = "${state.openedOrderCode ?: "Commande"} est chargée depuis Cookit. Encaissez-la, rafraîchissez-la ou utilisez Nouvelle commande.",
                    paymentSheetOpen = false
                )
            }
            return true
        }

        if (state.pendingRemoteOrderId != null) {
            _ui.update {
                it.copy(
                    checkoutError = "Une commande a déjà été créée sur Cookit et attend la fin de l'encaissement. Réessayez le paiement ou démarrez une nouvelle commande après synchronisation.",
                    paymentSheetOpen = false
                )
            }
            return true
        }
        return false
    }

    fun refreshDashboard() {
        viewModelScope.launch {
            var lastError: Throwable? = null

            repeat(4) { attempt ->
                val currentToken = token

                if (currentToken.isNullOrBlank()) {
                    lastError = IllegalStateException("Session Cookit indisponible")
                } else {
                    val result = runCatching { api.dashboard(currentToken) }

                    result.onSuccess { dashboard ->
                        _ui.update { state ->
                            state.copy(
                                dashboard = dashboard,
                                error = if (state.error?.startsWith("Dashboard —") == true) null else state.error
                            )
                        }
                        return@launch
                    }

                    lastError = result.exceptionOrNull()
                }

                if (attempt < 3) {
                    delay(500L * (attempt + 1))
                }
            }

            lastError?.let { error ->
                _ui.update {
                    it.copy(error = "Dashboard — ${readableError(error)}")
                }
            }
        }
    }

    fun refreshDeliveryOrders() {
        val currentToken = token ?: return
        viewModelScope.launch {
            runCatching {
                val orders = api.deliveryOrders(currentToken)
                val (executives, _) = api.deliveryBootstrap(currentToken)
                orders to executives
            }.onSuccess { (orders, executives) ->
                _ui.update { it.copy(deliveryOrders = orders, deliveryExecutives = executives) }
            }
        }
    }

    fun openDeliveryDetails() {
        _ui.update { it.copy(deliveryDetailsOpen = true, deliveryConfigBusy = true, deliveryConfigError = null) }
        val currentToken = token ?: run {
            _ui.update { it.copy(deliveryConfigBusy = false, deliveryConfigError = "load_failed") }
            return
        }
        viewModelScope.launch {
            runCatching {
                api.deliveryBootstrap(currentToken)
            }.onSuccess { (executives, settings) ->
                _ui.update { state ->
                    val currentFee = state.deliveryFeeText.replace(',', '.').toDoubleOrNull() ?: 0.0
                    val defaultFee = settings?.fixedFee ?: 0.0
                    state.copy(
                        deliveryExecutives = executives,
                        deliveryExecutiveId = state.deliveryExecutiveId ?: executives.singleOrNull()?.id,
                        deliveryFeeText = if (currentFee > 0.0) state.deliveryFeeText else java.lang.String.format(java.util.Locale.US, "%.2f", defaultFee),
                        deliveryConfigBusy = false,
                        deliveryConfigError = null
                    )
                }
            }.onFailure {
                _ui.update { it.copy(deliveryConfigBusy = false, deliveryConfigError = "load_failed") }
            }
        }
    }

    fun dismissDeliveryDetails() {
        _ui.update { it.copy(deliveryDetailsOpen = false, deliveryConfigError = null) }
    }

    fun updateDeliveryCustomerName(value: String) = _ui.update { it.copy(deliveryCustomerName = value) }
    fun updateDeliveryCustomerPhone(value: String) = _ui.update { it.copy(deliveryCustomerPhone = value) }
    fun updateDeliveryAddress(value: String) = _ui.update { it.copy(deliveryAddress = value) }
    fun updateDeliveryFee(value: String) = _ui.update { it.copy(deliveryFeeText = value) }
    fun selectDeliveryExecutive(id: Long) = _ui.update { it.copy(deliveryExecutiveId = id, deliveryConfigError = null) }

    fun confirmDeliveryDetails() {
        val state = _ui.value
        if (state.deliveryAddress.isBlank() || state.deliveryExecutiveId == null) {
            _ui.update { it.copy(deliveryConfigError = "required") }
            return
        }
        _ui.update { it.copy(deliveryDetailsOpen = false, deliveryConfigError = null) }
    }

    fun openOrderCancel(order: PosOrder) {
        val state = _ui.value
        if (!state.policy.canUpdateOrders) {
            _ui.update { it.copy(orderLoadError = "permission_denied") }
            return
        }

        val operational = order.remoteStatus.lowercase(java.util.Locale.ROOT)
        val settlement = order.settlementStatus.lowercase(java.util.Locale.ROOT)
        if (operational !in setOf("placed", "draft") || settlement in setOf("paid", "completed", "payment_due", "billed", "refunded", "canceled", "cancelled")) {
            _ui.update { it.copy(orderLoadError = "cancel_not_allowed") }
            return
        }

        val currentToken = token ?: return
        _ui.update {
            it.copy(
                orderCancelDialogOpen = true,
                orderCancelTarget = order,
                orderCancelReasons = emptyList(),
                orderCancelReasonId = null,
                orderCancelReasonText = "",
                orderCancelBusy = true,
                orderCancelError = null
            )
        }

        viewModelScope.launch {
            runCatching { api.orderCancelReasons(currentToken).filter { reason -> reason.cancelOrder } }
                .onSuccess { reasons ->
                    _ui.update { it.copy(orderCancelReasons = reasons, orderCancelBusy = false, orderCancelError = null) }
                }
                .onFailure { error ->
                    _ui.update { it.copy(orderCancelBusy = false, orderCancelError = readableError(error)) }
                }
        }
    }

    fun closeOrderCancel() {
        if (_ui.value.orderCancelBusy) return
        _ui.update {
            it.copy(
                orderCancelDialogOpen = false,
                orderCancelTarget = null,
                orderCancelReasons = emptyList(),
                orderCancelReasonId = null,
                orderCancelReasonText = "",
                orderCancelError = null
            )
        }
    }

    fun selectOrderCancelReason(reasonId: Long?) {
        _ui.update { it.copy(orderCancelReasonId = reasonId, orderCancelError = null) }
    }

    fun setOrderCancelReasonText(value: String) {
        _ui.update { it.copy(orderCancelReasonText = value.take(500), orderCancelError = null) }
    }

    fun confirmOrderCancel() {
        val currentToken = token ?: return
        val state = _ui.value
        val order = state.orderCancelTarget ?: return
        val freeText = state.orderCancelReasonText.trim().takeIf { it.isNotBlank() }

        if (state.orderCancelReasonId == null && freeText == null) {
            _ui.update { it.copy(orderCancelError = "cancel_reason_required") }
            return
        }
        if (state.orderCancelBusy) return

        viewModelScope.launch {
            _ui.update { it.copy(orderCancelBusy = true, orderCancelError = null) }
            runCatching {
                api.cancelOrder(
                    token = currentToken,
                    orderId = order.id,
                    cancelReasonId = state.orderCancelReasonId,
                    cancelReasonText = freeText
                )
                val freshOrders = api.orders(currentToken, _ui.value.user.branchId)
                val freshTables = api.tables(currentToken)
                val freshKots = api.kots(currentToken)
                Triple(freshOrders, freshTables, freshKots)
            }.onSuccess { (orders, tables, kots) ->
                knownOrderIds.addAll(orders.map { it.id })
                _ui.update {
                    it.copy(
                        orders = orders,
                        tables = tables,
                        kots = kots,
                        orderCancelDialogOpen = false,
                        orderCancelTarget = null,
                        orderCancelReasons = emptyList(),
                        orderCancelReasonId = null,
                        orderCancelReasonText = "",
                        orderCancelBusy = false,
                        orderCancelError = null,
                        orderLoadError = null
                    )
                }
            }.onFailure { error ->
                _ui.update {
                    it.copy(
                        orderCancelBusy = false,
                        orderCancelError = readableError(error)
                    )
                }
            }
        }
    }

    fun openOrderHistory(order: PosOrder) {
        val currentToken = token ?: return
        _ui.update {
            it.copy(
                orderHistoryOpen = true,
                orderHistoryTarget = order,
                orderHistoryDetail = null,
                orderHistoryFiscalDocuments = null,
                orderHistoryFiscalError = null,
                orderHistoryFiscalPreview = null,
                orderHistoryBusy = true,
                orderHistoryError = null,
                orderHistoryPrintMessage = null
            )
        }
        viewModelScope.launch {
            runCatching { api.orderHistoryDetail(currentToken, order.id) }
                .onSuccess { detail ->
                    _ui.update { it.copy(orderHistoryDetail = detail, orderHistoryBusy = false, orderHistoryError = null) }
                    refreshFiscalHistory(currentToken, order.id)
                }
                .onFailure { error ->
                    _ui.update { it.copy(orderHistoryBusy = false, orderHistoryError = readableError(error)) }
                }
        }
    }

    fun closeOrderHistory() {
        if (_ui.value.orderHistoryPrintBusy || _ui.value.orderRefundBusy) return
        _ui.update {
            it.copy(
                orderHistoryOpen = false,
                orderHistoryTarget = null,
                orderHistoryDetail = null,
                orderHistoryFiscalDocuments = null,
                orderHistoryFiscalError = null,
                orderHistoryFiscalPreview = null,
                orderHistoryBusy = false,
                orderHistoryError = null,
                orderHistoryPrintMessage = null,
                orderRefundDialogOpen = false,
                orderRefundContext = null,
                orderRefundError = null,
                orderRefundMessage = null
            )
        }
    }

    private suspend fun refreshFiscalHistory(currentToken: String, orderId: Long) {
        runCatchingPreservingCancellation { api.fiscalHistoryDocuments(currentToken,orderId) }
            .onSuccess { result ->
                if (_ui.value.orderHistoryDetail?.id == orderId) {
                    _ui.update { it.copy(orderHistoryFiscalDocuments=result,orderHistoryFiscalError=null) }
                }
            }.onFailure { error ->
                if (_ui.value.orderHistoryDetail?.id == orderId) {
                    _ui.update { it.copy(orderHistoryFiscalDocuments=null,orderHistoryFiscalError=readableError(error)) }
                }
            }
    }

    fun printFiscalHistoryDocument(originalId: Long, copy: Boolean) {
        val state = _ui.value
        val orderId = state.orderHistoryDetail?.id ?: return
        val currentToken = token ?: return
        val identity = state.fiscalIdentity ?: return
        val machineId = state.posMachineId ?: return
        val docs = state.orderHistoryFiscalDocuments ?: return
        if (state.orderHistoryPrintBusy || !docs.fiscalRequired) return
        val selected = docs.documents.firstOrNull { it.id==originalId } ?: return
        if ((copy && !selected.copyReady) || (!copy && !selected.originalPrintAvailable)) return
        val intentKey = listOf(state.user.restaurantId,state.user.branchId,machineId,state.user.id,identity.deviceId,originalId).joinToString(":")
        _ui.update { it.copy(orderHistoryPrintBusy=true,orderHistoryPrintMessage=null,orderHistoryFiscalPreview=null) }
        viewModelScope.launch {
            var actionId: String?=null
            try {
                api.bindNativeDeviceId(identity.deviceId)
                val payload = if (copy) {
                    val requestId=nativeMutationOperationStore.resolve("fiscal_copy",orderId,intentKey)
                    actionId=requestId
                    var fiscal=api.queueFiscalCopy(currentToken,orderId,originalId,requestId)
                    var checks=0
                    while (fiscal.status!="fiscalized" && checks<45) {
                        if (fiscal.manualHold || fiscal.status in setOf("failed","cancelled","rejected")) {
                            error("Fiscal copy needs review. No automatic reissue.")
                        }
                        delay(2_000)
                        fiscal=api.fiscalCopyStatus(currentToken,fiscal.publicId)
                        checks++
                    }
                    if (fiscal.status!="fiscalized") error("FDM confirmation pending. Copy request saved for safe resume.")
                    if (fiscal.printClaimed) error("This copy print was already claimed. Check printer; no automatic retry.")
                    if (_ui.value.user.id!=state.user.id || _ui.value.posMachineId!=machineId) {
                        error("POS operator or device changed before print.")
                    }
                    // One-use claim is never blindly retried, even if response arrives late.
                    api.claimFiscalCopy(currentToken,fiscal.publicId)
                } else {
                    api.printFiscalOriginal(currentToken,orderId,originalId)
                }
                _ui.update { it.copy(orderHistoryFiscalPreview=payload) }
                val printed = withContext(NonCancellable) {
                    if (state.hardwareMode == HardwareMode.SIMULATED) {
                        recordHardwareSimulationEvent(
                            action=if(copy) "fiscal_copy" else "fiscal_original",
                            detail="Original TX "+originalId+" • SHA256 "+payload.sha256,
                            previewText=payload.simulationPreview()
                        )
                        true
                    } else when(state.printerProvider) {
                        PrinterProviderType.ESC_POS -> printerService.printFiscalBlocks(state.printerHost,state.printerPort,payload.blocks)
                        PrinterProviderType.STAR -> starPrinterService.printFiscalBlocks(state.starIdentifier,state.starInterface,payload.blocks)
                    }
                }
                if (!printed) error("Print outcome uncertain. No automatic second fiscal copy or print.")
                actionId?.let { nativeMutationOperationStore.complete("fiscal_copy",orderId,intentKey,it) }
                _ui.update { it.copy(orderHistoryPrintMessage="receipt_printed") }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                _ui.update { it.copy(orderHistoryPrintMessage=readableError(error)) }
            } finally {
                _ui.update { it.copy(orderHistoryPrintBusy=false) }
            }
            refreshFiscalHistory(currentToken,orderId)
        }
    }

    fun reprintOrderHistory(mode: String = "summary", splitId: Long? = null) {
        val currentToken = token ?: return
        val detail = _ui.value.orderHistoryDetail ?: return
        if (_ui.value.orderHistoryPrintBusy) return
        if (_ui.value.orderHistoryFiscalDocuments?.fiscalRequired != false) {
            _ui.update { it.copy(orderHistoryPrintMessage="Fiscal document status unavailable or fiscal print required.") }
            return
        }
        viewModelScope.launch {
            _ui.update { it.copy(orderHistoryPrintBusy = true, orderHistoryPrintMessage = null) }
            val rendered = runCatching { api.renderOrderReceipt(currentToken, detail.id, mode, splitId) }
                .getOrElse { error ->
                    _ui.update { it.copy(orderHistoryPrintBusy = false, orderHistoryPrintMessage = readableError(error)) }
                    return@launch
                }
            if (rendered.printText.isBlank()) {
                _ui.update { it.copy(orderHistoryPrintBusy = false, orderHistoryPrintMessage = "receipt_empty") }
                return@launch
            }

            val state = _ui.value
            if (state.hardwareMode == HardwareMode.SIMULATED) {
                recordHardwareSimulationEvent(
                    action = "order_reprint",
                    detail = "${detail.id}:${rendered.mode}:${rendered.splitId ?: 0}",
                    previewText = rendered.printText
                )
                _ui.update { it.copy(orderHistoryPrintBusy = false, orderHistoryPrintMessage = "receipt_printed") }
                return@launch
            }

            val ok = when (state.printerProvider) {
                PrinterProviderType.ESC_POS -> runCatchingPreservingCancellation {
                    printerService.printText(state.printerHost, state.printerPort, rendered.printText, true)
                }.getOrDefault(false)
                PrinterProviderType.STAR -> runCatchingPreservingCancellation {
                    starPrinterService.printText(state.starIdentifier, state.starInterface, rendered.printText, true)
                }.getOrDefault(false)
            }
            _ui.update {
                it.copy(
                    orderHistoryPrintBusy = false,
                    orderHistoryPrintMessage = if (ok) "receipt_printed" else "receipt_print_failed"
                )
            }
        }
    }

    fun openOrderRefund() {
        val currentToken = token ?: return
        val detail = _ui.value.orderHistoryDetail ?: return
        if (! _ui.value.policy.canRefundPayments) {
            _ui.update { it.copy(orderRefundMessage = "permission_denied") }
            return
        }

        _ui.update {
            it.copy(
                orderRefundDialogOpen = true,
                orderRefundContext = null,
                orderRefundBusy = true,
                orderRefundError = null,
                orderRefundMessage = null,
                orderRefundPaymentId = null,
                orderRefundReasonId = null,
                orderRefundType = "full",
                orderRefundPartialType = "half",
                orderRefundAmountText = "",
                orderRefundNotes = ""
            )
        }

        viewModelScope.launch {
            runCatching { api.orderRefundContext(currentToken, detail.id) }
                .onSuccess { context ->
                    val selected = context.payments.firstOrNull {
                        it.canFullCustomerRefund || it.canPartialCustomerRefund || it.canWaste
                    } ?: context.payments.firstOrNull()
                    _ui.update {
                        it.copy(
                            orderRefundContext = context,
                            orderRefundBusy = false,
                            orderRefundPaymentId = selected?.id,
                            orderRefundAmountText = selected?.amount?.let(::formatRefundAmount).orEmpty(),
                            orderRefundError = null
                        )
                    }
                }
                .onFailure { error ->
                    _ui.update { it.copy(orderRefundBusy = false, orderRefundError = readableError(error)) }
                }
        }
    }

    fun closeOrderRefund() {
        if (_ui.value.orderRefundBusy) return
        _ui.update {
            it.copy(
                orderRefundDialogOpen = false,
                orderRefundContext = null,
                orderRefundError = null,
                orderRefundPaymentId = null,
                orderRefundReasonId = null,
                orderRefundType = "full",
                orderRefundPartialType = "half",
                orderRefundAmountText = "",
                orderRefundNotes = ""
            )
        }
    }

    fun selectOrderRefundPayment(paymentId: Long) {
        val state = _ui.value
        val payment = state.orderRefundContext?.payments?.firstOrNull { it.id == paymentId } ?: return
        val amount = when (state.orderRefundType) {
            "partial" -> if (state.orderRefundPartialType == "half") payment.amount / 2.0 else payment.amount / 2.0
            else -> payment.amount
        }
        _ui.update { it.copy(orderRefundPaymentId = paymentId, orderRefundAmountText = formatRefundAmount(amount), orderRefundError = null) }
    }

    fun selectOrderRefundReason(reasonId: Long) {
        _ui.update { it.copy(orderRefundReasonId = reasonId, orderRefundError = null) }
    }

    fun setOrderRefundType(type: String) {
        if (type !in setOf("full", "partial", "waste")) return
        val state = _ui.value
        val payment = state.orderRefundContext?.payments?.firstOrNull { it.id == state.orderRefundPaymentId }
        val partialType = if (type == "partial") "half" else state.orderRefundPartialType
        val amount = payment?.let { if (type == "partial") it.amount / 2.0 else it.amount }
        _ui.update {
            it.copy(
                orderRefundType = type,
                orderRefundPartialType = partialType,
                orderRefundAmountText = amount?.let(::formatRefundAmount).orEmpty(),
                orderRefundError = null
            )
        }
    }

    fun setOrderRefundPartialType(type: String) {
        if (type !in setOf("half", "fixed", "custom")) return
        val state = _ui.value
        val payment = state.orderRefundContext?.payments?.firstOrNull { it.id == state.orderRefundPaymentId }
        val amountText = if (type == "half") payment?.let { formatRefundAmount(it.amount / 2.0) }.orEmpty() else state.orderRefundAmountText
        _ui.update { it.copy(orderRefundPartialType = type, orderRefundAmountText = amountText, orderRefundError = null) }
    }

    fun setOrderRefundAmountText(value: String) {
        _ui.update { it.copy(orderRefundAmountText = value.replace(',', '.'), orderRefundError = null) }
    }

    fun setOrderRefundNotes(value: String) {
        _ui.update { it.copy(orderRefundNotes = value.take(1000), orderRefundError = null) }
    }

    fun confirmOrderRefund() {
        val currentToken = token ?: return
        val state = _ui.value
        val detail = state.orderHistoryDetail ?: return
        val context = state.orderRefundContext ?: return
        val payment = context.payments.firstOrNull { it.id == state.orderRefundPaymentId }
        val reasonId = state.orderRefundReasonId

        if (payment == null) {
            _ui.update { it.copy(orderRefundError = "payment_required") }
            return
        }
        if (reasonId == null) {
            _ui.update { it.copy(orderRefundError = "refund_reason_required") }
            return
        }

        val type = state.orderRefundType
        val fullBlockers = payment.fullRefundBlockers.filterNot {
            it == "fiscal_partial_refund_not_supported" ||
                it == "loyalty_partial_refund_not_supported"
        }
        val fullFallbackEligible = !payment.hasProcessedRefund &&
            payment.amount > 0.0 &&
            payment.fiscalFullRefundSupported &&
            payment.loyaltyFullReversalSupported &&
            fullBlockers.isEmpty()
        val allowed = when (type) {
            "full" -> payment.canFullCustomerRefund || fullFallbackEligible
            "partial" -> payment.canPartialCustomerRefund
            "waste" -> payment.canWaste
            else -> false
        }
        val blockers = when (type) {
            "full" -> fullBlockers
            "partial" -> payment.partialRefundBlockers
            "waste" -> payment.blockers.filter { it == "refund_already_processed" }
            else -> payment.blockers
        }
        if (!allowed) {
            _ui.update { it.copy(orderRefundError = blockers.firstOrNull() ?: "refund_not_allowed") }
            return
        }

        val partialAmount = if (type == "partial") state.orderRefundAmountText.toDoubleOrNull() else null
        if (type == "partial" && (partialAmount == null || partialAmount <= 0.0)) {
            _ui.update { it.copy(orderRefundError = "refund_amount_invalid") }
            return
        }

        viewModelScope.launch {
            _ui.update { it.copy(orderRefundBusy = true, orderRefundError = null) }
            runCatching {
                var outcome = api.processPaymentRefund(
                    token = currentToken,
                    paymentId = payment.id,
                    refundReasonId = reasonId,
                    refundType = type,
                    partialRefundType = if (type == "partial") state.orderRefundPartialType else null,
                    amount = partialAmount,
                    notes = state.orderRefundNotes
                )

                // P3B full fiscal refunds are two-phase: Cookit Cloud first queues
                // one immutable prepared correction, then the foreground fiscal agent
                // claims/submits/ACKs it. Repeating the exact request is idempotent and
                // finalizes the business refund only after the correction is fiscalized.
                if (type == "full" && outcome.status == "fiscal_pending") {
                    var attempts = 0
                    while (outcome.status == "fiscal_pending" && attempts < 30) {
                        attempts += 1
                        delay(2_000)
                        outcome = api.processPaymentRefund(
                            token = currentToken,
                            paymentId = payment.id,
                            refundReasonId = reasonId,
                            refundType = type,
                            partialRefundType = null,
                            amount = null,
                            notes = state.orderRefundNotes
                        )
                    }
                }

                if (outcome.status == "fiscal_pending") {
                    throw IllegalStateException("fiscal_refund_pending")
                }

                val freshDetail = api.orderHistoryDetail(currentToken, detail.id)
                val freshOrders = api.orders(currentToken, _ui.value.user.branchId)
                Triple(freshDetail, freshOrders, outcome)
            }.onSuccess { (freshDetail, freshOrders, outcome) ->
                knownOrderIds.addAll(freshOrders.map { it.id })
                _ui.update {
                    it.copy(
                        orderHistoryDetail = freshDetail,
                        orders = freshOrders,
                        orderRefundDialogOpen = false,
                        orderRefundContext = null,
                        orderRefundBusy = false,
                        orderRefundError = null,
                        orderRefundMessage = if (type == "waste") "waste_processed" else "refund_processed",
                        orderRefundPaymentId = null,
                        orderRefundReasonId = null,
                        orderRefundAmountText = "",
                        orderRefundNotes = ""
                    )
                }
            }.onFailure { error ->
                _ui.update { it.copy(orderRefundBusy = false, orderRefundError = readableError(error)) }
            }
        }
    }

    private fun formatRefundAmount(value: Double): String =
        String.format(java.util.Locale.US, "%.2f", value.coerceAtLeast(0.0))

    fun createKotForOrder(order: PosOrder) {
        if (order.id in _ui.value.orderKotBusyIds) return
        val currentToken = token ?: return
        viewModelScope.launch {
            _ui.update { it.copy(orderKotBusyIds = it.orderKotBusyIds + order.id, orderLoadError = null) }
            runCatching {
                api.ensureKot(currentToken, order.id)
                val freshKots = api.kots(currentToken)
                val freshOrders = api.orders(currentToken)
                freshOrders to freshKots
            }.onSuccess { (orders, kots) ->
                knownOrderIds.addAll(orders.map { it.id })
                _ui.update {
                    it.copy(
                        orders = orders,
                        kots = kots,
                        orderKotBusyIds = it.orderKotBusyIds - order.id,
                        orderLoadError = null
                    )
                }
            }.onFailure {
                _ui.update {
                    it.copy(
                        orderKotBusyIds = it.orderKotBusyIds - order.id,
                        orderLoadError = "kot_create_failed"
                    )
                }
            }
        }
    }

    private fun clearDeliveryDraft() {
        _ui.update {
            it.copy(
                deliveryCustomerName = "",
                deliveryCustomerPhone = "",
                deliveryAddress = "",
                deliveryExecutiveId = null,
                deliveryFeeText = "0.00",
                deliveryDetailsOpen = false,
                deliveryConfigError = null
            )
        }
    }

    fun requestCheckout() {
        val state = _ui.value
        val resumed = state.resumedRemoteOrderId != null
        if (state.draftCart.isEmpty() && (!resumed || (state.resumedRemoteOrderTotal ?: 0.0) <= 0.0)) return
        if (!resumed && state.draftOrderType == OrderType.DINE_IN && state.draftTableId == null) {
            _ui.update { it.copy(checkoutMessage = "table_required", checkoutError = null) }
            return
        }
        if (!resumed && state.draftOrderType == OrderType.DELIVERY && (state.deliveryAddress.isBlank() || state.deliveryExecutiveId == null)) {
            openDeliveryDetails()
            return
        }
        _ui.update {
            it.copy(
                paymentSheetOpen = true,
                checkoutMessage = null,
                checkoutError = null,
                error = null
            )
        }
    }

    fun dismissPaymentSheet() {
        if (_ui.value.checkoutBusy) return
        _ui.update { it.copy(paymentSheetOpen = false, checkoutError = null) }
    }

    fun confirmPayment(method: PosPaymentMethod, tenderedAmount: Double? = null) {
        val state = _ui.value
        val lines = state.draftCart
        val resumed = state.resumedRemoteOrderId != null
        if (lines.isEmpty() && !resumed) return

        val amountDue = state.resumedRemoteOrderTotal?.takeIf { it > 0 }
            ?: lines.sumOf { it.total }
        if (amountDue <= 0.0) {
            _ui.update { it.copy(checkoutError = "Montant de la commande indisponible. Rafraîchissez la commande avant l'encaissement.") }
            return
        }
        val initialRoundedCashDue = roundedCashTotal(amountDue)

        if (method == PosPaymentMethod.CASH) {
            val tendered = tenderedAmount ?: initialRoundedCashDue
            if (tendered + 0.0001 < initialRoundedCashDue) {
                _ui.update { it.copy(checkoutError = "Montant reçu insuffisant.") }
                return
            }
        }

        if (state.activeCashSession?.status?.lowercase() != "open") {
            _ui.update {
                it.copy(
                    checkoutMessage = "cash_required",
                    checkoutError = null,
                    paymentSheetOpen = false
                )
            }
            return
        }

        if (state.demoMode) {
            finishSuccessfulCheckout(
                emptyList(),
                cashChange = if (method == PosPaymentMethod.CASH) {
                    ((tenderedAmount ?: initialRoundedCashDue) - initialRoundedCashDue).coerceAtLeast(0.0)
                } else null
            )
            return
        }

        val currentToken = token ?: run {
            _ui.update { it.copy(checkoutError = "Session Cookit expirée. Reconnectez-vous.") }
            return
        }

        viewModelScope.launch {
            _ui.update {
                it.copy(
                    checkoutBusy = true,
                    checkoutMessage = null,
                    checkoutError = null,
                    error = null
                )
            }

            runCatching {
                val existingOrderId = _ui.value.resumedRemoteOrderId ?: _ui.value.pendingRemoteOrderId
                val orderId = if (existingOrderId != null) {
                    existingOrderId
                } else {
                    try {
                        api.createOrder(
                            currentToken,
                            _ui.value.draftOrderType,
                            _ui.value.draftCart,
                            _ui.value.draftTableId,
                            customerId = _ui.value.selectedCustomer?.id,
                            customerName = _ui.value.deliveryCustomerName.takeIf { it.isNotBlank() },
                            customerPhone = _ui.value.deliveryCustomerPhone.takeIf { it.isNotBlank() },
                            deliveryAddress = _ui.value.deliveryAddress.takeIf { it.isNotBlank() },
                            deliveryFee = _ui.value.deliveryFeeText.replace(',', '.').toDoubleOrNull() ?: 0.0,
                            deliveryExecutiveId = _ui.value.deliveryExecutiveId
                        )
                    } catch (e: Throwable) {
                        throw IllegalStateException("Création de la commande — ${readableError(e)}", e)
                    }.also { createdOrderId ->
                        updateDraft(pendingOrderId = createdOrderId)
                    }
                }

                // The backend is authoritative for base and modifier prices. For a newly
                // created order, reload its server total before the irreversible payment.
                val authoritativeAmountDue = if (existingOrderId == null) {
                    val remote = api.orderDraft(currentToken, orderId)
                    remote.total.takeIf { it > 0.0 } ?: amountDue
                } else {
                    _ui.value.resumedRemoteOrderTotal?.takeIf { it > 0.0 } ?: amountDue
                }

                if (existingOrderId == null) {
                    _ui.update { it.copy(resumedRemoteOrderTotal = authoritativeAmountDue) }
                    if (kotlin.math.abs(authoritativeAmountDue - amountDue) > 0.005) {
                        throw IllegalStateException("total_updated")
                    }
                }

                val authoritativeRoundedCashDue = roundedCashTotal(authoritativeAmountDue)
                val authoritativeRoundingAmount = if (method == PosPaymentMethod.CASH) {
                    cashRoundingAmount(authoritativeAmountDue)
                } else {
                    0.0
                }

                if (method == PosPaymentMethod.CASH) {
                    val tendered = tenderedAmount ?: authoritativeRoundedCashDue
                    if (tendered + 0.0001 < authoritativeRoundedCashDue) {
                        throw IllegalStateException("Montant reçu insuffisant après recalcul Cookit.")
                    }
                }

                // KOT is deliberately independent from settlement, matching Cookit Cloud.
                // A paid order can receive its KOT later from the Orders screen.

                // Two-phase fiscal guard: durable local evidence MUST exist before the
                // irreversible payment request. The cloud fiscal profile can remain OFF; this
                // local invariant is independent from production FDM activation.
                if (prepareFiscalSaleFromRemote(currentToken, orderId, method.apiValue) == null) {
                    throw IllegalStateException("Préparation fiscale locale — écriture SQLite impossible")
                }

                try {
                    api.payOrder(
                        currentToken,
                        orderId,
                        authoritativeAmountDue,
                        method,
                        authoritativeRoundingAmount
                    )
                } catch (e: Throwable) {
                    // Keep the outbox record in PREPARED. On reconnect the reconciliation loop
                    // checks the server settlement state before deciding whether to activate it.
                    throw IllegalStateException("Encaissement — ${readableError(e)}", e)
                }

                activateFiscalSale(orderId)

                val fresh = api.orders(currentToken)
                val freshKots = runCatching { api.kots(currentToken) }.getOrDefault(_ui.value.kots)
                knownOrderIds.addAll(fresh.map { it.id })
                val change = if (method == PosPaymentMethod.CASH) {
                    ((tenderedAmount ?: authoritativeRoundedCashDue) - authoritativeRoundedCashDue).coerceAtLeast(0.0)
                } else null
                finishSuccessfulCheckout(fresh, freshKots, change)
                clearDeliveryDraft()
            }.onFailure { e ->
                _ui.update {
                    it.copy(
                        checkoutBusy = false,
                        checkoutError = readableError(e),
                        paymentSheetOpen = true
                    )
                }
            }
        }
    }


    fun sendDraftToKitchen() {
        val state = _ui.value
        if (state.draftCart.isEmpty()) return
        if (state.draftOrderType == OrderType.DINE_IN && state.draftTableId == null) {
            _ui.update { it.copy(checkoutMessage = "table_required", checkoutError = null) }
            return
        }
        if (state.draftOrderType == OrderType.DELIVERY && (state.deliveryAddress.isBlank() || state.deliveryExecutiveId == null)) {
            openDeliveryDetails()
            return
        }
        if (state.demoMode) {
            draftStore.clear()
            persistedDraft = PersistedDraft()
            _ui.update {
                it.copy(
                    draftCart = emptyList(),
                    pendingRemoteOrderId = null,
                    resumedRemoteOrderId = null,
                    resumedRemoteOrderTotal = null,
                    openedOrderCode = null,
                    commercialSheetOpen = false,
                    commercialBusy = false,
                    commercialError = null,
                    commercialMessage = null,
                    commercialSnapshot = null,
                    loyaltySummary = null,
                    selectedCustomer = null,
                    customerSearchQuery = "",
                    customerSearchResults = emptyList(),
                    customerLookupBusy = false,
                    customerLookupError = null,
                    checkoutMessage = "sent_to_kitchen"
                )
            }
            return
        }

        val currentToken = token ?: return
        viewModelScope.launch {
            _ui.update { it.copy(checkoutBusy = true, checkoutError = null, error = null) }
            runCatching {
                val orderId = _ui.value.resumedRemoteOrderId ?: _ui.value.pendingRemoteOrderId ?: api.createOrder(
                    currentToken,
                    _ui.value.draftOrderType,
                    _ui.value.draftCart,
                    _ui.value.draftTableId,
                    customerId = _ui.value.selectedCustomer?.id,
                    customerName = _ui.value.deliveryCustomerName.takeIf { it.isNotBlank() },
                    customerPhone = _ui.value.deliveryCustomerPhone.takeIf { it.isNotBlank() },
                    deliveryAddress = _ui.value.deliveryAddress.takeIf { it.isNotBlank() },
                    deliveryFee = _ui.value.deliveryFeeText.replace(',', '.').toDoubleOrNull() ?: 0.0,
                    deliveryExecutiveId = _ui.value.deliveryExecutiveId
                ).also { createdId -> updateDraft(pendingOrderId = createdId) }

                api.ensureKot(currentToken, orderId)

                val freshOrders = api.orders(currentToken)
                val freshKots = api.kots(currentToken)
                knownOrderIds.addAll(freshOrders.map { it.id })

                draftStore.clear()
                persistedDraft = PersistedDraft()
                _ui.update {
                    it.copy(
                        checkoutBusy = false,
                        checkoutMessage = "sent_to_kitchen",
                        checkoutError = null,
                        paymentSheetOpen = false,
                        draftCart = emptyList(),
                        draftOrderType = OrderType.DINE_IN,
                        draftTableId = it.tables.firstOrNull { table -> table.available }?.id,
                        pendingRemoteOrderId = null,
                        resumedRemoteOrderId = null,
                        resumedRemoteOrderTotal = null,
                        openedOrderCode = null,
                        commercialSheetOpen = false,
                        commercialBusy = false,
                        commercialError = null,
                        commercialMessage = null,
                        commercialSnapshot = null,
                        loyaltySummary = null,
                        selectedCustomer = null,
                        customerSearchQuery = "",
                        customerSearchResults = emptyList(),
                        customerLookupBusy = false,
                        customerLookupError = null,
                        orders = freshOrders,
                        kots = freshKots,
                        online = true
                    )
                }
                clearDeliveryDraft()
            }.onFailure { e ->
                _ui.update {
                    it.copy(
                        checkoutBusy = false,
                        checkoutError = "Envoi en cuisine — ${readableError(e)}"
                    )
                }
            }
        }
    }

    fun openOrderForPos(order: PosOrder) {
        if (isTerminalSettlement(order.settlementStatus)) {
            _ui.update { it.copy(orderLoadError = "Cette commande est déjà soldée ou annulée.") }
            return
        }
        val currentToken = token ?: return
        viewModelScope.launch {
            loadRemoteOrderForPos(currentToken, order.id, order.code)
        }
    }

    fun openOrderForPosById(
        orderId: Long
    ) {
        if (orderId <= 0L) {
            return
        }

        val existing =
            _ui.value.orders.firstOrNull {
                it.id == orderId
            }

        if (existing != null) {
            openOrderForPos(existing)
            return
        }

        val currentToken = token ?: return

        viewModelScope.launch {
            loadRemoteOrderForPos(
                currentToken,
                orderId,
                "Commande #$orderId"
            )
        }
    }

    fun refreshOpenedOrder() {
        val currentToken = token ?: return
        val state = _ui.value
        val orderId = state.resumedRemoteOrderId ?: return
        val code = state.openedOrderCode ?: state.orders.firstOrNull { it.id == orderId }?.code ?: "Commande"
        viewModelScope.launch {
            loadRemoteOrderForPos(currentToken, orderId, code)
        }
    }

    private fun cartLinesFromRemote(remote: RemoteOrderDraft): List<CartLine> = remote.lines.map { line ->
        val product = _ui.value.products.firstOrNull { it.id == line.menuItemId }
            ?: Product(
                id = line.menuItemId,
                categoryId = line.categoryId ?: 0,
                name = line.name ?: "Article ${line.menuItemId}",
                description = "",
                price = line.price,
                emoji = "🍽️",
                vatRate = line.vatRate,
                vatLabel = line.vatLabel
            )
        val enriched = product.copy(
            categoryId = line.categoryId ?: product.categoryId,
            price = line.price.takeIf { it > 0 } ?: product.price,
            vatRate = line.vatRate ?: product.vatRate,
            vatLabel = line.vatLabel ?: product.vatLabel
        )
        CartLine(
            product = enriched,
            quantity = line.quantity,
            remoteLineId = line.orderItemId,
            amountOverride = line.amount,
            freeItem = line.freeItem,
            modifiers = line.modifiers.sortedBy { it.id },
            compositionSelection =
                line.compositionSelection
                    .sortedBy { it.groupId }
        )
    }

    private suspend fun loyaltySummaryIfExposed(currentToken: String, orderId: Long): LoyaltySummary? {
        val capabilities = _ui.value.certificationCapabilities
        if (!capabilities.loyaltyPoints && !capabilities.stampRewards) return null
        return runCatchingPreservingCancellation {
            api.loyaltySummary(currentToken, orderId)
        }.getOrNull()
    }

    private suspend fun refreshCommercialOrderState(
        currentToken: String,
        orderId: Long,
        code: String? = _ui.value.openedOrderCode
    ) {
        val remote = api.orderDraft(currentToken, orderId)
        if (isTerminalSettlement(remote.settlementStatus)) {
            startFreshDraftInternal(message = "remote_settled")
            return
        }

        val loyalty = loyaltySummaryIfExposed(currentToken, orderId)
        val lines = cartLinesFromRemote(remote)

        draftStore.clear()
        persistedDraft = PersistedDraft()
        _ui.update {
            it.copy(
                draftCart = lines,
                draftOrderType = remote.type,
                draftTableId = remote.tableId,
                pendingRemoteOrderId = null,
                resumedRemoteOrderId = remote.orderId,
                resumedRemoteOrderTotal = remote.total,
                openedOrderCode = code ?: it.openedOrderCode ?: "#${remote.orderId}",
                commercialSnapshot = remote.commercial,
                loyaltySummary = loyalty,
                selectedCustomer = remote.customerId?.let { customerId ->
                    PosCustomer(
                        id = customerId,
                        name = remote.customerName ?: loyalty?.customer?.name.orEmpty(),
                        phone = remote.customerPhone ?: loyalty?.customer?.phone.orEmpty()
                    )
                },
                deliveryCustomerName = remote.customerName ?: it.deliveryCustomerName,
                deliveryCustomerPhone = remote.customerPhone ?: it.deliveryCustomerPhone,
                commercialError = null
            )
        }
    }

    private suspend fun loadRemoteOrderForPos(currentToken: String, orderId: Long, code: String) {
        _ui.update { it.copy(orderLoadBusy = true, orderLoadError = null, checkoutError = null) }
        runCatching {
            val remote = api.orderDraft(currentToken, orderId)
            if (isTerminalSettlement(remote.settlementStatus)) {
                return@runCatching Pair(remote, null)
            }
            Pair(remote, loyaltySummaryIfExposed(currentToken, orderId))
        }
            .onSuccess { (remote, loyalty) ->
                if (isTerminalSettlement(remote.settlementStatus)) {
                    startFreshDraftInternal(message = "remote_settled")
                    val freshOrders = runCatching { api.orders(currentToken) }.getOrDefault(_ui.value.orders)
                    _ui.update { it.copy(orders = freshOrders, orderLoadBusy = false) }
                    return@onSuccess
                }

                val lines = cartLinesFromRemote(remote)

                // A reopened server order is not an idempotency-pending local checkout.
                // Do not persist its database id in DraftOrderStore: that was the source of
                // the permanent payment-modal lock after returning to the POS.
                draftStore.clear()
                persistedDraft = PersistedDraft()
                _ui.update {
                    it.copy(
                        orderLoadBusy = false,
                        draftCart = lines,
                        draftOrderType = remote.type,
                        draftTableId = remote.tableId,
                        pendingRemoteOrderId = null,
                        resumedRemoteOrderId = remote.orderId,
                        resumedRemoteOrderTotal = remote.total,
                        openedOrderCode = code,
                        paymentSheetOpen = false,
                        billingSheetOpen = false,
                        billingContext = null,
                        billingError = null,
                        checkoutError = null,
                        checkoutMessage = null,
                        commercialSnapshot = remote.commercial,
                        loyaltySummary = loyalty,
                        selectedCustomer = remote.customerId?.let { customerId ->
                            PosCustomer(
                                id = customerId,
                                name = remote.customerName ?: loyalty?.customer?.name.orEmpty(),
                                phone = remote.customerPhone ?: loyalty?.customer?.phone.orEmpty()
                            )
                        },
                        commercialError = null,
                        commercialMessage = null,
                        deliveryCustomerName = remote.customerName ?: it.deliveryCustomerName,
                        deliveryCustomerPhone = remote.customerPhone ?: it.deliveryCustomerPhone,
                        orderLoadError = if (lines.isEmpty() && remote.total <= 0.0) {
                            "La commande ne contient ni lignes ni montant exploitable. Utilisez Rafraîchir après le correctif API."
                        } else null
                    )
                }
            }
            .onFailure { e ->
                _ui.update { it.copy(orderLoadBusy = false, orderLoadError = readableError(e)) }
            }
    }

    fun openCommercialTools() {
        if (!_ui.value.certificationCapabilities.commercialToolsAvailable) return
        _ui.update {
            it.copy(
                commercialSheetOpen = true,
                commercialError = null,
                commercialMessage = null
            )
        }
        val orderId = _ui.value.resumedRemoteOrderId ?: _ui.value.pendingRemoteOrderId
        if (orderId != null && !_ui.value.demoMode) {
            refreshCommercialTools()
        }
    }

    fun dismissCommercialTools() {
        if (_ui.value.commercialBusy) return
        _ui.update {
            it.copy(
                commercialSheetOpen = false,
                commercialError = null,
                commercialMessage = null
            )
        }
    }

    fun refreshCommercialTools() {
        val currentToken = token ?: return
        val state = _ui.value
        val orderId = state.resumedRemoteOrderId ?: state.pendingRemoteOrderId ?: return
        _ui.update { it.copy(commercialBusy = true, commercialError = null, commercialMessage = null) }
        viewModelScope.launch {
            runCatching {
                refreshCommercialOrderState(currentToken, orderId)
            }.onSuccess {
                _ui.update { it.copy(commercialBusy = false, commercialError = null) }
            }.onFailure { error ->
                _ui.update {
                    it.copy(
                        commercialBusy = false,
                        commercialError = readableError(error)
                    )
                }
            }
        }
    }

    fun updateCustomerSearchQuery(value: String) {
        _ui.update {
            it.copy(
                customerSearchQuery = value.take(120),
                customerSearchResults = emptyList(),
                customerLookupError = null
            )
        }
    }

    fun searchCustomers() {
        val currentToken = token ?: run {
            _ui.update { it.copy(customerLookupError = "session_expired") }
            return
        }
        val query = _ui.value.customerSearchQuery.trim()
        if (query.length < 2) {
            _ui.update { it.copy(customerLookupError = "customer_search_min") }
            return
        }

        _ui.update { it.copy(customerLookupBusy = true, customerLookupError = null) }
        viewModelScope.launch {
            runCatching { api.customers(currentToken, query) }
                .onSuccess { customers ->
                    _ui.update {
                        it.copy(
                            customerLookupBusy = false,
                            customerSearchResults = customers,
                            customerLookupError = if (customers.isEmpty()) "customer_not_found" else null
                        )
                    }
                }
                .onFailure { error ->
                    _ui.update {
                        it.copy(
                            customerLookupBusy = false,
                            customerLookupError = readableError(error)
                        )
                    }
                }
        }
    }

    fun resolveCustomerQr(payload: String) {
        val currentToken = token ?: run {
            _ui.update { it.copy(customerLookupError = "session_expired") }
            return
        }
        if (payload.isBlank()) {
            _ui.update { it.copy(customerLookupError = "customer_qr_invalid") }
            return
        }
        if (customerChangeLocked()) {
            _ui.update { it.copy(customerLookupError = "customer_locked_by_loyalty") }
            return
        }

        _ui.update { it.copy(customerLookupBusy = true, customerLookupError = null) }
        viewModelScope.launch {
            runCatching { api.resolveCustomerQr(currentToken, payload) }
                .onSuccess { resolved -> attachCustomer(resolved.customer, resolved.loyalty) }
                .onFailure { error ->
                    _ui.update {
                        it.copy(
                            customerLookupBusy = false,
                            customerLookupError = if (error is CookitApiException && error.statusCode == 422) {
                                "customer_qr_invalid"
                            } else {
                                readableError(error)
                            }
                        )
                    }
                }
        }
    }

    fun reportCustomerScanFailure(message: String? = null) {
        _ui.update {
            it.copy(
                customerLookupBusy = false,
                customerLookupError = message?.takeIf { value -> value.isNotBlank() } ?: "customer_qr_invalid"
            )
        }
    }

    fun selectCustomer(customer: PosCustomer) {
        if (customerChangeLocked()) {
            _ui.update { it.copy(customerLookupError = "customer_locked_by_loyalty") }
            return
        }
        attachCustomer(customer, null)
    }

    fun clearSelectedCustomer() {
        if (customerChangeLocked()) {
            _ui.update { it.copy(customerLookupError = "customer_locked_by_loyalty") }
            return
        }
        val currentToken = token
        val orderId = _ui.value.resumedRemoteOrderId ?: _ui.value.pendingRemoteOrderId
        if (currentToken == null || orderId == null) {
            _ui.update {
                it.copy(
                    selectedCustomer = null,
                    loyaltySummary = null,
                    customerSearchQuery = "",
                    customerSearchResults = emptyList(),
                    customerLookupBusy = false,
                    customerLookupError = null,
                    deliveryCustomerName = "",
                    deliveryCustomerPhone = ""
                )
            }
            return
        }

        _ui.update { it.copy(customerLookupBusy = true, customerLookupError = null) }
        viewModelScope.launch {
            runCatching {
                api.updateOrderCustomer(currentToken, orderId, null)
                refreshCommercialOrderState(currentToken, orderId)
            }.onSuccess {
                _ui.update {
                    it.copy(
                        customerLookupBusy = false,
                        selectedCustomer = null,
                        customerSearchResults = emptyList(),
                        customerSearchQuery = "",
                        customerLookupError = null,
                        deliveryCustomerName = "",
                        deliveryCustomerPhone = ""
                    )
                }
            }.onFailure { error ->
                _ui.update {
                    it.copy(
                        customerLookupBusy = false,
                        customerLookupError = readableError(error)
                    )
                }
            }
        }
    }

    private fun attachCustomer(customer: PosCustomer, preloadedLoyalty: LoyaltySummary?) {
        val currentToken = token ?: run {
            _ui.update { it.copy(customerLookupBusy = false, customerLookupError = "session_expired") }
            return
        }
        val orderId = _ui.value.resumedRemoteOrderId ?: _ui.value.pendingRemoteOrderId

        _ui.update { it.copy(customerLookupBusy = true, customerLookupError = null) }
        viewModelScope.launch {
            runCatching {
                if (orderId != null) {
                    api.updateOrderCustomer(currentToken, orderId, customer.id)
                    refreshCommercialOrderState(currentToken, orderId)
                    null
                } else {
                    preloadedLoyalty ?: runCatchingPreservingCancellation {
                        api.customerLoyaltySummary(currentToken, customer.id)
                    }.getOrNull()
                }
            }.onSuccess { draftLoyalty ->
                _ui.update { state ->
                    state.copy(
                        customerLookupBusy = false,
                        selectedCustomer = customer,
                        loyaltySummary = if (orderId == null) draftLoyalty else state.loyaltySummary,
                        customerSearchResults = emptyList(),
                        customerSearchQuery = "",
                        customerLookupError = null,
                        deliveryCustomerName = customer.name.takeIf { it.isNotBlank() } ?: state.deliveryCustomerName,
                        deliveryCustomerPhone = customer.phone.takeIf { it.isNotBlank() } ?: state.deliveryCustomerPhone,
                        deliveryAddress = customer.deliveryAddress.takeIf { it.isNotBlank() } ?: state.deliveryAddress
                    )
                }
            }.onFailure { error ->
                _ui.update {
                    it.copy(
                        customerLookupBusy = false,
                        customerLookupError = readableError(error)
                    )
                }
            }
        }
    }

    private fun customerChangeLocked(): Boolean {
        val order = _ui.value.loyaltySummary?.order ?: return false
        return order.loyaltyPointsRedeemed > 0 ||
            order.loyaltyDiscountAmount > 0.0001 ||
            order.stampDiscountAmount > 0.0001 ||
            order.freeStampItemCount > 0
    }

    fun prepareCommercialDraft() {
        val state = _ui.value
        if (state.demoMode || state.draftCart.isEmpty()) return
        if (state.resumedRemoteOrderId != null || state.pendingRemoteOrderId != null) {
            refreshCommercialTools()
            return
        }
        if (state.draftOrderType == OrderType.DINE_IN && state.draftTableId == null) {
            _ui.update { it.copy(commercialError = "table_required") }
            return
        }
        if (
            state.draftOrderType == OrderType.DELIVERY &&
            (state.deliveryAddress.isBlank() || state.deliveryExecutiveId == null)
        ) {
            _ui.update { it.copy(commercialError = "delivery_required") }
            return
        }

        val currentToken = token ?: run {
            _ui.update { it.copy(commercialError = "session_expired") }
            return
        }

        val intentKey = buildString {
            append(state.draftOrderType.name)
            append('|').append(state.draftTableId ?: 0L)
            append("|customer:").append(state.selectedCustomer?.id ?: 0L)
            append('|').append(state.deliveryCustomerName.trim())
            append('|').append(state.deliveryCustomerPhone.trim())
            append('|').append(state.deliveryAddress.trim())
            append('|').append(state.deliveryExecutiveId ?: 0L)
            append('|').append(state.deliveryFeeText.trim())
            state.draftCart
                .sortedBy { it.stableKey }
                .forEach { line ->
                    append('|').append(line.product.id)
                    append(':').append(line.quantity)
                    append(':').append(line.modifierKey)
                }
        }
        val clientOrderUuid = runCatching {
            nativeMutationOperationStore.resolveOrderDraft(intentKey)
        }.getOrElse { error ->
            _ui.update { it.copy(commercialError = readableError(error)) }
            return
        }

        _ui.update { it.copy(commercialBusy = true, commercialError = null, commercialMessage = null) }
        viewModelScope.launch {
            runCatching {
                val orderId = api.createOrder(
                    token = currentToken,
                    type = _ui.value.draftOrderType,
                    lines = _ui.value.draftCart,
                    tableId = _ui.value.draftTableId,
                    customerId = _ui.value.selectedCustomer?.id,
                    customerName = _ui.value.deliveryCustomerName.takeIf { it.isNotBlank() },
                    customerPhone = _ui.value.deliveryCustomerPhone.takeIf { it.isNotBlank() },
                    deliveryAddress = _ui.value.deliveryAddress.takeIf { it.isNotBlank() },
                    deliveryFee = _ui.value.deliveryFeeText.replace(',', '.').toDoubleOrNull() ?: 0.0,
                    deliveryExecutiveId = _ui.value.deliveryExecutiveId,
                    clientOrderUuid = clientOrderUuid
                )
                val freshOrders = runCatchingPreservingCancellation {
                    api.orders(currentToken)
                }.getOrDefault(_ui.value.orders)
                val code = freshOrders.firstOrNull { it.id == orderId }?.code ?: "#$orderId"
                refreshCommercialOrderState(currentToken, orderId, code)
                nativeMutationOperationStore.completeOrderDraft(intentKey, clientOrderUuid)
                freshOrders
            }.onSuccess { freshOrders ->
                knownOrderIds.addAll(freshOrders.map { it.id })
                _ui.update {
                    it.copy(
                        commercialBusy = false,
                        commercialError = null,
                        commercialMessage = "order_prepared",
                        orders = if (freshOrders.isEmpty()) it.orders else freshOrders
                    )
                }
            }.onFailure { error ->
                _ui.update {
                    it.copy(
                        commercialBusy = false,
                        commercialError = readableError(error)
                    )
                }
            }
        }
    }

    fun applyLineDiscount(
        orderItemId: Long,
        type: String,
        value: Double,
        quantity: Int? = null
    ) {
        if (!_ui.value.certificationCapabilities.manualDiscount) return
        if (value <= 0.0 || (type == "percent" && value > 100.0)) return

        val line = _ui.value.draftCart.firstOrNull {
            it.remoteLineId == orderItemId && !it.freeItem
        } ?: return

        val normalizedQuantity = quantity ?: line.quantity
        if (normalizedQuantity !in 1..line.quantity) return

        mutateLineDiscount(
            orderItemId,
            type,
            value,
            "line_discount_applied",
            normalizedQuantity
        )
    }

    fun clearLineDiscount(orderItemId: Long) {
        if (!_ui.value.certificationCapabilities.manualDiscount) return
        mutateLineDiscount(orderItemId, null, 0.0, "line_discount_cleared", null)
    }

    private fun mutateLineDiscount(
        orderItemId: Long,
        type: String?,
        value: Double,
        successMessage: String,
        quantity: Int?
    ) {
        val currentToken = token ?: return
        val state = _ui.value
        val orderId = state.resumedRemoteOrderId ?: state.pendingRemoteOrderId ?: return

        // A line-level commercial mutation is only valid for a backend-persisted order item.
        // The backend remains authoritative for the resulting amount and totals.
        if (state.draftCart.none { it.remoteLineId == orderItemId && !it.freeItem }) return

        _ui.update { it.copy(commercialBusy = true, commercialError = null, commercialMessage = null) }
        viewModelScope.launch {
            runCatchingPreservingCancellation {
                api.updateLineDiscount(
                    token = currentToken,
                    orderId = orderId,
                    orderItemId = orderItemId,
                    type = type,
                    value = value,
                    quantity = quantity
                )

                // Never infer the new line total locally. Reload the authoritative order and
                // commercial snapshot so Android reflects the exact backend calculation.
                refreshCommercialOrderState(currentToken, orderId)
            }.onSuccess {
                _ui.update {
                    it.copy(
                        commercialBusy = false,
                        commercialError = null,
                        commercialMessage = successMessage
                    )
                }
            }.onFailure { error ->
                _ui.update {
                    it.copy(
                        commercialBusy = false,
                        commercialError = readableError(error)
                    )
                }
            }
        }
    }

    fun applyManualDiscount(type: String, value: Double) {
        if (!_ui.value.certificationCapabilities.manualDiscount) return
        if (value <= 0.0) return
        val currentToken = token ?: return
        val orderId = _ui.value.resumedRemoteOrderId ?: _ui.value.pendingRemoteOrderId ?: return
        _ui.update { it.copy(commercialBusy = true, commercialError = null, commercialMessage = null) }
        viewModelScope.launch {
            runCatching {
                api.updateCommercialAdjustments(
                    token = currentToken,
                    orderId = orderId,
                    includeDiscount = true,
                    discountType = type,
                    discountValue = value
                )
                refreshCommercialOrderState(currentToken, orderId)
            }.onSuccess {
                _ui.update { it.copy(commercialBusy = false, commercialMessage = "discount_applied") }
            }.onFailure { error ->
                _ui.update { it.copy(commercialBusy = false, commercialError = readableError(error)) }
            }
        }
    }

    fun clearManualDiscount() {
        if (!_ui.value.certificationCapabilities.manualDiscount) return
        val currentToken = token ?: return
        val orderId = _ui.value.resumedRemoteOrderId ?: _ui.value.pendingRemoteOrderId ?: return
        _ui.update { it.copy(commercialBusy = true, commercialError = null, commercialMessage = null) }
        viewModelScope.launch {
            runCatching {
                api.updateCommercialAdjustments(
                    token = currentToken,
                    orderId = orderId,
                    includeDiscount = true,
                    discountType = null,
                    discountValue = 0.0
                )
                refreshCommercialOrderState(currentToken, orderId)
            }.onSuccess {
                _ui.update { it.copy(commercialBusy = false, commercialMessage = "discount_cleared") }
            }.onFailure { error ->
                _ui.update { it.copy(commercialBusy = false, commercialError = readableError(error)) }
            }
        }
    }

    fun applyTip(amount: Double, note: String?) {
        if (!_ui.value.certificationCapabilities.tip) return
        if (amount < 0.0) return
        val currentToken = token ?: return
        val orderId = _ui.value.resumedRemoteOrderId ?: _ui.value.pendingRemoteOrderId ?: return
        _ui.update { it.copy(commercialBusy = true, commercialError = null, commercialMessage = null) }
        viewModelScope.launch {
            runCatching {
                api.updateCommercialAdjustments(
                    token = currentToken,
                    orderId = orderId,
                    includeTip = true,
                    tipAmount = amount,
                    tipNote = note
                )
                refreshCommercialOrderState(currentToken, orderId)
            }.onSuccess {
                _ui.update { it.copy(commercialBusy = false, commercialMessage = "tip_applied") }
            }.onFailure { error ->
                _ui.update { it.copy(commercialBusy = false, commercialError = readableError(error)) }
            }
        }
    }

    fun clearTip() = applyTip(0.0, null)

    fun redeemLoyaltyPoints(points: Int) {
        if (!_ui.value.certificationCapabilities.loyaltyPoints || points <= 0) return
        val currentToken = token ?: return
        val orderId = _ui.value.resumedRemoteOrderId ?: _ui.value.pendingRemoteOrderId ?: return
        val intentKey = points.toString()
        val operationId = runCatching {
            nativeMutationOperationStore.resolve("points_redeem", orderId, intentKey)
        }.getOrElse { error ->
            _ui.update { it.copy(commercialError = readableError(error)) }
            return
        }

        _ui.update { it.copy(commercialBusy = true, commercialError = null, commercialMessage = null) }
        viewModelScope.launch {
            runCatching {
                api.redeemLoyaltyPoints(currentToken, orderId, points, operationId)
                refreshCommercialOrderState(currentToken, orderId)
                nativeMutationOperationStore.complete("points_redeem", orderId, intentKey, operationId)
            }.onSuccess {
                _ui.update { it.copy(commercialBusy = false, commercialMessage = "points_applied") }
            }.onFailure { error ->
                _ui.update { it.copy(commercialBusy = false, commercialError = readableError(error)) }
            }
        }
    }

    fun removeLoyaltyPoints() {
        if (!_ui.value.certificationCapabilities.loyaltyPoints) return
        val currentToken = token ?: return
        val orderId = _ui.value.resumedRemoteOrderId ?: _ui.value.pendingRemoteOrderId ?: return
        val intentKey = "remove"
        val operationId = runCatching {
            nativeMutationOperationStore.resolve("points_remove", orderId, intentKey)
        }.getOrElse { error ->
            _ui.update { it.copy(commercialError = readableError(error)) }
            return
        }

        _ui.update { it.copy(commercialBusy = true, commercialError = null, commercialMessage = null) }
        viewModelScope.launch {
            runCatching {
                api.removeLoyaltyPoints(currentToken, orderId, operationId)
                refreshCommercialOrderState(currentToken, orderId)
                nativeMutationOperationStore.complete("points_remove", orderId, intentKey, operationId)
            }.onSuccess {
                _ui.update { it.copy(commercialBusy = false, commercialMessage = "points_removed") }
            }.onFailure { error ->
                _ui.update { it.copy(commercialBusy = false, commercialError = readableError(error)) }
            }
        }
    }

    fun redeemStampReward(ruleId: Long) {
        if (!_ui.value.certificationCapabilities.stampRewards || ruleId <= 0L) return
        val currentToken = token ?: return
        val orderId = _ui.value.resumedRemoteOrderId ?: _ui.value.pendingRemoteOrderId ?: return
        val intentKey = ruleId.toString()
        val operationId = runCatching {
            nativeMutationOperationStore.resolve("stamps_redeem", orderId, intentKey)
        }.getOrElse { error ->
            _ui.update { it.copy(commercialError = readableError(error)) }
            return
        }

        _ui.update { it.copy(commercialBusy = true, commercialError = null, commercialMessage = null) }
        viewModelScope.launch {
            runCatching {
                api.redeemLoyaltyStamp(currentToken, orderId, ruleId, operationId)
                refreshCommercialOrderState(currentToken, orderId)
                nativeMutationOperationStore.complete("stamps_redeem", orderId, intentKey, operationId)
            }.onSuccess {
                _ui.update { it.copy(commercialBusy = false, commercialMessage = "reward_applied") }
            }.onFailure { error ->
                _ui.update { it.copy(commercialBusy = false, commercialError = readableError(error)) }
            }
        }
    }

    fun openBillingTools() {
        val orderId = _ui.value.resumedRemoteOrderId ?: return
        val currentToken = token ?: return
        _ui.update { it.copy(billingSheetOpen = true, billingBusy = true, billingError = null) }
        viewModelScope.launch {
            runCatching { api.billingContext(currentToken, orderId) }
                .onSuccess { context ->
                    _ui.update { it.copy(billingBusy = false, billingContext = context, billingError = null) }
                }
                .onFailure { error ->
                    _ui.update { it.copy(billingBusy = false, billingError = readableError(error)) }
                }
        }
    }

    fun dismissBillingTools() {
        if (_ui.value.billingBusy) return
        _ui.update { it.copy(billingSheetOpen = false, billingError = null) }
    }

    private fun mutateBilling(action: suspend (String, Long) -> BillingContext) {
        val orderId = _ui.value.resumedRemoteOrderId ?: return
        val currentToken = token ?: return
        viewModelScope.launch {
            _ui.update { it.copy(billingBusy = true, billingError = null) }
            runCatching { action(currentToken, orderId) }
                .onSuccess { context ->
                    _ui.update {
                        it.copy(
                            billingBusy = false,
                            billingContext = context,
                            resumedRemoteOrderTotal = context.amountDue.takeIf { due -> due > 0.0 } ?: context.total,
                            billingError = null
                        )
                    }
                }
                .onFailure { error ->
                    _ui.update { it.copy(billingBusy = false, billingError = readableError(error)) }
                }
        }
    }

    fun splitBillEqual(parts: Int) {
        mutateBilling { currentToken, orderId -> api.splitEqual(currentToken, orderId, parts) }
    }

    fun splitBillCustom(amounts: List<Double>) {
        if (amounts.size < 2 || amounts.any { it <= 0.0 }) {
            _ui.update { it.copy(billingError = "Saisissez au moins deux montants positifs.") }
            return
        }
        mutateBilling { currentToken, orderId -> api.splitCustom(currentToken, orderId, amounts) }
    }

    fun splitBillItems(items: Map<Long, Int>) {
        if (items.isEmpty()) {
            _ui.update { it.copy(billingError = "Sélectionnez au moins un article.") }
            return
        }
        mutateBilling { currentToken, orderId -> api.splitItems(currentToken, orderId, items) }
    }

    fun cancelSplitBill() {
        mutateBilling { currentToken, orderId -> api.cancelSplit(currentToken, orderId) }
    }

    fun paySplitBill(billId: Long, method: PosPaymentMethod) {
        val state = _ui.value
        val currentToken = token ?: return
        val context = state.billingContext ?: return
        val bill = context.splitBills.firstOrNull { it.id == billId } ?: return
        if (bill.amountDue <= 0.0) return

        if (state.activeCashSession?.status?.lowercase() != "open") {
            _ui.update {
                it.copy(
                    billingError = "Ouvrez d'abord le fond de caisse."
                )
            }
            return
        }

        viewModelScope.launch {
            _ui.update { it.copy(billingBusy = true, billingError = null) }
            runCatching {
                if (prepareFiscalSaleFromRemote(currentToken, context.orderId, "split") == null) {
                    throw IllegalStateException("Préparation fiscale locale — écriture SQLite impossible")
                }
                api.paySplitBill(currentToken, billId, bill.amountDue, method)
            }
                .onSuccess { refreshed ->
                    if (refreshed.amountDue <= 0.0001 || isTerminalSettlement(refreshed.settlementStatus)) {
                        activateFiscalSale(context.orderId)
                    }
                    val freshOrders = runCatching { api.orders(currentToken) }.getOrDefault(_ui.value.orders)
                    _ui.update {
                        it.copy(
                            billingBusy = false,
                            billingContext = refreshed,
                            orders = freshOrders,
                            resumedRemoteOrderTotal = refreshed.amountDue.takeIf { due -> due > 0.0 } ?: refreshed.total,
                            billingError = null
                        )
                    }
                }
                .onFailure { error ->
                    _ui.update { it.copy(billingBusy = false, billingError = readableError(error)) }
                }
        }
    }

    fun mergeBillingTables(tableIds: List<Long>) {
        if (tableIds.isEmpty()) {
            _ui.update { it.copy(billingError = "Sélectionnez au moins une table à fusionner.") }
            return
        }
        mutateBilling { currentToken, orderId -> api.mergeTables(currentToken, orderId, tableIds) }
    }

    fun unmergeBillingTables(tableIds: List<Long> = emptyList()) {
        mutateBilling { currentToken, orderId -> api.unmergeTables(currentToken, orderId, tableIds) }
    }

    fun payMergedGroup(method: PosPaymentMethod, tenderedAmount: Double? = null) {
        val state = _ui.value
        val context = state.billingContext ?: return
        val currentToken = token ?: return
        val openOrders = context.groupOrders.filter { it.amountDue > 0.0001 }
        if (openOrders.isEmpty()) return

        val groupDue = openOrders.sumOf { it.amountDue }
        if (method == PosPaymentMethod.CASH) {
            val tendered = tenderedAmount ?: groupDue
            if (tendered + 0.0001 < groupDue) {
                _ui.update { it.copy(billingError = "Montant reçu insuffisant pour le groupe de tables.") }
                return
            }
        }

        if (state.activeCashSession?.status?.lowercase() != "open") {
            _ui.update { it.copy(billingError = "Ouvrez d'abord le fond de caisse.") }
            return
        }

        viewModelScope.launch {
            _ui.update { it.copy(billingBusy = true, billingError = null) }
            runCatching {
                openOrders.forEach { row ->
                    if (prepareFiscalSaleFromRemote(currentToken, row.orderId, method.apiValue) == null) {
                        throw IllegalStateException("Préparation fiscale locale — écriture SQLite impossible")
                    }
                    api.payOrder(currentToken, row.orderId, row.amountDue, method)
                    activateFiscalSale(row.orderId)
                }
                val freshOrders = api.orders(currentToken)
                val freshKots = runCatching { api.kots(currentToken) }.getOrDefault(_ui.value.kots)
                freshOrders to freshKots
            }.onSuccess { (freshOrders, freshKots) ->
                draftStore.clear()
                persistedDraft = PersistedDraft()
                _ui.update {
                    it.copy(
                        billingBusy = false,
                        billingSheetOpen = false,
                        billingContext = null,
                        billingError = null,
                        orders = freshOrders,
                        kots = freshKots,
                        draftCart = emptyList(),
                        pendingRemoteOrderId = null,
                        resumedRemoteOrderId = null,
                        resumedRemoteOrderTotal = null,
                        openedOrderCode = null,
                        paymentSheetOpen = false,
                        lastCashChange = null
                    )
                }
            }.onFailure { error ->
                _ui.update { it.copy(billingBusy = false, billingError = readableError(error)) }
            }
        }
    }

    fun startNewOrder() {
        val state = _ui.value
        if (state.resumedRemoteOrderId != null) {
            startFreshDraftInternal()
            return
        }

        val pendingId = state.pendingRemoteOrderId
        if (pendingId == null || state.demoMode) {
            startFreshDraftInternal()
            return
        }

        val currentToken = token ?: return
        viewModelScope.launch {
            _ui.update { it.copy(orderLoadBusy = true, checkoutError = null) }
            runCatching { api.orderDraft(currentToken, pendingId) }
                .onSuccess { remote ->
                    if (isTerminalSettlement(remote.settlementStatus)) {
                        startFreshDraftInternal(message = "remote_settled")
                    } else {
                        _ui.update {
                            it.copy(
                                orderLoadBusy = false,
                                paymentSheetOpen = false,
                                checkoutError = "La commande serveur en attente n'est pas encore soldée. Terminez son paiement avant de l'abandonner."
                            )
                        }
                    }
                }
                .onFailure { e ->
                    _ui.update { it.copy(orderLoadBusy = false, checkoutError = readableError(e)) }
                }
        }
    }

    private fun startFreshDraftInternal(message: String? = null) {
        draftStore.clear()
        persistedDraft = PersistedDraft()
        _ui.update {
            it.copy(
                orderLoadBusy = false,
                paymentSheetOpen = false,
                draftCart = emptyList(),
                draftOrderType = OrderType.DINE_IN,
                draftTableId = it.tables.firstOrNull { table -> table.available }?.id,
                pendingRemoteOrderId = null,
                resumedRemoteOrderId = null,
                resumedRemoteOrderTotal = null,
                openedOrderCode = null,
                checkoutError = null,
                orderLoadError = null,
                billingSheetOpen = false,
                billingBusy = false,
                billingError = null,
                billingContext = null,
                modifierDialogOpen = false,
                modifierBusy = false,
                modifierError = null,
                modifierProduct = null,
                modifierGroups = emptyList(),
                selectedModifierIds = emptySet(),
                choiceDialogOpen = false,
                choiceError = null,
                choiceProduct = null,
                selectedChoiceOptionIds = emptyMap(),
                commercialSheetOpen = false,
                commercialBusy = false,
                commercialError = null,
                commercialMessage = null,
                commercialSnapshot = null,
                loyaltySummary = null,
                    selectedCustomer = null,
                    customerSearchQuery = "",
                    customerSearchResults = emptyList(),
                    customerLookupBusy = false,
                    customerLookupError = null,
                deliveryCustomerName = "",
                deliveryCustomerPhone = "",
                deliveryAddress = "",
                deliveryExecutiveId = null,
                deliveryFeeText = "0.00",
                deliveryDetailsOpen = false,
                deliveryConfigError = null,
                checkoutMessage = message,
                lastCashChange = null
            )
        }
    }

    private fun isTerminalSettlement(status: String?): Boolean = status
        ?.lowercase()
        ?.let { it in setOf("paid", "settled", "cancelled", "canceled", "refunded", "completed") }
        ?: false


    private fun finishSuccessfulCheckout(freshOrders: List<PosOrder>, freshKots: List<KotTicket> = _ui.value.kots, cashChange: Double? = null) {
        draftStore.clear()
        persistedDraft = PersistedDraft()
        _ui.update {
            it.copy(
                checkoutBusy = false,
                checkoutMessage = if (it.demoMode) "demo" else "paid",
                checkoutError = null,
                checkoutNonce = it.checkoutNonce + 1,
                paymentSheetOpen = false,
                draftCart = emptyList(),
                draftOrderType = OrderType.DINE_IN,
                draftTableId = it.tables.firstOrNull { table -> table.available }?.id,
                pendingRemoteOrderId = null,
                resumedRemoteOrderId = null,
                resumedRemoteOrderTotal = null,
                openedOrderCode = null,
                billingSheetOpen = false,
                billingBusy = false,
                billingError = null,
                billingContext = null,
                modifierDialogOpen = false,
                modifierBusy = false,
                modifierError = null,
                modifierProduct = null,
                modifierGroups = emptyList(),
                selectedModifierIds = emptySet(),
                choiceDialogOpen = false,
                choiceError = null,
                choiceProduct = null,
                selectedChoiceOptionIds = emptyMap(),
                commercialSheetOpen = false,
                commercialBusy = false,
                commercialError = null,
                commercialMessage = null,
                commercialSnapshot = null,
                loyaltySummary = null,
                    selectedCustomer = null,
                    customerSearchQuery = "",
                    customerSearchResults = emptyList(),
                    customerLookupBusy = false,
                    customerLookupError = null,
                orders = if (freshOrders.isEmpty()) it.orders else freshOrders,
                kots = freshKots,
                lastCashChange = cashChange,
                online = true
            )
        }
        persistCurrentDraft()
    }

    private fun updateDraft(
        cart: List<CartLine> = _ui.value.draftCart,
        orderType: OrderType = _ui.value.draftOrderType,
        tableId: Long? = _ui.value.draftTableId,
        pendingOrderId: Long? = _ui.value.pendingRemoteOrderId
    ) {
        _ui.update {
            it.copy(
                draftCart = cart,
                draftOrderType = orderType,
                draftTableId = tableId,
                pendingRemoteOrderId = pendingOrderId,
                checkoutMessage = null,
                checkoutError = null
            )
        }
        persistCurrentDraft()
    }

    private fun persistCurrentDraft() {
        val state = _ui.value
        val draft = PersistedDraft(
            entries = state.draftCart.map(::draftEntryFromLine),
            orderType = state.draftOrderType,
            tableId = state.draftTableId,
            pendingOrderId = state.pendingRemoteOrderId
        )
        persistedDraft = draft
        if (draft.entries.isEmpty() && draft.pendingOrderId == null) {
            draftStore.clear()
        } else {
            draftStore.save(draft)
        }
    }

    private fun modifierCacheKey(productId: Long, orderType: OrderType): String =
        "$productId:${orderType.name}"

    private fun addConfiguredProduct(product: Product, modifiers: List<SelectedModifier>) {
        val candidate = CartLine(
            product = product,
            quantity = 1,
            modifiers = modifiers.sortedBy { it.id }
        )
        val next = _ui.value.draftCart.let { cart ->
            val existing = cart.firstOrNull { it.stableKey == candidate.stableKey }
            if (existing == null) {
                cart + candidate
            } else {
                cart.map {
                    if (it.stableKey == candidate.stableKey) it.copy(quantity = it.quantity + 1) else it
                }
            }
        }
        updateDraft(cart = next)
    }

    private fun addConfiguredChoiceProduct(
        product: Product,
        selection: List<ChoiceMenuSelectionGroup>
    ) {
        val candidate = CartLine(
            product = product,
            quantity = 1,
            modifiers = emptyList(),
            compositionSelection =
                selection
                    .sortedBy { it.groupId }
                    .map { selectedGroup ->
                        selectedGroup.copy(
                            optionIds =
                                selectedGroup.optionIds
                                    .distinct()
                                    .sorted()
                        )
                    }
        )

        val next =
            _ui.value.draftCart.let { cart ->
                val existing =
                    cart.firstOrNull {
                        it.stableKey == candidate.stableKey
                    }

                if (existing == null) {
                    cart + candidate
                } else {
                    cart.map {
                        if (
                            it.stableKey ==
                            candidate.stableKey
                        ) {
                            it.copy(
                                quantity =
                                    it.quantity + 1
                            )
                        } else {
                            it
                        }
                    }
                }
            }

        updateDraft(cart = next)
    }

    private fun draftEntryFromLine(
        line: CartLine
    ): DraftEntry = DraftEntry(
        productId = line.product.id,
        quantity = line.quantity,
        modifiers = line.modifiers.map {
            DraftModifier(
                id = it.id,
                groupId = it.groupId,
                name = it.name,
                price = it.price
            )
        },
        compositionSelection =
            line.compositionSelection
                .sortedBy { it.groupId }
                .map { selectedGroup ->
                    DraftChoiceSelectionGroup(
                        groupId = selectedGroup.groupId,
                        optionIds =
                            selectedGroup.optionIds
                                .distinct()
                                .sorted()
                    )
                }
    )

    private fun cartLineFromDraftEntry(
        product: Product,
        entry: DraftEntry
    ): CartLine = CartLine(
        product = product,
        quantity = entry.quantity.coerceAtLeast(1),
        modifiers = entry.modifiers.map {
            SelectedModifier(
                id = it.id,
                groupId = it.groupId,
                name = it.name,
                price = it.price
            )
        }.sortedBy { it.id },
        compositionSelection =
            entry.compositionSelection
                .sortedBy { it.groupId }
                .map { selectedGroup ->
                    ChoiceMenuSelectionGroup(
                        groupId = selectedGroup.groupId,
                        optionIds =
                            selectedGroup.optionIds
                                .distinct()
                                .sorted()
                    )
                }
    )

    fun advanceKitchenTicket(ticket: KotTicket) {
        val currentToken = token ?: return
        val nextStatus = when (ticket.status.lowercase()) {
            "pending", "pending_confirmation" -> "in_kitchen"
            "in_kitchen", "cooking" -> "food_ready"
            "food_ready", "ready" -> "served"
            else -> null
        } ?: return

        viewModelScope.launch {
            _ui.update { it.copy(kdsBusyKotIds = it.kdsBusyKotIds + ticket.id, kdsError = null) }
            runCatching {
                api.updateKotStatus(currentToken, ticket.id, nextStatus)
                val freshKots = api.kots(currentToken)
                val freshOrders = api.orders(currentToken)
                freshKots to freshOrders
            }.onSuccess { (freshKots, freshOrders) ->
                knownOrderIds.addAll(freshOrders.map { it.id })
                _ui.update {
                    it.copy(
                        kots = freshKots,
                        orders = freshOrders,
                        kdsBusyKotIds = it.kdsBusyKotIds - ticket.id,
                        kdsError = null,
                        online = true
                    )
                }
            }.onFailure { error ->
                _ui.update {
                    it.copy(
                        kdsBusyKotIds = it.kdsBusyKotIds - ticket.id,
                        kdsError = readableError(error)
                    )
                }
            }
        }
    }


    private data class CashRegisterSnapshot(
        val registers: List<CashRegister>,
        val denominations: List<CashDenomination>,
        val session: CashSession?,
        val summary: CashRegisterSummary?,
        val movements: List<CashMovement>
    )

    private suspend fun loadCashRegisterSnapshot(
        currentToken: String
    ): CashRegisterSnapshot {
        val nativeDeviceId =
            _ui.value
                .fiscalIdentity
                ?.deviceId
                ?.trim()
                .orEmpty()

        if (
            nativeDeviceId.isBlank()
        ) {
            throw IllegalStateException(
                "Native POS device identity is unavailable."
            )
        }

        api.bindNativeDeviceId(
            nativeDeviceId
        )

        val registers =
            api.cashRegisters(
                currentToken
            )

        val denominations =
            api.cashDenominations(
                currentToken
            )

        val session =
            api.activeCashSession(
                currentToken
            )

        val summary =
            session?.let {
                api.cashSessionSummary(
                    currentToken,
                    it.id
                )
            }

        val movements =
            session?.let {
                api.cashTransactions(
                    currentToken,
                    it.id
                )
            } ?: emptyList()

        return CashRegisterSnapshot(
            registers = registers,
            denominations = denominations,
            session = session,
            summary = summary,
            movements = movements
        )
    }

    private fun applyCashRegisterSnapshot(
        snapshot: CashRegisterSnapshot,
        message: String? = null
    ) {
        _ui.update {
            it.copy(
                cashRegisters =
                    snapshot.registers,
                cashDenominations =
                    snapshot.denominations,
                activeCashSession =
                    snapshot.session,
                cashSummary =
                    snapshot.summary,
                cashMovements =
                    snapshot.movements,
                cashBusy =
                    false,
                cashActionMessage =
                    message
                        ?: it.cashActionMessage,
                cashActionError =
                    null,
                online =
                    true
            )
        }
    }

    fun refreshCashRegister(
        silent: Boolean = false
    ) {
        val currentToken =
            token
                ?: return

        viewModelScope.launch {
            if (! silent) {
                _ui.update {
                    it.copy(
                        cashBusy = true,
                        cashActionError = null
                    )
                }
            }

            try {
                applyCashRegisterSnapshot(
                    loadCashRegisterSnapshot(
                        currentToken
                    )
                )
            } catch (error: Throwable) {
                _ui.update {
                    it.copy(
                        cashBusy = false,
                        cashActionError =
                            readableError(
                                error
                            )
                    )
                }
            }
        }
    }

    fun openCashSession(
        openingAmount: Double,
        registerId: Long? = null
    ) {
        val currentToken =
            token
                ?: return

        val register =
            registerId
                ?.let {
                    selectedId ->
                    _ui.value.cashRegisters
                        .firstOrNull {
                            it.id == selectedId
                        }
                }
                ?: _ui.value.cashRegisters
                    .firstOrNull {
                        it.isActive
                    }

        if (register == null) {
            _ui.update {
                it.copy(
                    cashActionError =
                        "cash_register_missing"
                )
            }

            return
        }

        viewModelScope.launch {
            _ui.update {
                it.copy(
                    cashBusy = true,
                    cashActionError = null,
                    cashActionMessage = null
                )
            }

            try {
                api.openCashSession(
                    currentToken,
                    register.id,
                    openingAmount
                )

                applyCashRegisterSnapshot(
                    loadCashRegisterSnapshot(
                        currentToken
                    ),
                    message =
                        "cash_session_opened"
                )
            } catch (error: Throwable) {
                _ui.update {
                    it.copy(
                        cashBusy = false,
                        cashActionError =
                            readableError(
                                error
                            )
                    )
                }
            }
        }
    }

    fun cashIn(
        amount: Double,
        reason: String?
    ) {
        recordCashMovement(
            type = "cash_in",
            amount = amount,
            reason = reason
        )
    }

    fun cashOut(
        amount: Double,
        reason: String?
    ) {
        recordCashMovement(
            type = "cash_out",
            amount = amount,
            reason = reason
        )
    }

    fun safeDrop(
        amount: Double,
        reason: String?
    ) {
        recordCashMovement(
            type = "safe_drop",
            amount = amount,
            reason = reason
        )
    }

    private fun recordCashMovement(
        type: String,
        amount: Double,
        reason: String?
    ) {
        val currentToken =
            token
                ?: return

        val session =
            _ui.value.activeCashSession

        if (
            session == null
            || ! session.status.equals(
                "open",
                ignoreCase = true
            )
        ) {
            _ui.update {
                it.copy(
                    cashActionError =
                        "cash_session_not_open"
                )
            }

            return
        }

        if (amount <= 0.0) {
            _ui.update {
                it.copy(
                    cashActionError =
                        "cash_amount_invalid"
                )
            }

            return
        }

        viewModelScope.launch {
            _ui.update {
                it.copy(
                    cashBusy = true,
                    cashActionError = null,
                    cashActionMessage = null
                )
            }

            try {
                when (type) {
                    "cash_in" ->
                        api.cashIn(
                            currentToken,
                            amount,
                            reason
                        )

                    "cash_out" ->
                        api.cashOut(
                            currentToken,
                            amount,
                            reason
                        )

                    "safe_drop" ->
                        api.safeDrop(
                            currentToken,
                            amount,
                            reason
                        )

                    else ->
                        error(
                            "Unsupported cash movement."
                        )
                }

                applyCashRegisterSnapshot(
                    loadCashRegisterSnapshot(
                        currentToken
                    ),
                    message =
                        "cash_movement_saved"
                )
            } catch (error: Throwable) {
                _ui.update {
                    it.copy(
                        cashBusy = false,
                        cashActionError =
                            readableError(
                                error
                            )
                    )
                }
            }
        }
    }

    fun submitCashClosing(
        denominationCounts: Map<Long, Int>,
        closingNote: String?
    ) {
        val currentToken =
            token
                ?: return

        val session =
            _ui.value.activeCashSession

        if (
            session == null
            || ! session.status.equals(
                "open",
                ignoreCase = true
            )
        ) {
            _ui.update {
                it.copy(
                    cashActionError =
                        "cash_session_not_open"
                )
            }

            return
        }

        if (denominationCounts.isEmpty()) {
            _ui.update {
                it.copy(
                    cashActionError =
                        "cash_denominations_missing"
                )
            }

            return
        }

        viewModelScope.launch {
            _ui.update {
                it.copy(
                    cashBusy = true,
                    cashActionError = null,
                    cashActionMessage = null
                )
            }

            try {
                api.closeCashSession(
                    currentToken,
                    session.id,
                    denominationCounts,
                    closingNote
                )

                applyCashRegisterSnapshot(
                    loadCashRegisterSnapshot(
                        currentToken
                    ),
                    message =
                        "cash_closing_submitted"
                )
            } catch (error: Throwable) {
                _ui.update {
                    it.copy(
                        cashBusy = false,
                        cashActionError =
                            readableError(
                                error
                            )
                    )
                }
            }
        }
    }

    fun approveCashClosing() {
        val currentToken =
            token
                ?: return

        val state =
            _ui.value

        if (
            ! state.policy.canApproveCashRegister
        ) {
            _ui.update {
                it.copy(
                    cashActionError =
                        "cash_approval_forbidden"
                )
            }

            return
        }

        val session =
            state.activeCashSession

        if (
            session == null
            || ! session.status.equals(
                "pending_approval",
                ignoreCase = true
            )
        ) {
            _ui.update {
                it.copy(
                    cashActionError =
                        "cash_session_not_pending"
                )
            }

            return
        }

        val deviceId =
            state.fiscalIdentity
                ?.deviceId
                ?.trim()
                .orEmpty()

        if (
            deviceId.isBlank()
        ) {
            _ui.update {
                it.copy(
                    cashActionError =
                        "cash_device_identity_missing"
                )
            }

            return
        }

        api.bindNativeDeviceId(
            deviceId
        )

        viewModelScope.launch {
            _ui.update {
                it.copy(
                    cashManagerBusy = true,
                    cashActionError = null,
                    cashActionMessage = null,
                    cashReportError = null
                )
            }

            try {
                /*
                 * This POST is never retried automatically here.
                 *
                 * The backend owns the atomic approval + FiscalShift close +
                 * M133 queue transaction. Android does not prepare or submit
                 * any fiscal provider payload.
                 */
                val approved =
                    api.approveCashSession(
                        currentToken,
                        session.id
                    )

                val reportResult =
                    if (
                        _ui.value
                            .policy
                            .canViewCashRegisterReports
                    ) {
                        runCatchingPreservingCancellation {
                            api.cashRegisterReport(
                                currentToken,
                                approved.id,
                                "z"
                            )
                        }
                    } else {
                        null
                    }

                val snapshotResult =
                    runCatchingPreservingCancellation {
                        loadCashRegisterSnapshot(
                            currentToken
                        )
                    }

                snapshotResult
                    .getOrNull()
                    ?.let {
                        snapshot ->
                        applyCashRegisterSnapshot(
                            snapshot
                        )
                    }

                _ui.update {
                    it.copy(
                        cashManagerBusy = false,
                        lastClosedCashSession =
                            approved,
                        cashReport =
                            reportResult
                                ?.getOrNull(),
                        cashReportError =
                            reportResult
                                ?.exceptionOrNull()
                                ?.let {
                                    error ->
                                    readableError(
                                        error
                                    )
                                },
                        cashActionMessage =
                            "cash_closing_approved",
                        cashActionError =
                            snapshotResult
                                .exceptionOrNull()
                                ?.let {
                                    error ->
                                    readableError(
                                        error
                                    )
                                }
                    )
                }
            } catch (
                error: Throwable
            ) {
                if (
                    error is CancellationException
                ) {
                    throw error
                }

                _ui.update {
                    it.copy(
                        cashManagerBusy = false,
                        cashActionError =
                            readableError(
                                error
                            )
                    )
                }
            }
        }
    }

    fun rejectCashClosing() {
        val currentToken =
            token
                ?: return

        val state =
            _ui.value

        if (
            ! state.policy.canApproveCashRegister
        ) {
            _ui.update {
                it.copy(
                    cashActionError =
                        "cash_approval_forbidden"
                )
            }

            return
        }

        val session =
            state.activeCashSession

        if (
            session == null
            || ! session.status.equals(
                "pending_approval",
                ignoreCase = true
            )
        ) {
            _ui.update {
                it.copy(
                    cashActionError =
                        "cash_session_not_pending"
                )
            }

            return
        }

        val deviceId =
            state.fiscalIdentity
                ?.deviceId
                ?.trim()
                .orEmpty()

        if (
            deviceId.isBlank()
        ) {
            _ui.update {
                it.copy(
                    cashActionError =
                        "cash_device_identity_missing"
                )
            }

            return
        }

        api.bindNativeDeviceId(
            deviceId
        )

        viewModelScope.launch {
            _ui.update {
                it.copy(
                    cashManagerBusy = true,
                    cashActionError = null,
                    cashActionMessage = null
                )
            }

            try {
                /*
                 * Rejection is a Cloud CashRegister operation only.
                 * It must not create any fiscal operation.
                 */
                val reopened =
                    api.rejectCashSession(
                        currentToken,
                        session.id
                    )

                val snapshotResult =
                    runCatchingPreservingCancellation {
                        loadCashRegisterSnapshot(
                            currentToken
                        )
                    }

                snapshotResult
                    .getOrNull()
                    ?.let {
                        snapshot ->
                        applyCashRegisterSnapshot(
                            snapshot
                        )
                    }

                _ui.update {
                    it.copy(
                        cashManagerBusy = false,
                        activeCashSession =
                            snapshotResult
                                .getOrNull()
                                ?.session
                                ?: reopened,
                        lastClosedCashSession =
                            null,
                        cashReport =
                            null,
                        cashReportError =
                            null,
                        cashReportPrintMessage =
                            null,
                        cashActionMessage =
                            "cash_closing_rejected",
                        cashActionError =
                            snapshotResult
                                .exceptionOrNull()
                                ?.let {
                                    error ->
                                    readableError(
                                        error
                                    )
                                }
                    )
                }
            } catch (
                error: Throwable
            ) {
                if (
                    error is CancellationException
                ) {
                    throw error
                }

                _ui.update {
                    it.copy(
                        cashManagerBusy = false,
                        cashActionError =
                            readableError(
                                error
                            )
                    )
                }
            }
        }
    }

    fun loadCashReport(
        reportType: String,
        sessionId: Long? = null
    ) {
        val currentToken =
            token
                ?: return

        val state =
            _ui.value

        if (
            ! state.policy
                .canViewCashRegisterReports
        ) {
            _ui.update {
                it.copy(
                    cashReportError =
                        "cash_report_forbidden"
                )
            }

            return
        }

        val normalizedType =
            reportType
                .trim()
                .lowercase()

        if (
            normalizedType !in
            setOf(
                "x",
                "z"
            )
        ) {
            _ui.update {
                it.copy(
                    cashReportError =
                        "cash_report_type_invalid"
                )
            }

            return
        }

        val targetSessionId =
            sessionId
                ?: if (
                    normalizedType == "z"
                ) {
                    state.lastClosedCashSession
                        ?.id
                        ?: state.cashReport
                            ?.takeIf {
                                it.reportType.equals(
                                    "z",
                                    ignoreCase = true
                                )
                            }
                            ?.sessionId
                } else {
                    state.activeCashSession
                        ?.id
                }

        if (
            targetSessionId == null
            || targetSessionId <= 0L
        ) {
            _ui.update {
                it.copy(
                    cashReportError =
                        "cash_report_session_missing"
                )
            }

            return
        }

        val deviceId =
            state.fiscalIdentity
                ?.deviceId
                ?.trim()
                .orEmpty()

        if (
            deviceId.isBlank()
        ) {
            _ui.update {
                it.copy(
                    cashReportError =
                        "cash_device_identity_missing"
                )
            }

            return
        }

        api.bindNativeDeviceId(
            deviceId
        )

        viewModelScope.launch {
            _ui.update {
                it.copy(
                    cashReportBusy = true,
                    cashReportError = null,
                    cashReportPrintMessage = null
                )
            }

            runCatchingPreservingCancellation {
                api.cashRegisterReport(
                    currentToken,
                    targetSessionId,
                    normalizedType
                )
            }
                .onSuccess {
                    report ->
                    _ui.update {
                        it.copy(
                            cashReportBusy = false,
                            cashReport =
                                report,
                            cashReportError =
                                null
                        )
                    }
                }
                .onFailure {
                    error ->
                    _ui.update {
                        it.copy(
                            cashReportBusy = false,
                            cashReportError =
                                readableError(
                                    error
                                )
                        )
                    }
                }
        }
    }

    fun clearCashReport() {
        _ui.update {
            it.copy(
                cashReport =
                    null,
                cashReportError =
                    null,
                cashReportPrintMessage =
                    null
            )
        }
    }

    fun printCashReport() {
        val state =
            _ui.value

        if (
            ! state.policy
                .canViewCashRegisterReports
        ) {
            _ui.update {
                it.copy(
                    cashReportPrintMessage =
                        "cash_report_print_forbidden"
                )
            }

            return
        }

        val report =
            state.cashReport

        if (
            report == null
        ) {
            _ui.update {
                it.copy(
                    cashReportPrintMessage =
                        "cash_report_print_missing"
                )
            }

            return
        }

        val text =
            buildCashReportPrintText(
                report,
                state.language
            )

        if (
            state.hardwareMode ==
            HardwareMode.SIMULATED
        ) {
            recordHardwareSimulationEvent(
                action =
                    "report_print",
                detail =
                    "${report.reportType.uppercase()}:" +
                        report.sessionId,
                previewText =
                    text
            )

            _ui.update {
                it.copy(
                    cashReportPrintMessage =
                        "cash_report_printed_simulated"
                )
            }

            return
        }

        viewModelScope.launch {
            _ui.update {
                it.copy(
                    cashReportPrintMessage =
                        "cash_report_printing"
                )
            }

            val ok =
                when (
                    state.printerProvider
                ) {
                    PrinterProviderType.ESC_POS ->
                        runCatchingPreservingCancellation {
                            printerService.printText(
                                host =
                                    state.printerHost,
                                port =
                                    state.printerPort,
                                text =
                                    text,
                                cut =
                                    true
                            )
                        }.getOrDefault(
                            false
                        )

                    PrinterProviderType.STAR ->
                        runCatchingPreservingCancellation {
                            starPrinterService.printText(
                                identifier =
                                    state.starIdentifier,
                                interfaceType =
                                    state.starInterface,
                                text =
                                    text,
                                cut =
                                    true
                            )
                        }.getOrDefault(
                            false
                        )
                }

            _ui.update {
                it.copy(
                    cashReportPrintMessage =
                        if (
                            ok
                        ) {
                            "cash_report_printed"
                        } else {
                            "cash_report_print_failed"
                        }
                )
            }
        }
    }

    private fun buildCashReportPrintText(
        report: CashRegisterReport,
        language: AppLanguage
    ): String {
        val labels =
            cashReportPrintLabels(
                language
            )

        fun money(
            value: Double
        ): String =
            java.lang.String.format(
                java.util.Locale.US,
                "%.2f",
                value
            )

        val lines =
            mutableListOf<String>()

        lines +=
            "COOKIT"

        lines +=
            if (
                report.reportType.equals(
                    "z",
                    ignoreCase = true
                )
            ) {
                labels.zTitle
            } else {
                labels.xTitle
            }

        lines +=
            "--------------------------------"

        lines +=
            "${labels.session}: #${report.sessionId}"

        report.registerName
            ?.takeIf {
                it.isNotBlank()
            }
            ?.let {
                lines +=
                    "${labels.register}: $it"
            }

        report.cashierName
            ?.takeIf {
                it.isNotBlank()
            }
            ?.let {
                lines +=
                    "${labels.cashier}: $it"
            }

        report.openedAt
            ?.takeIf {
                it.isNotBlank()
            }
            ?.let {
                lines +=
                    "${labels.opened}: $it"
            }

        report.closedAt
            ?.takeIf {
                it.isNotBlank()
            }
            ?.let {
                lines +=
                    "${labels.closed}: $it"
            }

        report.generatedAt
            ?.takeIf {
                it.isNotBlank()
            }
            ?.let {
                lines +=
                    "${labels.generated}: $it"
            }

        lines +=
            "--------------------------------"

        lines +=
            "${labels.opening}: ${money(report.openingFloat)}"

        lines +=
            "${labels.cashSales}: ${money(report.cashSales)}"

        lines +=
            "${labels.totalPayments}: ${money(report.totalPayments)}"

        lines +=
            "${labels.changeGiven}: ${money(report.changeGiven)}"

        lines +=
            "${labels.cashIn}: ${money(report.cashIn)}"

        lines +=
            "${labels.cashOut}: ${money(report.cashOut)}"

        lines +=
            "${labels.safeDrop}: ${money(report.safeDrops)}"

        lines +=
            "${labels.refunds}: ${money(report.refunds)}"

        lines +=
            "${labels.expected}: ${money(report.expectedCash)}"

        report.physicalCashCounted
            ?.let {
                lines +=
                    "${labels.physical}: ${money(it)}"
            }

        report.countedCash
            ?.let {
                lines +=
                    "${labels.counted}: ${money(it)}"
            }

        report.discrepancy
            ?.let {
                lines +=
                    "${labels.discrepancy}: ${money(it)}"
            }

        if (
            report.paymentMethodTotals
                .isNotEmpty()
        ) {
            lines +=
                "--------------------------------"

            lines +=
                labels.paymentMethods

            report.paymentMethodTotals
                .toSortedMap()
                .forEach {
                    (method, amount) ->

                    lines +=
                        "$method: ${money(amount)}"
                }
        }

        if (
            report.denominations
                .isNotEmpty()
        ) {
            lines +=
                "--------------------------------"

            lines +=
                labels.denominations

            report.denominations
                .forEach {
                    denomination ->

                    lines +=
                        "${denomination.count} x " +
                        "${money(denomination.value)} = " +
                        money(
                            denomination.subtotal
                        )
                }
        }

        lines +=
            "--------------------------------"

        return lines.joinToString(
            "\n"
        )
    }

    private data class CashReportPrintLabels(
        val xTitle: String,
        val zTitle: String,
        val session: String,
        val register: String,
        val cashier: String,
        val opened: String,
        val closed: String,
        val generated: String,
        val opening: String,
        val cashSales: String,
        val totalPayments: String,
        val changeGiven: String,
        val cashIn: String,
        val cashOut: String,
        val safeDrop: String,
        val refunds: String,
        val expected: String,
        val physical: String,
        val counted: String,
        val discrepancy: String,
        val paymentMethods: String,
        val denominations: String
    )

    private fun cashReportPrintLabels(
        language: AppLanguage
    ): CashReportPrintLabels =
        when (
            language
        ) {
            AppLanguage.NL ->
                CashReportPrintLabels(
                    xTitle = "X-RAPPORT",
                    zTitle = "Z-RAPPORT",
                    session = "Sessie",
                    register = "Kassa",
                    cashier = "Kassier",
                    opened = "Geopend",
                    closed = "Gesloten",
                    generated = "Gegenereerd",
                    opening = "Beginfonds",
                    cashSales = "Contante verkopen",
                    totalPayments = "Totale betalingen",
                    changeGiven = "Wisselgeld",
                    cashIn = "Kas in",
                    cashOut = "Kas uit",
                    safeDrop = "Veilige afstorting",
                    refunds = "Terugbetalingen",
                    expected = "Verwachte kas",
                    physical = "Fysiek geteld",
                    counted = "Geteld totaal",
                    discrepancy = "Verschil",
                    paymentMethods = "Betaalmethoden",
                    denominations = "Coupures"
                )

            AppLanguage.EN ->
                CashReportPrintLabels(
                    xTitle = "X REPORT",
                    zTitle = "Z REPORT",
                    session = "Session",
                    register = "Register",
                    cashier = "Cashier",
                    opened = "Opened",
                    closed = "Closed",
                    generated = "Generated",
                    opening = "Opening float",
                    cashSales = "Cash sales",
                    totalPayments = "Total payments",
                    changeGiven = "Change given",
                    cashIn = "Cash in",
                    cashOut = "Cash out",
                    safeDrop = "Safe drop",
                    refunds = "Refunds",
                    expected = "Expected cash",
                    physical = "Physical cash",
                    counted = "Counted total",
                    discrepancy = "Discrepancy",
                    paymentMethods = "Payment methods",
                    denominations = "Denominations"
                )

            AppLanguage.DE ->
                CashReportPrintLabels(
                    xTitle = "X-BERICHT",
                    zTitle = "Z-BERICHT",
                    session = "Sitzung",
                    register = "Kasse",
                    cashier = "Kassierer",
                    opened = "Geöffnet",
                    closed = "Geschlossen",
                    generated = "Erstellt",
                    opening = "Anfangsbestand",
                    cashSales = "Barverkäufe",
                    totalPayments = "Zahlungen gesamt",
                    changeGiven = "Wechselgeld",
                    cashIn = "Einzahlung",
                    cashOut = "Auszahlung",
                    safeDrop = "Tresoreinwurf",
                    refunds = "Rückerstattungen",
                    expected = "Erwarteter Bargeldbestand",
                    physical = "Physisch gezählt",
                    counted = "Gezählter Gesamtbetrag",
                    discrepancy = "Differenz",
                    paymentMethods = "Zahlungsarten",
                    denominations = "Stückelungen"
                )

            else ->
                CashReportPrintLabels(
                    xTitle = "RAPPORT X",
                    zTitle = "RAPPORT Z",
                    session = "Session",
                    register = "Caisse",
                    cashier = "Caissier",
                    opened = "Ouverte",
                    closed = "Fermée",
                    generated = "Généré",
                    opening = "Fond de caisse",
                    cashSales = "Ventes espèces",
                    totalPayments = "Paiements totaux",
                    changeGiven = "Monnaie rendue",
                    cashIn = "Entrée espèces",
                    cashOut = "Sortie espèces",
                    safeDrop = "Dépôt coffre",
                    refunds = "Remboursements",
                    expected = "Espèces attendues",
                    physical = "Espèces physiques",
                    counted = "Total compté",
                    discrepancy = "Écart",
                    paymentMethods = "Moyens de paiement",
                    denominations = "Coupures"
                )
        }

    fun clearCashFeedback() {
        _ui.update {
            it.copy(
                cashActionMessage = null,
                cashActionError = null
            )
        }
    }

    private suspend fun prepareFiscalSaleFromRemote(
        currentToken: String,
        orderId: Long,
        paymentMethod: String
    ): FiscalOutboxEntity? = runCatchingPreservingCancellation {
        val remote = api.orderDraft(currentToken, orderId)
        val state = _ui.value
        val catalogById = state.products.associateBy { it.id }
        val enrichedLines = remote.lines.map { line ->
            val product = catalogById[line.menuItemId]
            line.copy(
                name = line.name ?: product?.name,
                categoryId = line.categoryId ?: product?.categoryId,
                vatRate = line.vatRate ?: product?.vatRate,
                vatLabel = line.vatLabel ?: product?.vatLabel
            )
        }
        val categoryNames = state.categories.associate { it.id to it.name }
        val identity = fiscalRuntimeRepository.ensureIdentity()
        fiscalOutboxRepository.prepareRemoteSale(
            identity = identity,
            orderId = orderId,
            orderType = remote.type,
            lines = enrichedLines,
            amount = remote.total,
            paymentMethod = paymentMethod,
            cashierId = state.user.id.takeIf { it > 0L },
            cashierName = state.user.name.takeIf { it.isNotBlank() },
            categoryNamesById = categoryNames
        )
    }.onSuccess {
        refreshFiscalHealth()
    }.onFailure { error ->
        _ui.update {
            it.copy(fiscalLocalDbError = error.message ?: "Préparation fiscale locale impossible")
        }
    }.getOrNull()

    private suspend fun activateFiscalSale(orderId: Long) {
        runCatchingPreservingCancellation {
            val identity = fiscalRuntimeRepository.ensureIdentity()
            fiscalOutboxRepository.activate(identity, orderId)
        }
            .onSuccess {
                refreshFiscalHealth()
                kickFiscalSync()
            }
            .onFailure { error ->
                _ui.update {
                    it.copy(fiscalLocalDbError = error.message ?: "Activation de la fiscal outbox impossible")
                }
            }
    }

    private suspend fun refreshFiscalHealth() {
        runCatchingPreservingCancellation {
            val identity = fiscalRuntimeRepository.ensureIdentity()
            fiscalOutboxRepository.health(identity)
        }
            .onSuccess { health ->
                _ui.update { it.copy(fiscalOutboxHealth = health, fiscalLocalDbError = null) }
            }
            .onFailure { error ->
                _ui.update {
                    it.copy(fiscalLocalDbError = error.message ?: "Lecture de la fiscal outbox impossible")
                }
            }
    }

    private fun kickFiscalSync() {
        if (token == null || _ui.value.demoMode) return
        startFiscalSync(initialDelayMs = 250L)
    }

    private fun startFiscalSync(initialDelayMs: Long = 1_000L) {
        fiscalSyncJob?.cancel()
        fiscalSyncJob = viewModelScope.launch {
            delay(initialDelayMs)
            while (true) {
                val currentToken = token ?: break
                if (_ui.value.demoMode) break

                runCatchingPreservingCancellation {
                    val identity = fiscalRuntimeRepository.ensureIdentity()
                    fiscalSyncEngine.reconcilePrepared(identity) { orderId ->
                        api.orderDraft(currentToken, orderId)
                    }
                    val result = fiscalSyncEngine.sync(currentToken, identity)
                    refreshFiscalHealth()
                    result
                }.onSuccess { result ->
                    _ui.update { state ->
                        val message = when {
                            result.blockedProfileOff > 0 -> "profile_off"
                            result.failed > 0 -> "retry"
                            result.queued > 0 -> "cloud_queued"
                            else -> state.fiscalSyncMessage
                        }
                        state.copy(fiscalSyncMessage = message)
                    }
                }.onFailure {
                    // Cloud/network/provider failures are sync state, not SQLite failures.
                    _ui.update { it.copy(fiscalSyncMessage = "retry") }
                }

                delay(15_000L)
            }
        }
    }

    private suspend fun initializeFiscalRuntime() {
        runCatchingPreservingCancellation { fiscalRuntimeRepository.ensureIdentity() }
            .onSuccess { identity ->
                api.bindNativeDeviceId(
                    identity.deviceId
                )

                _ui.update {
                    it.copy(
                        fiscalIdentity = identity,
                        fiscalLocalDbError = null
                    )
                }

                refreshFiscalHealth()
                maybeResumeFiscalAgentAuto()
            }
            .onFailure { error ->
                _ui.update {
                    it.copy(
                        fiscalLocalDbError = error.message ?: "Initialisation SQLite fiscale impossible"
                    )
                }
            }
    }

    private suspend fun bootstrap(email: String) {
        val currentToken = token ?: return
        _ui.update { it.copy(loading = true, error = null) }

        val liveResult = runCatching { refreshLiveData(currentToken, email, primeOrders = true) }
        if (liveResult.isSuccess) {
            _ui.update { it.copy(authenticated = true, demoMode = false, loading = false, online = true) }
            refreshFiscalHealth()
            startPolling()
            startFiscalSync()
            maybeResumeFiscalAgentAuto()
            return
        }

        val error = liveResult.exceptionOrNull() ?: IllegalStateException("Cookit bootstrap failed")

        val sessionRejected =
            error is CookitApiException &&
                error.statusCode in setOf(
                    401,
                    403
                )

        if (sessionRejected) {
            pollingJob?.cancel()
            notificationPollingJob?.cancel()
            fiscalSyncJob?.cancel()

            token = null
            knownOrderIds.clear()
            knownNotificationIds.clear()
            notificationFeedPrimed = false
            sessionStore.clearSession()

            _ui.update {
                it.copy(
                    authenticated = false,
                    demoMode = false,
                    loading = false,
                    online = true,
                    error = readableError(error)
                )
            }

            return
        }

        /*
         * Transport failure / temporary cloud outage:
         * preserve the valid local session and reuse the existing
         * last-known-good offline bootstrap.
         */
        val restored = restoreOfflineBootstrap(error)
        if (!restored) {
            _ui.update {
                it.copy(
                    authenticated = false,
                    demoMode = false,
                    loading = false,
                    online = false,
                    error = readableError(error)
                )
            }
            return
        }

        // Local runtime remains usable offline. Polling/sync are retry-safe and will recover
        // automatically when Cookit Cloud becomes reachable again.
        refreshFiscalHealth()
        startPolling()
        startFiscalSync()
        maybeResumeFiscalAgentAuto()
    }

    private suspend fun restoreOfflineBootstrap(cause: Throwable): Boolean {
        val cached = offlineBootstrapStore.load() ?: return false
        val fiscalIdentityResult = runCatchingPreservingCancellation {
            fiscalRuntimeRepository.bindScope(
                restaurantId = cached.platform.user.restaurantId,
                branchId = cached.platform.user.branchId,
                restaurantName = cached.platform.user.restaurant,
                branchName = cached.platform.user.branch
            )
        }

        val liveProducts = cached.catalog.products
        val savedEntries = if (_ui.value.draftCart.isNotEmpty()) {
            _ui.value.draftCart.map(::draftEntryFromLine)
        } else {
            persistedDraft.entries
        }
        val restoredCart = savedEntries.mapNotNull { entry ->
            liveProducts.firstOrNull { it.id == entry.productId }
                ?.let { product -> cartLineFromDraftEntry(product, entry) }
        }
        val requestedTableId = _ui.value.draftTableId ?: persistedDraft.tableId
        val restoredTableId = requestedTableId
            ?.takeIf { id -> cached.tables.any { it.id == id } }
            ?: cached.tables.firstOrNull { it.available }?.id

        knownOrderIds.clear()
        knownOrderIds.addAll(cached.orders.map { it.id })

        _ui.update { state ->
            state.copy(
                authenticated = true,
                demoMode = false,
                loading = false,
                online = false,
                user = cached.platform.user,
                policy = cached.platform.policy,
                certificationCapabilities = cached.platform.certificationCapabilities,
                categories = cached.catalog.categories,
                products = cached.catalog.products,
                orders = cached.orders,
                tables = cached.tables,
                draftCart = restoredCart,
                draftOrderType = persistedDraft.orderType,
                draftTableId = restoredTableId,
                pendingRemoteOrderId = persistedDraft.pendingOrderId,
                fiscalIdentity = fiscalIdentityResult.getOrNull() ?: state.fiscalIdentity,
                fiscalLocalDbError = fiscalIdentityResult.exceptionOrNull()?.message ?: state.fiscalLocalDbError,
                lastSyncEpochMs = cached.savedAtEpochMs.takeIf { it > 0L },
                error = "Mode hors ligne — dernier état local chargé. ${readableError(cause)}"
            )
        }
        persistCurrentDraft()
        return true
    }

    private suspend fun refreshLiveData(currentToken: String, email: String, primeOrders: Boolean) {
        val platform = api.platform(currentToken, email)
        val fiscalIdentityResult = runCatchingPreservingCancellation {
            fiscalRuntimeRepository.bindScope(
                restaurantId = platform.user.restaurantId,
                branchId = platform.user.branchId,
                restaurantName = platform.user.restaurant,
                branchName = platform.user.branch
            )
        }

        val resolvedFiscalIdentity =
            fiscalIdentityResult.getOrNull()
                ?: _ui.value.fiscalIdentity

        val posDeviceBindingResult =
            platform.user.branchId
                ?.takeIf {
                    it > 0L
                }
                ?.let { branchId ->
                    resolvedFiscalIdentity
                        ?.takeIf {
                            it.deviceId.isNotBlank()
                        }
                        ?.let { identity ->
                            runCatchingPreservingCancellation {
                                api.checkNativePosDevice(
                                    token = currentToken,
                                    branchId = branchId,
                                    deviceId = identity.deviceId
                                )
                            }
                        }
                }

        val posDeviceCheck =
            posDeviceBindingResult
                ?.getOrNull()

        val posBinding =
            posDeviceCheck
                ?.machine

        val posBindingError =
            posDeviceBindingResult
                ?.exceptionOrNull()

        val posBindingStatus =
            when {
                posDeviceBindingResult == null ->
                    "unavailable"

                posBindingError != null ->
                    "unavailable"

                posBinding != null ->
                    posBinding
                        .status
                        .ifBlank {
                            "unavailable"
                        }

                else ->
                    "unassigned"
            }

        val catalog = api.catalog(currentToken)
        val liveOrders = api.orders(currentToken)
        val liveKots = runCatching { api.kots(currentToken) }.getOrDefault(emptyList())
        val tables = runCatching { api.tables(currentToken) }.getOrDefault(emptyList())
        val cashRegisters = runCatching { api.cashRegisters(currentToken) }.getOrDefault(emptyList())
        val denominations = runCatching { api.cashDenominations(currentToken) }.getOrDefault(emptyList())
        val activeCash = runCatching { api.activeCashSession(currentToken) }.getOrNull()

        if (primeOrders) {
            knownOrderIds.clear()
            knownOrderIds.addAll(liveOrders.map { it.id })
        }

        val liveProducts = catalog.products
        val savedEntries = if (_ui.value.draftCart.isNotEmpty()) {
            _ui.value.draftCart.map(::draftEntryFromLine)
        } else {
            persistedDraft.entries
        }
        val restoredCart = savedEntries.mapNotNull { entry ->
            liveProducts.firstOrNull { it.id == entry.productId }
                ?.let { product -> cartLineFromDraftEntry(product, entry) }
        }
        val requestedTableId = _ui.value.draftTableId ?: persistedDraft.tableId
        val restoredTableId = requestedTableId
            ?.takeIf { id -> tables.any { it.id == id } }
            ?: tables.firstOrNull { it.available }?.id

        val restoredPendingId = persistedDraft.pendingOrderId ?: _ui.value.pendingRemoteOrderId
        val pendingServerOrder = restoredPendingId?.let { id -> liveOrders.firstOrNull { it.id == id } }
        val clearStalePending = pendingServerOrder != null && isTerminalSettlement(pendingServerOrder.settlementStatus)
        if (clearStalePending) {
            draftStore.clear()
            persistedDraft = PersistedDraft()
        }

        runCatching {
            offlineBootstrapStore.save(
                platform = platform,
                catalog = catalog.copy(products = liveProducts),
                orders = liveOrders,
                tables = tables
            )
        }

        /*
         * FCM registration is best-effort.
         * POS bootstrap must remain successful even if Firebase or
         * token registration is temporarily unavailable.
         */
        runCatchingPreservingCancellation {
            pushRegistrationManager.registerIfAvailable(
                bearerToken = currentToken,
                branchId = platform.user.branchId,
                deviceId =
                    fiscalIdentityResult
                        .getOrNull()
                        ?.deviceId
            )
        }

        _ui.update {
            it.copy(
                authenticated = true,
                online = true,
                loading = false,
                user = platform.user,
                policy = platform.policy,
                certificationCapabilities = platform.certificationCapabilities,
                fiscalIdentity = fiscalIdentityResult.getOrNull() ?: it.fiscalIdentity,
                posMachineId = posBinding?.id,
                posMachinePublicId = posBinding?.publicId.orEmpty(),
                posMachineStatus = posBindingStatus,
                posDeviceBindingBusy = false,
                posDeviceBindingError =
                    posBindingError?.let {
                        error ->
                        readableError(error)
                    },
                fiscalLocalDbError = fiscalIdentityResult.exceptionOrNull()?.message,
                categories = catalog.categories,
                products = liveProducts,
                orders = liveOrders,
                kots = liveKots,
                tables = tables,
                draftCart = if (clearStalePending) emptyList() else restoredCart,
                draftOrderType = if (!clearStalePending && restoredCart.isNotEmpty()) persistedDraft.orderType else it.draftOrderType,
                draftTableId = restoredTableId,
                pendingRemoteOrderId = if (clearStalePending) null else restoredPendingId,
                resumedRemoteOrderId = if (clearStalePending) null else it.resumedRemoteOrderId,
                resumedRemoteOrderTotal = if (clearStalePending) null else it.resumedRemoteOrderTotal,
                openedOrderCode = if (clearStalePending) null else it.openedOrderCode,
                cashRegisters = cashRegisters,
                cashDenominations = denominations,
                activeCashSession = activeCash,
                lastSyncEpochMs = System.currentTimeMillis(),
                error = null
            )
        }
        persistCurrentDraft()
    }

    private fun startPolling() {
        pollingJob?.cancel()
        pollingJob = viewModelScope.launch {
            while (true) {
                delay(2_000)
                val currentToken = token ?: break
                runCatching {
                    val freshOrders = api.orders(currentToken)
                    val freshKots = runCatching { api.kots(currentToken) }.getOrDefault(_ui.value.kots)
                    freshOrders to freshKots
                }
                    .onSuccess { (fresh, freshKots) ->
                        val newInboundIds = fresh
                            .filter { it.id !in knownOrderIds && !it.channel.equals("POS", ignoreCase = true) }
                            .map { it.id }
                            .toSet()
                        if (newInboundIds.isNotEmpty()) runCatching { tone.startTone(ToneGenerator.TONE_PROP_BEEP2, 240) }
                        knownOrderIds.addAll(fresh.map { it.id })
                        _ui.update { state ->
                            val resumedSettled = state.resumedRemoteOrderId
                                ?.let { id -> fresh.firstOrNull { it.id == id } }
                                ?.let { isTerminalSettlement(it.settlementStatus) }
                                ?: false
                            state.copy(
                                online = true,
                                orders = fresh.map { it.copy(unread = it.id in newInboundIds) },
                                kots = freshKots,
                                unreadInbound = state.unreadInbound + newInboundIds.size,
                                lastSyncEpochMs = System.currentTimeMillis(),
                                draftCart = if (resumedSettled) emptyList() else state.draftCart,
                                pendingRemoteOrderId = if (resumedSettled) null else state.pendingRemoteOrderId,
                                resumedRemoteOrderId = if (resumedSettled) null else state.resumedRemoteOrderId,
                                resumedRemoteOrderTotal = if (resumedSettled) null else state.resumedRemoteOrderTotal,
                                openedOrderCode = if (resumedSettled) null else state.openedOrderCode,
                                paymentSheetOpen = if (resumedSettled) false else state.paymentSheetOpen,
                                commercialSheetOpen = if (resumedSettled) false else state.commercialSheetOpen,
                                commercialBusy = if (resumedSettled) false else state.commercialBusy,
                                commercialError = if (resumedSettled) null else state.commercialError,
                                commercialMessage = if (resumedSettled) null else state.commercialMessage,
                                commercialSnapshot = if (resumedSettled) null else state.commercialSnapshot,
                                loyaltySummary = if (resumedSettled) null else state.loyaltySummary,
                                checkoutMessage = if (resumedSettled) "remote_settled" else state.checkoutMessage,
                                error = null
                            )
                        }
                    }
                    .onFailure { error -> _ui.update { it.copy(online = false, error = readableError(error)) } }
            }
        }

        startNotificationPolling()
    }

    private fun startNotificationPolling() {
        notificationPollingJob?.cancel()

        /*
         * Persist only the current server feed, scoped by operator and branch.
         *
         * This gives a cold-start watermark without relying on UUID ordering
         * or replaying the complete unread history after every restart.
         */
        val notificationScope =
            "${_ui.value.user.id}:${_ui.value.user.branchId ?: 0L}"

        val persistedFeedInitialized =
            sessionStore.notificationFeedInitialized(
                notificationScope
            )

        knownNotificationIds.clear()
        knownNotificationIds.addAll(
            sessionStore.notificationIds(
                notificationScope
            )
        )

        notificationFeedPrimed =
            persistedFeedInitialized

        notificationPollingJob = viewModelScope.launch {
            /*
             * Only the first successful notification fetch after a real
             * process restart may recover missed order alerts.
             *
             * Afterwards, normal 2-second order polling remains responsible
             * for live order beeps so the same order never sounds twice.
             */
            var coldStartRecoveryPending =
                persistedFeedInitialized

            while (isActive) {
                val currentToken = token ?: break

                runCatching {
                    api.notifications(
                        currentToken,
                        _ui.value.user.branchId
                    )
                }.onSuccess { page ->
                    val incomingIds =
                        page.items
                            .map { it.id }
                            .toSet()

                    if (!notificationFeedPrimed) {
                        /*
                         * First-ever baseline on this user/branch:
                         * populate badge/history silently.
                         */
                        knownNotificationIds.addAll(
                            incomingIds
                        )

                        sessionStore.saveNotificationFeed(
                            notificationScope,
                            incomingIds
                        )

                        notificationFeedPrimed = true
                        coldStartRecoveryPending = false
                    } else {
                        val unseenUnreadNotifications =
                            page.items.filter { notification ->
                                !notification.read &&
                                    notification.id !in
                                        knownNotificationIds
                            }

                        /*
                         * Recover orders which arrived while this Android
                         * process was absent.
                         *
                         * This block intentionally runs only for the first
                         * successful fetch after cold start.
                         */
                        val recoveredOrderNotifications =
                            if (coldStartRecoveryPending) {
                                unseenUnreadNotifications.filter {
                                    notification ->
                                    (
                                        notification.eventKey
                                            ?.equals(
                                                "order.created",
                                                ignoreCase = true
                                            ) == true ||
                                            notification.action
                                                ?.equals(
                                                    "open_order",
                                                    ignoreCase = true
                                                ) == true
                                    ) &&
                                        notification.orderId != null
                                }
                            } else {
                                emptyList()
                            }

                        val recoveredOrderIds =
                            recoveredOrderNotifications
                                .mapNotNull {
                                    it.orderId
                                }
                                .toSet()

                        if (
                            recoveredOrderNotifications
                                .isNotEmpty()
                        ) {
                            /*
                             * Restore the transient POS banner from the
                             * durable server notifications.
                             */
                            _ui.update { state ->
                                state.copy(
                                    orders =
                                        state.orders.map {
                                            order ->
                                            if (
                                                order.id in
                                                    recoveredOrderIds
                                            ) {
                                                order.copy(
                                                    unread = true
                                                )
                                            } else {
                                                order
                                            }
                                        },
                                    unreadInbound =
                                        state.unreadInbound +
                                            recoveredOrderNotifications
                                                .size
                                )
                            }
                        }

                        val newWaiterNotifications =
                            unseenUnreadNotifications.filter {
                                notification ->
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
                            }

                        /*
                         * One recovery sound maximum for this fetch.
                         *
                         * Live orders are NOT sounded here after the first
                         * fetch because startPolling() already owns that path.
                         */
                        if (
                            recoveredOrderNotifications
                                .isNotEmpty() ||
                            newWaiterNotifications
                                .isNotEmpty()
                        ) {
                            runCatching {
                                tone.startTone(
                                    ToneGenerator.TONE_PROP_BEEP2,
                                    if (
                                        newWaiterNotifications
                                            .isNotEmpty()
                                    ) {
                                        420
                                    } else {
                                        240
                                    }
                                )
                            }
                        }

                        knownNotificationIds.addAll(
                            incomingIds
                        )

                        /*
                         * The endpoint is already bounded to the recent feed;
                         * persisting incomingIds keeps the local watermark
                         * bounded as well.
                         */
                        sessionStore.saveNotificationFeed(
                            notificationScope,
                            incomingIds
                        )

                        coldStartRecoveryPending = false
                    }

                    applyNotifications(page)

                    _ui.update {
                        it.copy(
                            notificationsError = null
                        )
                    }
                }.onFailure {
                    /*
                     * Notification availability must never mark the whole POS
                     * offline. Order/KDS polling remains the operational
                     * connectivity authority.
                     */
                }

                delay(8_000L)
            }
        }
    }

    private fun readableError(error: Throwable): String = when (error) {
        is CookitApiException -> when (error.statusCode) {
            401, 422 -> error.message ?: "Identifiants refusés ou requête invalide."
            403 -> "Accès POS refusé pour ce compte ou ce forfait."
            404 -> error.message ?: "Endpoint Cookit introuvable."
            else -> error.message ?: "Erreur API ${error.statusCode}"
        }
        else -> error.message ?: "Erreur réseau Cookit."
    }

    override fun onCleared() {
        pollingJob?.cancel()
        notificationPollingJob?.cancel()
        fiscalSyncJob?.cancel()
        tone.release()
        super.onCleared()
    }
}
