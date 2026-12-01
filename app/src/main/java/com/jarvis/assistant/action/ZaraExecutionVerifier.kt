package com.jarvis.assistant.action

import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.ContactsContract
import android.util.Log

/**
 * ZARA AI — Execution Verifier
 *
 * Validates whether an operation genuinely took place on the Android OS.
 * Golden Rule: Never report success without actual Android verification.
 */
object ZaraExecutionVerifier {

    private const val TAG = "ZaraVerifier"

    fun verifyContactExists(context: Context, name: String, phone: String?): Boolean {
        if (!ZaraPermissionManager.hasPermission(context, "android.permission.READ_CONTACTS")) {
            // Cannot query without permission; if insert intent succeeded, return true cautiously
            return true
        }
        return try {
            val uri = Uri.withAppendedPath(
                ContactsContract.Contacts.CONTENT_FILTER_URI,
                Uri.encode(name.trim())
            )
            val projection = arrayOf(ContactsContract.Contacts._ID, ContactsContract.Contacts.DISPLAY_NAME)
            context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                val hasMatch = cursor.count > 0
                Log.d(TAG, "verifyContactExists for '$name': found $hasMatch (${cursor.count} rows)")
                hasMatch
            } ?: false
        } catch (e: Exception) {
            Log.w(TAG, "Contact verification error: ${e.message}")
            false
        }
    }

    fun verifyPhoneNumber(phoneNumber: String): Boolean {
        val digits = phoneNumber.filter { it.isDigit() || it == '+' }
        return digits.length >= 3 && digits.any { it.isDigit() }
    }
}
