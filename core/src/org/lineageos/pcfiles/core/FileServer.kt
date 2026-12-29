package org.lineageos.pcfiles.core

/**
 * A folder this PC shares on the network (README, "Sharing folders"): the kernel's SMB server serves it, pc-sharesd
 * configures it. [path] is the folder relative to the user's storage ("" is all of it). A guest share is read only:
 * anyone on the network may open it without the password.
 */
data class ServerShare(
    val name: String,
    val path: String,
    val isReadOnly: Boolean,
    val isGuest: Boolean,
)

/** What pc-sharesd says about the server: the caller's shares, its account, and whether the server runs. */
data class ServerStatus(
    val shares: List<ServerShare> = emptyList(),
    val account: String = "",
    val isRunning: Boolean = false,
    val isMine: Boolean = false,
    val isSupported: Boolean = true,
    val isReachable: Boolean = false,
) {
    val isServing: Boolean get() = isRunning && isMine
}

enum class ServerShareProblem { NO_NAME, BAD_NAME, NAME_TAKEN, NO_ACCOUNT }

/** Why the server refused a change or did not start; the screen has one text for each. */
enum class ServerFailure { BAD_PATH, NAME_TAKEN, TOO_MANY, NO_SHARES, NO_ACCOUNT, UNSUPPORTED, DENIED, FAILED }

/**
 * Share names as clients type them after \\server\: at most 63 bytes, none of the characters Windows refuses in a
 * share name or that the server's configuration reads as syntax, and none of the names the server keeps for itself.
 * The same rules as pc-sharesd's.
 */
object ServerShareRules {
    private const val MAX_NAME_BYTES = 63
    private const val FORBIDDEN = "\\/:*?\"<>|[]=;,+#%"
    private const val FALLBACK = "Share"
    private val RESERVED = setOf("global", "ipc$", "homes", "printers", "print$")

    fun isValidName(name: String): Boolean =
        name.isNotEmpty() && name.toByteArray(Charsets.UTF_8).size <= MAX_NAME_BYTES && !name.startsWith(".") &&
            name == name.trim() && name.none { it < ' ' || it == '\u007f' || it in FORBIDDEN } &&
            name.lowercase() !in RESERVED

    /** [exceptName] is the share being edited (its own name is not taken). */
    fun check(share: ServerShare, others: List<ServerShare>, exceptName: String?, hasAccount: Boolean): ServerShareProblem? {
        val rules: List<Pair<Boolean, ServerShareProblem>> = listOf(
            share.name.isBlank() to ServerShareProblem.NO_NAME,
            !isValidName(share.name) to ServerShareProblem.BAD_NAME,
            others.any { !it.name.equals(exceptName, ignoreCase = true) && it.name.equals(share.name, ignoreCase = true) } to
                ServerShareProblem.NAME_TAKEN,
            (!share.isGuest && !hasAccount) to ServerShareProblem.NO_ACCOUNT,
        )
        return rules.firstOrNull { it.first }?.second
    }

    /** A free share name for a folder: its name without what a share name cannot hold, "Music 2" when taken. */
    fun suggestName(folderName: String, others: List<ServerShare>): String {
        val cleaned = folderName.map { if (it < ' ' || it == '\u007f' || it in FORBIDDEN) '_' else it }
            .joinToString("").trim().trimStart('.').let { cutToBytes(it) }.trim()
        val base = cleaned.takeIf(::isValidName) ?: FALLBACK
        val taken = others.map { it.name.lowercase() }.toSet()
        return generateSequence(1) { it + 1 }
            .map { number -> if (number == 1) base else cutToBytes(base, " $number".length) + " $number" }
            .first { it.lowercase() !in taken }
    }

    private fun cutToBytes(text: String, reserved: Int = 0): String {
        var result = text
        while (result.toByteArray(Charsets.UTF_8).size > MAX_NAME_BYTES - reserved) result = result.dropLast(1)
        return result
    }
}

/** A folder as pc-sharesd wants it: relative to the user's storage, or null for one that cannot be shared. */
object ServerPaths {
    /** Other apps' private folders, and ~/mnt (the network shares mounted there are not served again). */
    private val PRIVATE = listOf("Android/data", "Android/obb", ShareMounts.FOLDER)

