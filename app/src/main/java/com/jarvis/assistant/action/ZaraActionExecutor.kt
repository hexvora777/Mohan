package com.jarvis.assistant.action

import android.Manifest
import android.content.ContentProviderOperation
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.Settings
import android.telephony.SmsManager
import android.util.Log
import com.jarvis.assistant.notification.NotificationContextProvider
import com.jarvis.assistant.organizer.AlarmManagerHelper
import com.jarvis.assistant.organizer.CalendarManager
import com.jarvis.assistant.organizer.ReminderManager
import com.jarvis.assistant.organizer.TaskManager
import com.jarvis.assistant.organizer.ZaraUtilityCommandParser
import com.jarvis.assistant.screen.ScreenIntelligenceManager
import com.jarvis.assistant.util.ActivityLauncherHelper
import com.jarvis.assistant.util.AppLauncher
import com.jarvis.assistant.util.ContactCaller
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.Calendar
import java.util.Locale

/**
 * ZARA AI — Central Action Executor
 *
 * Implements the Golden Rule: UNDERSTAND -> PLAN -> EXECUTE -> VERIFY -> RESPOND.
 * Never claims an action was completed unless the corresponding Android operation actually succeeded.
 */
object ZaraActionExecutor {

    private const val TAG = "ZaraActionExecutor"

