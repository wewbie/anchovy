package com.anchovy.agent

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.UUID

/** One saved model configuration: where to call, which model, and with which key. */
data class ModelProfile(
    val id: String,
    /** What the user calls it; empty means "derive a label from the model and the endpoint". */
    val name: String,
    val baseUrl: String,
    val model: String,
    val apiKey: String,
) {
    /** Name to show in lists: the given name, else the model and the endpoint's host. */
    val label: String
        get() {
            if (name.isNotBlank()) return name.trim()
            val host = runCatching { URI(baseUrl.trim()).host }.getOrNull()?.ifBlank { null }
            return listOfNotNull(model.trim().ifEmpty { null }, host).joinToString(" · ").ifEmpty { "Unnamed model" }
        }
}

/** Saved model configurations. Pure JSON handling, unit-tested on the JVM. */
object Profiles {
    fun newId(): String = UUID.randomUUID().toString()

    fun parse(raw: String?): List<ModelProfile> {
        if (raw.isNullOrBlank()) return emptyList()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until array.length()).mapNotNull { i ->
            val o = array.optJSONObject(i) ?: return@mapNotNull null
            val id = o.optString("id")
            // A malformed entry without an id could never be selected or edited.
            if (id.isEmpty()) null
            else ModelProfile(id, o.optString("name"), o.optString("baseUrl"), o.optString("model"), o.optString("apiKey"))
        }
    }

    fun encode(profiles: List<ModelProfile>): String =
        JSONArray().also { array ->
            profiles.forEach { p ->
                array.put(
                    JSONObject()
                        .put("id", p.id)
                        .put("name", p.name)
                        .put("baseUrl", p.baseUrl)
                        .put("model", p.model)
                        .put("apiKey", p.apiKey)
                )
            }
        }.toString()

    /** Replaces the profile with the same id, or appends [p] when it is new. */
    fun upsert(profiles: List<ModelProfile>, p: ModelProfile): List<ModelProfile> {
        val index = profiles.indexOfFirst { it.id == p.id }
        if (index < 0) return profiles + p
        return profiles.toMutableList().also { it[index] = p }
    }
}

/** How the microphone button in the chat is used. The tag is what is saved in the settings. */
enum class VoiceInputStyle(val tag: String) {
    /** Hold the button to speak; letting go sends what was heard. */
    Hold("hold"),
    /** Tap to start and stop, and after each of the agent's turns the microphone opens by itself. */
    HandsFree("handsFree");

    companion object {
        fun from(tag: String?): VoiceInputStyle = entries.firstOrNull { it.tag == tag } ?: Hold
    }
}

/** User-configurable settings. Nothing here is hard-coded to a vendor. */
data class AppSettings(
    val maxSteps: Int = 15,
    val attachTree: Boolean = true,
    val confirmEveryStep: Boolean = false,
    /**
     * Guide the user instead of acting: every action that would touch an app is shown as an instruction in
     * the floating panel, and the user carries it out. Off = the agent does the steps itself.
     */
    val assistantMode: Boolean = false,
    /** In assistant mode, read each instruction aloud as well as showing it. */
    val speakInstructions: Boolean = false,
    /** The language of the screens and of what the agent says: a [Language] tag. */
    val language: String = Language.English.tag,
    val imageMaxSide: Int = 768,
    /** Type by pasting from the clipboard (behaves like real user input); off = set the field's text directly. */
    val pasteToType: Boolean = true,
    /** Multiplier on the model's own estimate of how long each action takes to load. 1 = trust it as is. */
    val patience: Float = 1f,
    val voiceInput: VoiceInputStyle = VoiceInputStyle.Hold,
    /** How fast instructions are read aloud: 1 is the phone's normal pace. Kept within [SPEECH_RATE_MIN, MAX]. */
    val speechRate: Float = SPEECH_RATE_DEFAULT,
    val profiles: List<ModelProfile> = emptyList(),
    /** The profile tasks run with; null when nothing is saved. */
    val activeProfileId: String? = null,
) {
    val activeProfile: ModelProfile?
        get() = profiles.firstOrNull { it.id == activeProfileId }

    val baseUrl: String
        get() = activeProfile?.baseUrl.orEmpty()
    val model: String
        get() = activeProfile?.model.orEmpty()
    val apiKey: String
        get() = activeProfile?.apiKey.orEmpty()

    /** The speech rate, held to what the adjuster offers (a saved value from outside it is brought back). */
    fun speechRateInRange(): Float = if (speechRate.isNaN()) SPEECH_RATE_DEFAULT else speechRate.coerceIn(SPEECH_RATE_MIN, SPEECH_RATE_MAX)

    val isConfigured: Boolean
        get() = baseUrl.isNotBlank() && model.isNotBlank() && apiKey.isNotBlank()

    /** Adds an empty profile (or [profile]) and makes it the active one. */
    fun withNewProfile(profile: ModelProfile = ModelProfile(Profiles.newId(), "", "", "", "")): AppSettings =
        copy(profiles = Profiles.upsert(profiles, profile), activeProfileId = profile.id)

    /** Saves a second, independently editable copy of the active profile under a new id and selects it. */
    fun withActiveProfileCopied(): AppSettings {
        val current = activeProfile ?: return this
        return withNewProfile(current.copy(id = Profiles.newId(), name = ""))
    }

    /** Switches the model tasks run with. Unknown ids leave the settings unchanged. */
    fun withActiveProfile(id: String): AppSettings =
        if (profiles.any { it.id == id }) copy(activeProfileId = id) else this

    /** Applies [edit] to the active profile. */
    fun editActiveProfile(edit: (ModelProfile) -> ModelProfile): AppSettings {
        val current = activeProfile ?: return this
        return copy(profiles = Profiles.upsert(profiles, edit(current)))
    }

    /** Removes a saved profile; the last one left becomes active. */
    fun withoutProfile(id: String): AppSettings {
        val rest = profiles.filterNot { it.id == id }
        if (rest.size == profiles.size) return this
        return copy(profiles = rest, activeProfileId = if (activeProfileId == id) rest.lastOrNull()?.id else activeProfileId)
    }
}

