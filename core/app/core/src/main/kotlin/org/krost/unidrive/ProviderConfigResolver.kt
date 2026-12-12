package org.krost.unidrive

object ProviderConfigResolver {
    fun requireEnv(
        name: String,
        usageBlock: String,
    ): String =
        System.getenv(name)
            ?: throw IllegalStateException("Missing required environment variable: $name\n\n$usageBlock")
}
