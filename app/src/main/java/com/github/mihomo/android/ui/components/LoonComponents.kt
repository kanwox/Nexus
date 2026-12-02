package com.github.mihomo.android.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import com.github.mihomo.android.ui.theme.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScrollModifierNode
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DelegatingNode
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Velocity
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.github.mihomo.android.i18n.AppStrings
import com.github.mihomo.android.i18n.LocalAppLanguage
import com.github.mihomo.android.ui.theme.*

@Composable
fun LoonTrafficCard(
    modifier: Modifier = Modifier,
    title: String,
    speed: String,
    isUpload: Boolean
) {
    val gradient = if (isUpload) {
        Brush.horizontalGradient(listOf(LoonGreen, LoonExtraColors.greenBright))
    } else {
        Brush.horizontalGradient(listOf(LoonBlue, LoonExtraColors.violet))
    }

    Surface(
        modifier = modifier
            // UI-A11Y-07: heightIn instead of a fixed height so the speed string is not
            // clipped at 1.3x/2.0x font scale.
            .heightIn(min = 82.dp)
            .shadow(
                elevation = 6.dp,
                shape = RoundedCornerShape(18.dp),
                spotColor = if (isUpload) LoonExtraColors.glowGreen else LoonExtraColors.glowBlue
            ),
        shape = RoundedCornerShape(18.dp),
        color = Color.Transparent
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(18.dp))
                .background(gradient)
        ) {
            Column(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .padding(start = 14.dp, end = 56.dp)
            ) {
                Text(
                    text = title,
                    color = LoonOnAccent.copy(alpha = 0.88f),
                    style = LoonTextStyles.subtitle(),
                    fontWeight = FontWeight.Medium
                )
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = if (speed.isBlank()) "--" else speed,
                    color = LoonOnAccent,
                    style = LoonTextStyles.cellTitleStrong(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Box(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 16.dp),
                contentAlignment = Alignment.Center
            ) {
                IosTrafficArrow(
                    isUpload = isUpload,
                    modifier = Modifier.size(width = 32.dp, height = 38.dp)
                )
            }
        }
    }
}

private data class ArrowMetrics(
    val cx: Float,
    val rApex: Float,
    val rWing: Float,
    val rInner: Float,
    val rBase: Float,
    val wingLeft: Float,
    val wingRight: Float,
    val stemLeft: Float,
    val stemRight: Float,
    val topY: Float,
    val bottomY: Float,
    val wingY: Float
)

private fun buildUploadArrowPath(m: ArrowMetrics): Path = Path().apply {
    moveTo(m.cx - m.rApex * 0.8f, m.topY + m.rApex * 0.8f)
    quadraticTo(m.cx, m.topY, m.cx + m.rApex * 0.8f, m.topY + m.rApex * 0.8f)
    lineTo(m.wingRight - m.rWing * 0.7f, m.wingY - m.rWing * 0.7f)
    quadraticTo(m.wingRight, m.wingY, m.wingRight - m.rWing, m.wingY)
    lineTo(m.stemRight + m.rInner, m.wingY)
    quadraticTo(m.stemRight, m.wingY, m.stemRight, m.wingY + m.rInner)
    lineTo(m.stemRight, m.bottomY - m.rBase)
    quadraticTo(m.stemRight, m.bottomY, m.stemRight - m.rBase, m.bottomY)
    lineTo(m.stemLeft + m.rBase, m.bottomY)
    quadraticTo(m.stemLeft, m.bottomY, m.stemLeft, m.bottomY - m.rBase)
    lineTo(m.stemLeft, m.wingY + m.rInner)
    quadraticTo(m.stemLeft, m.wingY, m.stemLeft - m.rInner, m.wingY)
    lineTo(m.wingLeft + m.rWing, m.wingY)
    quadraticTo(m.wingLeft, m.wingY, m.wingLeft + m.rWing * 0.7f, m.wingY - m.rWing * 0.7f)
    lineTo(m.cx - m.rApex * 0.8f, m.topY + m.rApex * 0.8f)
    close()
}