    /**
     * Null for a folder outside the storage, inside another app's private folders (Android/data, Android/obb) or in
     * ~/mnt, or with ";" or "#" in its path (the server's configuration reads them as the start of a comment).
     */
    fun relativeOf(path: String, storageRoot: String): String? {
        val relative = when {
            path == storageRoot -> ""
            Paths.isInside(path, storageRoot) -> path.removePrefix("$storageRoot/")
            else -> return null
        }
        val isPrivate = PRIVATE.any { relative.equals(it, ignoreCase = true) || relative.startsWith("$it/", ignoreCase = true) }
        val hasSyntax = relative.any { it == ';' || it == '#' || it < ' ' } || relative.endsWith(" ")
        return relative.takeUnless { isPrivate || hasSyntax }
    }

    fun absoluteOf(share: ServerShare, storageRoot: String): String =
        if (share.path.isEmpty()) storageRoot else Paths.child(storageRoot, share.path)
}

/** The one account of the password shares: letters, digits, ".", "_" and "-", at most 47 characters. */
object ServerAccounts {
    private val NAME = Regex("[A-Za-z0-9_][A-Za-z0-9._-]{0,46}")
    private const val MAX_PASSWORD_BYTES = 128

    fun isValidName(user: String): Boolean = NAME.matches(user) && user != "nobody"

    fun isValidPassword(password: String): Boolean =
        password.isNotEmpty() && password.toByteArray(Charsets.UTF_8).size <= MAX_PASSWORD_BYTES
}

/** The computer's name on the network: a NetBIOS name, at most 15 letters, digits or hyphens. */
object ServerNames {
    private const val MAX_LENGTH = 15
    private const val FALLBACK = "LINEAGE-PC"
    private val NOT_ALLOWED = Regex("[^A-Za-z0-9-]+")
    private val VALID = Regex("[A-Za-z0-9][A-Za-z0-9-]{0,14}")

    fun isValid(name: String): Boolean = VALID.matches(name)

    /** "Mateus's PC" becomes "MATEUS-S-PC". */
    fun fromDeviceName(name: String): String =
        NOT_ALLOWED.replace(name.trim(), "-").trim('-').uppercase().take(MAX_LENGTH).trimEnd('-').ifEmpty { FALLBACK }
}

/**
 * The networks the server may run on. Sharing runs only on private networks: wired ones and Wi-Fi with a password.
 * Open Wi-Fi (cafés, hotels, Enhanced Open included) is public, and mobile data is never asked for.
 */
enum class NetworkKind(val isPrivate: Boolean, val order: Int) {
    ETHERNET(isPrivate = true, order = 0),
    WIFI_SECURED(isPrivate = true, order = 1),
    WIFI_OPEN(isPrivate = false, order = 2),
}

/**
 * A local network the PC is on: its kind, its interface (eth0, wlan0), and its IPv4 address with the prefix length,
 * when it has one.
 */
data class LanNetwork(val id: Long, val kind: NetworkKind, val iface: String, val ipv4: String?, val prefix: Int = 24)

object LanNetworks {
    /** The private networks, wired first: the server listens on their interfaces only. */
    fun privateOf(networks: Collection<LanNetwork>): List<LanNetwork> =
        networks.filter { it.kind.isPrivate && it.iface.isNotEmpty() }.sortedBy { it.kind.order }

    /** True while the PC is only on public networks: the screen warns, the server pauses. */
    fun isOnlyPublic(networks: Collection<LanNetwork>): Boolean = networks.isNotEmpty() && privateOf(networks).isEmpty()

    /** The network a peer at [sender] (four bytes, IPv4) is on: the one whose subnet holds it, else the first. */
    fun networkFor(sender: ByteArray, networks: List<LanNetwork>): LanNetwork? =
        networks.firstOrNull { network -> network.ipv4?.let { isSameSubnet(sender, it, network.prefix) } == true }
            ?: networks.firstOrNull { it.ipv4 != null }

