# Frozen names and the product-name ratchet (#1480)

The product is being renamed to Universal Drive (#1461), but some "unidrive" strings are not product names: they are
bytes in stored data or wire labels. Examples are the X-tra associated data and key-file magics, the credential prefixes
and HKDF info, the IPC proof labels and socket name, the namespace ids in state.db, `.unidrive.ignore`,
`.unidrive-trash` and `*.unidrive-tmp`. Renaming one breaks decryption, sign-in or the clients, or orphans data on every
account, so they never change. They live in one place, `org.krost.unidrive.FrozenNames` (`:app:core`), and the code
references them from there. `FrozenNamesKeepTheirBytesTest` pins each name as a literal and as the hex of its UTF-8
bytes, so a sed or IDE rename over the tree fails CI. `FrozenNamesOutsideKotlinTest` pins the copies in files that
cannot reference the constants (systemd units, logback.xml, launchers). A new stored or wire name joins `FrozenNames`
with its own pin. The Windows client, the Linux mount and the MCP bridge carry some of the same bytes.

The product name itself comes from `core/gradle.properties` (`productName`, `siteUrl`), generated into
`org.krost.unidrive.ProductNames`. `scripts/check-product-name.sh` counts the remaining "unidrive" strings, in any
case, in tracked files. It skips the names that stay by decision: the frozen names, the package, the command, the
jar, the `UNIDRIVE_*` variables, the directories and the domain. It also skips history and tests. CI fails when the
count exceeds `scripts/product-name-baseline.txt`; on a pull request it compares against the base branch's baseline.
The count only goes down: after a rename, run `scripts/check-product-name.sh --lower` and commit the baseline.
`--list` shows every counted line. A new name of an allowed kind belongs in the script's `ALLOWED` list, not in the
baseline.