private fun buildDownloadArrowPath(m: ArrowMetrics): Path = Path().apply {
    moveTo(m.stemLeft, m.topY + m.rBase)
    quadraticTo(m.stemLeft, m.topY, m.stemLeft + m.rBase, m.topY)
    lineTo(m.stemRight - m.rBase, m.topY)
    quadraticTo(m.stemRight, m.topY, m.stemRight, m.topY + m.rBase)
    lineTo(m.stemRight, m.wingY - m.rInner)
    quadraticTo(m.stemRight, m.wingY, m.stemRight + m.rInner, m.wingY)
    lineTo(m.wingRight - m.rWing, m.wingY)
    quadraticTo(m.wingRight, m.wingY, m.wingRight - m.rWing * 0.7f, m.wingY + m.rWing * 0.7f)
    lineTo(m.cx + m.rApex * 0.8f, m.bottomY - m.rApex * 0.8f)
    quadraticTo(m.cx, m.bottomY, m.cx - m.rApex * 0.8f, m.bottomY - m.rApex * 0.8f)
    lineTo(m.wingLeft + m.rWing * 0.7f, m.wingY + m.rWing * 0.7f)
    quadraticTo(m.wingLeft, m.wingY, m.wingLeft + m.rWing, m.wingY)
    lineTo(m.stemLeft - m.rInner, m.wingY)
    quadraticTo(m.stemLeft, m.wingY, m.stemLeft, m.wingY - m.rInner)
    lineTo(m.stemLeft, m.topY + m.rBase)
    close()
}

/**
 * Modern iOS SF Symbols rounded traffic arrow.
 * Features organic rounded apex, rounded wingtips, smooth concave fillets, and rounded base.
 */
@Composable
private fun IosTrafficArrow(
    isUpload: Boolean,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val cx = w * 0.5f
        val wingW = w * 0.92f
        val stemW = w * 0.36f
        val metrics = ArrowMetrics(
            cx = cx,
            rApex = 2.4.dp.toPx(),
            rWing = 2.4.dp.toPx(),
            rInner = 2.8.dp.toPx(),
            rBase = 2.6.dp.toPx(),
            wingLeft = cx - wingW * 0.5f,
            wingRight = cx + wingW * 0.5f,
            stemLeft = cx - stemW * 0.5f,
            stemRight = cx + stemW * 0.5f,
            topY = 1.5.dp.toPx(),
            bottomY = h - 1.5.dp.toPx(),
            wingY = if (isUpload) h * 0.52f else h * 0.48f
        )
        val path = if (isUpload) buildUploadArrowPath(metrics) else buildDownloadArrowPath(metrics)

        val fillBrush = Brush.verticalGradient(
            colors = if (isUpload) {
                listOf(LoonOnAccent.copy(alpha = 0.78f), LoonOnAccent.copy(alpha = 0.45f))
            } else {
                listOf(LoonOnAccent.copy(alpha = 0.45f), LoonOnAccent.copy(alpha = 0.78f))
            },
            startY = 0f,
            endY = h
        )
        drawPath(path = path, brush = fillBrush)

        val strokeBrush = Brush.verticalGradient(
            colors = if (isUpload) {
                listOf(LoonOnAccent.copy(alpha = 0.95f), LoonOnAccent.copy(alpha = 0.65f))
            } else {
                listOf(LoonOnAccent.copy(alpha = 0.65f), LoonOnAccent.copy(alpha = 0.95f))
            },
            startY = 0f,
            endY = h
        )
        drawPath(
            path = path,
            brush = strokeBrush,
            style = Stroke(
                width = 1.4.dp.toPx(),
                cap = StrokeCap.Round,
                join = StrokeJoin.Round
            )
        )
    }
}

@Composable
fun LoonShortcutCard(
    modifier: Modifier = Modifier,
    title: String,
    subtitle: String,
    icon: @Composable () -> Unit,
    isEditing: Boolean = false,
    onDelete: (() -> Unit)? = null,
    onClick: () -> Unit
) {
    val haptic = rememberIosHaptic()
    val cardShape = RoundedCornerShape(18.dp)
    Surface(
        modifier = modifier
            .heightIn(min = 118.dp)
            .iosPressable(enabled = !isEditing, pressedScale = 0.982f, focusShape = cardShape) {
                haptic.lightTick()
                onClick()
            }
            .shadow(1.5.dp, cardShape, spotColor = LoonExtraColors.shadowHairline)
            .clip(cardShape)
            .border(width = 0.5.dp, color = LoonCardBorder, shape = cardShape),
        color = LoonCard
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(start = 14.dp, top = 14.dp, end = 56.dp)
            ) {
                Text(
                    text = title,
                    color = LoonTextPrimary,
                    style = LoonTextStyles.cellTitleStrong(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (subtitle.isNotBlank()) {
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = subtitle,
                        color = LoonTextSecondary,
                        style = LoonTextStyles.subtitle(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Box(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = 14.dp, bottom = 14.dp),
                contentAlignment = Alignment.Center
            ) {
                ShortcutCardTrailingHandle(isEditing = isEditing)
            }

            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 10.dp, bottom = 10.dp)
                    .size(54.dp),
                contentAlignment = Alignment.BottomEnd
            ) {
                icon()
            }

            if (isEditing && onDelete != null) {
                ShortcutCardDeleteBadge(
                    onDelete = onDelete,
                    modifier = Modifier.align(Alignment.TopEnd)
                )
            }
        }
    }
}

