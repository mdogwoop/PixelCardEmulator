package io.github.realtvop.pixelcardemulator

import android.Manifest
import android.app.KeyguardManager
import android.app.PendingIntent
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Icon
import android.net.Uri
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
import kotlin.math.min
import kotlin.math.roundToInt

internal const val WalletCardIdExtra = "wallet_card_id"

class PixelQuickAccessWalletService : QuickAccessWalletService() {
    private val store by lazy { CardStore(this) }
    private val emulator by lazy { NfcEmulationCoordinator(this) }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    @Volatile private var highlightedId: String? = null

    override fun onWalletCardsRequested(request: GetWalletCardsRequest, callback: GetWalletCardsCallback) {
        executor.execute {
            val response = runCatching { walletCards(request) }
            response.onSuccess(callback::onSuccess).onFailure {
                callback.onFailure(GetWalletCardsError(null, getString(R.string.wallet_cards_unavailable)))
            }
        }
    }

    override fun onWalletCardSelected(request: SelectWalletCardRequest) {
        val selectedId = request.cardId
        if (getSystemService(KeyguardManager::class.java)?.isDeviceLocked != false ||
            highlightedId == selectedId
        ) return
        highlightedId = selectedId
        executor.execute {
            if (highlightedId == selectedId) activateWalletCard(selectedId)
        }
    }

    override fun onWalletDismissed() {
        highlightedId = null
    }

    override fun onDestroy() {
        highlightedId = null
        executor.shutdown()
        super.onDestroy()
    }

    private fun activateWalletCard(id: String) {
        if (getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_WALLET) != true ||
            getSystemService(KeyguardManager::class.java)?.isDeviceLocked != false
        ) return

        val saved = store.loadCards()
        val selected = saved.find { it.id == id } ?: return
        val activeId = store.loadActiveCardId()
        if (activeId == id) return

        val result = runCatching {
            check(checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED)
            check(emulator.isSupported && !emulator.requiresExperimentalRawConsent)
            emulator.activateSavedCard(store, selected, saved.find { it.id == activeId })
        }
        result.onSuccess {
            PixelCardTileService.requestTileUpdate(this)
        }.onFailure { error ->
            Log.w("PixelQuickAccessWallet", "Wallet card activation failed", error)
            mainHandler.post {
                if (highlightedId == id) {
                    Toast.makeText(this, R.string.wallet_activation_failed, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun walletCards(request: GetWalletCardsRequest): GetWalletCardsResponse {
        val saved = store.loadCards()
        val activeId = store.loadActiveCardId()
        val preferredId = listOfNotNull(highlightedId, activeId, store.loadDefaultCardId())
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
        val sizeScale = min(640f / safeWidth, 480f / safeHeight).coerceAtMost(1f)
        val width = (safeWidth * sizeScale).roundToInt().coerceAtLeast(1)
        val height = (safeHeight * sizeScale).roundToInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(0xFF223840.toInt())
        val cover = loadCardCover(this, card.cover)
        if (cover != null) {
            val scale = min(width.toFloat() / cover.width, height.toFloat() / cover.height)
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
