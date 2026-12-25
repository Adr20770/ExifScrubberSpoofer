package com.ADR20770.exifscrubberspoofer

import android.content.ContentValues
import android.content.Context
import android.media.MediaDataSource
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.biometric.BiometricManager
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.KeyStore
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Leichtgewichtiger Eintrag für die Tresor-Galerie (Metadaten werden erst beim Entschlüsseln gelesen). */
data class VaultEntry(
    val file: File,
    val displayName: String? = null,
    val mimeType: String = "application/octet-stream",
    val sizeBytes: Long = 0L,
    val addedAt: Long = file.lastModified()
)

/** Entschlüsselte Metadaten eines Tresor-Eintrags (ohne Dateiinhalt). */
data class VaultFileInfo(
    val displayName: String,
    val mimeType: String,
    val addedAt: Long,
    val sizeBytes: Long
)

/** Vollständig entschlüsselter Tresor-Inhalt (nur im Arbeitsspeicher, wird nie unverschlüsselt gespeichert). */
data class VaultFileData(
    val bytes: ByteArray,
    val displayName: String,
    val mimeType: String,
    val addedAt: Long,
    val sizeBytes: Long
)

class VaultLockedException : IllegalStateException("Vault is locked")

class VaultFileTooLargeException : IOException("File too large")

/**
 * Verschlüsselter Tresor mit echter Schlüsselhierarchie:
 *
 *  - Zufälliger 256-Bit-Datenschlüssel (DEK) verschlüsselt jede Datei mit AES-256-GCM.
 *  - Neue Importe nutzen den streamingfähigen EXV2-Container: Die Datei wird in 64-KiB-Blöcken
 *    mit je eigener Nonce und Authentifizierung verschlüsselt, sodass auch große Videos, Archive
 *    oder APKs ohne vollständiges Laden in den Arbeitsspeicher importiert werden können.
 *    Metadaten (Name, MIME-Typ, Größe, Zeitpunkt) liegen verschlüsselt am Dateiende.
 *  - Ältere EXV1-Dateien (eine GCM-Nachricht pro Datei) bleiben lesbar und löschbar.
 *  - Der DEK wird mit einem aus dem Tresor-Passwort abgeleiteten Schlüssel (PBKDF2-HMAC-SHA256,
 *    zufälliges Salt, 600.000 Iterationen) per AES-256-GCM "verpackt" (pass_wrap).
 *  - Optional wird der DEK zusätzlich mit einem nicht exportierbaren Android-Keystore-Schlüssel
 *    (AES-256-GCM, StrongBox wenn verfügbar, sonst TEE/Software) verpackt (ks_wrap). Die
 *    Schnellentsperrung per Fingerabdruck / Geräte-PIN ist derzeit ein UI-Gate vor dem Entpacken:
 *    Der Keystore-Schlüssel selbst ist nicht biometrie- oder PIN-gebunden
 *    (setUserAuthenticationRequired(false)). Der Passwort-Pfad bleibt immer als Fallback erhalten.
 *  - Der Klartext-DEK existiert nur während einer entsperrten Sitzung im RAM und wird beim Sperren
 *    überschrieben. Dateien liegen ausschließlich im internen App-Speicher (Ordner vault, Endung .exv).
 *  - Das Passwort selbst wird nirgends gespeichert und ist nicht wiederherstellbar.
 */
object VaultManager {

    private const val TAG = "VaultManager"

    const val EXTRA_IMPORT_URI = "com.ADR20770.exifscrubberspoofer.extra.VAULT_IMPORT_URI"

    /** Maximale Größe einer einzelnen Importdatei (streamingfähig, kein Arbeitsspeicher-Limit). */
    const val MAX_IMPORT_BYTES = 2L * 1024L * 1024L * 1024L

    /** Größere Bilder werden in der Galerie nicht als Vollbild/Vorschau in den RAM geladen. */
    const val MAX_IMAGE_PREVIEW_BYTES = 80L * 1024L * 1024L

    private const val PREFS_NAME = "vault_prefs"
    private const val VAULT_DIR_NAME = "vault"
    private const val FILE_EXT = ".exv"
    private const val TMP_EXT = ".tmp"

    private const val KEY_INITIALIZED = "initialized"
    private const val KEY_SALT = "kdf_salt"
    private const val KEY_ITERATIONS = "kdf_iterations"
    private const val KEY_PASS_WRAP = "pass_wrap"
    private const val KEY_KS_WRAP = "ks_wrap"
    private const val KEY_QUICK_UNLOCK = "quick_unlock_enabled"

    private const val KDF_ITERATIONS = 600_000
    private const val SALT_BYTES = 16
    private const val DEK_BYTES = 32
    private const val GCM_NONCE_BYTES = 12
    private const val GCM_TAG_BITS = 128
    private const val GCM_TAG_BYTES = 16

    private const val V2_PREFIX_BYTES = 8
    private const val V2_HEADER_BYTES = 4 + V2_PREFIX_BYTES + 4
    private const val V2_CHUNK_BYTES = 64 * 1024
    private const val V2_FOOTER_BYTES = 8
    private const val V2_META_COUNTER = -1
    private const val V2_META_FLAG = 1
    private const val V2_DATA_FLAG = 0

    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "exif_vault_keystore_kek_v1"