@Composable
private fun ShortcutCardTrailingHandle(isEditing: Boolean) {
    if (isEditing) {
        val handleColor = LoonTextSecondary
        Canvas(modifier = Modifier.size(18.dp)) {
            val stroke = 2.dp.toPx()
            val w = size.width
            val h = size.height
            drawLine(handleColor, Offset(0f, h * 0.35f), Offset(w, h * 0.35f), stroke, StrokeCap.Round)
            drawLine(handleColor, Offset(0f, h * 0.65f), Offset(w, h * 0.65f), stroke, StrokeCap.Round)
        }
    } else {
        Icon(
            painter = painterResource(NexusIcons.ChevronRight),
            contentDescription = null,
            tint = LoonTextSecondary,
            modifier = Modifier.size(20.dp)
        )
    }
}

@Composable
private fun ShortcutCardDeleteBadge(
    onDelete: () -> Unit,
    modifier: Modifier = Modifier
) {
    val deleteLabel = AppStrings.get("profile_delete", LocalAppLanguage.current)
    Box(
        modifier = modifier
            .sizeIn(minWidth = LoonSizes.touchTargetMin, minHeight = LoonSizes.touchTargetMin)
            .iosFocusRing(CircleShape)
            .clickable(onClick = onDelete)
            .semantics {
                contentDescription = deleteLabel
                role = Role.Button
            },
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(22.dp)
                .clip(CircleShape)
                .background(IosRed),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "\u2212",
                color = LoonOnAccent,
                style = LoonTextStyles.calloutLarge(),
                fontWeight = FontWeight.ExtraBold
            )
        }
    }
}

// -------------------------------------------------------------
// iOS/Loon Style High-Fidelity Canvas Illustrations
// -------------------------------------------------------------

@Composable
fun RequestLogsIllustration() {
    Box(modifier = Modifier.size(54.dp)) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height

            // Main document paper card (vibrant violet-purple with subtle lighting)
            val docGrad = Brush.verticalGradient(
                colors = listOf(LoonExtraColors.purple, LoonExtraColors.purpleDark),
                startY = h * 0.16f,
                endY = h * 0.84f
            )
            drawRoundRect(
                brush = docGrad,
                topLeft = Offset(w * 0.18f, h * 0.16f),
                size = Size(w * 0.64f, h * 0.68f),
                cornerRadius = CornerRadius(8.dp.toPx())
            )

            // Three white data lines on document body (1:1 identical to original Loon image)
            // Top line: shorter and bolder
            drawRoundRect(
                color = LoonOnAccent,
                topLeft = Offset(w * 0.28f, h * 0.32f),
                size = Size(w * 0.24f, h * 0.055f),
                cornerRadius = CornerRadius(2.dp.toPx())
            )
            // Middle line: longer
            drawRoundRect(
                color = LoonOnAccent.copy(alpha = 0.95f),
                topLeft = Offset(w * 0.28f, h * 0.45f),
                size = Size(w * 0.44f, h * 0.055f),
                cornerRadius = CornerRadius(2.dp.toPx())
            )
            // Bottom line: medium length
            drawRoundRect(
                color = LoonOnAccent.copy(alpha = 0.95f),
                topLeft = Offset(w * 0.28f, h * 0.58f),
                size = Size(w * 0.32f, h * 0.055f),
                cornerRadius = CornerRadius(2.dp.toPx())
            )
        }
    }
}

@Composable
fun ProfilesIllustration() {
    Box(modifier = Modifier.size(54.dp)) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val cardW = w * 0.62f
            val cardH = h * 0.52f
            val cornerRadius = CornerRadius(5.5.dp.toPx())

            // Two stacked card layers (from back to front)
            // 1. Back card (upper-right)
            drawRoundRect(
                color = LoonExtraColors.bluePale,
                topLeft = Offset(w * 0.22f, h * 0.18f),
                size = Size(cardW, cardH),
                cornerRadius = cornerRadius
            )

            // Subtle drop shadow under front card for depth separation
            drawRoundRect(
                color = LoonOverlayScrim,
                topLeft = Offset(w * 0.12f, h * 0.30f + 1.dp.toPx()),
                size = Size(cardW, cardH),
                cornerRadius = cornerRadius
            )

            // 2. Front card (blue gradient)
            val frontGradient = Brush.linearGradient(
                colors = listOf(LoonExtraColors.blue, LoonExtraColors.blueDark),
                start = Offset(w * 0.12f, h * 0.30f),
                end = Offset(w * 0.12f + cardW, h * 0.30f + cardH)
            )
            drawRoundRect(
                brush = frontGradient,
                topLeft = Offset(w * 0.12f, h * 0.30f),
                size = Size(cardW, cardH),
                cornerRadius = cornerRadius
            )

            // White lines on front card
            drawRoundRect(
                color = LoonOnAccent.copy(alpha = 0.9f),
                topLeft = Offset(w * 0.20f, h * 0.45f),
                size = Size(w * 0.38f, h * 0.07f),
                cornerRadius = CornerRadius(2.dp.toPx())
            )
            drawRoundRect(
                color = LoonOnAccent.copy(alpha = 0.6f),
                topLeft = Offset(w * 0.20f, h * 0.59f),
                size = Size(w * 0.28f, h * 0.07f),
                cornerRadius = CornerRadius(2.dp.toPx())
            )
        }
    }
}

