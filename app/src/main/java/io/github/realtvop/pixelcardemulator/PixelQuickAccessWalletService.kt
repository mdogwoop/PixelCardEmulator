package io.github.realtvop.pixelcardemulator

import android.app.PendingIntent
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Icon
import android.net.Uri
import android.nfc.cardemulation.HostApduService
import android.os.Bundle
import android.service.quickaccesswallet.GetWalletCardsCallback
import android.service.quickaccesswallet.GetWalletCardsError
import android.service.quickaccesswallet.GetWalletCardsRequest
import android.service.quickaccesswallet.GetWalletCardsResponse
import android.service.quickaccesswallet.QuickAccessWalletService
import android.service.quickaccesswallet.SelectWalletCardRequest
import android.service.quickaccesswallet.WalletCard
import android.text.TextPaint
import android.text.TextUtils
import java.util.concurrent.Executors
import kotlin.math.max

internal const val WalletCardIdExtra = "wallet_card_id"

class PixelQuickAccessWalletService : QuickAccessWalletService() {
    private val store by lazy { CardStore(this) }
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
        // System UI calls this when first opened and while scrolling. Activate only in the picker.
        highlightedId = request.cardId
    }

    override fun onWalletDismissed() {
        highlightedId = null
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun walletCards(request: GetWalletCardsRequest): GetWalletCardsResponse {
        val saved = store.loadCards()
        val activeId = store.loadActiveCardId()
        val preferredId = listOfNotNull(highlightedId, activeId, store.loadDefaultCardId())
            .firstOrNull { id -> saved.any { it.id == id } }
        val limit = request.maxCards.coerceIn(0, 10)
        val cards = saved.sortedBy { it.id != preferredId }.take(limit).map { card ->
            // Untyped cards work with AOSP's legacy carousel without declaring payment capability.
            WalletCard.Builder(
                card.id,
                walletImage(card, request.cardWidthPx, request.cardHeightPx),
                card.name,
                pickerIntent(card.id),
            ).setCardLabel(card.name).build()
        }
        return GetWalletCardsResponse(cards, 0)
    }

    private fun pickerIntent(id: String): PendingIntent {
        val intent = Intent(this, CardPickerActivity::class.java)
            .setData(Uri.Builder().scheme("pixelcard").authority("wallet").appendPath(id).build())
            .putExtra(WalletCardIdExtra, id)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
    }

    private fun walletImage(card: SavedCard, requestedWidth: Int, requestedHeight: Int): Icon {
        val width = requestedWidth.coerceIn(1, 640)
        val height = requestedHeight.coerceIn(1, 480)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(0xFF223840.toInt())
        val cover = loadCardCover(card.cover)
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
