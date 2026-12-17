package works.resolve.pathfinder.data.credentials

import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import works.resolve.pathfinder.ai.auth.Credential
import works.resolve.pathfinder.ai.auth.CredentialInfo
import works.resolve.pathfinder.ai.auth.CredentialStore

/**
 * Persistent [CredentialStore]: one credential per provider, stored as
 * AES-GCM ciphertext (via [KeystoreAeadCipher], backed by the Android
 * Keystore) in per-provider files under the app's private storage and
 * serialized with [CredentialCodec].
 *
 * Mutual exclusion is per provider id; pi also permits cross-process
 * locking, but the single-process app needs only this in-process mutex. Key
 * material never leaves the credential boundary in plaintext and is never
 * logged.
 */
class EncryptedCredentialStore(
    private val dir: File,
    private val encrypt: (ByteArray) -> ByteArray,
    private val decrypt: (ByteArray) -> ByteArray
) : CredentialStore {

    constructor(
        context: Context,
        cipher: KeystoreAeadCipher
    ) : this(
        dir = File(context.filesDir, DIRECTORY),
        encrypt = cipher::encrypt,
        decrypt = cipher::decrypt
    )

    private val locks = ConcurrentHashMap<String, Mutex>()

    private fun lockFor(providerId: String): Mutex = locks.computeIfAbsent(providerId) { Mutex() }

    private fun fileFor(providerId: String): File {
        require(PROVIDER_ID_REGEX.matches(providerId)) { "Invalid provider id" }
        return File(dir, "$providerId.bin")
    }

    private suspend fun readRaw(providerId: String): String? = withContext(Dispatchers.IO) {
        val file = fileFor(providerId)
        if (!file.exists()) return@withContext null
        String(decrypt(file.readBytes()), Charsets.UTF_8)
    }

    private suspend fun writeRaw(providerId: String, encoded: String) =
        withContext(Dispatchers.IO) {
            val file = fileFor(providerId)
            Files.createDirectories(dir.toPath())
            val tmp = File(dir, "${file.name}.tmp")
            try {
                tmp.writeBytes(encrypt(encoded.toByteArray(Charsets.UTF_8)))
                Files.move(tmp.toPath(), file.toPath(), ATOMIC_MOVE)
            } finally {
                tmp.delete()
            }
        }

    private suspend fun decodeRaw(providerId: String): Credential? =
        readRaw(providerId)?.let { raw ->
            try {
                CredentialCodec.decode(raw)
            } catch (error: CredentialFormatException) {
                throw CredentialFormatException(
                    "Stored credential for $providerId is malformed: ${error.message}"
                )
            }
        }

    override suspend fun read(providerId: String): Credential? = lockFor(providerId).withLock {
        decodeRaw(providerId)
    }

    override suspend fun list(): List<CredentialInfo> {
        val names = withContext(Dispatchers.IO) {
            (dir.listFiles { f -> f.isFile && f.name.endsWith(FILE_SUFFIX) } ?: emptyArray())
                .map { it.name.removeSuffix(FILE_SUFFIX) }
        }
        val infos = mutableListOf<CredentialInfo>()
        for (providerId in names) {
            // Each entry is read under its provider lock so a same-provider
            // modify/delete cannot interleave, and storage/format failures
            // reject: configured credentials never silently disappear from
            // the listing. Only the non-secret type tag is surfaced.
            val credential = lockFor(providerId).withLock { decodeRaw(providerId) }
                ?: continue // deleted between snapshot and lock: a race, not a failure
            infos += CredentialInfo(providerId, credential.type)
        }
        return infos.sortedBy { it.providerId }
    }

    override suspend fun modify(
        providerId: String,
        update: suspend (current: Credential?) -> Credential?
    ): Credential? = lockFor(providerId).withLock {
        val current = decodeRaw(providerId)
        val next = update(current)
        if (next != null) writeRaw(providerId, CredentialCodec.encode(next))
        next ?: current
    }

    override suspend fun delete(providerId: String): Unit = lockFor(providerId).withLock {
        withContext(Dispatchers.IO) { Files.deleteIfExists(fileFor(providerId).toPath()) }
    }

    private companion object {
        const val DIRECTORY = "credentials"
        const val FILE_SUFFIX = ".bin"
        val PROVIDER_ID_REGEX = Regex("[A-Za-z0-9_-]{1,64}")
    }
}