@Composable
fun RulesIllustration() {
    Box(modifier = Modifier.size(54.dp)) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val gradient = Brush.linearGradient(
                colors = listOf(LoonExtraColors.sky, LoonExtraColors.skyDark),
                start = Offset(0f, 0f),
                end = Offset(w, h)
            )
            val drawDiamond = { cy: Float, alpha: Float ->
                val path = Path().apply {
                    moveTo(w * 0.48f, cy - h * 0.14f)
                    lineTo(w * 0.86f, cy)
                    lineTo(w * 0.48f, cy + h * 0.14f)
                    lineTo(w * 0.10f, cy)
                    close()
                }
                drawPath(path, brush = gradient, alpha = alpha)
            }
            drawDiamond(h * 0.64f, 0.5f)
            drawDiamond(h * 0.48f, 0.75f)
            drawDiamond(h * 0.32f, 1.0f)

            // White connected nodes on top diamond
            val n1 = Offset(w * 0.36f, h * 0.32f)
            val n2 = Offset(w * 0.60f, h * 0.26f)
            val n3 = Offset(w * 0.58f, h * 0.38f)
            drawLine(LoonOnAccent, n1, n2, strokeWidth = 2.dp.toPx())
            drawLine(LoonOnAccent, n1, n3, strokeWidth = 2.dp.toPx())
            drawCircle(LoonOnAccent, radius = 3.dp.toPx(), center = n1)
            drawCircle(LoonOnAccent, radius = 2.5.dp.toPx(), center = n2)
            drawCircle(LoonOnAccent, radius = 2.5.dp.toPx(), center = n3)
        }
    }
}

@Composable
fun PluginsIllustration() {
    Box(modifier = Modifier.size(54.dp)) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val gradient = Brush.linearGradient(
                colors = listOf(LoonExtraColors.indigo, LoonExtraColors.indigoDark),
                start = Offset(0f, 0f),
                end = Offset(w, h)
            )
            // Puzzle main body
            drawRoundRect(
                brush = gradient,
                topLeft = Offset(w * 0.18f, h * 0.18f),
                size = Size(w * 0.56f, h * 0.56f),
                cornerRadius = CornerRadius(6.dp.toPx())
            )
            // Top tab knob
            drawCircle(
                brush = gradient,
                radius = w * 0.14f,
                center = Offset(w * 0.46f, h * 0.18f)
            )
            // Right tab knob
            drawCircle(
                brush = gradient,
                radius = w * 0.14f,
                center = Offset(w * 0.74f, h * 0.46f)
            )
        }
    }
}

@Composable
fun NodesIllustration() {
    Box(modifier = Modifier.size(54.dp)) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height

            val bladeGradient = Brush.linearGradient(
                colors = listOf(LoonExtraColors.blue, LoonExtraColors.blueMain),
                start = Offset(0f, 0f),
                end = Offset(w, h)
            )

            val cornerRadius = CornerRadius(6.dp.toPx())
            val bladeWidth = w * 0.66f
            val bladeHeight = h * 0.29f
            val bladeLeft = w * 0.17f

            // Top Server Blade
            val topBladeY = h * 0.16f
            drawRoundRect(
                brush = bladeGradient,
                topLeft = Offset(bladeLeft, topBladeY),
                size = Size(bladeWidth, bladeHeight),
                cornerRadius = cornerRadius
            )
            // Top Blade LED indicator (clean white dot on the left)
            drawCircle(
                color = LoonOnAccent,
                radius = 3.6.dp.toPx(),
                center = Offset(bladeLeft + bladeHeight * 0.58f, topBladeY + bladeHeight * 0.50f)
            )

            // Bottom Server Blade
            val bottomBladeY = h * 0.53f
            drawRoundRect(
                brush = bladeGradient,
                topLeft = Offset(bladeLeft, bottomBladeY),
                size = Size(bladeWidth, bladeHeight),
                cornerRadius = cornerRadius
            )
            // Bottom Blade LED indicator (clean white dot on the left)
            drawCircle(
                color = LoonOnAccent,
                radius = 3.6.dp.toPx(),
                center = Offset(bladeLeft + bladeHeight * 0.58f, bottomBladeY + bladeHeight * 0.50f)
            )
        }
    }
}


