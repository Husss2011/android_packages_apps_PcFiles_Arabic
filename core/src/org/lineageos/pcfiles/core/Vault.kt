package org.lineageos.pcfiles.core

import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.security.spec.KeySpec
import java.util.Base64
import java.util.Properties
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import org.lineageos.pcfiles.core.android.annotation.Keep

/*
 * Encrypted vault folders (README, "Vaults"). A vault is a normal folder holding:
 *   .pcvault   the header: the key derivation's name and parameters, its salt, and the vault's random master key
 *              encrypted with the key derived from the password (AES-256-GCM).
 *   .nomedia   so the media scanner leaves the encrypted files alone.
 *   the files and folders, each with an encrypted name; files with an encrypted content.
 * Names: AES-256-GCM with a synthetic nonce (HMAC-SHA256 of the name, first 12 bytes), so the same name always gives
 * the same stored name and a lookup needs no listing; base64url without padding. The nonce does not depend on the
 * folder, so a folder rename is one rename; the cost is that two files of the same name in two folders have the same
 * stored name.
 * Content: a 20 byte header (magic "PCV1" and a random 16 byte file id) and chunks of up to 64 KiB, each
 * [12 byte random nonce][AES-256-GCM ciphertext and 16 byte tag], authenticated with the file id, the chunk's index and
 * whether it is the last one: chunks cannot be reordered, moved between files or cut off. An empty file has one empty
 * last chunk. Sizes come from the file's length, without decrypting.
 */

/** The password does not open this vault. */
class WrongVaultPasswordException : IOException("wrong password")

/** Key derivation from the password, by the name the header keeps. */
fun interface VaultKdf {
    /** A 32 byte key from [password] and [salt], with the header's [params]. */
    fun derive(password: CharArray, salt: ByteArray, params: Map<String, String>): ByteArray
}

/**
 * scrypt's parameters in the shape Conscrypt's SecretKeyFactory "SCRYPT" reads by reflection (its own ScryptKeySpec is
 * internal to the platform): public getters with these names. Nothing calls them directly, so without [Keep] R8
 * drops them from the release build and every new vault fails with "Not a valid scrypt KeySpec".
 */
@Keep
class VaultScryptSpec(
    private val password: CharArray,
    private val salt: ByteArray,
    private val costParameter: Int,
    private val blockSize: Int,
    private val parallelizationParameter: Int,
    private val keyLength: Int,
) : KeySpec {
    fun getPassword(): CharArray = password

    fun getSalt(): ByteArray = salt

    fun getCostParameter(): Int = costParameter

    fun getBlockSize(): Int = blockSize

    fun getParallelizationParameter(): Int = parallelizationParameter

    fun getKeyLength(): Int = keyLength
}

object VaultKdfs {
    const val SCRYPT = "scrypt"
    const val PBKDF2 = "pbkdf2-sha256"
    private const val KEY_BITS = 256

    /** scrypt N=2^16, r=8, p=1: 64 MiB of memory and a fraction of a second per try. */
    val SCRYPT_PARAMS = mapOf("n" to "65536", "r" to "8", "p" to "1")

    /** For a system without scrypt: PBKDF2-HMAC-SHA256 with OWASP's 2023 iteration count. */
    val PBKDF2_PARAMS = mapOf("iterations" to "600000")

    val ALL: Map<String, VaultKdf> = mapOf(
        SCRYPT to VaultKdf { password, salt, params ->
            val spec = VaultScryptSpec(password, salt, params.int("n"), params.int("r"), params.int("p"), KEY_BITS)
            SecretKeyFactory.getInstance("SCRYPT").generateSecret(spec).encoded
        },
        PBKDF2 to VaultKdf { password, salt, params ->
            val spec = PBEKeySpec(password, salt, params.int("iterations"), KEY_BITS)
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        },
    )

