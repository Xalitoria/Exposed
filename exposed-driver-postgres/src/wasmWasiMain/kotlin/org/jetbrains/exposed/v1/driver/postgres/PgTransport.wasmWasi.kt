package org.jetbrains.exposed.v1.driver.postgres

actual fun defaultPgTransportFactory(): PgTransportFactory = object : PgTransportFactory {
    private fun requireRegistered(): PgTransportFactory =
        PgTransportRegistry.factory ?: error(
            "No PgTransportFactory registered in PgTransportRegistry.factory. " +
                "Register a host socket bridge before connecting to PostgreSQL from WasmWasi."
        )

    override suspend fun connect(host: String, port: Int): PgTransport =
        requireRegistered().connect(host, port)

    override suspend fun connect(host: String, port: Int, options: PgConnectOptions): PgTransport =
        requireRegistered().connect(host, port, options)
}
