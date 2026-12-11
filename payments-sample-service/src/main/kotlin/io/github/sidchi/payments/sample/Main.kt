package io.github.sidchi.payments.sample

import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import kotlinx.coroutines.Dispatchers

/** Starts the sample service; see [ServiceConfig] for the environment variables. */
fun main() {
    val config = ServiceConfig.fromEnvironment(System.getenv())
    val metrics = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
    val service = chargeService(LoadTestModel.processors(), metrics)
    // Dispatchers.IO views may exceed IO's own default of 64 threads; that default would cap throughput here.
    val chargeDispatcher = Dispatchers.IO.limitedParallelism(config.chargeThreads)
    embeddedServer(Netty, port = config.port, host = config.host) {
        chargeApi(service, metrics, chargeDispatcher)
    }.start(wait = true)
}
