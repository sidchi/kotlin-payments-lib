package io.github.sidchi.payments.sample

/**
 * Settings of the sample service, read from environment variables.
 *
 * [chargeThreads] is the setting that matters under load. A charge blocks its thread for as long as the processor
 * takes to answer, so the service completes at most `chargeThreads / mean processor latency` charges per second no
 * matter how much CPU is free (Little's law). See `docs/load-testing.md`.
 */
internal data class ServiceConfig(
    /** Interface to bind. Loopback by default: this sample has no authentication. */
    val host: String = DEFAULT_HOST,
    val port: Int = DEFAULT_PORT,
    /** Most charges executing against processors at once. */
    val chargeThreads: Int = DEFAULT_CHARGE_THREADS,
) {
    init {
        require(port in PORTS) { "PORT must be in $PORTS, was $port" }
        require(chargeThreads >= 1) { "CHARGE_THREADS must be at least 1, was $chargeThreads" }
    }

    companion object {
        const val DEFAULT_HOST: String = "127.0.0.1"
        const val DEFAULT_PORT: Int = 8080
        const val DEFAULT_CHARGE_THREADS: Int = 256
        private val PORTS = 1..65_535

        /** Reads `HOST`, `PORT` and `CHARGE_THREADS`; absent variables take the defaults. */
        fun fromEnvironment(environment: Map<String, String>): ServiceConfig = ServiceConfig(
            host = environment["HOST"] ?: DEFAULT_HOST,
            port = environment.int("PORT", DEFAULT_PORT),
            chargeThreads = environment.int("CHARGE_THREADS", DEFAULT_CHARGE_THREADS),
        )

        private fun Map<String, String>.int(name: String, default: Int): Int {
            val text = this[name] ?: return default
            return requireNotNull(text.toIntOrNull()) { "$name must be a whole number, was '$text'" }
        }
    }
}