    /** The derivation a new vault uses: scrypt where the system has it (Android's Conscrypt), else PBKDF2. */
    fun preferred(): Pair<String, Map<String, String>> =
        (SCRYPT to SCRYPT_PARAMS).takeIf { runCatching { SecretKeyFactory.getInstance("SCRYPT") }.isSuccess } ?: (PBKDF2 to PBKDF2_PARAMS)

    private fun Map<String, String>.int(key: String): Int = get(key)?.toIntOrNull() ?: throw IOException("vault header: no $key")
}

/** The keys of an open vault, derived from its master key. [close] wipes them. */
class VaultKeys internal constructor(master: ByteArray) {
    private val contentKey = derive(master, "pcvault content")
    private val nameKey = derive(master, "pcvault names")
    private val nameMacKey = derive(master, "pcvault name nonce")

    @Volatile
    var isClosed = false
        private set

    internal fun content(): SecretKeySpec = SecretKeySpec(check(contentKey), AES)

    internal fun names(): SecretKeySpec = SecretKeySpec(check(nameKey), AES)

    internal fun nameNonce(name: ByteArray): ByteArray =
        Mac.getInstance(HMAC).apply { init(SecretKeySpec(check(nameMacKey), HMAC)) }.doFinal(name).copyOf(NONCE_BYTES)

    fun close() {
        isClosed = true
        contentKey.fill(0)
        nameKey.fill(0)
        nameMacKey.fill(0)
    }

    private fun check(key: ByteArray): ByteArray {
        if (isClosed) throw IOException("vault locked")
        return key
    }

    private companion object {
        fun derive(master: ByteArray, label: String): ByteArray =
            Mac.getInstance(HMAC).apply { init(SecretKeySpec(master, HMAC)) }.doFinal(label.toByteArray(Charsets.UTF_8))
    }
}

private const val AES = "AES"
private const val HMAC = "HmacSHA256"
private const val GCM = "AES/GCM/NoPadding"
private const val NONCE_BYTES = 12
private const val TAG_BITS = 128
private val random = SecureRandom()

private fun randomBytes(count: Int) = ByteArray(count).also(random::nextBytes)

private fun gcm(mode: Int, key: SecretKeySpec, nonce: ByteArray, aad: ByteArray): Cipher =
    Cipher.getInstance(GCM).apply {
        init(mode, key, GCMParameterSpec(TAG_BITS, nonce))
        updateAAD(aad)
    }

/** Creating and opening vaults: the header. */
object Vaults {
    const val HEADER = ".pcvault"
    private const val NOMEDIA = ".nomedia"
    private const val FORMAT = "pcvault1"
    private const val SALT_BYTES = 16
    private const val MASTER_BYTES = 32
    private val HEADER_AAD = FORMAT.toByteArray(Charsets.UTF_8)

    /** True when [dir] is a vault folder. */
    fun isVault(dir: File): Boolean = File(dir, HEADER).isFile

    /** Makes [dir] (new or empty) a vault opened by [password]; returns its keys, open. */
    fun create(dir: File, password: CharArray, kdfName: String, params: Map<String, String>): VaultKeys {
        if (dir.exists() && dir.list()?.isNotEmpty() == true) throw IOException("folder not empty")
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("cannot create ${dir.path}")
        val salt = randomBytes(SALT_BYTES)
        val master = randomBytes(MASTER_BYTES)
        val kek = kdf(kdfName).derive(password, salt, params)
        val nonce = randomBytes(NONCE_BYTES)
        val wrapped = gcm(Cipher.ENCRYPT_MODE, SecretKeySpec(kek, AES), nonce, HEADER_AAD).doFinal(master)
        kek.fill(0)
        val header = Properties().apply {
            setProperty("format", FORMAT)
            setProperty("kdf", kdfName)
            params.forEach { (key, value) -> setProperty("kdf.$key", value) }
            setProperty("salt", encode(salt))
            setProperty("key", encode(nonce + wrapped))
        }
        File(dir, HEADER).outputStream().use { header.store(it, null) }
        File(dir, NOMEDIA).createNewFile()
        return VaultKeys(master).also { master.fill(0) }
    }

