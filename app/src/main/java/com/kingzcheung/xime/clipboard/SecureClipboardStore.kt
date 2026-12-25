package com.kingzcheung.xime.clipboard

import android.content.ClipDescription
import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 安全剪贴板条目（仅存放在独立加密通道中，绝不进入普通 Room 表、同步插件或 JS 插件）。
 */
data class SecureClipboardItem(
    val id: String = UUID.randomUUID().toString(),
    val text: String,
    val createdAt: Long = System.currentTimeMillis(),
    val expiresAt: Long = createdAt + SecureClipboardStore.DEFAULT_TTL_MS,
    val source: String = SOURCE_HEURISTIC,
) {
    val isExpired: Boolean get() = System.currentTimeMillis() >= expiresAt

    /** 脱敏预览（UI 未显式解锁时显示，避免旁窥）。 */
    fun maskedPreview(): String {
        val len = text.length
        return when {
            len <= 4 -> "••••"
            len <= 10 -> "${text.take(1)}•••${text.takeLast(1)}"
            else -> "${text.take(2)}••••••${text.takeLast(2)}"
        }
    }

    companion object {
        const val SOURCE_SYSTEM_SENSITIVE = "system_sensitive"
        const val SOURCE_HEURISTIC = "heuristic"
        const val SOURCE_MANUAL = "manual"
    }
}

/**
 * 独立双通道安全剪贴板存储：
 * - 使用 Android Keystore AES-256-GCM 静态加密，落盘到 `files/secure_clipboard.enc`
 * - 与普通 `clipboard_entries` Room 表物理隔离（零数据库迁移风险）
 * - 默认 5 分钟自动过期、最多保留 20 条
 * - 提供敏感内容检测（API 33+ `EXTRA_IS_SENSITIVE` + 常见密钥/令牌/验证码规则）
 */
