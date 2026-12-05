package io.github.realtvop.pixelcardemulator

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings

internal const val ActionRfFieldOn = "com.android.nfc_extras.action.RF_FIELD_ON_DETECTED"
internal const val ActionRfFieldOff = "com.android.nfc_extras.action.RF_FIELD_OFF_DETECTED"

private const val PickerStatePreferences = "automatic_card_picker"
private const val TapModeKey = "tap_mode"
private const val LastLaunchKey = "last_launch_elapsed"
private const val LastSelectionKey = "last_selection_elapsed"
private const val LaunchDebounceMillis = 1_500L
private const val SelectionCooldownMillis = 4_000L

internal enum class NfcTapMode {
    Off,
    Animation,
    Picker;

    companion object {
        fun load(context: Context, overlayGranted: Boolean = Settings.canDrawOverlays(context)): NfcTapMode {
            val value = context.getSharedPreferences(PickerStatePreferences, Context.MODE_PRIVATE)
                .getString(TapModeKey, null)
            if (!overlayGranted) {
                if (value != Off.name) save(context, Off)
                return Off
            }
            return entries.firstOrNull { it.name == value } ?: Animation
        }

        fun save(context: Context, mode: NfcTapMode) {
            context.getSharedPreferences(PickerStatePreferences, Context.MODE_PRIVATE)
                .edit().putString(TapModeKey, mode.name).apply()
        }
    }
}

/** Shows feedback for an active card, or opens the restricted picker when needed. */
class NfcFieldReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ActionRfFieldOn) return

        val mode = NfcTapMode.load(context)
        if (mode == NfcTapMode.Off) return

        val store = CardStore(context)
        val cards = store.loadCards()
        if (cards.isEmpty()) return

        val showTap = mode == NfcTapMode.Animation
        val activeId = store.loadActiveCardId()
        if (showTap && cards.none { it.id == activeId }) return

        val now = SystemClock.elapsedRealtime()
        val preferences = context.getSharedPreferences(PickerStatePreferences, Context.MODE_PRIVATE)
        val lastLaunch = preferences.getLong(LastLaunchKey, -1L)
        val lastSelection = preferences.getLong(LastSelectionKey, -1L)
        if (lastLaunch >= 0 && now - lastLaunch in 0 until LaunchDebounceMillis) return
        if (!showTap && lastSelection >= 0 && now - lastSelection in 0 until SelectionCooldownMillis) return

        val destination = if (showTap) CardTapActivity::class.java else CardPickerActivity::class.java
        runCatching {
            context.startActivity(
                Intent(context, destination).apply {
                    if (showTap) putExtra(TappedCardIdExtra, activeId)
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP,
                    )
                },
            )
        }.onSuccess {
            preferences.edit().putLong(LastLaunchKey, now).apply()
        }
    }

    companion object {
        fun markSelectionCompleted(context: Context) {
            context.getSharedPreferences(PickerStatePreferences, Context.MODE_PRIVATE)
                .edit()
                .putLong(LastSelectionKey, SystemClock.elapsedRealtime())
                .apply()
        }
    }
}
