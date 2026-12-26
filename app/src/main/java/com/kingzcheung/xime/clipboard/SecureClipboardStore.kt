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
 * 私密安全剪贴板条目：
 * - 仅存放在输入法独立 AES-256-GCM 加密文件中
 * - 绝不进入普通 Room 表、同步插件（WebDAV/S3/P2P/ximed）或 JS 插件
 * - 默认无过期时间、无数量上限（受手机剩余存储空间限制）
 */
data class SecureClipboardItem(
    val id: String = UUID.randomUUID().toString(),
    val text: String,
    val createdAt: Long = System.currentTimeMillis(),
    /** 0 表示永久保留（不自动过期）。 */
    val expiresAt: Long = 0L,
    val source: String = SOURCE_TAKEOVER,
) {
    val isExpired: Boolean get() = expiresAt > 0L && System.currentTimeMillis() >= expiresAt

    /** 脱敏预览（防止旁窥）。 */
    fun maskedPreview(): String {
        val len = text.length
        return when {
            len <= 4 -> "••••"
            len <= 10 -> "${text.take(1)}•••${text.takeLast(1)}"
            else -> "${text.take(2)}••••••${text.takeLast(2)}"
        }
    }

    companion object {
        const val SOURCE_TAKEOVER = "takeover"
        const val SOURCE_SYSTEM_SENSITIVE = "system_sensitive"
        const val SOURCE_HEURISTIC = "heuristic"
        const val SOURCE_MANUAL = "manual"
    }
}

/**
 * 独立双通道私密安全剪贴板存储（超大容量 / 永久保留 / 自动清空系统剪贴板）：
 * - 使用 Android Keystore AES-256-GCM 加密，存储于 `files/secure_clipboard.enc`
 * - 与普通 `clipboard_entries` Room 表物理隔离（零数据库迁移风险）
 * - 默认 `ttlMs = 0L`（永久保留）、`maxItems = Int.MAX_VALUE`（无硬性条数上限）
 * - 提供「私密接管模式」开关：开启后复制文本自动转入私密库并立即清空系统剪贴板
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
        private const val PREFS_NAME = "secure_clipboard_prefs"
        private const val KEY_TAKEOVER_ENABLED = "takeover_clear_system_enabled"
        private const val KEY_MASK_PREVIEW = "mask_preview_enabled"

        /** 默认 0L = 永久保留，不自动清空。 */
        const val DEFAULT_TTL_MS = 0L
        /** 默认不设条数上限（仅受设备存储空间限制）。 */
        const val DEFAULT_MAX_ITEMS = Int.MAX_VALUE

        private val SECRET_PATTERNS = listOf(
            Regex("-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----"),
            Regex("\\b(ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{20,}\\b"),
            Regex("\\bgithub_pat_[A-Za-z0-9_]{20,}\\b"),
            Regex("\\bsk-[A-Za-z0-9_-]{20,}\\b"),
            Regex("\\bAIza[0-9A-Za-z_-]{30,}\\b"),
            Regex("\\beyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\b"),
            Regex("(?i)\\bBearer\\s+[A-Za-z0-9._-]{20,}"),
            Regex("(?i)(验证码|校验码|动态码|otp|verification code|one[- ]time).{0,12}\\d{4,8}"),
            Regex("(?i)(password|passwd|secret|api[_-]?key|access[_-]?token)\\s*[:=]\\s*\\S{6,}"),
        )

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

        fun looksSensitive(text: String?): Boolean {
            if (text.isNullOrBlank()) return false
            return SECRET_PATTERNS.any { it.containsMatchIn(text) }
        }
    }

    private val lock = Any()
    private val vaultFile = File(context.filesDir, VAULT_FILENAME)
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _items = MutableStateFlow<List<SecureClipboardItem>>(emptyList())
    val items: StateFlow<List<SecureClipboardItem>> = _items.asStateFlow()

    /** 是否开启「私密接管模式」：复制后写入私密库并立即清空系统剪贴板（默认开启）。 */
    private val _takeoverEnabled = MutableStateFlow(prefs.getBoolean(KEY_TAKEOVER_ENABLED, true))
    val takeoverEnabled: StateFlow<Boolean> = _takeoverEnabled.asStateFlow()

    /** 是否默认脱敏隐藏预览文字。 */
    private val _maskPreview = MutableStateFlow(prefs.getBoolean(KEY_MASK_PREVIEW, false))
    val maskPreview: StateFlow<Boolean> = _maskPreview.asStateFlow()

    init {
        if (persistEncrypted) {
            loadFromDiskLocked()
        }
        purgeExpired()
    }

    fun isTakeoverModeEnabled(): Boolean = _takeoverEnabled.value

    fun setTakeoverModeEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_TAKEOVER_ENABLED, enabled).apply()
        _takeoverEnabled.value = enabled
    }

    fun setMaskPreview(masked: Boolean) {
        prefs.edit().putBoolean(KEY_MASK_PREVIEW, masked).apply()
        _maskPreview.value = masked
    }

    /** 写入一条私密剪贴板记录（去重并置顶，默认永久保留、无数量上限）。 */
    fun add(
        text: String,
        source: String = SecureClipboardItem.SOURCE_TAKEOVER,
        customTtlMs: Long = ttlMs,
    ) {
        if (text.isEmpty()) return
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val expiresAt = if (customTtlMs > 0L) now + customTtlMs else 0L
            val alive = _items.value.filter { !it.isExpired && it.text != text }.toMutableList()
            alive.add(
                0,
                SecureClipboardItem(
                    text = text,
                    createdAt = now,
                    expiresAt = expiresAt,
                    source = source,
                )
            )
            val trimmed = if (alive.size > maxItems) alive.take(maxItems) else alive
            _items.value = trimmed
            if (persistEncrypted) saveToDiskLocked(trimmed)
        }
    }

    fun remove(id: String) {
        synchronized(lock) {
            val updated = _items.value.filter { it.id != id && !it.isExpired }
            _items.value = updated
            if (persistEncrypted) saveToDiskLocked(updated)
        }
    }

    fun clearAll() {
        synchronized(lock) {
            _items.value = emptyList()
            if (vaultFile.exists()) {
                runCatching { vaultFile.delete() }
            }
        }
    }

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

    fun isKnownSecret(text: String?): Boolean {
        if (text.isNullOrEmpty()) return false
        purgeExpired()
        return _items.value.any { it.text == text }
    }

    fun vaultSizeBytes(): Long = if (vaultFile.exists()) vaultFile.length() else 0L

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
                put("v", 2)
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
                if (expiresAt == 0L || expiresAt > now) {
                    restored.add(
                        SecureClipboardItem(
                            id = obj.optString("id", UUID.randomUUID().toString()),
                            text = obj.getString("text"),
                            createdAt = obj.optLong("createdAt", now),
                            expiresAt = expiresAt,
                            source = obj.optString("source", SecureClipboardItem.SOURCE_TAKEOVER),
                        )
                    )
                }
            }
            _items.value = if (restored.size > maxItems) restored.take(maxItems) else restored
        } catch (e: Exception) {
            Log.w(TAG, "Failed to decrypt secure clipboard vault, wiping corrupted file", e)
            runCatching { vaultFile.delete() }
            _items.value = emptyList()
        }
    }
}
