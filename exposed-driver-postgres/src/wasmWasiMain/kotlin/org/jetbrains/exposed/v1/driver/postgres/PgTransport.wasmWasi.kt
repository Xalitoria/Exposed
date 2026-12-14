package org.jetbrains.exposed.v1.driver.postgres

actual fun defaultPgTransportFactory(): PgTransportFactory = object : PgTransportFactory {
    override suspend fun connect(host: String, port: Int): PgTransport {
        val registered = PgTransportRegistry.factory
            ?: error(
                "No PgTransportFactory registered in PgTransportRegistry.factory. " +
                    "Register a host socket bridge before connecting to PostgreSQL from WasmWasi."
            )
        return registered.connect(host, port)
    }
}
