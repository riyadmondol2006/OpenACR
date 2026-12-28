package com.riyadm.openacr.data

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.CallLog
import android.provider.ContactsContract
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.util.Log
import android.util.LruCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

class Contact(val id: Long, val key: String?, val name: String?, val photo: Uri?) { val uri: Uri? get() = if (id > 0 && key != null) ContactsContract.Contacts.getLookupUri(id, key) else null }

class LoggedCall(val id: Long, val answered: Boolean, val number: String?, val name: String?, val direction: Direction, val at: Long, val seconds: Long, val sim: String?)

/** Looks people up in the phone's address book and call log. Everything works without the permissions, just without names. */
@SuppressLint("MissingPermission")
class Contacts(private val ctx: Context) {
    private val cache = LruCache<String, Contact>(400)
    private val none = Contact(0, null, null, null)

    private fun may(p: String) = ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
    val allowed get() = may(Manifest.permission.READ_CONTACTS)

    fun cached(number: String?): Contact? = number?.let { cache.get(it) }?.takeIf { it !== none }

    suspend fun find(number: String?): Contact? = withContext(Dispatchers.IO) {
        if (number.isNullOrBlank() || !allowed) return@withContext null
        cache.get(number)?.let { return@withContext it.takeIf { c -> c !== none } }
        val hit = runCatching {
            ctx.contentResolver.query(
                Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number)),
                arrayOf(ContactsContract.PhoneLookup._ID, ContactsContract.PhoneLookup.LOOKUP_KEY, ContactsContract.PhoneLookup.DISPLAY_NAME, ContactsContract.PhoneLookup.PHOTO_THUMBNAIL_URI), null, null, null,
            )?.use { c -> if (c.moveToFirst()) Contact(c.getLong(0), c.getString(1), c.getString(2), c.getString(3)?.let(Uri::parse)) else null }
        }.getOrNull()
        cache.put(number, hit ?: none)
        hit
    }

    fun forget() = cache.evictAll()

    suspend fun numberOf(contact: Uri): Pair<String, String?>? = withContext(Dispatchers.IO) {
        runCatching {
            ctx.contentResolver.query(contact, arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER, ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) to c.getString(1) else null }
        }.getOrNull()
    }

    /** The newest entry in the call log. The entry of a running call will have a higher number. */
    suspend fun newestLogId(): Long = withContext(Dispatchers.IO) {
        if (!may(Manifest.permission.READ_CALL_LOG)) return@withContext 0L
        runCatching { ctx.contentResolver.query(CallLog.Calls.CONTENT_URI, arrayOf(CallLog.Calls._ID), null, null, "${CallLog.Calls._ID} DESC")?.use { if (it.moveToFirst()) it.getLong(0) else 0L } }.getOrNull() ?: 0L
    }

    /** True when the call log says that a waiting call was not taken. */
    suspend fun declined(since: Long, afterId: Long): Boolean = calls(since - 60_000, System.currentTimeMillis() + 60_000).any { it.id > afterId && !it.answered }

    /** The call log entry of a call that started around [at]. */
    suspend fun logged(at: Long, afterId: Long = 0, windowMs: Long = 20_000): LoggedCall? = calls(at - 4 * 3_600_000L, System.currentTimeMillis() + 60_000).filter { it.id > afterId }
        // The log notes when a call began to ring, a recording may begin when it is answered or later.
        .filter { at - it.at in -windowMs..(it.seconds * 1000 + if (afterId > 0) windowMs * 6 else windowMs) }.minByOrNull { abs(it.at - at) }

    suspend fun calls(from: Long, to: Long): List<LoggedCall> = withContext(Dispatchers.IO) {
        if (!may(Manifest.permission.READ_CALL_LOG)) return@withContext emptyList()
        runCatching {
            ctx.contentResolver.query(
                CallLog.Calls.CONTENT_URI, arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME, CallLog.Calls.TYPE, CallLog.Calls.DATE, CallLog.Calls.DURATION, CallLog.Calls.PHONE_ACCOUNT_ID, CallLog.Calls.PHONE_ACCOUNT_COMPONENT_NAME, CallLog.Calls._ID),
                "${CallLog.Calls.DATE} BETWEEN ? AND ?", arrayOf(from.toString(), to.toString()), "${CallLog.Calls.DATE} DESC",
            )?.use { c ->
                buildList {
                    while (c.moveToNext() && size < 200) {
                        val dir = when (c.getInt(2)) { CallLog.Calls.OUTGOING_TYPE -> Direction.OUT; CallLog.Calls.INCOMING_TYPE, CallLog.Calls.ANSWERED_EXTERNALLY_TYPE -> Direction.IN; else -> Direction.UNKNOWN }
                        add(LoggedCall(c.getLong(7), dir != Direction.UNKNOWN, c.getString(0)?.ifBlank { null }, c.getString(1)?.ifBlank { null }, dir, c.getLong(3), c.getLong(4), simLabel(c.getString(6), c.getString(5))))
                    }
                }
            }
        }.getOrNull().orEmpty()
    }

    private val sims = HashMap<String, String?>()

    private fun simLabel(component: String?, id: String?): String? {
        if (component == null || id == null) return null
        return sims.getOrPut(id) {
            runCatching {
                val t = ctx.getSystemService(TelecomManager::class.java)
                if (!may(Manifest.permission.READ_PHONE_STATE) || t.callCapablePhoneAccounts.size < 2) null
                else t.getPhoneAccount(PhoneAccountHandle(android.content.ComponentName.unflattenFromString(component)!!, id))?.label?.toString()
            }.getOrNull()
        }
    }

    /** Names of the SIM cards, when there is more than one. */
    fun simNames(): List<String> = runCatching {
        val t = ctx.getSystemService(TelecomManager::class.java)
        t.callCapablePhoneAccounts.mapNotNull { t.getPhoneAccount(it)?.label?.toString() }.takeIf { it.size > 1 }.orEmpty()
    }.getOrDefault(emptyList())
}

/** A short history of everything that affects whether calls get recorded. */
class ReliabilityLog(private val db: Db, private val scope: CoroutineScope) {
    fun add(type: String, text: String, recordingId: Long? = null) {
        Log.i("OpenACR", "$type: $text")
        scope.launch {
            db.misc().add(Event(at = System.currentTimeMillis(), type = type, text = text, recordingId = recordingId))
            db.misc().trimEvents()
        }
    }
}
