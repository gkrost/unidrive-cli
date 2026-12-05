package org.krost.unidrive.cli.ext.consumer

import org.krost.unidrive.CloudProvider
import org.krost.unidrive.cli.ext.CliExtension
import org.krost.unidrive.cli.ext.CliExtensionRegistrar
import org.krost.unidrive.sync.SyncConfig

// Compiled by `compileConsumerKotlin` against :app:cli-spi alone (see build.gradle.kts): the types the SPI's
// signatures hand out must reach an extension without it declaring :app:core or :app:sync itself.
class SampleExtension : CliExtension {
    override val id: String = "sample"

    override fun register(registrar: CliExtensionRegistrar) {
        val services = registrar.services
        val provider: CloudProvider = services.createProvider("p")
        val config: SyncConfig = services.loadSyncConfig("p")
        check(provider.id.isNotEmpty() && config.toString().isNotEmpty())
    }
}