    private val MAGIC_V1 = "EXV1".toByteArray(Charsets.US_ASCII)
    private val MAGIC_V2 = "EXV2".toByteArray(Charsets.US_ASCII)
    private val MAGIC_V2_END = "V2ND".toByteArray(Charsets.US_ASCII)
    private val AAD_PASS = "ExifScrubberVaultPassV1".toByteArray(Charsets.US_ASCII)
    private val AAD_KS = "ExifScrubberVaultKeystoreV1".toByteArray(Charsets.US_ASCII)

    private val rng = SecureRandom()
    private val sessionLock = Any()

    @Volatile
    private var sessionKey: ByteArray? = null

    private data class V2Inspection(
        val prefix: ByteArray,
        val chunkSize: Int,
        val metaStart: Long,
        val info: VaultFileInfo
    )

    // ---------------------------------------------------------------------------------------------
    // Status / Sitzung
    // ---------------------------------------------------------------------------------------------

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun vaultDir(context: Context): File =
        File(context.applicationContext.filesDir, VAULT_DIR_NAME).also { if (!it.exists()) it.mkdirs() }

    fun isInitialized(context: Context): Boolean =
        prefs(context).getBoolean(KEY_INITIALIZED, false)

    fun isUnlocked(): Boolean = synchronized(sessionLock) { sessionKey != null }

    fun lock() {
        synchronized(sessionLock) {
            sessionKey?.fill(0)
            sessionKey = null
        }
    }

    private fun setSessionKey(key: ByteArray) {
        synchronized(sessionLock) {
            sessionKey?.fill(0)
            sessionKey = key.copyOf()
        }
    }

    private fun requireSessionKey(): ByteArray = synchronized(sessionLock) {
        sessionKey?.copyOf() ?: throw VaultLockedException()
    }

    // ---------------------------------------------------------------------------------------------
    // Einrichtung / Entsperren
    // ---------------------------------------------------------------------------------------------

    /** Legt einen neuen Tresor an und hinterlegt den Schlüssel für die aktuelle Sitzung. */
    fun createVault(context: Context, passphrase: String): Boolean {
        val ctx = context.applicationContext
        val p = prefs(ctx)
        if (p.getBoolean(KEY_INITIALIZED, false)) return false
        if (passphrase.isEmpty()) return false

        val dek = ByteArray(DEK_BYTES).also { rng.nextBytes(it) }
        val salt = ByteArray(SALT_BYTES).also { rng.nextBytes(it) }
        val kek = deriveKey(passphrase, salt, KDF_ITERATIONS)
        try {
            val wrapped = gcmEncrypt(kek, dek, AAD_PASS)
            val ok = p.edit()
                .clear()
                .putBoolean(KEY_INITIALIZED, true)
                .putString(KEY_SALT, b64(salt))
                .putInt(KEY_ITERATIONS, KDF_ITERATIONS)
                .putString(KEY_PASS_WRAP, b64(wrapped))
                .putBoolean(KEY_QUICK_UNLOCK, false)
                .commit()
            if (ok) setSessionKey(dek)
            return ok
        } finally {
            kek.fill(0)
            dek.fill(0)
        }
    }

    fun unlockWithPassphrase(context: Context, passphrase: String): Boolean {
        val dek = unwrapWithPassphrase(context.applicationContext, passphrase) ?: return false
        return try {
            if (dek.size != DEK_BYTES) return false
            setSessionKey(dek)
            true
        } finally {
            dek.fill(0)
        }
    }

    private fun unwrapWithPassphrase(context: Context, passphrase: String): ByteArray? {
        val p = prefs(context)
        val salt = decodeB64(p.getString(KEY_SALT, null)) ?: return null
        val iterations = p.getInt(KEY_ITERATIONS, KDF_ITERATIONS)
        val wrapped = decodeB64(p.getString(KEY_PASS_WRAP, null)) ?: return null
        val kek = deriveKey(passphrase, salt, iterations)
        return try {
            gcmDecrypt(kek, wrapped, AAD_PASS)
        } catch (_: Exception) {
            null
        } finally {
            kek.fill(0)
        }
    }

