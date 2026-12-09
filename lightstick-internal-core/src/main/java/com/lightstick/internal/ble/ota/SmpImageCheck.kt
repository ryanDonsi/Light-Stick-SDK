package com.lightstick.internal.ble.ota

import io.runtime.mcumgr.exception.McuMgrException
import io.runtime.mcumgr.image.McuMgrImage

/**
 * Runs the Nordic library's own image parser (header + TLV trailer + SHA-256 hash) before the
 * SDK drops its connection, so a file the library would reject fails without disconnecting.
 * Only call when [isSmpLibraryAvailable] is true: this class references `mcumgr`.
 */
internal object SmpImageCheck {
    /** null if the library accepts [firmware], otherwise its reason. */
    fun problem(firmware: ByteArray): String? = try {
        McuMgrImage.fromBytes(firmware)
        null
    } catch (e: McuMgrException) {
        e.message ?: e.javaClass.simpleName
    } catch (e: RuntimeException) {
        e.message ?: e.javaClass.simpleName
    }
}