class SecureClipboardStore(
    context: Context,
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val maxItems: Int = DEFAULT_MAX_ITEMS,
    private val persistEncrypted: Boolean = true,
) {
    companion object {
        private const val TAG = "SecureClipboardStore"
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "xime_secure_clipboard_aes_key"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val VAULT_FILENAME = "secure_clipboard.enc"

        const val DEFAULT_TTL_MS = 5 * 60 * 1000L
        const val DEFAULT_MAX_ITEMS = 20

        // 常见高敏感密钥/令牌正则（避免误伤普通短句）
        private val SECRET_PATTERNS = listOf(
            // PEM 私钥
            Regex("-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----"),
            // GitHub / OpenAI / Google / Slack 等常见 API Token
            Regex("\\b(ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{20,}\\b"),
            Regex("\\bgithub_pat_[A-Za-z0-9_]{20,}\\b"),
            Regex("\\bsk-[A-Za-z0-9_-]{20,}\\b"),
            Regex("\\bAIza[0-9A-Za-z_-]{30,}\\b"),
            // JWT
            Regex("\\beyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\b"),
            // Bearer Token
            Regex("(?i)\\bBearer\\s+[A-Za-z0-9._-]{20,}"),
            // 明确带有验证码/密码上下文的短文本
            Regex("(?i)(验证码|校验码|动态码|otp|verification code|one[- ]time).{0,12}\\d{4,8}"),
            Regex("(?i)(password|passwd|secret|api[_-]?key|access[_-]?token)\\s*[:=]\\s*\\S{6,}"),
        )

        /** API 33+ 系统敏感剪贴板标记判定。 */
        fun isSystemSensitive(description: ClipDescription?): Boolean {
            if (description == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                return false
            }
            return try {
                description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true
            } catch (_: Exception) {
                false
            }
        }

        /** 基于特征规则的敏感文本判定。 */
        fun looksSensitive(text: String?): Boolean {
            if (text.isNullOrBlank()) return false
            return SECRET_PATTERNS.any { it.containsMatchIn(text) }
        }
    }

    private val lock = Any()
    private val vaultFile = File(context.filesDir, VAULT_FILENAME)
    private val _items = MutableStateFlow<List<SecureClipboardItem>>(emptyList())
    val items: StateFlow<List<SecureClipboardItem>> = _items.asStateFlow()

    init {
        if (persistEncrypted) {
            loadFromDiskLocked()
        }
        purgeExpired()
    }

    /** 写入一条安全剪贴板记录（去重并置顶，超过上限淘汰最旧）。 */
    fun add(
        text: String,
        source: String = SecureClipboardItem.SOURCE_HEURISTIC,
        customTtlMs: Long = ttlMs,
    ) {
        if (text.isBlank()) return
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val alive = _items.value.filter { !it.isExpired && it.text != text }.toMutableList()
            alive.add(
                0,
                SecureClipboardItem(
                    text = text,
                    createdAt = now,
                    expiresAt = now + customTtlMs.coerceAtLeast(10_000L),
                    source = source,
                )
            )
            val trimmed = if (alive.size > maxItems) alive.take(maxItems) else alive
            _items.value = trimmed
            if (persistEncrypted) saveToDiskLocked(trimmed)
        }
    }

    /** 删除指定安全条目。 */
    fun remove(id: String) {
        synchronized(lock) {
            val updated = _items.value.filter { it.id != id && !it.isExpired }
            _items.value = updated
            if (persistEncrypted) saveToDiskLocked(updated)
        }
    }

    /** 立即清空安全通道（内存 + 加密文件）。 */
    fun clearAll() {
        synchronized(lock) {
            _items.value = emptyList()
            if (vaultFile.exists()) {
                runCatching { vaultFile.delete() }
            }
        }
    }

    /** 清理已过期条目。 */
    fun purgeExpired() {
        synchronized(lock) {
            val current = _items.value
            val alive = current.filter { !it.isExpired }
            if (alive.size != current.size) {
                _items.value = alive
                if (persistEncrypted) saveToDiskLocked(alive)
            }
        }
    }

    /** 判断指定文本当前是否仍在安全通道有效期内。 */
    fun isKnownSecret(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        purgeExpired()
        return _items.value.any { it.text == text }
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    private fun saveToDiskLocked(list: List<SecureClipboardItem>) {
        if (list.isEmpty()) {
            if (vaultFile.exists()) runCatching { vaultFile.delete() }
            return
        }
        try {
            val arr = JSONArray()
            list.forEach { item ->
                arr.put(
                    JSONObject().apply {
                        put("id", item.id)
                        put("text", item.text)
                        put("createdAt", item.createdAt)
                        put("expiresAt", item.expiresAt)
                        put("source", item.source)
                    }
                )
            }
            val plaintext = arr.toString().toByteArray(Charsets.UTF_8)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val iv = cipher.iv
            val ciphertext = cipher.doFinal(plaintext)

            val payload = JSONObject().apply {
                put("v", 1)
                put("iv", Base64.encodeToString(iv, Base64.NO_WRAP))
                put("ct", Base64.encodeToString(ciphertext, Base64.NO_WRAP))
            }.toString()

            val tmp = File(vaultFile.parentFile, "${vaultFile.name}.tmp")
            tmp.writeText(payload, Charsets.UTF_8)
            if (!tmp.renameTo(vaultFile)) {
                vaultFile.writeText(payload, Charsets.UTF_8)
                tmp.delete()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to encrypt secure clipboard vault", e)
        }
    }

    private fun loadFromDiskLocked() {
        if (!vaultFile.exists()) return
        try {
            val payload = JSONObject(vaultFile.readText(Charsets.UTF_8))
            val iv = Base64.decode(payload.getString("iv"), Base64.NO_WRAP)
            val ct = Base64.decode(payload.getString("ct"), Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            val plaintext = String(cipher.doFinal(ct), Charsets.UTF_8)

            val arr = JSONArray(plaintext)
            val now = System.currentTimeMillis()
            val restored = mutableListOf<SecureClipboardItem>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val expiresAt = obj.optLong("expiresAt", 0L)
                if (expiresAt > now) {
                    restored.add(
                        SecureClipboardItem(
                            id = obj.optString("id", UUID.randomUUID().toString()),
                            text = obj.getString("text"),
                            createdAt = obj.optLong("createdAt", now),
                            expiresAt = expiresAt,
                            source = obj.optString("source", SecureClipboardItem.SOURCE_HEURISTIC),
                        )
                    )
                }
            }
            _items.value = restored.take(maxItems)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to decrypt secure clipboard vault, wiping corrupted file", e)
            runCatching { vaultFile.delete() }
            _items.value = emptyList()
        }
    }
}
