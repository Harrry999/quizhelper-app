package com.quizhelper.app

import android.content.Context
import android.provider.Settings
import java.security.MessageDigest
import java.util.UUID

/**
 * Tạo mã thiết bị (uid) = SHA-256 của ANDROID_ID, viết thường, đúng 64 ký tự.
 * Số dư Credit không lưu trong app, chỉ lưu trên máy chủ theo uid này.
 */
object DeviceIdentity {

    private const val PREFERENCES_NAME = "quizhelper_device"
    private const val KEY_FALLBACK_ID = "fallback_id"

    fun getUid(context: Context): String {
        val androidId: String? = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ANDROID_ID
        )
        val source = if (!androidId.isNullOrBlank()) androidId else getFallbackId(context)
        return sha256Hex(source)
    }

    private fun getFallbackId(context: Context): String {
        val preferences = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
        val saved = preferences.getString(KEY_FALLBACK_ID, null)
        if (!saved.isNullOrBlank()) {
            return saved
        }
        val created = UUID.randomUUID().toString()
        preferences.edit().putString(KEY_FALLBACK_ID, created).apply()
        return created
    }

    private fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val bytes = digest.digest(text.toByteArray(Charsets.UTF_8))
        val builder = StringBuilder(bytes.size * 2)
        for (byte in bytes) {
            builder.append(String.format("%02x", byte.toInt() and 0xff))
        }
        return builder.toString()
    }
}
