package be.cookit.pos.android.ui

import java.util.Locale

/** Fiscal document consultation is independent from commercial settlement. */
internal object FiscalUiAccess {
    fun canOpenOrderDetails(paid: Boolean, cancelled: Boolean, fiscalReportAccess: Boolean): Boolean =
        paid || cancelled || fiscalReportAccess

    fun isTerminalOrder(settlement: String?, operational: String?): Boolean =
        settlement.orEmpty().lowercase(Locale.ROOT) in setOf("paid", "refunded", "completed", "cancelled", "canceled") ||
            operational.orEmpty().lowercase(Locale.ROOT) in setOf("cancelled", "canceled")

    fun canReadModule2Status(module2: Boolean, demo: Boolean, administrator: Boolean, fiscalReportAccess: Boolean): Boolean =
        module2 && !demo && (administrator || fiscalReportAccess)
}