@Composable
fun NetworkShareIllustration() {
    Box(modifier = Modifier.size(54.dp)) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val gradient = Brush.linearGradient(
                colors = listOf(LoonExtraColors.red, LoonExtraColors.redDark),
                start = Offset(0f, 0f),
                end = Offset(w, h)
            )
            val center = Offset(w * 0.46f, h * 0.48f)
            // Central transmitter circle
            drawCircle(brush = gradient, radius = 5.5.dp.toPx(), center = center)
            // Inner radiating arc wave
            drawArc(
                brush = gradient,
                startAngle = 135f,
                sweepAngle = 270f,
                useCenter = false,
                topLeft = Offset(center.x - 12.dp.toPx(), center.y - 12.dp.toPx()),
                size = Size(24.dp.toPx(), 24.dp.toPx()),
                style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round)
            )
            // Outer radiating arc wave
            drawArc(
                brush = gradient,
                startAngle = 135f,
                sweepAngle = 270f,
                useCenter = false,
                topLeft = Offset(center.x - 19.dp.toPx(), center.y - 19.dp.toPx()),
                size = Size(38.dp.toPx(), 38.dp.toPx()),
                style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round)
            )
        }
    }
}

@Composable
fun DnsIllustration() {
    Box(modifier = Modifier.size(54.dp)) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val gradient = Brush.linearGradient(
                colors = listOf(LoonExtraColors.green, LoonExtraColors.greenDark),
                start = Offset(0f, 0f),
                end = Offset(w, h)
            )
            // Main server chip body
            drawRoundRect(
                brush = gradient,
                topLeft = Offset(w * 0.18f, h * 0.20f),
                size = Size(w * 0.64f, h * 0.60f),
                cornerRadius = CornerRadius(6.dp.toPx())
            )
            // Three server slots
            val slotColor = LoonOnAccent.copy(alpha = 0.85f)
            drawRoundRect(color = slotColor, topLeft = Offset(w * 0.26f, h * 0.31f), size = Size(w * 0.14f, h * 0.08f), cornerRadius = CornerRadius(2.dp.toPx()))
            drawRoundRect(color = slotColor, topLeft = Offset(w * 0.26f, h * 0.46f), size = Size(w * 0.14f, h * 0.08f), cornerRadius = CornerRadius(2.dp.toPx()))
            drawRoundRect(color = slotColor, topLeft = Offset(w * 0.26f, h * 0.61f), size = Size(w * 0.14f, h * 0.08f), cornerRadius = CornerRadius(2.dp.toPx()))
            // Right-side label lines
            drawRoundRect(color = LoonOnAccent.copy(alpha = 0.7f), topLeft = Offset(w * 0.46f, h * 0.33f), size = Size(w * 0.28f, h * 0.06f), cornerRadius = CornerRadius(2.dp.toPx()))
            drawRoundRect(color = LoonOnAccent.copy(alpha = 0.7f), topLeft = Offset(w * 0.46f, h * 0.48f), size = Size(w * 0.20f, h * 0.06f), cornerRadius = CornerRadius(2.dp.toPx()))
            drawRoundRect(color = LoonOnAccent.copy(alpha = 0.7f), topLeft = Offset(w * 0.46f, h * 0.63f), size = Size(w * 0.24f, h * 0.06f), cornerRadius = CornerRadius(2.dp.toPx()))
        }
    }
}