    /** Opens the vault in [dir]; [WrongVaultPasswordException] when the password does not match. */
    fun unlock(dir: File, password: CharArray): VaultKeys {
        val header = Properties().apply { File(dir, HEADER).inputStream().use { load(it) } }
        if (header.getProperty("format") != FORMAT) throw IOException("not a vault of this version")
        val kdfName = header.getProperty("kdf").orEmpty()
        val params = header.stringPropertyNames().filter { it.startsWith("kdf.") }.associate { it.removePrefix("kdf.") to header.getProperty(it) }
        val salt = decode(header.getProperty("salt").orEmpty())
        val sealed = decode(header.getProperty("key").orEmpty())
        if (sealed.size <= NONCE_BYTES) throw IOException("vault header: no key")
        val kek = kdf(kdfName).derive(password, salt, params)
        try {
            val master = gcm(Cipher.DECRYPT_MODE, SecretKeySpec(kek, AES), sealed.copyOf(NONCE_BYTES), HEADER_AAD)
                .doFinal(sealed, NONCE_BYTES, sealed.size - NONCE_BYTES)
            return VaultKeys(master).also { master.fill(0) }
        } catch (_: AEADBadTagException) {
            throw WrongVaultPasswordException()
        } finally {
            kek.fill(0)
        }
    }

    /** The vault's own files, never shown inside it. */
    fun isOwnFile(name: String): Boolean = name == HEADER || name == NOMEDIA

    private fun kdf(name: String): VaultKdf = VaultKdfs.ALL[name] ?: throw IOException("unknown key derivation $name")

    private fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    private fun decode(text: String): ByteArray = Base64.getDecoder().decode(text)
}

/** Names inside a vault, encrypted and decrypted. */
object VaultNames {
    /** ext4 takes 255 bytes; base64 of nonce + name + tag must fit. */
    private const val MAX_PLAIN_BYTES = 160
    private val NO_AAD = ByteArray(0)

    fun encrypt(keys: VaultKeys, name: String): String {
        val plain = name.toByteArray(Charsets.UTF_8)
        if (plain.size > MAX_PLAIN_BYTES) throw IOException("name too long for a vault")
        val nonce = keys.nameNonce(plain)
        val sealed = gcm(Cipher.ENCRYPT_MODE, keys.names(), nonce, NO_AAD).doFinal(plain)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(nonce + sealed)
    }

    /** Null for a stored name that is not one of this vault's (a file copied in by another app). */
    fun decrypt(keys: VaultKeys, stored: String): String? = runCatching {
        val bytes = Base64.getUrlDecoder().decode(stored)
        if (bytes.size <= NONCE_BYTES) return null
        val plain = gcm(Cipher.DECRYPT_MODE, keys.names(), bytes.copyOf(NONCE_BYTES), NO_AAD).doFinal(bytes, NONCE_BYTES, bytes.size - NONCE_BYTES)
        String(plain, Charsets.UTF_8)
    }.getOrNull()
}

/** File contents inside a vault: chunked AES-GCM (see the top of this file). */
object VaultContent {
    const val CHUNK = 64 * 1024
    private val MAGIC = "PCV1".toByteArray(Charsets.US_ASCII)
    private const val ID_BYTES = 16
    private const val HEADER_BYTES = 4 + ID_BYTES
    private const val TAG_BYTES = TAG_BITS / 8
    private const val OVERHEAD = NONCE_BYTES + TAG_BYTES
    private const val STORED_CHUNK = CHUNK + OVERHEAD

    /** The plain size of a stored file of [storedLength] bytes. */
    fun plainSize(storedLength: Long): Long {
        val body = storedLength - HEADER_BYTES
        if (body < OVERHEAD) return 0L
        val chunks = (body + STORED_CHUNK - 1) / STORED_CHUNK
        return (body - chunks * OVERHEAD).coerceAtLeast(0L)
    }