    fun changePassphrase(context: Context, currentPassphrase: String, newPassphrase: String): Boolean {
        val ctx = context.applicationContext
        if (newPassphrase.length < 8) return false
        val p = prefs(ctx)
        if (!p.getBoolean(KEY_INITIALIZED, false)) return false

        val dek = unwrapWithPassphrase(ctx, currentPassphrase) ?: return false
        val newSalt = ByteArray(SALT_BYTES).also { rng.nextBytes(it) }
        val newKek = deriveKey(newPassphrase, newSalt, KDF_ITERATIONS)
        return try {
            if (dek.size != DEK_BYTES) return false
            val wrapped = gcmEncrypt(newKek, dek, AAD_PASS)
            val ok = p.edit()
                .putString(KEY_SALT, b64(newSalt))
                .putInt(KEY_ITERATIONS, KDF_ITERATIONS)
                .putString(KEY_PASS_WRAP, b64(wrapped))
                .commit()
            if (ok) setSessionKey(dek)
            ok
        } finally {
            newKek.fill(0)
            dek.fill(0)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Android-Keystore / Schnellentsperrung
    // ---------------------------------------------------------------------------------------------

    fun isDeviceSecure(context: Context): Boolean {
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager
        return km.isDeviceSecure
    }

    fun canUseBiometricPrompt(context: Context): Boolean {
        val bm = BiometricManager.from(context)
        val allowed = BiometricManager.Authenticators.BIOMETRIC_STRONG or
            BiometricManager.Authenticators.DEVICE_CREDENTIAL
        return bm.canAuthenticate(allowed) == BiometricManager.BIOMETRIC_SUCCESS
    }

    fun hasKeystoreKey(): Boolean = try {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        ks.containsAlias(KEY_ALIAS)
    } catch (_: Exception) {
        false
    }

    fun isQuickUnlockEnabled(context: Context): Boolean {
        val p = prefs(context)
        return p.getBoolean(KEY_QUICK_UNLOCK, false) && hasKeystoreKey() && isDeviceSecure(context)
    }

    /** Verpackt den aktuellen Sitzungsschlüssel zusätzlich mit dem Android-Keystore-Schlüssel. */
    fun enableQuickUnlock(context: Context): Boolean {
        if (!isDeviceSecure(context)) return false
        val key = synchronized(sessionLock) { sessionKey?.copyOf() } ?: return false
        return try {
            val ksKey = getOrCreateKeystoreKey()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, ksKey)
            val ct = cipher.doFinal(key)
            val blob = cipher.iv + ct
            prefs(context).edit()
                .putString(KEY_KS_WRAP, b64(blob))
                .putBoolean(KEY_QUICK_UNLOCK, true)
                .commit()
        } catch (e: Exception) {
            Log.e(TAG, "Could not enable quick unlock", e)
            false
        } finally {
            key.fill(0)
        }
    }

    fun disableQuickUnlock(context: Context): Boolean {
        val ctx = context.applicationContext
        val ok = prefs(ctx).edit()
            .remove(KEY_KS_WRAP)
            .putBoolean(KEY_QUICK_UNLOCK, false)
            .commit()
        try {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (ks.containsAlias(KEY_ALIAS)) ks.deleteEntry(KEY_ALIAS)
        } catch (_: Exception) {
        }
        return ok
    }

    /** Entschlüsselt den DEK mit dem Keystore-geschützten Wrap. Nur nach erfolgreicher Nutzer-Authentifizierung aufrufen. */
    fun unlockWithKeystore(context: Context): Boolean {
        val ctx = context.applicationContext
        val blob = decodeB64(prefs(ctx).getString(KEY_KS_WRAP, null)) ?: return false
        if (blob.size <= GCM_NONCE_BYTES) return false
        return try {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val ksKey = ks.getKey(KEY_ALIAS, null) as? SecretKey ?: return false
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val nonce = blob.copyOfRange(0, GCM_NONCE_BYTES)
            cipher.init(Cipher.DECRYPT_MODE, ksKey, GCMParameterSpec(GCM_TAG_BITS, nonce))
            val dek = cipher.doFinal(blob.copyOfRange(GCM_NONCE_BYTES, blob.size))
            try {
                if (dek.size != DEK_BYTES) return false
                setSessionKey(dek)
                true
            } finally {
                dek.fill(0)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Keystore unlock failed", e)
            false
        }
    }

    private fun getOrCreateKeystoreKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = try {
            ks.getKey(KEY_ALIAS, null) as? SecretKey
        } catch (_: Exception) {
            null
        }
        if (existing != null) return existing
        if (ks.containsAlias(KEY_ALIAS)) ks.deleteEntry(KEY_ALIAS)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
                kg.init(buildKeySpec(strongBox = true))
                return kg.generateKey()
            } catch (_: Exception) {
                try {
                    val ks2 = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
                    if (ks2.containsAlias(KEY_ALIAS)) ks2.deleteEntry(KEY_ALIAS)
                } catch (_: Exception) {
                }
            }
        }
        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        kg.init(buildKeySpec(strongBox = false))
        return kg.generateKey()
    }

    private fun buildKeySpec(strongBox: Boolean): KeyGenParameterSpec {
        val builder = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(false)
            .setRandomizedEncryptionRequired(true)
        if (strongBox && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            builder.setIsStrongBoxBacked(true)
        }
        return builder.build()
    }

    // ---------------------------------------------------------------------------------------------
    // Dateien (alle verschlüsselt als .exv; neue Importe im EXV2-Format)
    // ---------------------------------------------------------------------------------------------

    fun listEntries(context: Context): List<VaultEntry> {
        val dir = File(context.applicationContext.filesDir, VAULT_DIR_NAME)
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(FILE_EXT) } ?: emptyArray()
        return files.sortedByDescending { it.lastModified() }.map { VaultEntry(file = it) }
    }

    fun importFromUri(context: Context, uri: Uri, fallbackName: String = "file.bin"): VaultEntry {
        val ctx = context.applicationContext
        val resolver = ctx.contentResolver
        val displayName = sanitizeDisplayName(queryDisplayName(ctx, uri), fallbackName)
        val resolvedMime = try {
            resolver.getType(uri)
        } catch (_: Exception) {
            null
        }
        val mime = resolveMime(resolvedMime, displayName)
        val knownSize = querySize(ctx, uri)
        if (knownSize != null && knownSize > MAX_IMPORT_BYTES) throw VaultFileTooLargeException()
        val input = resolver.openInputStream(uri) ?: throw IOException("Cannot open source URI")
        return input.use { importStream(ctx, it, displayName, mime) }
    }

    fun importBytes(context: Context, bytes: ByteArray, displayName: String, mimeType: String): VaultEntry {
        return ByteArrayInputStream(bytes).use {
            importStream(
                context.applicationContext,
                it,
                sanitizeDisplayName(displayName, "file.bin"),
                mimeType.ifBlank { resolveMime(null, displayName) }
            )
        }
    }

    private fun importStream(
        ctx: Context,
        input: InputStream,
        displayName: String,
        mimeType: String
    ): VaultEntry {
        val key = requireSessionKey()
        val now = System.currentTimeMillis()
        val dir = vaultDir(ctx)
        val target = File(dir, "vault_${now}_${UUID.randomUUID().toString().take(8)}$FILE_EXT")
        val tmp = File(dir, ".import_${UUID.randomUUID()}$TMP_EXT")
        try {
            val prefix = ByteArray(V2_PREFIX_BYTES).also { rng.nextBytes(it) }
            val secret = SecretKeySpec(key, "AES")
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            var total = 0L
            var chunkIndex = 0

            FileOutputStream(tmp).use { out ->
                val header = ByteArrayOutputStream(V2_HEADER_BYTES)
                header.write(MAGIC_V2)
                header.write(prefix)
                writeIntBE(header, V2_CHUNK_BYTES)
                out.write(header.toByteArray())

                val buf = ByteArray(V2_CHUNK_BYTES)
                while (true) {
                    val n = readChunk(input, buf)
                    if (n == 0) break
                    total += n
                    if (total > MAX_IMPORT_BYTES) throw VaultFileTooLargeException()
                    if (chunkIndex == Int.MAX_VALUE) throw IOException("File too large")
                    val ct = encryptV2Chunk(cipher, secret, prefix, chunkIndex, V2_DATA_FLAG, buf, n)
                    writeIntBE(out, ct.size)
                    out.write(ct)
                    chunkIndex++
                    if (n < buf.size) break
                }

                val meta = JSONObject().apply {
                    put("name", displayName)
                    put("mime", mimeType)
                    put("addedAt", now)
                    put("size", total)
                }.toString().toByteArray(Charsets.UTF_8)
                val metaCt = encryptV2Chunk(
                    cipher, secret, prefix, V2_META_COUNTER, V2_META_FLAG, meta, meta.size
                )
                out.write(metaCt)
                writeIntBE(out, metaCt.size)
                out.write(MAGIC_V2_END)
                out.flush()
                out.fd.sync()
            }

            if (!tmp.renameTo(target)) throw IOException("Could not finalize vault file")
            target.setLastModified(now)
            return VaultEntry(target, displayName, mimeType, total, now)
        } catch (e: Exception) {
            tmp.delete()
            target.delete()
            throw e
        } finally {
            key.fill(0)
        }
    }

    /** Liest nur die entschlüsselten Metadaten (Name, Typ, Größe, Datum) eines Tresor-Eintrags. */
    fun readEntryInfo(context: Context, file: File): VaultFileInfo {
        val key = requireSessionKey()
        try {
            RandomAccessFile(file, "r").use { raf ->
                val magic = readMagic(raf)
                return when {
                    magic.contentEquals(MAGIC_V1) -> {
                        val data = readV1(raf, file, key)
                        VaultFileInfo(data.displayName, data.mimeType, data.addedAt, data.sizeBytes)
                    }
                    magic.contentEquals(MAGIC_V2) -> inspectV2(raf, key, file.lastModified()).info
                    else -> throw IOException("Invalid vault header")
                }
            }
        } finally {
            key.fill(0)
        }
    }

    /** Entschlüsselt einen Tresor-Eintrag vollständig in den Arbeitsspeicher (nur für Vorschau/Tests). */
    fun readEntry(context: Context, file: File): VaultFileData {
        val key = requireSessionKey()
        try {
            RandomAccessFile(file, "r").use { raf ->
                val magic = readMagic(raf)
                return when {
                    magic.contentEquals(MAGIC_V1) -> readV1(raf, file, key)
                    magic.contentEquals(MAGIC_V2) -> readV2(raf, key, file.lastModified())
                    else -> throw IOException("Invalid vault header")
                }
            }
        } finally {
            key.fill(0)
        }
    }

    fun deleteEntry(context: Context, file: File): Boolean {
        return try {
            val dir = File(context.applicationContext.filesDir, VAULT_DIR_NAME).canonicalFile
            if (file.canonicalFile.parentFile == dir) file.delete() else false
        } catch (_: Exception) {
            false
        }
    }

    /** Entschlüsselt einen Tresor-Eintrag und speichert ihn im öffentlichen Speicher (Galerie / Dokumente). */
    fun exportEntryToStorage(context: Context, file: File): Boolean {
        val key = requireSessionKey()
        try {
            val info = readEntryInfo(context, file)
            val resolver = context.contentResolver
            val mime = info.mimeType.lowercase(java.util.Locale.US)

            val (collection, relativePath) = when {
                mime.startsWith("image/") -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI to "Pictures/ExifScrubber"
                mime.startsWith("video/") -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI to "Movies/ExifScrubber"
                else -> MediaStore.Files.getContentUri("external") to "Documents/ExifScrubber"
            }

            val contentValues = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, info.displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, info.mimeType)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
            }

            val targetUri = resolver.insert(collection, contentValues) ?: return false
            var success = false

            resolver.openOutputStream(targetUri)?.use { outStream ->
                RandomAccessFile(file, "r").use { raf ->
                    val magic = readMagic(raf)
                    when {
                        magic.contentEquals(MAGIC_V1) -> {
                            val data = readV1(raf, file, key)
                            outStream.write(data.bytes)
                            success = true
                        }
                        magic.contentEquals(MAGIC_V2) -> {
                            val data = readV2(raf, key, file.lastModified())
                            outStream.write(data.bytes)
                            success = true
                        }
                    }
                }
            }

            if (success && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                contentValues.clear()
                contentValues.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(targetUri, contentValues, null, null)
            }
            return success
        } catch (e: Exception) {
            Log.e(TAG, "Export entry to storage failed", e)
            return false
        } finally {
            key.fill(0)
        }
    }

    /** Entschlüsselt einen Tresor-Eintrag und schreibt ihn in einen beliebigen OutputStream (z.B. Dateimanager oder MediaStore). */
    fun exportEntryToStream(context: Context, file: File, outStream: java.io.OutputStream): Boolean {
        val key = requireSessionKey()
        try {
            RandomAccessFile(file, "r").use { raf ->
                val magic = readMagic(raf)
                return when {
                    magic.contentEquals(MAGIC_V1) -> {
                        val data = readV1(raf, file, key)
                        outStream.write(data.bytes)
                        true
                    }
                    magic.contentEquals(MAGIC_V2) -> {
                        val data = readV2(raf, key, file.lastModified())
                        outStream.write(data.bytes)
                        true
                    }
                    else -> false
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Export entry to stream failed", e)
            return false
        } finally {
            key.fill(0)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // EXV2-Streaming-Format
    // ---------------------------------------------------------------------------------------------

    private fun encryptV2Chunk(
        cipher: Cipher,
        secret: SecretKey,
        prefix: ByteArray,
        counter: Int,
        flag: Int,
        data: ByteArray,
        length: Int
    ): ByteArray {
        cipher.init(Cipher.ENCRYPT_MODE, secret, GCMParameterSpec(GCM_TAG_BITS, v2Nonce(prefix, counter)))
        cipher.updateAAD(v2Aad(flag, counter))
        return cipher.doFinal(data, 0, length)
    }

    private fun gcmDecryptV2(
        key: ByteArray,
        prefix: ByteArray,
        counter: Int,
        flag: Int,
        blob: ByteArray
    ): ByteArray {
        if (blob.size < GCM_TAG_BYTES) throw IOException("Corrupt encrypted data")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(key, "AES"),
            GCMParameterSpec(GCM_TAG_BITS, v2Nonce(prefix, counter))
        )
        cipher.updateAAD(v2Aad(flag, counter))
        return cipher.doFinal(blob)
    }

    private fun v2Nonce(prefix: ByteArray, counter: Int): ByteArray {
        val nonce = ByteArray(GCM_NONCE_BYTES)
        System.arraycopy(prefix, 0, nonce, 0, V2_PREFIX_BYTES)
        nonce[8] = (counter ushr 24).toByte()
        nonce[9] = (counter ushr 16).toByte()
        nonce[10] = (counter ushr 8).toByte()
        nonce[11] = counter.toByte()
        return nonce
    }

    private fun v2Aad(flag: Int, counter: Int): ByteArray {
        val aad = ByteArray(MAGIC_V2.size + 1 + 4)
        System.arraycopy(MAGIC_V2, 0, aad, 0, MAGIC_V2.size)
        aad[MAGIC_V2.size] = flag.toByte()
        aad[5] = (counter ushr 24).toByte()
        aad[6] = (counter ushr 16).toByte()
        aad[7] = (counter ushr 8).toByte()
        aad[8] = counter.toByte()
        return aad
    }

    private fun inspectV2(raf: RandomAccessFile, key: ByteArray, fallbackModified: Long): V2Inspection {
        val fileLen = raf.length()
        if (fileLen < V2_HEADER_BYTES.toLong() + GCM_TAG_BYTES + V2_FOOTER_BYTES) {
            throw IOException("Corrupt vault file")
        }
        raf.seek(0)
        val header = ByteArray(V2_HEADER_BYTES)
        raf.readFully(header)
        if (!header.copyOfRange(0, 4).contentEquals(MAGIC_V2)) throw IOException("Invalid vault header")
        val prefix = header.copyOfRange(4, 12)
        val chunkSize = readIntBE(header, 12)
        if (chunkSize !in 1024..(1024 * 1024)) throw IOException("Corrupt vault header")

        raf.seek(fileLen - V2_FOOTER_BYTES)
        val footer = ByteArray(V2_FOOTER_BYTES)
        raf.readFully(footer)
        if (!footer.copyOfRange(4, 8).contentEquals(MAGIC_V2_END)) throw IOException("Corrupt vault footer")
        val metaLen = readIntBE(footer, 0)
        if (metaLen < GCM_TAG_BYTES) throw IOException("Corrupt vault metadata")
        val metaStart = fileLen - V2_FOOTER_BYTES - metaLen
        if (metaStart < V2_HEADER_BYTES) throw IOException("Corrupt vault metadata")
        raf.seek(metaStart)
        val metaCt = ByteArray(metaLen)
        raf.readFully(metaCt)
        val plain = gcmDecryptV2(key, prefix, V2_META_COUNTER, V2_META_FLAG, metaCt)
        val info = try {
            parseMeta(plain, fallbackModified)
        } finally {
            plain.fill(0)
        }
        return V2Inspection(prefix, chunkSize, metaStart, info)
    }

    private fun readV2(raf: RandomAccessFile, key: ByteArray, fallbackModified: Long): VaultFileData {
        val inspected = inspectV2(raf, key, fallbackModified)
        val info = inspected.info
        if (info.sizeBytes > Int.MAX_VALUE.toLong() - 8L) throw IOException("File too large for preview")
        val out = ByteArray(info.sizeBytes.toInt())
        var written = 0
        var index = 0
        try {
            raf.seek(V2_HEADER_BYTES.toLong())
            val maxCt = inspected.chunkSize + GCM_TAG_BYTES
            while (raf.filePointer < inspected.metaStart) {
                val frameStart = raf.filePointer
                if (inspected.metaStart - frameStart < 4L) throw IOException("Corrupt vault data")
                val lenBytes = ByteArray(4)
                raf.readFully(lenBytes)
                val ctLen = readIntBE(lenBytes, 0)
                if (ctLen < GCM_TAG_BYTES || ctLen > maxCt) throw IOException("Corrupt vault data")
                if (frameStart + 4L + ctLen > inspected.metaStart) throw IOException("Corrupt vault data")
                val ct = ByteArray(ctLen)
                raf.readFully(ct)
                val chunk = gcmDecryptV2(key, inspected.prefix, index, V2_DATA_FLAG, ct)
                try {
                    if (chunk.isEmpty() || chunk.size > inspected.chunkSize) throw IOException("Corrupt vault chunk")
                    if (written + chunk.size > out.size) throw IOException("Vault data exceeds declared size")
                    System.arraycopy(chunk, 0, out, written, chunk.size)
                    written += chunk.size
                } finally {
                    chunk.fill(0)
                }
                if (index == Int.MAX_VALUE) throw IOException("Too many vault chunks")
                index++
            }
            if (raf.filePointer != inspected.metaStart) throw IOException("Corrupt vault data")
            if (written.toLong() != info.sizeBytes) throw IOException("Vault data length mismatch")
            return VaultFileData(out, info.displayName, info.mimeType, info.addedAt, info.sizeBytes)
        } catch (e: Exception) {
            out.fill(0)
            throw e
        }
    }

    private fun parseMeta(plain: ByteArray, fallbackModified: Long): VaultFileInfo {
        val meta = try {
            JSONObject(String(plain, Charsets.UTF_8))
        } catch (_: Exception) {
            throw IOException("Corrupt vault metadata")
        }
        val name = meta.optString("name", "").trim().ifBlank { "file" }
        val mime = meta.optString("mime", "").trim().ifBlank { "application/octet-stream" }
        val addedAt = meta.optLong("addedAt", 0L).let { if (it > 0L) it else fallbackModified }
        val size = meta.optLong("size", -1L)
        if (size < 0L) throw IOException("Corrupt vault metadata")
        return VaultFileInfo(name, mime, addedAt, size)
    }

    private fun readMagic(raf: RandomAccessFile): ByteArray {
        if (raf.length() < 4L) throw IOException("Corrupt vault file")
        raf.seek(0)
        val magic = ByteArray(4)
        raf.readFully(magic)
        return magic
    }

    private fun readChunk(input: InputStream, buf: ByteArray): Int {
        var off = 0
        while (off < buf.size) {
            val r = input.read(buf, off, buf.size - off)
            if (r < 0) break
            if (r == 0) continue
            off += r
        }
        return off
    }

    private fun writeIntBE(out: java.io.OutputStream, value: Int) {
        out.write((value ushr 24) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun readIntBE(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)

    // ---------------------------------------------------------------------------------------------
    // EXV1-Lesepfad (Abwärtskompatibilität für ältere Tresor-Dateien)
    // ---------------------------------------------------------------------------------------------

    private fun readV1(raf: RandomAccessFile, file: File, key: ByteArray): VaultFileData {
        val len = raf.length()
        if (len < MAGIC_V1.size + GCM_NONCE_BYTES + GCM_TAG_BYTES || len > Int.MAX_VALUE) {
            throw IOException("Corrupt vault file")
        }
        val raw = ByteArray(len.toInt())
        raf.seek(0)
        raf.readFully(raw)
        if (!raw.copyOfRange(0, 4).contentEquals(MAGIC_V1)) throw IOException("Invalid vault header")
        var plain: ByteArray? = null
        try {
            plain = gcmDecrypt(key, raw.copyOfRange(4, raw.size), MAGIC_V1)
            val p = plain
            if (p.size < 4) throw IOException("Corrupt vault payload")
            val metaLen = readIntBE(p, 0)
            if (metaLen < 0 || 4L + metaLen > p.size) throw IOException("Corrupt vault metadata")
            val meta = try {
                JSONObject(String(p, 4, metaLen, Charsets.UTF_8))
            } catch (_: Exception) {
                throw IOException("Corrupt vault metadata")
            }
            val payload = p.copyOfRange(4 + metaLen, p.size)
            return VaultFileData(
                bytes = payload,
                displayName = meta.optString("name", file.nameWithoutExtension + ".jpg").ifBlank { "file" },
                mimeType = meta.optString("mime", "image/jpeg").ifBlank { "application/octet-stream" },
                addedAt = meta.optLong("addedAt", file.lastModified()),
                sizeBytes = payload.size.toLong()
            )
        } finally {
            plain?.fill(0)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Streaming-Wiedergabe (MediaPlayer) direkt aus dem verschlüsselten EXV2-Container.
    // Es wird nie eine entschlüsselte Video-Temporärdatei angelegt. Der Leser hält eine eigene
    // Kopie des Sitzungsschlüssels, die beim Schließen überschrieben wird.
    // ---------------------------------------------------------------------------------------------

    private const val MAX_LEGACY_MEDIA_BYTES = 256L * 1024L * 1024L

    fun openEntryDataSource(context: Context, file: File): MediaDataSource {
        val key = requireSessionKey()
        val lock = Any()
        var raf: RandomAccessFile? = null
        var closed = false
        var legacyBytes: ByteArray? = null
        var dataSize = 0L
        var prefix = ByteArray(0)
        var chunkSize = 0
        var fullChunks = 0
        var lastChunkLen = 0
        var chunkCount = 0
        var metaStart = 0L
        var headerBytes = 0
        var cachedIndex = -1
        var cachedChunk: ByteArray? = null

        try {
            raf = RandomAccessFile(file, "r")
            val magic = readMagic(raf)
            if (magic.contentEquals(MAGIC_V1)) {
                if (raf.length() > MAX_LEGACY_MEDIA_BYTES) throw IOException("Legacy media file too large")
                val data = readV1(raf, file, key)
                legacyBytes = data.bytes
                dataSize = data.bytes.size.toLong()
                raf.close()
                raf = null
                key.fill(0)
            } else if (magic.contentEquals(MAGIC_V2)) {
                val inspected = inspectV2(raf, key, file.lastModified())
                dataSize = inspected.info.sizeBytes
                raf.seek(0)
                val header = ByteArray(V2_HEADER_BYTES)
                raf.readFully(header)
                prefix = header.copyOfRange(4, 12)
                chunkSize = readIntBE(header, 12)
                metaStart = inspected.metaStart
                headerBytes = V2_HEADER_BYTES
                val full = (dataSize / chunkSize).toInt()
                val last = (dataSize % chunkSize).toInt()
                val expectedEnd = V2_HEADER_BYTES.toLong() +
                    full.toLong() * (4L + chunkSize + GCM_TAG_BYTES) +
                    if (last > 0) 4L + last + GCM_TAG_BYTES else 0L
                if (expectedEnd != metaStart) throw IOException("Corrupt vault data layout")
                fullChunks = full
                lastChunkLen = last
                chunkCount = full + if (last > 0) 1 else 0
                if (chunkCount < 0) throw IOException("Vault file too large")
            } else {
                throw IOException("Invalid vault header")
            }
        } catch (e: Exception) {
            try {
                raf?.close()
            } catch (_: Exception) {
            }
            key.fill(0)
            throw e
        }

        val rafRef = raf
        val prefixRef = prefix
        return object : MediaDataSource() {
            override fun getSize(): Long = dataSize

            override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                if (position < 0 || offset < 0 || size < 0 || offset > buffer.size - size) {
                    throw IllegalArgumentException("Invalid readAt arguments")
                }
                if (size == 0) return 0
                synchronized(lock) {
                    if (closed) return -1
                    if (position >= dataSize) return -1
                    val legacy = legacyBytes
                    if (legacy != null) {
                        val available = minOf(size.toLong(), legacy.size - position).toInt()
                        System.arraycopy(legacy, position.toInt(), buffer, offset, available)
                        return available
                    }
                    val random = rafRef ?: return -1
                    var copied = 0
                    var pos = position
                    while (copied < size && pos < dataSize) {
                        val idx = (pos / chunkSize).toInt()
                        if (idx !in 0 until chunkCount) throw IOException("Corrupt vault data")
                        var chunk = if (cachedIndex == idx) cachedChunk else null
                        if (chunk == null) {
                            chunk = loadV2Chunk(random, idx)
                            cachedChunk?.fill(0)
                            cachedChunk = chunk
                            cachedIndex = idx
                        }
                        val inChunk = (pos % chunkSize).toInt()
                        val avail = minOf(chunk.size - inChunk, size - copied, (dataSize - pos).toInt())
                        if (avail <= 0) break
                        System.arraycopy(chunk, inChunk, buffer, offset + copied, avail)
                        copied += avail
                        pos += avail
                    }
                    return if (copied == 0) -1 else copied
                }
            }

            private fun loadV2Chunk(random: RandomAccessFile, index: Int): ByteArray {
                val expectedLen = if (index < fullChunks) chunkSize else lastChunkLen
                if (expectedLen <= 0) throw IOException("Corrupt vault chunk")
                val frameStart = headerBytes.toLong() +
                    index.toLong() * (4L + chunkSize + GCM_TAG_BYTES)
                if (frameStart + 4L + GCM_TAG_BYTES > metaStart) throw IOException("Corrupt vault chunk")
                random.seek(frameStart)
                val lenBytes = ByteArray(4)
                random.readFully(lenBytes)
                val ctLen = readIntBE(lenBytes, 0)
                if (ctLen != expectedLen + GCM_TAG_BYTES) throw IOException("Corrupt vault chunk")
                if (frameStart + 4L + ctLen > metaStart) throw IOException("Corrupt vault chunk")
                val ct = ByteArray(ctLen)
                random.readFully(ct)
                val chunk = gcmDecryptV2(key, prefixRef, index, V2_DATA_FLAG, ct)
                if (chunk.size != expectedLen) {
                    chunk.fill(0)
                    throw IOException("Corrupt vault chunk")
                }
                return chunk
            }

            override fun close() {
                synchronized(lock) {
                    if (closed) return
                    closed = true
                    try {
                        rafRef?.close()
                    } catch (_: Exception) {
                    }
                    cachedChunk?.fill(0)
                    cachedChunk = null
                    cachedIndex = -1
                    legacyBytes?.fill(0)
                    legacyBytes = null
                    key.fill(0)
                }
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Krypto-Primitive
    // ---------------------------------------------------------------------------------------------

    private fun deriveKey(passphrase: String, salt: ByteArray, iterations: Int): ByteArray {
        val chars = passphrase.toCharArray()
        val spec = PBEKeySpec(chars, salt, iterations, 256)
        try {
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            return factory.generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
            chars.fill('\u0000')
        }
    }

    private fun gcmEncrypt(key: ByteArray, plain: ByteArray, aad: ByteArray): ByteArray {
        val nonce = ByteArray(GCM_NONCE_BYTES).also { rng.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val secret = SecretKeySpec(key, "AES")
        cipher.init(Cipher.ENCRYPT_MODE, secret, GCMParameterSpec(GCM_TAG_BITS, nonce))
        cipher.updateAAD(aad)
        val ct = cipher.doFinal(plain)
        return nonce + ct
    }

    private fun gcmDecrypt(key: ByteArray, blob: ByteArray, aad: ByteArray): ByteArray {
        if (blob.size < GCM_NONCE_BYTES + GCM_TAG_BYTES) throw IOException("Corrupt encrypted data")
        val nonce = blob.copyOfRange(0, GCM_NONCE_BYTES)
        val ct = blob.copyOfRange(GCM_NONCE_BYTES, blob.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val secret = SecretKeySpec(key, "AES")
        cipher.init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(GCM_TAG_BITS, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(ct)
    }

    // ---------------------------------------------------------------------------------------------
    // Metadaten / Dateinamen / MIME-Typen
    // ---------------------------------------------------------------------------------------------

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        return try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0 && !c.isNull(idx)) c.getString(idx) else null
                } else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun querySize(context: Context, uri: Uri): Long? {
        return try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (idx >= 0 && !c.isNull(idx)) c.getLong(idx) else null
                } else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun sanitizeDisplayName(raw: String?, fallback: String): String {
        val cleaned = raw
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?.trim()
            ?.filterNot { it.isISOControl() }
            ?.take(160)
        val safeFallback = fallback
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .trim()
            .filterNot { it.isISOControl() }
            .take(160)
            .ifBlank { "file.bin" }
        return if (cleaned.isNullOrBlank() || cleaned == "." || cleaned == "..") safeFallback else cleaned
    }

    private fun resolveMime(resolved: String?, displayName: String): String {
        val r = resolved?.trim()?.lowercase().orEmpty()
        val guessed = guessMimeOrNull(displayName)
        val resolvedIsGeneric = r.isEmpty() || r == "*/*" || r.endsWith("/*") ||
            r == "application/octet-stream" || r == "application/zip" || r == "application/x-zip-compressed"
        if (resolvedIsGeneric) {
            return guessed ?: if (r.isEmpty() || r == "*/*" || r.endsWith("/*")) {
                "application/octet-stream"
            } else {
                r
            }
        }
        return r
    }

    private fun guessMimeOrNull(name: String): String? {
        val ext = name.substringAfterLast('.', "").trim().lowercase()
        if (ext.isEmpty()) return null
        val explicit = when (ext) {
            "jpg", "jpeg", "jpe" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "bmp" -> "image/bmp"
            "heic", "heif" -> "image/heif"
            "tif", "tiff" -> "image/tiff"
            "svg" -> "image/svg+xml"
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "avi" -> "video/x-msvideo"
            "3gp" -> "video/3gpp"
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "aac" -> "audio/aac"
            "wav" -> "audio/wav"
            "ogg", "oga" -> "audio/ogg"
            "opus" -> "audio/opus"
            "flac" -> "audio/flac"
            "amr" -> "audio/amr"
            "pdf" -> "application/pdf"
            "txt", "log" -> "text/plain"
            "md" -> "text/markdown"
            "csv" -> "text/csv"
            "json" -> "application/json"
            "xml" -> "application/xml"
            "html", "htm" -> "text/html"
            "zip" -> "application/zip"
            "rar" -> "application/vnd.rar"
            "7z" -> "application/x-7z-compressed"
            "tar" -> "application/x-tar"
            "gz" -> "application/gzip"
            "bz2" -> "application/x-bzip2"
            "xz" -> "application/x-xz"
            "apk", "xapk", "apks" -> "application/vnd.android.package-archive"
            "aab", "dex" -> "application/octet-stream"
            "jar" -> "application/java-archive"
            "doc" -> "application/msword"
            "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            "xls" -> "application/vnd.ms-excel"
            "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            "ppt" -> "application/vnd.ms-powerpoint"
            "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
            "odt" -> "application/vnd.oasis.opendocument.text"
            "ods" -> "application/vnd.oasis.opendocument.spreadsheet"
            "odp" -> "application/vnd.oasis.opendocument.presentation"
            "epub" -> "application/epub+zip"
            "rtf" -> "application/rtf"
            "exe" -> "application/vnd.microsoft.portable-executable"
            "msi" -> "application/x-msi"
            "iso" -> "application/x-iso9660-image"
            "dmg" -> "application/x-apple-diskimage"
            "torrent" -> "application/x-bittorrent"
            "bin" -> "application/octet-stream"
            else -> null
        }
        if (explicit != null) return explicit
        return try {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.lowercase()
        } catch (_: Exception) {
            null
        }
    }

    private fun b64(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)

    private fun decodeB64(value: String?): ByteArray? {
        if (value.isNullOrEmpty()) return null
        return try {
            Base64.decode(value, Base64.NO_WRAP)
        } catch (_: Exception) {
            null
        }
    }
}
