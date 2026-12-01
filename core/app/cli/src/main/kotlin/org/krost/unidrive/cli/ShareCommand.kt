package org.krost.unidrive.cli

import kotlinx.coroutines.runBlocking
import org.krost.unidrive.http.Priority
import org.krost.unidrive.AuthenticationException
import org.krost.unidrive.CapabilityResult
import org.krost.unidrive.ShareInfo
import picocli.CommandLine
import picocli.CommandLine.ArgGroup
import picocli.CommandLine.Command
import picocli.CommandLine.Model.CommandSpec
import picocli.CommandLine.Option
import picocli.CommandLine.Parameters
import picocli.CommandLine.ParentCommand
import picocli.CommandLine.Spec

@Command(name = "share", description = ["Generate a shareable link for a file or folder"], mixinStandardHelpOptions = true)
class ShareCommand : Runnable {
    @ParentCommand
    lateinit var parent: Main

    // gkrost/unidrive-cli#1207: `share --list` alone lists the links the provider can list account-wide, so <path>
    // is optional for it; share creation and --revoke still need one and run() refuses the combination below.
    @Parameters(index = "0", arity = "0..1", description = ["Remote path to share (optional with --list)"])
    var path: String? = null

    @Option(
        names = ["-e", "--expiry"],
        description = ["Link expiry in hours (default: 24); 0 for a link without expiry where the provider allows one"],
        defaultValue = "24",
    )
    var expiryHours: Int = 24

    @Option(names = ["--password"], description = ["Password-protect the share link"])
    var password: String? = null

    // UD-243: list and revoke are distinct modes — picking both is
    // contradictory. @ArgGroup(exclusive = true) rejects the combination at
    // parse time with exit 2 instead of silently letting --list win in the
    // when-branch below.
    @ArgGroup(exclusive = true, multiplicity = "0..1")
    var mode: Mode? = null

    class Mode {
        @Option(names = ["--list"], description = ["List active share links"])
        var listShares: Boolean = false

        @Option(names = ["--revoke"], description = ["Revoke a share link by ID"])
        var revokeId: String? = null
    }

    val listShares: Boolean
        get() = mode?.listShares == true

    val revokeId: String?
        get() = mode?.revokeId

    @Spec
    lateinit var spec: CommandSpec

    override fun run() {
        expiryProblem(expiryHours)?.let { throw CommandLine.ParameterException(spec.commandLine(), it) }
        if (path == null && !listShares) {
            throw CommandLine.ParameterException(spec.commandLine(), "the <path> argument is required unless --list is given")
        }
        runBlocking(Priority.Foreground) {
            val provider =
                try {
                    parent.createProvider()
                } catch (e: AuthenticationException) {
                    parent.handleAuthErrorForProfile(e)
                    return@runBlocking
                } catch (e: Exception) {
                    System.err.println("Error: ${e.message}")
                    System.exit(1)
                    return@runBlocking
                }

            try {
                // Authenticate before the first provider call, as ls and get do: the
                // token is loaded by authenticate(), so share, --list and --revoke
                // all ended in "Not authenticated" without it.
                provider.authenticateOrSignIn()
                when {
                    listShares -> {
                        val target = path
                        if (target == null) {
                            when (val result = provider.listAllShares()) {
                                is CapabilityResult.Success -> {
                                    val shares = result.value
                                    if (shares.isEmpty()) {
                                        println("No active share links")
                                    } else {
                                        printShareTable(shares)
                                    }
                                }
                                is CapabilityResult.Unsupported -> {
                                    System.err.println("Unsupported: ${result.reason}")
                                    System.exit(1)
                                }
                            }
                        } else {
                            when (val result = provider.listShares(target)) {
                                is CapabilityResult.Success -> {
                                    val shares = result.value
                                    if (shares.isEmpty()) {
                                        println("No active share links for: $target")
                                    } else {
                                        printShareTable(shares)
                                    }
                                }
                                is CapabilityResult.Unsupported -> {
                                    System.err.println("Unsupported: ${result.reason}")
                                    System.exit(1)
                                }
                            }
                        }
                    }
                    revokeId != null -> {
                        when (val result = provider.revokeShare(path!!, revokeId!!)) {
                            is CapabilityResult.Success -> println("Share link revoked: $revokeId")
                            is CapabilityResult.Unsupported -> {
                                System.err.println("Unsupported: ${result.reason}")
                                System.exit(1)
                            }
                        }
                    }
                    else -> {
                        when (val result = provider.share(path!!, expiryHours, password)) {
                            is CapabilityResult.Success -> println(result.value)
                            is CapabilityResult.Unsupported -> {
                                System.err.println("Unsupported: ${result.reason}")
                                System.exit(1)
                            }
                        }
                    }
                }
            } catch (e: AuthenticationException) {
                parent.handleAuthError(e, provider)
            } catch (e: Exception) {
                System.err.println("Error: ${e.message}")
                System.exit(1)
            } finally {
                // gkrost/unidrive-cli#455: the provider's HTTP client and sockets close with the command, not with the halt watchdog.
                runCatching { provider.close() }
            }
        }
    }
}

/**
 * Why [expiryHours] is not a valid `--expiry`, or null when it is. 0 asks for a link without expiry (the providers read
 * `expiryHours <= 0` that way); some accounts allow only links without one, and a provider's own error advice names it.
 */
internal fun expiryProblem(expiryHours: Int): String? = if (expiryHours < 0) "--expiry must be 0 (no expiry) or more hours (got $expiryHours)" else null

private fun printShareTable(shares: List<ShareInfo>) {
    println("%-36s  %-6s  %-14s  %-4s  %-20s  %s".format("ID", "Type", "Scope", "Pwd", "Expiry", "URL"))
    println("-".repeat(120))
    for (s in shares) {
        println(
            "%-36s  %-6s  %-14s  %-4s  %-20s  %s".format(
                s.id,
                s.type,
                s.scope,
                if (s.hasPassword) "yes" else "no",
                s.expiration ?: "-",
                s.url,
            ),
        )
    }
}