    /** Encrypts [source] into [target] (replaced). */
    fun encrypt(keys: VaultKeys, source: File, target: File) {
        val id = randomBytes(ID_BYTES)
        target.outputStream().buffered().use { out ->
            out.write(MAGIC)
            out.write(id)
            source.inputStream().use { input ->
                // One chunk read ahead: a chunk is the last one when nothing follows it.
                var current = ByteArray(CHUNK)
                var ahead = ByteArray(CHUNK)
                var index = 0L
                var count = readFully(input, current)
                while (true) {
                    val aheadCount = if (count == CHUNK) readFully(input, ahead) else 0
                    val isLast = aheadCount == 0
                    out.write(sealChunk(keys, id, index, isLast, current, count))
                    if (isLast) break
                    current = ahead.also { ahead = current }
                    count = aheadCount
                    index++
                }
            }
        }
    }

    /** Up to [length] plain bytes from [offset] of the stored [file]; fewer only at the end. */
    fun read(keys: VaultKeys, file: File, offset: Long, length: Int): ByteArray {
        RandomAccessFile(file, "r").use { raf ->
            val stored = raf.length()
            val size = plainSize(stored)
            if (offset >= size || length <= 0) return ByteArray(0)
            val id = readHeader(raf)
            val chunks = (stored - HEADER_BYTES + STORED_CHUNK - 1) / STORED_CHUNK
            val end = minOf(size, offset + length)
            val out = ByteBuffer.allocate((end - offset).toInt())
            var index = offset / CHUNK
            while (out.hasRemaining()) {
                val plain = openChunk(keys, raf, id, index, index == chunks - 1)
                val from = if (index == offset / CHUNK) (offset % CHUNK).toInt() else 0
                val take = minOf(plain.size - from, out.remaining())
                if (take <= 0) break
                out.put(plain, from, take)
                index++
            }
            return out.array().copyOf(out.position())
        }
    }

    private fun readHeader(raf: RandomAccessFile): ByteArray {
        val header = ByteArray(HEADER_BYTES)
        raf.seek(0)
        raf.readFully(header)
        if (!header.copyOf(MAGIC.size).contentEquals(MAGIC)) throw IOException("not a vault file")
        return header.copyOfRange(MAGIC.size, HEADER_BYTES)
    }

    private fun openChunk(keys: VaultKeys, raf: RandomAccessFile, id: ByteArray, index: Long, isLast: Boolean): ByteArray {
        val start = HEADER_BYTES + index * STORED_CHUNK
        val length = minOf(STORED_CHUNK.toLong(), raf.length() - start).toInt()
        if (length < OVERHEAD) throw IOException("vault file cut short")
        val sealed = ByteArray(length)
        raf.seek(start)
        raf.readFully(sealed)
        return try {
            gcm(Cipher.DECRYPT_MODE, keys.content(), sealed.copyOf(NONCE_BYTES), aad(id, index, isLast))
                .doFinal(sealed, NONCE_BYTES, length - NONCE_BYTES)
        } catch (error: GeneralSecurityException) {
            throw IOException("vault file damaged", error)
        }
    }

    private fun sealChunk(keys: VaultKeys, id: ByteArray, index: Long, isLast: Boolean, plain: ByteArray, count: Int): ByteArray {
        val nonce = randomBytes(NONCE_BYTES)
        return nonce + gcm(Cipher.ENCRYPT_MODE, keys.content(), nonce, aad(id, index, isLast)).doFinal(plain, 0, count.coerceAtLeast(0))
    }

    private fun aad(id: ByteArray, index: Long, isLast: Boolean): ByteArray =
        ByteBuffer.allocate(ID_BYTES + Long.SIZE_BYTES + 1).put(id).putLong(index).put((if (isLast) 1 else 0).toByte()).array()

    // A full chunk unless the stream ends; 0 at the end, never -1.
    private fun readFully(input: java.io.InputStream, buffer: ByteArray): Int {
        var total = 0
        while (total < buffer.size) {
            val count = input.read(buffer, total, buffer.size - total)
            if (count < 0) break
            total += count
        }
        return total
    }
}