@Composable
fun AppRoutingIllustration() {
    Box(modifier = Modifier.size(54.dp)) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height

            // Single rounded square background (scaled down to 0.72f to match other icons)
            val bgGrad = Brush.linearGradient(
                colors = listOf(LoonExtraColors.indigoDark, LoonExtraColors.blueMain),
                start = Offset(0f, 0f),
                end = Offset(w, h)
            )
            drawRoundRect(
                brush = bgGrad,
                topLeft = Offset(w * 0.14f, h * 0.14f),
                size = Size(w * 0.72f, h * 0.72f),
                cornerRadius = CornerRadius(8.dp.toPx())
            )

            // 1. Larger Plus (+) in Top-Left
            val cx1 = w * 0.38f
            val cy1 = h * 0.38f
            val armPlus = 4.8.dp.toPx()
            val strokePlus = 2.5.dp.toPx()
            // Horizontal bar of plus
            drawLine(
                color = LoonOnAccent,
                start = Offset(cx1 - armPlus, cy1),
                end = Offset(cx1 + armPlus, cy1),
                strokeWidth = strokePlus,
                cap = StrokeCap.Round
            )
            // Vertical bar of plus
            drawLine(
                color = LoonOnAccent,
                start = Offset(cx1, cy1 - armPlus),
                end = Offset(cx1, cy1 + armPlus),
                strokeWidth = strokePlus,
                cap = StrokeCap.Round
            )

            // 2. Smaller Minus (-) in Bottom-Right
            val cx2 = w * 0.62f
            val cy2 = h * 0.62f
            val armMinus = 3.4.dp.toPx()
            val strokeMinus = 2.0.dp.toPx()
            // Horizontal bar of minus
            drawLine(
                color = LoonOnAccent.copy(alpha = 0.95f),
                start = Offset(cx2 - armMinus, cy2),
                end = Offset(cx2 + armMinus, cy2),
                strokeWidth = strokeMinus,
                cap = StrokeCap.Round
            )
        }
    }
}

// -------------------------------------------------------------
// Floating Bottom Navigation Bar
// -------------------------------------------------------------

@Composable
fun LoonFloatingBottomBar(
    selectedTab: Int,
    onTabSelected: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier
            .shadow(16.dp, RoundedCornerShape(32.dp), spotColor = LoonExtraColors.shadowSoft)
            .border(0.5.dp, LocalLoonColors.current.bottomBarBorder, RoundedCornerShape(32.dp)),
        shape = RoundedCornerShape(32.dp),
        color = LocalLoonColors.current.bottomBarBg
    ) {
        Row(
            modifier = Modifier
                .padding(horizontal = 16.dp, vertical = 7.dp)
                .selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val lang = LocalAppLanguage.current
            BottomNavItem(
                iconRes = NexusIcons.Speed,
                label = AppStrings.get("nav_dashboard", lang),
                isSelected = selectedTab == 0,
                onClick = { onTabSelected(0) }
            )
            BottomNavItem(
                customIcon = { tint ->
                    StandardCubeIcon(tint = tint, modifier = Modifier.size(22.dp))
                },
                label = AppStrings.get("nav_proxies", lang),
                isSelected = selectedTab == 1,
                onClick = { onTabSelected(1) }
            )
            BottomNavItem(
                iconRes = NexusIcons.SettingsOutlined,
                label = AppStrings.get("nav_settings", lang),
                isSelected = selectedTab == 2,
                onClick = { onTabSelected(2) }
            )
        }
    }
}

@Composable
fun StandardCubeIcon(
    tint: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = Stroke(
            width = 1.8.dp.toPx(),
            cap = StrokeCap.Round,
            join = StrokeJoin.Round
        )

        // Center point where the 3 visible isometric edges join
        val cx = w * 0.5f
        val cy = h * 0.52f

        // Top diamond (top face)
        val topP = Path().apply {
            moveTo(cx, h * 0.12f)
            lineTo(w * 0.88f, h * 0.32f)
            lineTo(cx, cy)
            lineTo(w * 0.12f, h * 0.32f)
            close()
        }
        drawPath(topP, color = tint.copy(alpha = 0.08f))
        drawPath(topP, color = tint, style = stroke)

        // Left face
        val leftP = Path().apply {
            moveTo(w * 0.12f, h * 0.32f)
            lineTo(cx, cy)
            lineTo(cx, h * 0.92f)
            lineTo(w * 0.12f, h * 0.72f)
            close()
        }
        drawPath(leftP, color = tint, style = stroke)

        // Right face
        val rightP = Path().apply {
            moveTo(cx, cy)
            lineTo(w * 0.88f, h * 0.32f)
            lineTo(w * 0.88f, h * 0.72f)
            lineTo(cx, h * 0.92f)
            close()
        }
        drawPath(rightP, color = tint, style = stroke)
    }
}

