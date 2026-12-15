package data.contract

/**
 * Immutable per-car log header mappings for ME7-style and MED17/DS1 log parsers.
 *
 * Passed explicitly into parsers and [ecu.api.EcuLogAdapter] calls instead of mutating
 * process-global enum fields on [Me7LogFileContract.Header] / [Med17LogFileContract.Header].
 */
data class LogHeaderConfig(
    val me7: Map<Me7LogFileContract.Header, String> = Me7LogFileContract.DEFAULT_HEADERS,
    val med17: Map<Med17LogFileContract.Header, String> = Med17LogFileContract.DEFAULT_HEADERS,
) {
    companion object {
        val DEFAULT = LogHeaderConfig()

        fun fromMaps(
            me7Overrides: Map<String, String> = emptyMap(),
            med17Overrides: Map<String, String> = emptyMap(),
        ): LogHeaderConfig = LogHeaderConfig(
            me7 = Me7LogFileContract.resolveHeaders(me7Overrides),
            med17 = Med17LogFileContract.resolveHeaders(med17Overrides),
        )
    }
}
