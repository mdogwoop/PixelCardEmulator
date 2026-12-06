package io.github.realtvop.pixelcardemulator

import android.Manifest
import android.app.KeyguardManager
import android.app.PendingIntent
import android.app.role.RoleManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Icon
import android.net.Uri
import android.nfc.NfcManager
import android.nfc.cardemulation.HostApduService
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.quickaccesswallet.GetWalletCardsCallback
import android.service.quickaccesswallet.GetWalletCardsError
import android.service.quickaccesswallet.GetWalletCardsRequest
import android.service.quickaccesswallet.GetWalletCardsResponse
import android.service.quickaccesswallet.QuickAccessWalletService
import android.service.quickaccesswallet.SelectWalletCardRequest
import android.service.quickaccesswallet.WalletCard
import android.text.TextPaint
import android.text.TextUtils
import android.util.Log
import android.widget.Toast
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal const val WalletCardIdExtra = "wallet_card_id"

class PixelQuickAccessWalletService : QuickAccessWalletService() {
    private val store by lazy { CardStore(this) }
    private val emulator by lazy { NfcEmulationCoordinator(this) }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    @Volatile private var selection: Selection? = null
    private var pendingUnlock = false
    private val keyguard by lazy { getSystemService(KeyguardManager::class.java) }
    private val unlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != Intent.ACTION_USER_PRESENT || !pendingUnlock) return
            pendingUnlock = false
            selection?.let(::activateWhenUnlocked)
        }
    }

    private class Selection(val id: String)

    override fun onCreate() {
        super.onCreate()
        registerReceiver(unlockReceiver, IntentFilter(Intent.ACTION_USER_PRESENT), Context.RECEIVER_EXPORTED)
    }

    override fun onWalletCardsRequested(request: GetWalletCardsRequest, callback: GetWalletCardsCallback) {
        executor.execute {
            val response = runCatching { walletCards(request) }
            response.onSuccess(callback::onSuccess).onFailure {
                Log.w("PixelQuickAccessWallet", "Could not load wallet cards", it)
                callback.onFailure(GetWalletCardsError(null, getString(R.string.wallet_cards_unavailable)))
            }
        }
    }

    override fun onWalletCardSelected(request: SelectWalletCardRequest) {
        if (selection?.id == request.cardId) return
        val selected = Selection(request.cardId)
        selection = selected
        activateWhenUnlocked(selected)
    }

    private fun activateWhenUnlocked(selected: Selection) {
        pendingUnlock = keyguard?.isDeviceLocked != false
        if (pendingUnlock) return
        executor.execute {
            if (selection === selected) activateWalletCard(selected)
        }
    }

    override fun onWalletDismissed() {
        selection = null
        pendingUnlock = false
    }

    override fun onDestroy() {
        onWalletDismissed()
        unregisterReceiver(unlockReceiver)
        mainHandler.removeCallbacksAndMessages(null)
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun activateWalletCard(selection: Selection) {
        if (getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_WALLET) != true) return
        if (keyguard?.isDeviceLocked != false) {
            mainHandler.post { if (this.selection === selection) activateWhenUnlocked(selection) }
            return
        }

        val saved = store.loadCards()
        val selected = saved.find { it.id == selection.id } ?: return
        val activeId = store.loadActiveCardId()
        val adapter = getSystemService(NfcManager::class.java)?.defaultAdapter
        val blockedReason = when {
            checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) != PackageManager.PERMISSION_GRANTED ->
                R.string.wallet_activation_permission
            adapter == null || !emulator.isSupported -> R.string.uid_emulation_unsupported
            !adapter.isEnabled -> R.string.nfc_turn_on_to_activate
            emulator.requiresExperimentalRawConsent -> R.string.wallet_activation_raw_consent
            else -> null
        }
        if (blockedReason != null) {
            Log.w("PixelQuickAccessWallet", getString(blockedReason))
            reportActivationFailure(selection, blockedReason)
            return
        }
        if (activeId == selected.id) return

        try {
            emulator.activateSavedCard(store, selected, saved.find { it.id == activeId })
            PixelCardTileService.requestTileUpdate(this)
        } catch (error: Exception) {
            Log.w("PixelQuickAccessWallet", "Wallet card activation failed", error)
            reportActivationFailure(selection, R.string.wallet_activation_failed)
        }
    }

    private fun reportActivationFailure(selected: Selection, message: Int) {
        mainHandler.post {
            if (selection === selected) {
                selection = null
                Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun walletCards(request: GetWalletCardsRequest): GetWalletCardsResponse {
        val saved = store.loadCards()
        val activeId = store.loadActiveCardId()
        val preferredId = listOfNotNull(selection?.id, activeId, store.loadDefaultCardId())
            .firstOrNull { id -> saved.any { it.id == id } }
        val limit = request.maxCards.coerceIn(0, 10)
        val visible = saved.take(limit).toMutableList()
        if (visible.isNotEmpty() && preferredId != null && visible.none { it.id == preferredId }) {
            visible[visible.lastIndex] = saved.first { it.id == preferredId }
        }
        val cards = visible.map { card ->
            // Untyped cards work with AOSP's legacy carousel without declaring payment capability.
            WalletCard.Builder(
                card.id,
                walletImage(card, request.cardWidthPx, request.cardHeightPx),
                card.name,
                pickerIntent(card.id),
            )
                .setCardIcon(Icon.createWithResource(this, R.drawable.ic_contactless))
                .setCardLabel(getString(R.string.wallet_hold_near_reader))
                .build()
        }
        val selectedIndex = visible.indexOfFirst { it.id == preferredId }.coerceAtLeast(0)
        return GetWalletCardsResponse(cards, selectedIndex)
    }

    private fun pickerIntent(id: String): PendingIntent {
        val intent = Intent(this, CardPickerActivity::class.java)
            .setData(Uri.Builder().scheme("pixelcard").authority("wallet").appendPath(id).build())
            .putExtra(WalletCardIdExtra, id)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
    }

    private fun walletImage(card: SavedCard, requestedWidth: Int, requestedHeight: Int): Icon {
        val safeWidth = requestedWidth.coerceAtLeast(1)
        val safeHeight = requestedHeight.coerceAtLeast(1)
        val sizeScale = min(CoverMasterWidth.toFloat() / safeWidth, CoverMasterHeight.toFloat() / safeHeight).coerceAtMost(1f)
        val width = (safeWidth * sizeScale).roundToInt().coerceAtLeast(1)
        val height = (safeHeight * sizeScale).roundToInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(0xFF223840.toInt())
        val cover = loadCardCover(this, card.cover)
        if (cover != null) {
            val scale = max(width.toFloat() / cover.width, height.toFloat() / cover.height)
            val left = (width - cover.width * scale) / 2
            val top = (height - cover.height * scale) / 2
            val bounds = RectF(left, top, width - left, height - top)
            canvas.drawBitmap(cover, null, bounds, Paint(Paint.FILTER_BITMAP_FLAG))
        } else {
            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = android.graphics.Color.WHITE
                textSize = height * 0.16f
            }
            val label = TextUtils.ellipsize(card.name, paint, width * 0.84f, TextUtils.TruncateAt.END)
            canvas.drawText(label.toString(), width * 0.08f, height * 0.58f, paint)
        }
        // System UI rejects wallet cards backed by software bitmaps.
        val hardwareBitmap = bitmap.copy(Bitmap.Config.HARDWARE, false)
        bitmap.recycle()
        return if (hardwareBitmap != null) {
            Icon.createWithBitmap(hardwareBitmap)
        } else {
            Icon.createWithResource(this, R.drawable.ic_payment_card)
        }
    }
}

/** Declares a private test AID for wallet-role eligibility. It never handles payment APDUs. */
class WalletRoleApduService : HostApduService() {
    override fun processCommandApdu(commandApdu: ByteArray?, extras: Bundle?): ByteArray =
        byteArrayOf(0x6A, 0x82.toByte())

    override fun onDeactivated(reason: Int) = Unit
}
