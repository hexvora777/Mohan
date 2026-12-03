package com.aura.aura_ui.contacts

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.util.Log
import androidx.core.content.ContextCompat
import com.aura.aura_ui.data.database.dao.AuraContactDao
import com.aura.aura_ui.data.database.dao.SttCorrectionDao
import com.aura.aura_ui.data.database.entities.AuraContactEntity
import com.aura.aura_ui.data.database.entities.SttCorrectionEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Manages contact sync from the device ContactsContract into the local Room DB.
 *
 * Responsibilities:
 *  1. Permission check — on denial emits [HITLSignal.PermissionRequired] to [HITLBroker]
 *  2. Bulk sync — reads all device contacts, computes phonetic keys, upserts to DB
 *  3. Change observer — re-syncs when ContactsContract notifies of changes
 *  4. Learning loop — [recordCorrection] tracks user disambiguation choices;
 *     when a (sttHeard, contactId) pair reaches [SttCorrectionEntity.ALIAS_THRESHOLD]
 *     confirmations, the STT spelling is promoted to that contact's aliases list
 *
 * Contact data NEVER leaves the device.
 */
@Singleton
class ContactSyncService @Inject constructor(
    private val contactDao: AuraContactDao,
    private val correctionDao: SttCorrectionDao,
    private val resolver: ContactResolver
) {
    companion object {
        private const val TAG = "ContactSyncService"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var observer: ContentObserver? = null

    // ─────────────────────────────────────────────────────────────────────────
    // Permission + sync entry point
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Call this from a coroutine context (e.g. from onStart in MainActivity).
     * Checks READ_CONTACTS permission; if denied, emits a HITL signal so the
     * broker can show a Settings deeplink. If granted, runs a full sync and
     * registers the ContentObserver for future changes.
     */
    suspend fun syncWithPermissionCheck(context: Context) {
        if (!hasContactsPermission(context)) {
            Log.w(TAG, "READ_CONTACTS not granted — emitting HITL signal")
            HITLBroker.emit(
                HITLSignal.PermissionRequired(
                    permissionName = Manifest.permission.READ_CONTACTS,
                    rationale = "Zara AI needs access to your contacts to resolve names " +
                            "from voice commands. Your contact data never leaves your device.",
                    onOpenSettings = {
                        // Caller is responsible for launching the Settings intent
                        Log.i(TAG, "User chose to open Settings for READ_CONTACTS")
                    },
                    onCancelled = {
                        Log.i(TAG, "User declined READ_CONTACTS — contact commands degraded")
                    }
                )
            )
            return
        }

        syncIfPermitted(context)
    }

    /**
     * Silent sync + live [ContentObserver] registration when `READ_CONTACTS` is already granted.
     * Safe to invoke from bridges or resume hooks without emitting permission UI prompts.
     */
    suspend fun syncIfPermitted(context: Context) {
        if (!hasContactsPermission(context)) return
        syncContacts(context)
        registerObserver(context)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Sync
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Reads all contacts from ContactsContract, computes phonetic keys, upserts
     * into [AuraContactDao]. Runs on the calling coroutine (already on IO).
     */
    suspend fun syncContacts(context: Context) {
        if (!hasContactsPermission(context)) return

        Log.i(TAG, "Starting contact sync…")
        val existingAliasesById = runCatching {
            contactDao.getAllContacts().associate { it.contactId to it.aliases }
        }.getOrDefault(emptyMap())
        val deviceContacts = readDeviceContacts(context, existingAliasesById)
        Log.i(TAG, "Read ${deviceContacts.size} contacts from device")

        contactDao.insertAll(deviceContacts)

        // Remove contacts that no longer exist on the device
        val activeIds = deviceContacts.map { it.contactId }
        if (activeIds.isNotEmpty()) {
            contactDao.deleteStale(activeIds)
        }

        Log.i(TAG, "Sync complete — ${deviceContacts.size} contacts in DB")
    }

    private fun readDeviceContacts(
        context: Context,
        existingAliasesById: Map<String, String> = emptyMap(),
    ): List<AuraContactEntity> {
        val contactMap = mutableMapOf<String, MutableAuraContact>()

        // Query phone numbers grouped by contactId
        val phoneProjection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.PHOTO_URI
        )

        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            phoneProjection,
            null, null,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC"
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.CONTACT_ID)
            val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
            val numberIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
            val photoIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.PHOTO_URI)

            while (cursor.moveToNext()) {
                val id = cursor.getString(idIdx) ?: continue
                val name = cursor.getString(nameIdx) ?: continue
                val number = cursor.getString(numberIdx) ?: continue
                val photo = cursor.getString(photoIdx)

                contactMap.getOrPut(id) {
                    MutableAuraContact(id, name, photo)
                }.phones.add(number)
            }
        }

        // Query email addresses
        val emailProjection = arrayOf(
            ContactsContract.CommonDataKinds.Email.CONTACT_ID,
            ContactsContract.CommonDataKinds.Email.ADDRESS
        )
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Email.CONTENT_URI,
            emailProjection,
            null, null, null
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Email.CONTACT_ID)
            val emailIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Email.ADDRESS)
            while (cursor.moveToNext()) {
                val id = cursor.getString(idIdx) ?: continue
                val email = cursor.getString(emailIdx) ?: continue
                contactMap[id]?.emails?.add(email)
            }
        }

        // Query stored nicknames and relations so spoken relationship/nickname queries resolve deterministically
        runCatching {
            val dataProj = arrayOf(
                ContactsContract.Data.CONTACT_ID,
                ContactsContract.Data.MIMETYPE,
                ContactsContract.Data.DATA1,
                ContactsContract.Data.DATA2,
            )
            val selection = "${ContactsContract.Data.MIMETYPE} IN (?, ?)"
            val selectionArgs = arrayOf(
                ContactsContract.CommonDataKinds.Nickname.CONTENT_ITEM_TYPE,
                ContactsContract.CommonDataKinds.Relation.CONTENT_ITEM_TYPE,
            )
            context.contentResolver.query(
                ContactsContract.Data.CONTENT_URI,
                dataProj,
                selection,
                selectionArgs,
                null,
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(ContactsContract.Data.CONTACT_ID)
                val mimeIdx = cursor.getColumnIndex(ContactsContract.Data.MIMETYPE)
                val data1Idx = cursor.getColumnIndex(ContactsContract.Data.DATA1)
                val data2Idx = cursor.getColumnIndex(ContactsContract.Data.DATA2)
                while (cursor.moveToNext()) {
                    val id = if (idIdx >= 0) cursor.getString(idIdx) else null
                    val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx) else null
                    val label = if (data1Idx >= 0) cursor.getString(data1Idx)?.trim() else null
                    val type = if (data2Idx >= 0 && !cursor.isNull(data2Idx)) cursor.getInt(data2Idx) else -1
                    val target = if (id != null) contactMap[id] else null
                    if (target != null && !label.isNullOrBlank()) {
                        target.storedAliases.add(label)
                        if (mime == ContactsContract.CommonDataKinds.Relation.CONTENT_ITEM_TYPE) {
                            when (type) {
                                ContactsContract.CommonDataKinds.Relation.TYPE_MOTHER -> target.storedAliases.add("Amma")
                                ContactsContract.CommonDataKinds.Relation.TYPE_FATHER -> target.storedAliases.add("Appa")
                                ContactsContract.CommonDataKinds.Relation.TYPE_BROTHER -> target.storedAliases.add("Anna")
                                ContactsContract.CommonDataKinds.Relation.TYPE_SISTER -> target.storedAliases.add("Akka")
                            }
                        }
                    }
                }
            }
        }

        // Convert to Room entities with phonetic keys
        return contactMap.values.map { c ->
            val firstToken = c.displayName.trim().split(" ").firstOrNull() ?: c.displayName
            val phoneticKey = resolver.computePhoneticKey(firstToken)
            val phoneticKeyAlt = resolver.computePhoneticKeyAlt(firstToken)

            // Preserve existing promoted STT aliases and merge stored device nicknames/relations safely
            val existingList = parseJsonStringList(existingAliasesById[c.id])
            val mergedAliases = (existingList + c.storedAliases)
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.equals(c.displayName.trim(), ignoreCase = true) }
                .distinctBy { it.lowercase() }

            AuraContactEntity(
                contactId = c.id,
                displayName = c.displayName,
                phoneNumbers = c.phones.toJsonArray(),
                emails = c.emails.toJsonArray(),
                photoUri = c.photoUri,
                phoneticKey = phoneticKey,
                phoneticKeyAlt = phoneticKeyAlt,
                aliases = mergedAliases.toJsonArray(),
                lastSyncedAt = System.currentTimeMillis()
            )
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // ContentObserver
    // ─────────────────────────────────────────────────────────────────────────

    private fun registerObserver(context: Context) {
        if (observer != null) return
        val obs = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                Log.d(TAG, "ContactsContract changed — scheduling re-sync")
                scope.launch { syncContacts(context) }
            }
        }
        context.contentResolver.registerContentObserver(
            ContactsContract.Contacts.CONTENT_URI,
            true,
            obs
        )
        observer = obs
        Log.d(TAG, "ContentObserver registered")
    }

    fun unregisterObserver(context: Context) {
        observer?.let {
            context.contentResolver.unregisterContentObserver(it)
            observer = null
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Learning loop (Task 5)
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Call this every time the user confirms a contact via the disambiguation sheet.
     *
     * After [SttCorrectionEntity.ALIAS_THRESHOLD] confirmations for the same
     * (sttHeard, contactId) pair, [sttHeard] is appended to that contact's
     * `aliases` list. Future Stage 1 exact matches will resolve it instantly
     * without going through fuzzy stages.
     */
    fun recordCorrectionByDisplayName(
        sttHeard: String,
        displayName: String,
        phoneNumber: String? = null,
    ) {
        val cleanStt = sttHeard.trim()
        if (cleanStt.length < 2) return
        scope.launch {
            val contacts = runCatching { contactDao.getAllContacts() }.getOrDefault(emptyList())
            val targetName = displayName.trim()
            val targetDigits = phoneNumber?.filter(Char::isDigit)?.takeLast(7)
            val matched = contacts.firstOrNull { entity ->
                entity.displayName.trim().equals(targetName, ignoreCase = true)
            } ?: if (!targetDigits.isNullOrBlank()) {
                contacts.firstOrNull { entity ->
                    entity.phoneNumbers.filter(Char::isDigit).contains(targetDigits)
                }
            } else {
                null
            }
            if (matched != null) {
                recordCorrection(cleanStt, matched.contactId)
            }
        }
    }

    fun recordCorrection(sttHeard: String, contactId: String) {
        scope.launch {
            val normalized = sttHeard.lowercase().trim()
            val existing = correctionDao.find(normalized, contactId)
            if (existing == null) {
                correctionDao.insert(
                    SttCorrectionEntity(
                        sttHeard = normalized,
                        resolvedContactId = contactId,
                        correctionCount = 1
                    )
                )
            } else {
                correctionDao.increment(normalized, contactId)
            }

            // Check if this pair is ready for alias promotion
            val updated = correctionDao.find(normalized, contactId) ?: return@launch
            if (updated.correctionCount >= SttCorrectionEntity.ALIAS_THRESHOLD) {
                promoteAlias(normalized, contactId)
            }
        }
    }

    private suspend fun promoteAlias(sttHeard: String, contactId: String) {
        val contact = contactDao.getById(contactId) ?: return

        val aliases = try {
            val arr = org.json.JSONArray(contact.aliases)
            (0 until arr.length()).map { arr.getString(it) }.toMutableList()
        } catch (e: Exception) { mutableListOf() }

        if (sttHeard !in aliases) {
            aliases.add(sttHeard)
            val updated = contact.copy(aliases = aliases.toJsonArray())
            contactDao.update(updated)
            Log.i(TAG, "✅ Alias promoted: '$sttHeard' → contact '${contact.displayName}'")
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Helpers
    // ─────────────────────────────────────────────────────────────────────────

    private fun hasContactsPermission(context: Context) =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) ==
                PackageManager.PERMISSION_GRANTED

    private data class MutableAuraContact(
        val id: String,
        val displayName: String,
        val photoUri: String?,
        val phones: MutableList<String> = mutableListOf(),
        val emails: MutableList<String> = mutableListOf(),
        val storedAliases: MutableList<String> = mutableListOf(),
    )

    private fun parseJsonStringList(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i -> arr.optString(i)?.takeIf { it.isNotBlank() } }
        }.getOrDefault(emptyList())
    }

    private fun List<String>.toJsonArray(): String {
        val arr = JSONArray()
        forEach { arr.put(it) }
        return arr.toString()
    }
}
