package be.cookit.pos.android.ui

import org.junit.Assert.*
import org.junit.Test

class FiscalUiAccessTest {
    @Test fun unpaidKotFiscalDetailsAreAccessibleWithoutClosingOrder() {
        assertTrue(FiscalUiAccess.canOpenOrderDetails(false, false, true))
        assertFalse(FiscalUiAccess.canOpenOrderDetails(false, false, false))
        assertTrue(FiscalUiAccess.canOpenOrderDetails(true, false, false))
        assertTrue(FiscalUiAccess.canOpenOrderDetails(false, true, false))
        assertFalse(FiscalUiAccess.isTerminalOrder("unpaid", "kot"))
        assertTrue(FiscalUiAccess.isTerminalOrder("paid", "completed"))
        assertTrue(FiscalUiAccess.isTerminalOrder("unpaid", "cancelled"))
    }

    @Test fun module2ReadOnlyOperatorAccessIsScoped() {
        assertTrue(FiscalUiAccess.canReadModule2Status(true, false, false, true))
        assertTrue(FiscalUiAccess.canReadModule2Status(true, false, true, false))
        assertFalse(FiscalUiAccess.canReadModule2Status(true, false, false, false))
        assertFalse(FiscalUiAccess.canReadModule2Status(false, false, true, true))
        assertFalse(FiscalUiAccess.canReadModule2Status(true, true, true, true))
    }
}
