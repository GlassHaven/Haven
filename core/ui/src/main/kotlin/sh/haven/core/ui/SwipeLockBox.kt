package sh.haven.core.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Left-swipe wrapper (#940) that reveals a lock/unlock badge behind the trailing
 * edge of a list row and triggers [onToggleLock] when released past the swipe
 * threshold, then snaps back to rest without ever dismissing or deleting the row.
 */
@Composable
fun SwipeLockBox(
    isLocked: Boolean,
    actionContentDescription: String,
    onToggleLock: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    if (!enabled) {
        Box(modifier = modifier) { content() }
        return
    }

    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    val currentOnToggle by rememberUpdatedState(onToggleLock)
    val thresholdPx = with(density) { 64.dp.toPx() }
    val maxSwipePx = with(density) { 96.dp.toPx() }

    var rawOffsetPx by remember { mutableFloatStateOf(0f) }
    var dragging by remember { mutableStateOf(false) }
    var crossedThreshold by remember { mutableStateOf(false) }

    val animatedOffsetPx by animateFloatAsState(
        targetValue = if (dragging) rawOffsetPx else 0f,
        label = "swipe-lock-offset",
    )
    val displayOffsetPx = if (dragging) rawOffsetPx else animatedOffsetPx
    val armed = abs(displayOffsetPx) >= thresholdPx

    Box(
        modifier = modifier
            .fillMaxWidth()
            .pointerInput(thresholdPx, maxSwipePx) {
                detectHorizontalDragGestures(
                    onDragStart = {
                        dragging = true
                        rawOffsetPx = 0f
                        crossedThreshold = false
                    },
                    onDragEnd = {
                        val shouldFire = abs(rawOffsetPx) >= thresholdPx
                        dragging = false
                        rawOffsetPx = 0f
                        crossedThreshold = false
                        if (shouldFire) {
                            currentOnToggle()
                        }
                    },
                    onDragCancel = {
                        dragging = false
                        rawOffsetPx = 0f
                        crossedThreshold = false
                    },
                    onHorizontalDrag = { change, dragAmount ->
                        val next = (rawOffsetPx + dragAmount).coerceIn(-maxSwipePx, 0f)
                        if (next != rawOffsetPx) {
                            change.consume()
                            rawOffsetPx = next
                            val nowArmed = abs(next) >= thresholdPx
                            if (nowArmed && !crossedThreshold) {
                                crossedThreshold = true
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            } else if (!nowArmed && crossedThreshold) {
                                crossedThreshold = false
                            }
                        }
                    },
                )
            },
    ) {
        if (displayOffsetPx < -6f) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 16.dp)
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(
                        if (armed) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = if (isLocked) Icons.Filled.LockOpen else Icons.Filled.Lock,
                    contentDescription = actionContentDescription,
                    tint = if (armed) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .offset { IntOffset(displayOffsetPx.roundToInt(), 0) },
        ) {
            content()
        }
    }
}