@Composable
private fun BottomNavItem(
    @DrawableRes iconRes: Int? = null,
    customIcon: (@Composable (Color) -> Unit)? = null,
    label: String,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    val haptic = rememberIosHaptic()
    val reduceMotion = LocalReduceMotion.current
    val targetTint = if (isSelected) LoonInfoText else LoonTextSecondary
    val tint by animateColorAsState(
        targetValue = targetTint,
        animationSpec = if (reduceMotion) snap() else tween(durationMillis = LoonMotion.normalMs),
        label = "nav_tint"
    )

    Column(
        modifier = Modifier
            .widthIn(min = 56.dp)
            .sizeIn(minWidth = LoonSizes.touchTargetMin, minHeight = LoonSizes.touchTargetMin)
            .iosFocusRing(RoundedCornerShape(LoonRadii.control))
            .selectable(
                selected = isSelected,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                role = Role.Tab,
                onClick = {
                    haptic.navTabSelection()
                    onClick()
                }
            )
            .padding(horizontal = 6.dp, vertical = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (customIcon != null) {
            customIcon(tint)
        } else if (iconRes != null) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(22.dp)
            )
        }
        Spacer(modifier = Modifier.height(1.dp))
        Text(
            text = label,
            color = tint,
            style = LoonTextStyles.tab(strong = isSelected),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

// -------------------------------------------------------------
// iOS-style Rubber-Band Bounce Overscroll (Translates content rigidly without stretching)
// allowTop=true  → produces space when pulling past the top edge
// allowBottom=true → produces space when pushing past the bottom edge
// -------------------------------------------------------------
@Composable
fun rememberBounceOverscrollConnection(
    allowTop: Boolean = true,
    allowBottom: Boolean = true
): Pair<NestedScrollConnection, State<Float>> {
    val coroutineScope = rememberCoroutineScope()
    val overscrollOffset = remember { mutableFloatStateOf(0f) }
    val density = androidx.compose.ui.platform.LocalDensity.current
    val reduceMotion = LocalReduceMotion.current
    val maxPullPx = with(density) { 110.dp.toPx() }.coerceAtLeast(1f)
    val dampingZonePx = with(density) { 250.dp.toPx() }.coerceAtLeast(1f)

    val connection = remember(allowTop, allowBottom, maxPullPx, dampingZonePx, reduceMotion) {
        BounceOverscrollConnection(
            coroutineScope = coroutineScope,
            overscrollOffset = overscrollOffset,
            allowTop = allowTop,
            allowBottom = allowBottom,
            maxPullPx = maxPullPx,
            dampingZonePx = dampingZonePx,
            reduceMotion = reduceMotion
        )
    }
    return Pair(connection, overscrollOffset)
}

private class BounceOverscrollConnection(
    private val coroutineScope: kotlinx.coroutines.CoroutineScope,
    private val overscrollOffset: MutableFloatState,
    private val allowTop: Boolean,
    private val allowBottom: Boolean,
    private val maxPullPx: Float,
    private val dampingZonePx: Float,
    private val reduceMotion: Boolean
) : NestedScrollConnection {
    private var springJob: kotlinx.coroutines.Job? = null

    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        if (reduceMotion) return Offset.Zero
        val current = overscrollOffset.floatValue
        if (current == 0f) return Offset.Zero
        if (current > 0f && available.y < 0f) {
            springJob?.cancel()
            val consumed = available.y.coerceAtLeast(-current)
            overscrollOffset.floatValue = current + consumed
            return Offset(0f, consumed)
        } else if (current < 0f && available.y > 0f) {
            springJob?.cancel()
            val consumed = available.y.coerceAtMost(-current)
            overscrollOffset.floatValue = current + consumed
            return Offset(0f, consumed)
        }
        return Offset.Zero
    }

    override fun onPostScroll(
        consumed: Offset,
        available: Offset,
        source: NestedScrollSource
    ): Offset {
        if (reduceMotion) return Offset.Zero
        if (source == NestedScrollSource.UserInput && available.y != 0f) {
            val blocked = if (available.y > 0f) !allowTop else !allowBottom
            if (blocked) {
                return Offset.Zero
            }
            springJob?.cancel()
            val current = overscrollOffset.floatValue
            val resistance = (1f - (kotlin.math.abs(current) / dampingZonePx).coerceIn(0f, 0.85f)) * 0.42f
            val delta = available.y * resistance
            overscrollOffset.floatValue = (current + delta).coerceIn(-maxPullPx, maxPullPx)
            return Offset(0f, available.y)
        }
        return Offset.Zero
    }

    private fun animateBackToZero() {
        val startValue = overscrollOffset.floatValue
        if (startValue == 0f) return
        springJob?.cancel()
        if (reduceMotion) {
            overscrollOffset.floatValue = 0f
            return
        }
        springJob = coroutineScope.launch {
            animate(
                initialValue = startValue,
                targetValue = 0f,
                animationSpec = spring(
                    dampingRatio = LoonMotion.accordionDampingRatio,
                    stiffness = LoonMotion.accordionStiffness
                )
            ) { value, _ ->
                overscrollOffset.floatValue = value
            }
        }
    }

    override suspend fun onPreFling(available: Velocity): Velocity {
        if (overscrollOffset.floatValue != 0f) {
            animateBackToZero()
        }
        return Velocity.Zero
    }

    override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
        if (overscrollOffset.floatValue != 0f) {
            animateBackToZero()
        }
        return Velocity.Zero
    }
}

