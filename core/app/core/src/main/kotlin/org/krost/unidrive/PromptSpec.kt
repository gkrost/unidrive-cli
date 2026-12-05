package org.krost.unidrive

/**
 * One prompt of the `profile add` wizard, from [ProviderFactory.credentialPrompts]; the CLI stores each answer in
 * `properties` under [key] before calling [ProviderFactory.create].
 */
data class PromptSpec(
    val key: String,
    val label: String,
    val isMasked: Boolean = false,
    val default: String? = null,
    val required: Boolean = true,
)
