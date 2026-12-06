package io.github.realtvop.pixelcardemulator

import android.content.Intent
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.view.HapticFeedbackConstants
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

internal const val TappedCardIdExtra = "tapped_card_id"
private const val TapDisplayMillis = 2_800L

class CardTapActivity : ComponentActivity() {
    private val card = mutableStateOf<SavedCard?>(null)
    private val event = mutableStateOf(0)
    private var lastFeedbackEvent = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showCard(intent)
        if (savedInstanceState != null) lastFeedbackEvent = event.value
        enableEdgeToEdge()
        setContent {
            PixelCardTheme {
                val tapped = card.value
                val currentEvent = event.value
                if (tapped != null) {
                    CardTapScreen(tapped, currentEvent, onOpenCards = {
                        startActivity(
                            Intent(this, MainActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                        )
                        finish()
                    })
                    val view = LocalView.current
                    LaunchedEffect(currentEvent) {
                        withFrameNanos { }
                        val tone = if (lastFeedbackEvent != currentEvent) {
                            lastFeedbackEvent = currentEvent
                            view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                            playTapTone()
                        } else {
                            null
                        }
                        try {
                            delay(TapDisplayMillis)
                            finish()
                        } finally {
                            tone?.release()
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        showCard(intent)
    }

    private fun playTapTone(): ToneGenerator? {
        val audio = getSystemService(AudioManager::class.java)
        if (audio?.ringerMode != AudioManager.RINGER_MODE_NORMAL) return null
        val tone = try {
            ToneGenerator(AudioManager.STREAM_SYSTEM, 45)
        } catch (_: RuntimeException) {
            return null
        }
        if (tone.startTone(ToneGenerator.TONE_PROP_ACK, 120)) return tone
        tone.release()
        return null
    }

    private fun showCard(intent: Intent) {
        val store = CardStore(this)
        val id = intent.getStringExtra(TappedCardIdExtra)
        val tapped = if (id != null && id == store.loadActiveCardId()) {
            store.loadCards().find { it.id == id }
        } else {
            null
        }
        card.value = tapped
        if (tapped == null) finish() else event.value++
    }
}

@Composable
private fun CardTapScreen(card: SavedCard, event: Int, onOpenCards: () -> Unit) {
    val progress = remember(event) { Animatable(0f) }
    LaunchedEffect(event) { progress.animateTo(1f, tween(540)) }
    val colors = MaterialTheme.colorScheme

    BoxWithConstraints(
        Modifier.fillMaxSize()
            .background(colors.surface)
            .safeDrawingPadding(),
    ) {
        val checkSize = minOf(maxWidth * 0.21f, maxHeight * 0.18f, 112.dp)
        val cardWidth = minOf(maxWidth * 0.88f, maxHeight * 0.37f * CardAspectRatio, 500.dp)

        Canvas(
            Modifier.align(Alignment.TopCenter)
                .padding(top = maxHeight * 0.11f)
                .size(checkSize),
        ) {
            val phase = progress.value
            val radius = size.minDimension * 0.5f
            drawCircle(colors.primaryContainer)
            drawCircle(
                colors.primary.copy(alpha = (1f - phase) * 0.4f),
                radius = radius - 2.dp.toPx() + 8.dp.toPx() * phase,
                style = Stroke(2.dp.toPx()),
            )

            val start = center + Offset(-radius * 0.48f, 0f)
            val corner = center + Offset(-radius * 0.14f, radius * 0.32f)
            val end = center + Offset(radius * 0.52f, -radius * 0.35f)
            val ink = colors.onPrimaryContainer
            val thickness = radius * 0.10f
            drawLine(ink, start, lerp(start, corner, (phase * 2f).coerceAtMost(1f)), thickness, StrokeCap.Round)
            if (phase > 0.5f) {
                drawLine(ink, corner, lerp(corner, end, phase * 2f - 1f), thickness, StrokeCap.Round)
            }
        }

        Column(
            Modifier.align(Alignment.TopCenter)
                .padding(top = maxHeight * 0.29f)
                .width(cardWidth)
                .graphicsLayer {
                    val phase = progress.value
                    translationY = (1f - phase) * 18.dp.toPx()
                    scaleX = 0.94f + 0.06f * phase
                    scaleY = scaleX
                    alpha = 0.5f + 0.5f * phase
                },
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            CardArtwork(card.cover, Modifier.width(cardWidth))
            Text(
                card.name,
                Modifier.padding(top = 8.dp),
                color = colors.onSurface,
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        FilledTonalButton(
            onClick = onOpenCards,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp).heightIn(min = 52.dp),
            shape = CircleShape,
            contentPadding = PaddingValues(horizontal = 22.dp, vertical = 12.dp),
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_payment_card),
                contentDescription = null,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = stringResource(R.string.open_card_app),
                modifier = Modifier.padding(start = 8.dp),
            )
        }
    }
}