    private fun isSameSubnet(sender: ByteArray, ipv4: String, prefix: Int): Boolean {
        val own = ipv4.split('.').mapNotNull { it.toIntOrNull() }
        if (own.size != IPV4_BYTES || sender.size != IPV4_BYTES) return false
        val mask = if (prefix <= 0) 0L else (0xFFFFFFFFL shl (32 - prefix.coerceAtMost(32))) and 0xFFFFFFFFL
        val ownValue = own.fold(0L) { value, byte -> (value shl 8) or byte.toLong() }
        val senderValue = sender.fold(0L) { value, byte -> (value shl 8) or (byte.toLong() and 0xFF) }
        return (ownValue and mask) == (senderValue and mask)
    }

    private const val IPV4_BYTES = 4
}

/** pc-sharesd's SERVER_* requests (README, "Protocol"). Values are percent-coded UTF-8. */
object ServerDaemon {
    private val CODES: Map<String, ServerFailure> = mapOf(
        "bad_path" to ServerFailure.BAD_PATH,
        "name_taken" to ServerFailure.NAME_TAKEN,
        "too_many" to ServerFailure.TOO_MANY,
        "no_shares" to ServerFailure.NO_SHARES,
        "no_account" to ServerFailure.NO_ACCOUNT,
        "unsupported" to ServerFailure.UNSUPPORTED,
        "denied" to ServerFailure.DENIED,
    )

    fun buildStatus(): String = "SERVER_STATUS\n"

    fun buildAccount(user: String, password: String): String = line("SERVER_ACCOUNT", mapOf("user" to user, "pass" to password))

    /** [oldName]: the share being changed, when its name changes. */
    fun buildExport(share: ServerShare, oldName: String? = null): String {
        val fields = linkedMapOf(
            "name" to share.name,
            "path" to share.path,
            "ro" to flag(share.isReadOnly || share.isGuest),
            "guest" to flag(share.isGuest),
        )
        oldName?.takeIf { it != share.name }?.let { fields["old"] = it }
        return line("SERVER_EXPORT", fields)
    }

    fun buildUnexport(name: String): String = line("SERVER_UNEXPORT", mapOf("name" to name))

    /** [ifaces]: the interfaces to listen on, wired first. */
    fun buildStart(host: String, ifaces: List<String>): String =
        line("SERVER_START", mapOf("host" to host, "iface" to ifaces.joinToString(",")))

    fun buildStop(): String = "SERVER_STOP\n"

    /** Null for "OK ...", the failure for "ERR code=...", [ServerFailure.FAILED] for anything else. */
    fun parseResult(line: String): ServerFailure? {
        val words = line.trim().split(' ')
        if (words.first() == "OK") return null
        val code = words.drop(1).firstOrNull { it.startsWith("code=") }?.substringAfter('=')
        return CODES[code] ?: ServerFailure.FAILED
    }

    /** The lines of a SERVER_STATUS reply: "EXPORT ..." lines, an optional "ACCOUNT user=...", then "OK ...". */
    fun parseStatus(lines: List<String>): ServerStatus {
        val result = lines.lastOrNull { it.startsWith("OK") } ?: return ServerStatus()
        val flags = fieldsOf(result)
        return ServerStatus(
            shares = lines.filter { it.startsWith("EXPORT ") }.map(::fieldsOf).mapNotNull(::shareOf),
            account = lines.firstOrNull { it.startsWith("ACCOUNT ") }?.let { fieldsOf(it)["user"] }.orEmpty(),
            isRunning = flags["running"] == "1",
            isMine = flags["mine"] == "1",
            isSupported = flags["supported"] != "0",
            isReachable = true,
        )
    }

    private fun shareOf(fields: Map<String, String>): ServerShare? {
        val name = fields["name"]?.takeIf { it.isNotEmpty() } ?: return null
        return ServerShare(name, fields["path"].orEmpty(), isReadOnly = fields["ro"] == "1", isGuest = fields["guest"] == "1")
    }

    private fun fieldsOf(line: String): Map<String, String> = line.trim().split(' ').drop(1).associate { field ->
        field.substringBefore('=') to (PercentCoding.decode(field.substringAfter('=', "")) ?: "")
    }

    private fun flag(value: Boolean): String = if (value) "1" else "0"

    private fun line(word: String, fields: Map<String, String>): String =
        word + fields.entries.joinToString("") { (key, value) -> " $key=${PercentCoding.encode(value)}" } + "\n"
}