/**
 * An open vault as a [ShareStore], so [FuseServer] serves it as a normal folder (~/mnt/<name>) while it is open: every
 * call maps the plain path to the stored one and encrypts or decrypts on the way. After [close] (the vault locked) every
 * call fails, so a file an app still holds open gives an error instead of its content. [lastUsedMillis] is when an app
 * last touched it, for the lock after a while unused.
 */
class VaultStore(private val root: File, private val keys: VaultKeys, private val clock: () -> Long) : ShareStore {
    @Volatile
    var lastUsedMillis: Long = clock()
        private set

    override fun stat(path: String): RemoteItem? {
        val file = storedFile(path)
        if (!file.exists()) return null
        return itemOf(Paths.name(path).takeIf { path != "/" } ?: "/", file)
    }

    override fun list(path: String): List<RemoteItem> {
        val dir = storedFile(path)
        if (!dir.isDirectory) throw FileNotFoundException(path)
        return dir.listFiles().orEmpty()
            .filter { path != "/" || !Vaults.isOwnFile(it.name) }
            .mapNotNull { file -> VaultNames.decrypt(keys, file.name)?.let { itemOf(it, file) } }
    }

    override fun makeDirectory(path: String) {
        if (!storedFile(path).mkdir()) throw IOException("cannot create $path")
    }

    override fun delete(path: String, isDirectory: Boolean) {
        val file = storedFile(path)
        if (!file.exists()) throw FileNotFoundException(path)
        if (!file.delete()) throw IOException("cannot delete $path")
    }

    override fun rename(from: String, to: String) {
        val target = storedFile(to)
        target.delete()
        if (!storedFile(from).renameTo(target)) throw IOException("cannot rename $from")
    }

    override fun read(path: String, offset: Long, length: Int): ByteArray {
        val file = storedFile(path)
        if (!file.isFile) throw FileNotFoundException(path)
        return VaultContent.read(keys, file, offset, length)
    }

    /** Encrypted next to the old file, then put in its place: a failure leaves the old content. */
    override fun write(path: String, source: File) {
        val target = storedFile(path)
        val partial = File(target.parentFile, ".${target.name}.part")
        try {
            VaultContent.encrypt(keys, source, partial)
            if (!partial.renameTo(target)) throw IOException("cannot save $path")
        } finally {
            partial.delete()
        }
    }

    override fun close() = keys.close()

    private fun itemOf(name: String, file: File) = RemoteItem(
        name,
        file.isDirectory,
        if (file.isDirectory) 0L else VaultContent.plainSize(file.length()),
        file.lastModified(),
    )

    private fun storedFile(path: String): File {
        if (keys.isClosed) throw IOException("vault locked")
        lastUsedMillis = clock()
        return Paths.normalize(path).split('/').filter { it.isNotEmpty() }
            .fold(root) { dir, name -> File(dir, VaultNames.encrypt(keys, name)) }
    }
}

/** Why a new vault's password is not accepted yet. */
enum class VaultPasswordProblem { TOO_SHORT, MISMATCH }

/** The vault's rules that are not cryptography: password length, where it shows when open, when it locks itself. */
object VaultRules {
    const val MIN_PASSWORD = 8

    /** An open vault no app touched for this long locks itself. */
    const val IDLE_LOCK_MILLIS = 10 * 60 * 1000L

    fun checkPassword(password: String, confirm: String): VaultPasswordProblem? = listOf(
        (password.length < MIN_PASSWORD) to VaultPasswordProblem.TOO_SHORT,
        (password != confirm) to VaultPasswordProblem.MISMATCH,
    ).firstOrNull { it.first }?.second

    fun isIdle(lastUsedMillis: Long, nowMillis: Long): Boolean = nowMillis - lastUsedMillis >= IDLE_LOCK_MILLIS

    /** The open vault's folder name in ~/mnt: the vault folder's own name. */
    fun mountName(vaultPath: String): String = ShareNames.mountName(Paths.name(vaultPath))
}