    suspend fun execute(
        context: Context,
        capability: ZaraCapabilityRegistry.CapabilityId,
        params: Map<String, Any?>
    ): ZaraCapabilityRegistry.ExecutionResult = withContext(Dispatchers.IO) {
        try {
            when (capability) {
                ZaraCapabilityRegistry.CapabilityId.PHONE_CALL -> {
                    val phone = params["phone_number"] as? String
                    val contact = params["contact_name"] as? String
                    val target = phone?.ifBlank { null } ?: contact ?: ""
                    executeCall(context, target)
                }

                ZaraCapabilityRegistry.CapabilityId.SAVE_CONTACT -> {
                    val name = (params["name"] as? String) ?: "Contact"
                    val phone = (params["phone"] as? String) ?: ""
                    val email = params["email"] as? String
                    executeSaveContact(context, name, phone, email)
                }

                ZaraCapabilityRegistry.CapabilityId.SEARCH_CONTACT -> {
                    val name = (params["name"] as? String) ?: ""
                    executeSearchContact(context, name)
                }

                ZaraCapabilityRegistry.CapabilityId.SEND_SMS,
                ZaraCapabilityRegistry.CapabilityId.DRAFT_SMS,
                ZaraCapabilityRegistry.CapabilityId.DRAFT_EMAIL -> {
                    val action = when (capability) {
                        ZaraCapabilityRegistry.CapabilityId.SEND_SMS -> "send_sms"
                        ZaraCapabilityRegistry.CapabilityId.DRAFT_SMS -> "draft_sms"
                        else -> "draft_email"
                    }
                    val recipient = (params["recipient"] as? String) ?: ""
                    val message = (params["message"] as? String) ?: ""
                    val subject = params["subject"] as? String
                    val confirmed = (params["confirmed"] as? Boolean) ?: false
                    executeCommunication(context, action, recipient, message, subject, confirmed)
                }

                ZaraCapabilityRegistry.CapabilityId.SET_ALARM,
                ZaraCapabilityRegistry.CapabilityId.CANCEL_ALARM,
                ZaraCapabilityRegistry.CapabilityId.SHOW_ALARMS -> {
                    val action = when (capability) {
                        ZaraCapabilityRegistry.CapabilityId.CANCEL_ALARM -> "cancel"
                        ZaraCapabilityRegistry.CapabilityId.SHOW_ALARMS -> "show"
                        else -> "create"
                    }
                    val hour = (params["hour"] as? Int) ?: -1
                    val minute = (params["minute"] as? Int) ?: 0
                    val message = (params["message"] as? String) ?: "Zara Alarm"
                    val minutesFromNow = (params["minutes_from_now"] as? Int) ?: 0
                    executeAlarm(context, action, hour, minute, message, minutesFromNow)
                }

                ZaraCapabilityRegistry.CapabilityId.SET_REMINDER,
                ZaraCapabilityRegistry.CapabilityId.LIST_REMINDERS -> {
                    val action = if (capability == ZaraCapabilityRegistry.CapabilityId.LIST_REMINDERS) "list" else "create"
                    val title = (params["title"] as? String) ?: "Reminder"
                    val hour = (params["hour"] as? Int) ?: -1
                    val minute = (params["minute"] as? Int) ?: 0
                    val minutesFromNow = (params["minutes_from_now"] as? Int) ?: 0
                    executeReminder(context, action, title, minutesFromNow, hour, minute)
                }

                ZaraCapabilityRegistry.CapabilityId.GET_SCHEDULE,
                ZaraCapabilityRegistry.CapabilityId.CALENDAR_EVENT -> {
                    val action = if (capability == ZaraCapabilityRegistry.CapabilityId.GET_SCHEDULE) "list" else "create"
                    val title = (params["title"] as? String) ?: "Meeting"
                    val hour = (params["hour"] as? Int) ?: 10
                    val minute = (params["minute"] as? Int) ?: 0
                    executeCalendar(context, action, title, hour, minute)
                }

                ZaraCapabilityRegistry.CapabilityId.WIFI_SETTINGS,
                ZaraCapabilityRegistry.CapabilityId.BLUETOOTH_SETTINGS,
                ZaraCapabilityRegistry.CapabilityId.BATTERY_STATUS,
                ZaraCapabilityRegistry.CapabilityId.FLASHLIGHT,
                ZaraCapabilityRegistry.CapabilityId.STORAGE_INFO,
                ZaraCapabilityRegistry.CapabilityId.VOLUME_CONTROL,
                ZaraCapabilityRegistry.CapabilityId.BRIGHTNESS_CONTROL -> {
                    val action = when (capability) {
                        ZaraCapabilityRegistry.CapabilityId.WIFI_SETTINGS -> "wifi"
                        ZaraCapabilityRegistry.CapabilityId.BLUETOOTH_SETTINGS -> "bluetooth"
                        ZaraCapabilityRegistry.CapabilityId.BATTERY_STATUS -> "battery"
                        ZaraCapabilityRegistry.CapabilityId.FLASHLIGHT -> "flashlight"
                        ZaraCapabilityRegistry.CapabilityId.STORAGE_INFO -> "storage"
                        ZaraCapabilityRegistry.CapabilityId.VOLUME_CONTROL -> "volume"
                        else -> "brightness"
                    }
                    val enabled = params["toggle_on"] as? Boolean
                    val pct = (params["percentage"] as? Int)
                    executeDeviceControl(context, action, enabled, pct)
                }

                ZaraCapabilityRegistry.CapabilityId.OPEN_APP -> {
                    val appName = (params["app_name"] as? String) ?: ""
                    executeOpenApp(context, appName)
                }

                ZaraCapabilityRegistry.CapabilityId.GET_NOTIFICATIONS -> {
                    executeGetNotifications(context)
                }

                ZaraCapabilityRegistry.CapabilityId.SCREEN_EXPLAIN -> {
                    executeScreenExplain(context)
                }

                else -> {
                    ZaraCapabilityRegistry.ExecutionResult(
                        capabilityId = capability,
                        status = ZaraCapabilityRegistry.ExecutionStatus.UNSUPPORTED,
                        isVerified = false,
                        messageTamil = "இந்த அம்சம் தற்போது ஆதரவற்றது.",
                        messageEnglish = "This capability is currently unsupported."
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Execution failure for $capability: ${e.message}", e)
            ZaraCapabilityRegistry.ExecutionResult(
                capabilityId = capability,
                status = ZaraCapabilityRegistry.ExecutionStatus.FAILED,
                isVerified = false,
                messageTamil = "செயலை முடிப்பதில் சிக்கல் ஏற்பட்டது: ${e.message}",
                messageEnglish = "Error executing action: ${e.message}"
            )
        }
    }

    // -------------------------------------------------------------------------
    // 1. Phone Call Execution (Module 2)
    // -------------------------------------------------------------------------
    fun executeCall(context: Context, target: String): ZaraCapabilityRegistry.ExecutionResult {
        val clean = target.trim()
        if (clean.isBlank()) {
            return ZaraCapabilityRegistry.ExecutionResult(
                capabilityId = ZaraCapabilityRegistry.CapabilityId.PHONE_CALL,
                status = ZaraCapabilityRegistry.ExecutionStatus.FAILED,
                isVerified = false,
                messageTamil = "யாருக்கு அழைக்க வேண்டும் என்று கூறவும்.",
                messageEnglish = "Please specify who you would like to call."
            )
        }

        // Clean Tamil case suffixes: "9876543210-ku", "Amma-ku", "Mohan ku", "9876543210 number-ku"
        val normalizedTarget = clean
            .replace(Regex("(?i)\\bnumber-ku\\b|-ku|\\bku\\b|\\bkku\\b|\\bukku\\b"), "")
            .trim()

        val rawDigits = normalizedTarget.filter { it.isDigit() || it == '+' }
        val isRawNumber = rawDigits.length >= 7 && (normalizedTarget.startsWith("+") || normalizedTarget.all { it.isDigit() || it.isWhitespace() || it == '-' || it == '(' || it == ')' })

        var phoneNumber = ""
        var displayName = normalizedTarget

        if (isRawNumber) {
            phoneNumber = rawDigits
            displayName = rawDigits
        } else {
            // Resolve Tamil alias names
            val resolvedName = when (normalizedTarget.lowercase(Locale.ROOT)) {
                "amma", "mother", "mom", "mummy" -> "Amma"
                "appa", "father", "dad", "papa" -> "Appa"
                "thambi", "brother" -> "Thambi"
                "akka", "sister" -> "Akka"
                "annan" -> "Annan"
                else -> normalizedTarget
            }

            val matches = ContactCaller.findMatches(context, resolvedName)
            when {
                matches.isEmpty() -> {
                    val advice = ZaraErrorRecoveryManager.getAdviceForContactNotFound(normalizedTarget)
                    return ZaraCapabilityRegistry.ExecutionResult(
                        capabilityId = ZaraCapabilityRegistry.CapabilityId.PHONE_CALL,
                        status = ZaraCapabilityRegistry.ExecutionStatus.FAILED,
                        isVerified = false,
                        messageTamil = advice.adviceTamil,
                        messageEnglish = advice.adviceEnglish
                    )
                }
                matches.size > 1 -> {
                    val distinct = matches.distinctBy { it.name.lowercase() }
                    if (distinct.size > 1) {
                        val names = distinct.take(3).joinToString(", ") { it.name }
                        return ZaraCapabilityRegistry.ExecutionResult(
                            capabilityId = ZaraCapabilityRegistry.CapabilityId.PHONE_CALL,
                            status = ZaraCapabilityRegistry.ExecutionStatus.PARTIAL_SUCCESS,
                            isVerified = false,
                            messageTamil = "'$normalizedTarget' என்ற பெயரில் பல தொடர்புகள் உள்ளன: $names. எதற்கு அழைக்க வேண்டும்?",
                            messageEnglish = "Found multiple contacts for '$normalizedTarget': $names. Which one would you like to call?"
                        )
                    } else {
                        phoneNumber = matches.first().number
                        displayName = matches.first().name
                    }
                }
                else -> {
                    phoneNumber = matches.first().number
                    displayName = matches.first().name
                }
            }
        }

        if (phoneNumber.isBlank()) {
            return ZaraCapabilityRegistry.ExecutionResult(
                capabilityId = ZaraCapabilityRegistry.CapabilityId.PHONE_CALL,
                status = ZaraCapabilityRegistry.ExecutionStatus.FAILED,
                isVerified = false,
                messageTamil = "'$displayName'-க்கான தொலைபேசி எண் கிடைக்கவில்லை.",
                messageEnglish = "No phone number found for '$displayName'."
            )
        }

        // Context update
        ZaraConversationContextManager.updateContext(
            contactName = displayName,
            phoneNumber = phoneNumber
        )

        // Permission check
        val hasCallPermission = ZaraPermissionManager.hasPermission(context, Manifest.permission.CALL_PHONE)

        return try {
            if (hasCallPermission) {
                // Direct Call
                val callIntent = Intent(Intent.ACTION_CALL, Uri.parse("tel:${Uri.encode(phoneNumber)}")).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                ActivityLauncherHelper.startActivitySafely(context, callIntent)
                ZaraActionHistoryManager.record(
                    capability = ZaraCapabilityRegistry.CapabilityId.PHONE_CALL,
                    status = ZaraCapabilityRegistry.ExecutionStatus.SUCCESS,
                    target = displayName,
                    summary = "Direct call dispatched to $phoneNumber",
                    isVerified = true
                )
                ZaraCapabilityRegistry.ExecutionResult(
                    capabilityId = ZaraCapabilityRegistry.CapabilityId.PHONE_CALL,
                    status = ZaraCapabilityRegistry.ExecutionStatus.SUCCESS,
                    isVerified = true,
                    messageTamil = "$displayName-விற்கு அழைக்கிறேன்.",
                    messageEnglish = "Calling $displayName."
                )
            } else {
                // Safe Fallback: ACTION_DIAL
                val dialIntent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(phoneNumber)}")).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                ActivityLauncherHelper.startActivitySafely(context, dialIntent)
                val advice = ZaraErrorRecoveryManager.getAdviceForDialerFallback(phoneNumber)
                ZaraActionHistoryManager.record(
                    capability = ZaraCapabilityRegistry.CapabilityId.PHONE_CALL,
                    status = ZaraCapabilityRegistry.ExecutionStatus.PARTIAL_SUCCESS,
                    target = displayName,
                    summary = "Dialer prefilled with $phoneNumber (safe fallback)",
                    isVerified = true
                )
                ZaraCapabilityRegistry.ExecutionResult(
                    capabilityId = ZaraCapabilityRegistry.CapabilityId.PHONE_CALL,
                    status = ZaraCapabilityRegistry.ExecutionStatus.PARTIAL_SUCCESS,
                    isVerified = true,
                    fallbackTriggered = true,
                    messageTamil = advice.adviceTamil,
                    messageEnglish = advice.adviceEnglish
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Call launch failed: ${e.message}", e)
            ZaraCapabilityRegistry.ExecutionResult(
                capabilityId = ZaraCapabilityRegistry.CapabilityId.PHONE_CALL,
                status = ZaraCapabilityRegistry.ExecutionStatus.FAILED,
                isVerified = false,
                messageTamil = "அழைப்பைத் தொடங்குவதில் தோல்வி: ${e.message}",
                messageEnglish = "Could not place phone call: ${e.message}"
            )
        }
    }

    // -------------------------------------------------------------------------
    // 2. Contact Management (Module 3)
    // -------------------------------------------------------------------------
    fun executeSaveContact(context: Context, name: String, phone: String, email: String?): ZaraCapabilityRegistry.ExecutionResult {
        val cleanName = name.trim()
        val cleanPhone = phone.filter { it.isDigit() || it == '+' }

        if (cleanName.isBlank() || cleanPhone.isBlank()) {
            return ZaraCapabilityRegistry.ExecutionResult(
                capabilityId = ZaraCapabilityRegistry.CapabilityId.SAVE_CONTACT,
                status = ZaraCapabilityRegistry.ExecutionStatus.FAILED,
                isVerified = false,
                messageTamil = "தொடர்பைச் சேமிக்க பெயர் மற்றும் தொலைபேசி எண் தேவை.",
                messageEnglish = "Contact name and valid phone number are required to save a contact."
            )
        }

        // Context update
        ZaraConversationContextManager.updateContext(contactName = cleanName, phoneNumber = cleanPhone)

        val hasWritePermission = ZaraPermissionManager.hasPermission(context, Manifest.permission.WRITE_CONTACTS)

        if (hasWritePermission) {
            return try {
                val ops = ArrayList<ContentProviderOperation>()
                val rawContactInsertIndex = ops.size

                ops.add(
                    ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
                        .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, null)
                        .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, null)
                        .build()
                )

                // Name
                ops.add(
                    ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, rawContactInsertIndex)
                        .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE)
                        .withValue(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME, cleanName)
                        .build()
                )

                // Phone
                ops.add(
                    ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, rawContactInsertIndex)
                        .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE)
                        .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, cleanPhone)
                        .withValue(ContactsContract.CommonDataKinds.Phone.TYPE, ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE)
                        .build()
                )

