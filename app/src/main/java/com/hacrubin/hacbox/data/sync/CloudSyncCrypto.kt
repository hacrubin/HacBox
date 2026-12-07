package com.hacrubin.hacbox.data.sync

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * PBKDF2-HMAC-SHA256 (120,000 iterations, 256-bit key) + AES-256-GCM envelope codec.
 * Wire-compatible byte-for-byte with Go `core-daemon/internal/cloudsync/schema.go`.
 */
object CloudSyncCrypto {
    private val secureRandom = SecureRandom()
    private val b64Encoder = Base64.getEncoder()
    private val b64Decoder = Base64.getDecoder()

    fun encodeEnvelope(payload: SyncPayloadDto, passphrase: String): ByteArray {
        val normalized = if (payload.schemaVersion <= 0) {
            payload.copy(schemaVersion = SYNC_SCHEMA_VERSION)
        } else {
            payload
        }
        val pass = passphrase.trim()
        val env = if (pass.isEmpty()) {
            SyncEnvelopeDto(
                schemaVersion = SYNC_SCHEMA_VERSION,
                encrypted = false,
                payload = normalized,
                updatedAtMs = normalized.updatedAtMs,
                deviceName = normalized.deviceName,
                platform = normalized.platform,
                groupCount = normalized.groups.size,
                profileCount = normalized.profiles.size,
                ruleCount = normalized.rules.size,
            )
        } else {
            val plain = CloudSyncCompactJson.encodeToString(SyncPayloadDto.serializer(), normalized)
                .toByteArray(Charsets.UTF_8)
            val salt = ByteArray(16).also(secureRandom::nextBytes)
            val nonce = ByteArray(12).also(secureRandom::nextBytes)
            val keyBytes = deriveKey(pass, salt, SYNC_KDF_ITERATIONS)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(keyBytes, "AES"),
                GCMParameterSpec(128, nonce),
            )
            val ciphertext = cipher.doFinal(plain)
            SyncEnvelopeDto(
                schemaVersion = SYNC_SCHEMA_VERSION,
                encrypted = true,
                kdf = SYNC_KDF_PBKDF2_SHA256,
                iterations = SYNC_KDF_ITERATIONS,
                salt = b64Encoder.encodeToString(salt),
                nonce = b64Encoder.encodeToString(nonce),
                ciphertext = b64Encoder.encodeToString(ciphertext),
                updatedAtMs = normalized.updatedAtMs,
                deviceName = normalized.deviceName,
                platform = normalized.platform,
                groupCount = normalized.groups.size,
                profileCount = normalized.profiles.size,
                ruleCount = normalized.rules.size,
            )
        }
        return CloudSyncJson.encodeToString(SyncEnvelopeDto.serializer(), env).toByteArray(Charsets.UTF_8)
    }

    fun parseRemoteMeta(raw: ByteArray): CloudRemoteMeta {
        val env = parseEnvelope(raw)
        val groupCount = if (env.groupCount > 0) env.groupCount else env.payload?.groups?.size ?: 0
        val profileCount = if (env.profileCount > 0) env.profileCount else env.payload?.profiles?.size ?: 0
        val ruleCount = if (env.ruleCount > 0) env.ruleCount else env.payload?.rules?.size ?: 0
        return CloudRemoteMeta(
            exists = true,
            encrypted = env.encrypted,
            updatedAtMs = env.updatedAtMs,
            deviceName = env.deviceName,
            platform = env.platform,
            groupCount = groupCount,
            profileCount = profileCount,
            ruleCount = ruleCount,
            sizeBytes = raw.size.toLong(),
        )
    }

    fun decodeEnvelope(raw: ByteArray, passphrase: String): SyncPayloadDto {
        val env = parseEnvelope(raw)
        if (!env.encrypted) {
            return env.payload ?: throw CloudSyncException(
                CloudSyncErrorCode.INVALID_DATA,
                "Cloud sync document is missing payload",
            )
        }
        val pass = passphrase.trim()
        if (pass.isEmpty()) {
            throw CloudSyncException(
                CloudSyncErrorCode.PASSWORD_REQUIRED,
                "Cloud backup is encrypted; enter your sync password to decrypt",
            )
        }
        val salt = runCatching { b64Decoder.decode(env.salt.orEmpty()) }.getOrElse {
            throw CloudSyncException(CloudSyncErrorCode.DECRYPT_FAILED, "Invalid sync salt", it)
        }
        val nonce = runCatching { b64Decoder.decode(env.nonce.orEmpty()) }.getOrElse {
            throw CloudSyncException(CloudSyncErrorCode.DECRYPT_FAILED, "Invalid sync nonce", it)
        }
        val ciphertext = runCatching { b64Decoder.decode(env.ciphertext.orEmpty()) }.getOrElse {
            throw CloudSyncException(CloudSyncErrorCode.DECRYPT_FAILED, "Invalid sync ciphertext", it)
        }
        val iterations = (env.iterations ?: SYNC_KDF_ITERATIONS).takeIf { it > 0 } ?: SYNC_KDF_ITERATIONS
        val plain = try {
            val keyBytes = deriveKey(pass, salt, iterations)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(keyBytes, "AES"),
                GCMParameterSpec(128, nonce),
            )
            cipher.doFinal(ciphertext)
        } catch (e: AEADBadTagException) {
            throw CloudSyncException(
                CloudSyncErrorCode.DECRYPT_FAILED,
                "Failed to decrypt cloud backup; check your sync password",
                e,
            )
        } catch (e: Exception) {
            throw CloudSyncException(
                CloudSyncErrorCode.DECRYPT_FAILED,
                "Failed to decrypt cloud backup; check your sync password",
                e,
            )
        }
        return runCatching {
            CloudSyncCompactJson.decodeFromString(SyncPayloadDto.serializer(), plain.toString(Charsets.UTF_8))
        }.getOrElse {
            throw CloudSyncException(
                CloudSyncErrorCode.INVALID_DATA,
                "Decrypted cloud backup payload is invalid: ${it.message}",
                it,
            )
        }
    }

    private fun parseEnvelope(raw: ByteArray): SyncEnvelopeDto {
        val env = runCatching {
            CloudSyncJson.decodeFromString(SyncEnvelopeDto.serializer(), raw.toString(Charsets.UTF_8))
        }.getOrElse {
            throw CloudSyncException(
                CloudSyncErrorCode.INVALID_DATA,
                "Invalid cloud sync document: ${it.message}",
                it,
            )
        }
        if (env.schemaVersion <= 0) {
            throw CloudSyncException(
                CloudSyncErrorCode.INVALID_DATA,
                "Unsupported cloud sync schema version: ${env.schemaVersion}",
            )
        }
        return env
    }

    private fun deriveKey(passphrase: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, iterations, 256)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }
}