// iOS-style Rubber-Band Bounce Overscroll backed by Modifier.Node (zero composed overhead)
fun Modifier.bounceOverscroll(
    allowTop: Boolean = true,
    allowBottom: Boolean = true
): Modifier = this.then(BounceOverscrollElement(allowTop = allowTop, allowBottom = allowBottom))

private data class BounceOverscrollElement(
    val allowTop: Boolean,
    val allowBottom: Boolean
) : ModifierNodeElement<BounceOverscrollNode>() {
    override fun create(): BounceOverscrollNode = BounceOverscrollNode(allowTop, allowBottom)

    override fun update(node: BounceOverscrollNode) {
        node.allowTop = allowTop
        node.allowBottom = allowBottom
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "bounceOverscroll"
        properties["allowTop"] = allowTop
        properties["allowBottom"] = allowBottom
    }
}

private class BounceOverscrollNode(
    var allowTop: Boolean,
    var allowBottom: Boolean
) : DelegatingNode(), LayoutModifierNode, CompositionLocalConsumerModifierNode {
    private var overscrollOffsetPx by mutableFloatStateOf(0f)
    private var springJob: Job? = null

    private val connection = object : NestedScrollConnection {
        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
            if (!isAttached || currentValueOf(LocalReduceMotion)) {
                if (overscrollOffsetPx != 0f) overscrollOffsetPx = 0f
                return Offset.Zero
            }
            val current = overscrollOffsetPx
            if (current == 0f) return Offset.Zero
            return if (current > 0f && available.y < 0f) {
                springJob?.cancel()
                val consumed = available.y.coerceAtLeast(-current)
                overscrollOffsetPx = current + consumed
                Offset(0f, consumed)
            } else if (current < 0f && available.y > 0f) {
                springJob?.cancel()
                val consumed = available.y.coerceAtMost(-current)
                overscrollOffsetPx = current + consumed
                Offset(0f, consumed)
            } else {
                Offset.Zero
            }
        }

        override fun onPostScroll(
            consumed: Offset,
            available: Offset,
            source: NestedScrollSource
        ): Offset {
            if (!isAttached || currentValueOf(LocalReduceMotion)) return Offset.Zero
            if (source == NestedScrollSource.UserInput && available.y != 0f) {
                val blocked = if (available.y > 0f) !allowTop else !allowBottom
                if (blocked) return Offset.Zero
                springJob?.cancel()
                val density = currentValueOf(LocalDensity)
                val maxPullPx = with(density) { 110.dp.toPx() }.coerceAtLeast(1f)
                val dampingZonePx = with(density) { 250.dp.toPx() }.coerceAtLeast(1f)
                val current = overscrollOffsetPx
                val resistance = (1f - (kotlin.math.abs(current) / dampingZonePx).coerceIn(0f, 0.85f)) * 0.42f
                val delta = available.y * resistance
                overscrollOffsetPx = (current + delta).coerceIn(-maxPullPx, maxPullPx)
                return Offset(0f, available.y)
            }
            return Offset.Zero
        }

        override suspend fun onPreFling(available: Velocity): Velocity {
            if (overscrollOffsetPx != 0f) {
                animateBackToZero()
            }
            return Velocity.Zero
        }

        override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
            if (overscrollOffsetPx != 0f) {
                animateBackToZero()
            }
            return Velocity.Zero
        }
    }

    init {
        delegate(nestedScrollModifierNode(connection = connection, dispatcher = null))
    }

    private fun animateBackToZero() {
        val startValue = overscrollOffsetPx
        if (startValue == 0f) return
        springJob?.cancel()
        if (!isAttached || currentValueOf(LocalReduceMotion)) {
            overscrollOffsetPx = 0f
            return
        }
        springJob = coroutineScope.launch {
            animate(
                initialValue = startValue,
                targetValue = 0f,
                animationSpec = spring(
                    dampingRatio = LoonMotion.accordionDampingRatio,
                    stiffness = LoonMotion.accordionStiffness
                )
            ) { value, _ ->
                overscrollOffsetPx = value
            }
        }
    }

    override fun onDetach() {
        springJob?.cancel()
        springJob = null
        overscrollOffsetPx = 0f
    }

    override fun MeasureScope.measure(
        measurable: Measurable,
        constraints: Constraints
    ): MeasureResult {
        val placeable = measurable.measure(constraints)
        return layout(placeable.width, placeable.height) {
            placeable.placeWithLayer(0, 0) {
                clip = true
                translationY = overscrollOffsetPx
            }
        }
    }
}