/** The slowest and fastest the speech speed adjuster goes, and what it is set to on a phone that has never chosen. */
const val SPEECH_RATE_MIN = 0.25f
const val SPEECH_RATE_MAX = 2f
const val SPEECH_RATE_DEFAULT = 0.5f

object SettingsStore {
    private const val FILE = "settings"

    fun load(context: Context): AppSettings {
        val p: SharedPreferences = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val legacyId = "default"
        val profiles = if (p.contains("profiles")) {
            Profiles.parse(p.getString("profiles", null))
        } else {
            // Settings saved before profiles existed held one model directly; keep it as the first profile.
            val old = ModelProfile(
                legacyId, "",
                p.getString("baseUrl", "") ?: "",
                p.getString("model", "") ?: "",
                p.getString("apiKey", "") ?: "",
            )
            if (old.baseUrl.isBlank() && old.model.isBlank() && old.apiKey.isBlank()) emptyList() else listOf(old)
        }
        val activeId = p.getString("activeProfileId", null)?.takeIf { id -> profiles.any { it.id == id } }
        return AppSettings(
            maxSteps = p.getInt("maxSteps", 15).coerceIn(1, 250),
            attachTree = p.getBoolean("attachTree", true),
            confirmEveryStep = p.getBoolean("confirmEveryStep", false),
            assistantMode = p.getBoolean("assistantMode", false),
            speakInstructions = p.getBoolean("speakInstructions", false),
            language = p.getString("language", Language.English.tag) ?: Language.English.tag,
            imageMaxSide = p.getInt("imageMaxSide", 768).coerceIn(384, 2048),
            pasteToType = p.getBoolean("pasteToType", true),
            patience = p.getFloat("patience", 1f).coerceIn(AgentLogic.PATIENCE_MIN, AgentLogic.PATIENCE_MAX),
            voiceInput = VoiceInputStyle.from(p.getString("voiceInput", null)),
            speechRate = p.getFloat("speechRate", SPEECH_RATE_DEFAULT).let { if (it.isNaN()) SPEECH_RATE_DEFAULT else it.coerceIn(SPEECH_RATE_MIN, SPEECH_RATE_MAX) },
            profiles = profiles,
            activeProfileId = activeId ?: profiles.firstOrNull()?.id,
        )
    }

    fun save(context: Context, s: AppSettings) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString("profiles", Profiles.encode(s.profiles))
            .putString("activeProfileId", s.activeProfileId)
            .putInt("maxSteps", s.maxSteps.coerceIn(1, 250))
            .putBoolean("attachTree", s.attachTree)
            .putBoolean("confirmEveryStep", s.confirmEveryStep)
            .putBoolean("assistantMode", s.assistantMode)
            .putBoolean("speakInstructions", s.speakInstructions)
            .putString("language", s.language)
            .putInt("imageMaxSide", s.imageMaxSide.coerceIn(384, 2048))
            .putBoolean("pasteToType", s.pasteToType)
            .putFloat("patience", s.patience.coerceIn(AgentLogic.PATIENCE_MIN, AgentLogic.PATIENCE_MAX))
            .putString("voiceInput", s.voiceInput.tag)
            .putFloat("speechRate", s.speechRateInRange())
            .apply()
        // The screens follow the setting at once, without the activity being recreated.
        LanguageState.set(Language.from(s.language))
    }
}