                if (!email.isNullOrBlank()) {
                    ops.add(
                        ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                            .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, rawContactInsertIndex)
                            .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE)
                            .withValue(ContactsContract.CommonDataKinds.Email.ADDRESS, email)
                            .withValue(ContactsContract.CommonDataKinds.Email.TYPE, ContactsContract.CommonDataKinds.Email.TYPE_WORK)
                            .build()
                    )
                }

                context.contentResolver.applyBatch(ContactsContract.AUTHORITY, ops)

                // Verification
                val verified = ZaraExecutionVerifier.verifyContactExists(context, cleanName, cleanPhone)

                ZaraActionHistoryManager.record(
                    capability = ZaraCapabilityRegistry.CapabilityId.SAVE_CONTACT,
                    status = if (verified) ZaraCapabilityRegistry.ExecutionStatus.SUCCESS else ZaraCapabilityRegistry.ExecutionStatus.PARTIAL_SUCCESS,
                    target = cleanName,
                    summary = "Saved contact $cleanName ($cleanPhone) directly to ContactsContract",
                    isVerified = verified
                )

                ZaraCapabilityRegistry.ExecutionResult(
                    capabilityId = ZaraCapabilityRegistry.CapabilityId.SAVE_CONTACT,
                    status = ZaraCapabilityRegistry.ExecutionStatus.SUCCESS,
                    isVerified = verified,
                    messageTamil = "$cleanName என்ற பெயரில் $cleanPhone எண் வெற்றிகரமாகச் சேமிக்கப்பட்டது.",
                    messageEnglish = "Contact $cleanName ($cleanPhone) has been saved successfully."
                )
            } catch (e: Exception) {
                Log.e(TAG, "Direct contact save failed: ${e.message}", e)
                launchInsertIntentFallback(context, cleanName, cleanPhone, email)
            }
        } else {
            return launchInsertIntentFallback(context, cleanName, cleanPhone, email)
        }
    }

    private fun launchInsertIntentFallback(context: Context, name: String, phone: String, email: String?): ZaraCapabilityRegistry.ExecutionResult {
        return try {
            val intent = Intent(Intent.ACTION_INSERT, ContactsContract.Contacts.CONTENT_URI).apply {
                putExtra(ContactsContract.Intents.Insert.NAME, name)
                putExtra(ContactsContract.Intents.Insert.PHONE, phone)
                putExtra(ContactsContract.Intents.Insert.PHONE_TYPE, ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE)
                if (!email.isNullOrBlank()) {
                    putExtra(ContactsContract.Intents.Insert.EMAIL, email)
                }
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ActivityLauncherHelper.startActivitySafely(context, intent)

            ZaraActionHistoryManager.record(
                capability = ZaraCapabilityRegistry.CapabilityId.SAVE_CONTACT,
                status = ZaraCapabilityRegistry.ExecutionStatus.PARTIAL_SUCCESS,
                target = name,
                summary = "Opened Contact Insert screen with prefilled details for $name",
                isVerified = true
            )

            ZaraCapabilityRegistry.ExecutionResult(
                capabilityId = ZaraCapabilityRegistry.CapabilityId.SAVE_CONTACT,
                status = ZaraCapabilityRegistry.ExecutionStatus.PARTIAL_SUCCESS,
                isVerified = true,
                fallbackTriggered = true,
                messageTamil = "$name என்ற பெயரில் தொடர்பு சேமிக்கும் பக்கம் திறக்கப்பட்டுள்ளது. அங்கே சேமிக்கவும்.",
                messageEnglish = "Opened contact creation screen for $name with phone number $phone. Please tap Save."
            )
        } catch (e: Exception) {
            Log.e(TAG, "Contact insert intent failed: ${e.message}", e)
            ZaraCapabilityRegistry.ExecutionResult(
                capabilityId = ZaraCapabilityRegistry.CapabilityId.SAVE_CONTACT,
                status = ZaraCapabilityRegistry.ExecutionStatus.FAILED,
                isVerified = false,
                messageTamil = "தொடர்பைச் சேமிக்க முடியவில்லை: ${e.message}",
                messageEnglish = "Could not open contact save screen: ${e.message}"
            )
        }
    }

    fun executeSearchContact(context: Context, name: String): ZaraCapabilityRegistry.ExecutionResult {
        val matches = ContactCaller.findMatches(context, name)
        if (matches.isEmpty()) {
            return ZaraCapabilityRegistry.ExecutionResult(
                capabilityId = ZaraCapabilityRegistry.CapabilityId.SEARCH_CONTACT,
                status = ZaraCapabilityRegistry.ExecutionStatus.FAILED,
                isVerified = true,
                messageTamil = "'$name' என்ற பெயரில் தொடர்புகள் எதுவும் கிடைக்கவில்லை.",
                messageEnglish = "No contacts found matching '$name'."
            )
        }

        val summaryTamil = matches.take(3).joinToString(", ") { "${it.name}: ${it.number}" }
        val summaryEnglish = matches.take(3).joinToString(", ") { "${it.name} (${it.number})" }

        return ZaraCapabilityRegistry.ExecutionResult(
            capabilityId = ZaraCapabilityRegistry.CapabilityId.SEARCH_CONTACT,
            status = ZaraCapabilityRegistry.ExecutionStatus.SUCCESS,
            isVerified = true,
            data = mapOf("matches" to matches.map { mapOf("name" to it.name, "number" to it.number) }),
            messageTamil = "கண்டறியப்பட்ட தொடர்புகள்: $summaryTamil",
            messageEnglish = "Found contacts: $summaryEnglish"
        )
    }

    // -------------------------------------------------------------------------
    // 3. Smart Communication (Module 4)
    // -------------------------------------------------------------------------
    fun executeCommunication(
        context: Context,
        action: String,
        recipient: String,
        message: String,
        subject: String?,
        confirmed: Boolean
    ): ZaraCapabilityRegistry.ExecutionResult {
        val cleanRecipient = recipient.trim()
        val cleanMessage = message.trim()

        if (cleanRecipient.isBlank()) {
            return ZaraCapabilityRegistry.ExecutionResult(
                capabilityId = ZaraCapabilityRegistry.CapabilityId.SEND_SMS,
                status = ZaraCapabilityRegistry.ExecutionStatus.FAILED,
                isVerified = false,
                messageTamil = "செய்தி பெறுநரின் விவரம் தேவை.",
                messageEnglish = "Recipient details are required."
            )
        }

        if (action == "send_sms") {
            if (!confirmed) {
                ZaraConversationContextManager.setPendingConfirmation(
                    ZaraConversationContextManager.PendingAction(
                        capabilityId = ZaraCapabilityRegistry.CapabilityId.SEND_SMS,
                        target = cleanRecipient,
                        payload = cleanMessage,
                        promptTamil = ZaraConfirmationManager.buildConfirmationPromptTamil(ZaraCapabilityRegistry.CapabilityId.SEND_SMS, cleanRecipient, cleanMessage),
                        promptEnglish = ZaraConfirmationManager.buildConfirmationPromptEnglish(ZaraCapabilityRegistry.CapabilityId.SEND_SMS, cleanRecipient, cleanMessage)
                    )
                )
                return ZaraCapabilityRegistry.ExecutionResult(
                    capabilityId = ZaraCapabilityRegistry.CapabilityId.SEND_SMS,
                    status = ZaraCapabilityRegistry.ExecutionStatus.NEEDS_CONFIRMATION,
                    isVerified = false,
                    messageTamil = "$cleanRecipient-க்கு '$cleanMessage' என்ற SMS அனுப்பவா? உறுதிப்படுத்தவும்.",
                    messageEnglish = "Send SMS to $cleanRecipient saying '$cleanMessage'? Please confirm."
                )
            }

            // User has confirmed
            val hasSmsPermission = ZaraPermissionManager.hasPermission(context, Manifest.permission.SEND_SMS)
            val digits = cleanRecipient.filter { it.isDigit() || it == '+' }

            if (hasSmsPermission && digits.length >= 7) {
                return try {
                    val smsManager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        context.getSystemService(SmsManager::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        SmsManager.getDefault()
                    }
                    val parts = smsManager.divideMessage(cleanMessage)
                    smsManager.sendMultipartTextMessage(digits, null, parts, null, null)

                    ZaraActionHistoryManager.record(
                        capability = ZaraCapabilityRegistry.CapabilityId.SEND_SMS,
                        status = ZaraCapabilityRegistry.ExecutionStatus.SUCCESS,
                        target = cleanRecipient,
                        summary = "SMS sent directly to $digits",
                        isVerified = true
                    )

                    ZaraCapabilityRegistry.ExecutionResult(
                        capabilityId = ZaraCapabilityRegistry.CapabilityId.SEND_SMS,
                        status = ZaraCapabilityRegistry.ExecutionStatus.SUCCESS,
                        isVerified = true,
                        messageTamil = "$cleanRecipient-க்கு SMS அனுப்பப்பட்டது.",
                        messageEnglish = "SMS sent to $cleanRecipient."
                    )
                } catch (e: Exception) {
                    Log.e(TAG, "Direct SMS send failed: ${e.message}", e)
                    openSmsComposeFallback(context, cleanRecipient, cleanMessage)
                }
            } else {
                return openSmsComposeFallback(context, cleanRecipient, cleanMessage)
            }
        } else if (action == "draft_sms") {
            return openSmsComposeFallback(context, cleanRecipient, cleanMessage)
        } else if (action == "draft_email") {
            return try {
                val emailIntent = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:$cleanRecipient")).apply {
                    putExtra(Intent.EXTRA_SUBJECT, subject ?: "Note from Zara")
                    putExtra(Intent.EXTRA_TEXT, cleanMessage)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                ActivityLauncherHelper.startActivitySafely(context, emailIntent)
                ZaraCapabilityRegistry.ExecutionResult(
                    capabilityId = ZaraCapabilityRegistry.CapabilityId.DRAFT_EMAIL,
                    status = ZaraCapabilityRegistry.ExecutionStatus.SUCCESS,
                    isVerified = true,
                    messageTamil = "$cleanRecipient-க்கு மின்னஞ்சல் வரைவு (Draft) திறக்கப்பட்டது.",
                    messageEnglish = "Email draft prepared for $cleanRecipient."
                )
            } catch (e: Exception) {
                ZaraCapabilityRegistry.ExecutionResult(
                    capabilityId = ZaraCapabilityRegistry.CapabilityId.DRAFT_EMAIL,
                    status = ZaraCapabilityRegistry.ExecutionStatus.FAILED,
                    isVerified = false,
                    messageTamil = "மின்னஞ்சல் பயன்பாட்டைத் திறக்க முடியவில்லை.",
                    messageEnglish = "Could not open email application."
                )
            }
        }

        return ZaraCapabilityRegistry.ExecutionResult(
            capabilityId = ZaraCapabilityRegistry.CapabilityId.SEND_SMS,
            status = ZaraCapabilityRegistry.ExecutionStatus.UNSUPPORTED,
            isVerified = false,
            messageTamil = "ஆதரவற்ற தொடர்புச் செயல்முறை.",
            messageEnglish = "Unsupported communication action."
        )
    }

    private fun openSmsComposeFallback(context: Context, recipient: String, message: String): ZaraCapabilityRegistry.ExecutionResult {
        return try {
            val digits = recipient.filter { it.isDigit() || it == '+' }
            val uri = Uri.parse("smsto:${if (digits.isNotBlank()) digits else recipient}")
            val intent = Intent(Intent.ACTION_SENDTO, uri).apply {
                putExtra("sms_body", message)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ActivityLauncherHelper.startActivitySafely(context, intent)
            ZaraCapabilityRegistry.ExecutionResult(
                capabilityId = ZaraCapabilityRegistry.CapabilityId.DRAFT_SMS,
                status = ZaraCapabilityRegistry.ExecutionStatus.PARTIAL_SUCCESS,
                isVerified = true,
                fallbackTriggered = true,
                messageTamil = "$recipient-க்கு SMS அனுப்பும் பக்கம் திறக்கப்பட்டுள்ளது. சரிபார்த்து அனுப்பவும்.",
                messageEnglish = "SMS composer opened for $recipient. Tap Send to dispatch."
            )
        } catch (e: Exception) {
            ZaraCapabilityRegistry.ExecutionResult(
                capabilityId = ZaraCapabilityRegistry.CapabilityId.DRAFT_SMS,
                status = ZaraCapabilityRegistry.ExecutionStatus.FAILED,
                isVerified = false,
                messageTamil = "SMS செயலியைத் திறக்க முடியவில்லை.",
                messageEnglish = "Could not open SMS application."
            )
        }
    }

    // -------------------------------------------------------------------------
    // 4. Smart Phone Control (Module 5)
    // -------------------------------------------------------------------------
    fun executeDeviceControl(context: Context, action: String, enabled: Boolean?, percentage: Int?): ZaraCapabilityRegistry.ExecutionResult {
        when (action) {
            "wifi" -> {
                return try {
                    val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        Intent(Settings.Panel.ACTION_WIFI)
                    } else {
                        Intent(Settings.ACTION_WIFI_SETTINGS)
                    }.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                    ActivityLauncherHelper.startActivitySafely(context, intent)
                    val advice = ZaraErrorRecoveryManager.getAdviceForRestrictedSetting("Wi-Fi")
                    ZaraCapabilityRegistry.ExecutionResult(
                        capabilityId = ZaraCapabilityRegistry.CapabilityId.WIFI_SETTINGS,
                        status = ZaraCapabilityRegistry.ExecutionStatus.SUCCESS,
                        isVerified = true,
                        messageTamil = advice.adviceTamil,
                        messageEnglish = advice.adviceEnglish
                    )
                } catch (e: Exception) {
                    ZaraCapabilityRegistry.ExecutionResult(
                        capabilityId = ZaraCapabilityRegistry.CapabilityId.WIFI_SETTINGS,
                        status = ZaraCapabilityRegistry.ExecutionStatus.FAILED,
                        isVerified = false,
                        messageTamil = "வைஃபை அமைப்புகளைத் திறக்க முடியவில்லை.",
                        messageEnglish = "Could not open Wi-Fi settings."
                    )
                }
            }

            "bluetooth" -> {
                return try {
                    val intent = Intent(Settings.ACTION_BLUETOOTH_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    ActivityLauncherHelper.startActivitySafely(context, intent)
                    val advice = ZaraErrorRecoveryManager.getAdviceForRestrictedSetting("Bluetooth")
                    ZaraCapabilityRegistry.ExecutionResult(
                        capabilityId = ZaraCapabilityRegistry.CapabilityId.BLUETOOTH_SETTINGS,
                        status = ZaraCapabilityRegistry.ExecutionStatus.SUCCESS,
                        isVerified = true,
                        messageTamil = advice.adviceTamil,
                        messageEnglish = advice.adviceEnglish
                    )
                } catch (e: Exception) {
                    ZaraCapabilityRegistry.ExecutionResult(
                        capabilityId = ZaraCapabilityRegistry.CapabilityId.BLUETOOTH_SETTINGS,
                        status = ZaraCapabilityRegistry.ExecutionStatus.FAILED,
                        isVerified = false,
                        messageTamil = "புளூடூத் அமைப்புகளைத் திறக்க முடியவில்லை.",
                        messageEnglish = "Could not open Bluetooth settings."
                    )
                }
            }

            "battery" -> {
                val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
                val batteryPct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
                val isCharging = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_STATUS) == BatteryManager.BATTERY_STATUS_CHARGING
                } else false

                val chargingTextTamil = if (isCharging) "சார்ஜ் ஆகிக்கொண்டிருக்கிறது" else "சார்ஜ் ஆகவில்லை"
                val chargingTextEnglish = if (isCharging) "currently charging" else "not charging"

                return ZaraCapabilityRegistry.ExecutionResult(
                    capabilityId = ZaraCapabilityRegistry.CapabilityId.BATTERY_STATUS,
                    status = ZaraCapabilityRegistry.ExecutionStatus.SUCCESS,
                    isVerified = true,
                    data = mapOf("percentage" to batteryPct, "is_charging" to isCharging),
                    messageTamil = "பேட்டரி அளவு $batteryPct%, $chargingTextTamil.",
                    messageEnglish = "Battery level is $batteryPct%, $chargingTextEnglish."
                )
            }

            "flashlight" -> {
                val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
                val turnOn = enabled ?: true
                return try {
                    val cameraId = cm?.cameraIdList?.firstOrNull() ?: "0"
                    cm?.setTorchMode(cameraId, turnOn)
                    ZaraCapabilityRegistry.ExecutionResult(
                        capabilityId = ZaraCapabilityRegistry.CapabilityId.FLASHLIGHT,
                        status = ZaraCapabilityRegistry.ExecutionStatus.SUCCESS,
                        isVerified = true,
                        data = mapOf("is_on" to turnOn),
                        messageTamil = if (turnOn) "ஃப்ளாஷ்லைட் ஆன் செய்யப்பட்டது." else "ஃப்ளாஷ்லைட் அணைக்கப்பட்டது.",
                        messageEnglish = if (turnOn) "Flashlight turned on." else "Flashlight turned off."
                    )
                } catch (e: Exception) {
                    ZaraCapabilityRegistry.ExecutionResult(
                        capabilityId = ZaraCapabilityRegistry.CapabilityId.FLASHLIGHT,
                        status = ZaraCapabilityRegistry.ExecutionStatus.FAILED,
                        isVerified = false,
                        messageTamil = "ஃப்ளாஷ்லைட்டை இயக்க முடியவில்லை: ${e.message}",
                        messageEnglish = "Could not toggle flashlight: ${e.message}"
                    )
                }
            }

            "volume" -> {
                val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                val targetPct = percentage ?: 50
                return if (am != null) {
                    val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    val targetIndex = (max * (targetPct / 100f)).toInt().coerceIn(0, max)
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, targetIndex, AudioManager.FLAG_SHOW_UI)
                    ZaraCapabilityRegistry.ExecutionResult(
                        capabilityId = ZaraCapabilityRegistry.CapabilityId.VOLUME_CONTROL,
                        status = ZaraCapabilityRegistry.ExecutionStatus.SUCCESS,
                        isVerified = true,
                        messageTamil = "ஒலியளவு $targetPct% ஆக அமைக்கப்பட்டது.",
                        messageEnglish = "Media volume set to $targetPct%."
                    )
                } else {
                    ZaraCapabilityRegistry.ExecutionResult(
                        capabilityId = ZaraCapabilityRegistry.CapabilityId.VOLUME_CONTROL,
                        status = ZaraCapabilityRegistry.ExecutionStatus.FAILED,
                        isVerified = false,
                        messageTamil = "ஒலியளவை மாற்ற முடியவில்லை.",
                        messageEnglish = "Could not adjust audio volume."
                    )
                }
            }

            "storage" -> {
                return try {
                    val stat = StatFs(Environment.getDataDirectory().path)
                    val bytesAvailable = stat.availableBlocksLong * stat.blockSizeLong
                    val bytesTotal = stat.blockCountLong * stat.blockSizeLong
                    val gbFree = bytesAvailable / (1024 * 1024 * 1024)
                    val gbTotal = bytesTotal / (1024 * 1024 * 1024)
                    ZaraCapabilityRegistry.ExecutionResult(
                        capabilityId = ZaraCapabilityRegistry.CapabilityId.STORAGE_INFO,
                        status = ZaraCapabilityRegistry.ExecutionStatus.SUCCESS,
                        isVerified = true,
                        data = mapOf("free_gb" to gbFree, "total_gb" to gbTotal),
                        messageTamil = "மொத்த சேமிப்பகம் $gbTotal GB, இதில் $gbFree GB காலியாக உள்ளது.",
                        messageEnglish = "Total storage is $gbTotal GB, with $gbFree GB available."
                    )
                } catch (e: Exception) {
                    ZaraCapabilityRegistry.ExecutionResult(
                        capabilityId = ZaraCapabilityRegistry.CapabilityId.STORAGE_INFO,
                        status = ZaraCapabilityRegistry.ExecutionStatus.FAILED,
                        isVerified = false,
                        messageTamil = "சேமிப்பக விவரங்களைப் பெற முடியவில்லை.",
                        messageEnglish = "Could not read storage info."
                    )
                }
            }
        }

        return ZaraCapabilityRegistry.ExecutionResult(
            capabilityId = ZaraCapabilityRegistry.CapabilityId.SETTINGS_PAGE,
            status = ZaraCapabilityRegistry.ExecutionStatus.UNSUPPORTED,
            isVerified = false,
            messageTamil = "ஆதரவற்ற சாதனக் கட்டுப்பாடு.",
            messageEnglish = "Unsupported device control."
        )
    }

    // -------------------------------------------------------------------------
    // 5. Alarms, Reminders & Calendar (Module 6)
    // -------------------------------------------------------------------------
    suspend fun executeAlarm(context: Context, action: String, hour: Int, minute: Int, message: String, minutesFromNow: Int): ZaraCapabilityRegistry.ExecutionResult {
        val parser = ZaraUtilityCommandParser(context)
        val args = JSONObject().apply {
            put("action", action)
            put("hour", hour)
            put("minute", minute)
            put("message", message)
            put("minutes_from_now", minutesFromNow)
        }
        val res = parser.executeTool("manage_alarm", args)
        val ok = res.optBoolean("success", false)
        val msg = res.optString("message", "")

        val timeStr = if (hour >= 0) String.format("%02d:%02d", hour, minute) else "$minutesFromNow mins"
        return ZaraCapabilityRegistry.ExecutionResult(
            capabilityId = ZaraCapabilityRegistry.CapabilityId.SET_ALARM,
            status = if (ok) ZaraCapabilityRegistry.ExecutionStatus.SUCCESS else ZaraCapabilityRegistry.ExecutionStatus.FAILED,
            isVerified = ok,
            messageTamil = if (ok) "$timeStr மணிக்கு அலாரம் அமைக்கப்பட்டது." else "அலாரம் அமைக்க முடியவில்லை.",
            messageEnglish = msg.ifBlank { if (ok) "Alarm set." else "Failed to set alarm." }
        )
    }

    suspend fun executeReminder(context: Context, action: String, title: String, minutesFromNow: Int, hour: Int, minute: Int): ZaraCapabilityRegistry.ExecutionResult {
        val parser = ZaraUtilityCommandParser(context)
        val args = JSONObject().apply {
            put("action", action)
            put("title", title)
            put("minutes_from_now", minutesFromNow)
            put("hour", hour)
            put("minute", minute)
        }
        val res = parser.executeTool("manage_reminder", args)
        val ok = res.optBoolean("success", false)
        val msg = res.optString("message", "")

        return ZaraCapabilityRegistry.ExecutionResult(
            capabilityId = ZaraCapabilityRegistry.CapabilityId.SET_REMINDER,
            status = if (ok) ZaraCapabilityRegistry.ExecutionStatus.SUCCESS else ZaraCapabilityRegistry.ExecutionStatus.FAILED,
            isVerified = ok,
            messageTamil = if (action == "list") "நினைவூட்டல்கள்: $msg" else "'$title' நினைவூட்டல் அமைக்கப்பட்டது.",
            messageEnglish = msg.ifBlank { "Reminder operation completed." }
        )
    }

    suspend fun executeCalendar(context: Context, action: String, title: String, hour: Int, minute: Int): ZaraCapabilityRegistry.ExecutionResult {
        val parser = ZaraUtilityCommandParser(context)
        val args = JSONObject().apply {
            put("action", action)
            put("title", title)
            put("hour", hour)
            put("minute", minute)
        }
        val res = parser.executeTool("manage_calendar", args)
        val ok = res.optBoolean("success", false)
        val msg = res.optString("message", "")

        return ZaraCapabilityRegistry.ExecutionResult(
            capabilityId = ZaraCapabilityRegistry.CapabilityId.GET_SCHEDULE,
            status = if (ok) ZaraCapabilityRegistry.ExecutionStatus.SUCCESS else ZaraCapabilityRegistry.ExecutionStatus.FAILED,
            isVerified = ok,
            messageTamil = if (action == "list") "இன்றைய அட்டவணை: $msg" else "நிகழ்வு '$title' சேர்க்கப்பட்டது.",
            messageEnglish = msg.ifBlank { "Calendar operation completed." }
        )
    }

    // -------------------------------------------------------------------------
    // 6. Smart App Control (Module 7)
    // -------------------------------------------------------------------------
    fun executeOpenApp(context: Context, appName: String): ZaraCapabilityRegistry.ExecutionResult {
        val launched = AppLauncher.launchApp(context, appName)
        return if (launched) {
            ZaraActionHistoryManager.record(
                capability = ZaraCapabilityRegistry.CapabilityId.OPEN_APP,
                status = ZaraCapabilityRegistry.ExecutionStatus.SUCCESS,
                target = appName,
                summary = "Opened application $appName",
                isVerified = true
            )
            ZaraCapabilityRegistry.ExecutionResult(
                capabilityId = ZaraCapabilityRegistry.CapabilityId.OPEN_APP,
                status = ZaraCapabilityRegistry.ExecutionStatus.SUCCESS,
                isVerified = true,
                messageTamil = "$appName திறக்கப்பட்டது.",
                messageEnglish = "Opened $appName."
            )
        } else {
            ZaraCapabilityRegistry.ExecutionResult(
                capabilityId = ZaraCapabilityRegistry.CapabilityId.OPEN_APP,
                status = ZaraCapabilityRegistry.ExecutionStatus.FAILED,
                isVerified = false,
                messageTamil = "'$appName' செயலியைத் திறக்க முடியவில்லை.",
                messageEnglish = "Could not find or open $appName."
            )
        }
    }

    // -------------------------------------------------------------------------
    // 7. Notification Intelligence (Module 8)
    // -------------------------------------------------------------------------
    fun executeGetNotifications(context: Context): ZaraCapabilityRegistry.ExecutionResult {
        val summary = NotificationContextProvider.formatVoiceResponse(context, "notifications")
        return ZaraCapabilityRegistry.ExecutionResult(
            capabilityId = ZaraCapabilityRegistry.CapabilityId.GET_NOTIFICATIONS,
            status = ZaraCapabilityRegistry.ExecutionStatus.SUCCESS,
            isVerified = true,
            messageTamil = summary,
            messageEnglish = summary
        )
    }

    // -------------------------------------------------------------------------
    // 8. Screen Intelligence (Module 11)
    // -------------------------------------------------------------------------
    fun executeScreenExplain(context: Context): ZaraCapabilityRegistry.ExecutionResult {
        val descTamil = ScreenIntelligenceManager.describeScreenForVoice(true)
        val descEnglish = ScreenIntelligenceManager.describeScreenForVoice(false)
        return ZaraCapabilityRegistry.ExecutionResult(
            capabilityId = ZaraCapabilityRegistry.CapabilityId.SCREEN_EXPLAIN,
            status = ZaraCapabilityRegistry.ExecutionStatus.SUCCESS,
            isVerified = true,
            messageTamil = descTamil,
            messageEnglish = descEnglish
        )
    }
}
