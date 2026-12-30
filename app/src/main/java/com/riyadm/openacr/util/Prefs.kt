package com.riyadm.openacr.util

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

/** One setting: read it now, watch it change, or write it. */
class Pref<T>(val key: String, val default: T, private val read: () -> T, private val write: (T) -> Unit) {
    private val state = MutableStateFlow(read())
    val flow: StateFlow<T> = state
    var value: T
        get() = state.value
        set(v) { write(v); state.value = v }
    fun reload() { state.value = read() }
}

class Prefs(ctx: Context) {
    private val sp: SharedPreferences = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val all = ArrayList<Pref<*>>()
    private val private = HashSet<String>()

    private fun <T> add(p: Pref<T>) = p.also { all += it }
    private fun bool(k: String, d: Boolean) = add(Pref(k, d, { sp.getBoolean(k, d) }, { sp.edit().putBoolean(k, it).apply() }))
    private fun int(k: String, d: Int) = add(Pref(k, d, { sp.getInt(k, d) }, { sp.edit().putInt(k, it).apply() }))
    private fun long(k: String, d: Long) = add(Pref(k, d, { sp.getLong(k, d) }, { sp.edit().putLong(k, it).apply() }))
    private fun float(k: String, d: Float) = add(Pref(k, d, { sp.getFloat(k, d) }, { sp.edit().putFloat(k, it).apply() }))
    private fun text(k: String, d: String) = add(Pref(k, d, { sp.getString(k, d) ?: d }, { sp.edit().putString(k, it).apply() }))
    private fun set(k: String, d: Set<String> = emptySet()) = add(Pref(k, d, { sp.getStringSet(k, d)?.toSet() ?: d }, { sp.edit().putStringSet(k, it).apply() }))
    /** Settings that describe this installation and never go into an export. */
    private fun <T> Pref<T>.local() = also { private += key }

    // Setup
    val onboarded = bool("onboarded", false).local()
    val engineMethod = text("engine_method", "").local()
    /** Ways to start the engine that have worked here before. If the chosen one fails, these are tried. */
    val engineKnown = set("engine_known").local()
    val selfHeal = bool("self_heal", true)
    val hadAccessibility = bool("had_accessibility", false).local()
    /** The accessibility service was switched on by the app itself, only for as long as the engine is away. */
    val standIn = bool("stand_in", false).local()
    val hadListener = bool("had_listener", false).local()

    // What gets recorded
    val autoRecord = text("auto_record", "all") // all, listed, off
    val autoBefore = text("auto_before", "all")
    val recordIncoming = bool("record_incoming", true)
    val recordOutgoing = bool("record_outgoing", true)
    val recordVoip = bool("record_voip", true)
    val unknownNumbers = text("unknown_numbers", "default") // default, always, never
    val skipHeadset = bool("skip_headset", false)
    val skipSims = set("skip_sims")
    val voipOff = set("voip_off")
    val voipExtra = set("voip_extra")
    val otherApps = bool("other_apps", false)
    val splitCalls = bool("split_calls", false)
    val phoneDelay = float("phone_delay", 0f)
    val voipDelay = float("voip_delay", 0f)

    // Sound
    val format = text("format", "auto")
    val stereo = bool("stereo", true)
    val phoneSource = text("phone_source", "auto")
    val voipSource = text("voip_source", "auto")
    val autoLevel = bool("auto_level", true)
    val phoneBoost = int("phone_boost", 0)
    val voipBoost = int("voip_boost", 0)
    val speakerPhone = bool("speaker_phone", false)
    val speakerVoip = bool("speaker_voip", false)
    val forceCommMode = bool("force_comm_mode", false)
    val forceCallMode = bool("force_call_mode", false)
    val maxVolume = bool("max_volume", false)

    // During and after the call
    val controls = text("controls", "notification") // notification, overlay
    val hideControls = bool("hide_controls", false)
    val overlayLeft = bool("overlay_left", false)
    val overlayY = int("overlay_y", 35)
    val afterCall = text("after_call", "notification") // off, notification, overlay
    val shake = bool("shake", false)
    val shakeLevel = int("shake_level", 25)
    val shakeVibrate = bool("shake_vibrate", true)
    val volumeKeys = bool("volume_keys", false)
    val announce = bool("announce", false)
    val geotag = bool("geotag", false)
    val geoPassive = bool("geo_passive", true)

    // Storage
    val folder = text("folder", "").local()
    val nameTemplate = text("name_template", DEFAULT_TEMPLATE)
    val minSeconds = int("min_seconds", 0)
    val cleanupDays = int("cleanup_days", 0)
    val maxSizeMb = int("max_size_mb", 0)
    val trashDays = int("trash_days", 30)

    // Backup
    val backupCellular = bool("backup_cellular", false)
    val backupDeleteLocal = bool("backup_delete_local", false)
    val backupDateFirst = bool("backup_date_first", true)
    val backupEncrypt = bool("backup_encrypt", false)
    val backupPassphrase = text("backup_passphrase", "").local()

    // Playback
    val backgroundPlay = bool("background_play", true)
    val proximityOff = bool("proximity_off", false)
    val skipSilence = bool("skip_silence", false)
    val speed = float("speed", 1f)

    // Transcription
    val speechModel = text("speech_model", "")
    val speechLanguage = text("speech_language", "")
    val autoTranscribe = bool("auto_transcribe", false)

    // Look and privacy
    val theme = text("theme", "system") // system, light, dark, black
    val dynamicColor = bool("dynamic_color", false)
    val pin = text("pin", "").local()
    val biometric = bool("biometric", true).local()
    val lockAfter = int("lock_after", 0).local()
    val pinFails = int("pin_fails", 0).local()
    val pinLockedUntil = long("pin_locked_until", 0).local()
    val sort = text("sort", "date")
    val sortDescending = bool("sort_desc", true)

    // Updates
    val updateCheck = bool("update_check", true)
    val updateBeta = bool("update_beta", false)
    val updateSkipped = text("update_skipped", "").local()
    val updateLast = long("update_last", 0).local()
    val updateFound = text("update_found", "").local()

    // Missed-call audit
    val auditedUntil = long("audited_until", 0).local()

    fun export(): JSONObject = JSONObject().apply {
        for (p in all) if (p.key !in private && p.value != p.default) put(p.key, when (val v = p.value) { is Set<*> -> JSONArray(v.toList()); is Float -> v.toDouble(); else -> v })
    }

    /** Takes over known settings of the right type and ignores everything else. */
    fun import(j: JSONObject) {
        for (p in all) {
            if (p.key in private || !j.has(p.key)) continue
            @Suppress("UNCHECKED_CAST")
            runCatching {
                when (p.default) {
                    is Boolean -> (p as Pref<Boolean>).value = j.getBoolean(p.key)
                    is Int -> (p as Pref<Int>).value = j.getInt(p.key)
                    is Long -> (p as Pref<Long>).value = j.getLong(p.key)
                    is Float -> (p as Pref<Float>).value = j.getDouble(p.key).toFloat()
                    is String -> (p as Pref<String>).value = j.getString(p.key)
                    is Set<*> -> (p as Pref<Set<String>>).value = j.getJSONArray(p.key).let { a -> (0 until a.length()).map { a.getString(it) }.toSet() }
                }
            }
        }
    }

    companion object { const val DEFAULT_TEMPLATE = "{date} {time} {direction} {name} {number}" }
}
