package com.maps.navigator.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.maps.navigator.navigation.ManeuverType

/**
 * Pure vector Canvas maneuver icon renderer for all road maneuver types,
 * eliminating heavyweight icon-pack dependencies while ensuring sharp high-DPI rendering.
 */
@Composable
fun ManeuverIcon(
    type: ManeuverType,
    exitNumber: Int? = null,
    tint: Color = Color.White,
    size: Dp = 44.dp,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier.size(size),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = this.size.width
            val h = this.size.height
            val stroke = (w * 0.11f).coerceAtLeast(3f)

            when (type) {
                ManeuverType.ROUNDABOUT, ManeuverType.ROTARY -> {
                    drawCircle(
                        color = tint,
                        radius = w * 0.34f,
                        center = Offset(w * 0.5f, h * 0.54f),
                        style = Stroke(width = stroke)
                    )
                    // Top-right exit arrow
                    drawArrowSegment(
                        from = Offset(w * 0.68f, h * 0.30f),
                        to = Offset(w * 0.86f, h * 0.14f),
                        color = tint,
                        strokeWidth = stroke
                    )
                }

                ManeuverType.ARRIVE, ManeuverType.ARRIVE_LEFT, ManeuverType.ARRIVE_RIGHT -> {
                    drawCircle(
                        color = tint,
                        radius = w * 0.24f,
                        center = Offset(w * 0.5f, h * 0.38f),
                        style = Stroke(width = stroke)
                    )
                    drawCircle(
                        color = tint,
                        radius = w * 0.08f,
                        center = Offset(w * 0.5f, h * 0.38f)
                    )
                    drawLine(
                        color = tint,
                        start = Offset(w * 0.5f, h * 0.62f),
                        end = Offset(w * 0.5f, h * 0.88f),
                        strokeWidth = stroke,
                        cap = StrokeCap.Round
                    )
                }

                ManeuverType.U_TURN_LEFT, ManeuverType.U_TURN_RIGHT -> {
                    val isRight = type == ManeuverType.U_TURN_RIGHT
                    val stemX = if (isRight) w * 0.32f else w * 0.68f
                    val tipX = if (isRight) w * 0.72f else w * 0.28f
                    val path = Path().apply {
                        moveTo(stemX, h * 0.86f)
                        lineTo(stemX, h * 0.38f)
                        cubicTo(
                            stemX, h * 0.14f,
                            tipX, h * 0.14f,
                            tipX, h * 0.38f
                        )
                        lineTo(tipX, h * 0.70f)
                    }
                    drawPath(
                        path = path,
                        color = tint,
                        style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
                    )
                    drawArrowHead(
                        from = Offset(tipX, h * 0.50f),
                        tip = Offset(tipX, h * 0.74f),
                        color = tint,
                        strokeWidth = stroke
                    )
                }

                ManeuverType.TURN_LEFT, ManeuverType.ON_RAMP_LEFT, ManeuverType.OFF_RAMP_LEFT -> {
                    drawBentArrow(
                        stemBottom = Offset(w * 0.62f, h * 0.86f),
                        elbow = Offset(w * 0.62f, h * 0.44f),
                        tip = Offset(w * 0.18f, h * 0.44f),
                        color = tint,
                        strokeWidth = stroke
                    )
                }

                ManeuverType.TURN_RIGHT, ManeuverType.ON_RAMP_RIGHT, ManeuverType.OFF_RAMP_RIGHT -> {
                    drawBentArrow(
                        stemBottom = Offset(w * 0.38f, h * 0.86f),
                        elbow = Offset(w * 0.38f, h * 0.44f),
                        tip = Offset(w * 0.82f, h * 0.44f),
                        color = tint,
                        strokeWidth = stroke
                    )
                }

                ManeuverType.SLIGHT_LEFT, ManeuverType.FORK_LEFT, ManeuverType.MERGE_LEFT -> {
                    drawBentArrow(
                        stemBottom = Offset(w * 0.58f, h * 0.86f),
                        elbow = Offset(w * 0.58f, h * 0.54f),
                        tip = Offset(w * 0.24f, h * 0.18f),
                        color = tint,
                        strokeWidth = stroke
                    )
                }

                ManeuverType.SLIGHT_RIGHT, ManeuverType.FORK_RIGHT, ManeuverType.MERGE_RIGHT,
                ManeuverType.ON_RAMP, ManeuverType.OFF_RAMP -> {
                    drawBentArrow(
                        stemBottom = Offset(w * 0.42f, h * 0.86f),
                        elbow = Offset(w * 0.42f, h * 0.54f),
                        tip = Offset(w * 0.76f, h * 0.18f),
                        color = tint,
                        strokeWidth = stroke
                    )
                }

                ManeuverType.SHARP_LEFT -> {
                    drawBentArrow(
                        stemBottom = Offset(w * 0.64f, h * 0.86f),
                        elbow = Offset(w * 0.64f, h * 0.28f),
                        tip = Offset(w * 0.20f, h * 0.72f),
                        color = tint,
                        strokeWidth = stroke
                    )
                }

                ManeuverType.SHARP_RIGHT -> {
                    drawBentArrow(
                        stemBottom = Offset(w * 0.36f, h * 0.86f),
                        elbow = Offset(w * 0.36f, h * 0.28f),
                        tip = Offset(w * 0.80f, h * 0.72f),
                        color = tint,
                        strokeWidth = stroke
                    )
                }

                ManeuverType.DEPART, ManeuverType.STRAIGHT, ManeuverType.CONTINUE, ManeuverType.MERGE -> {
                    drawArrowSegment(
                        from = Offset(w * 0.5f, h * 0.86f),
                        to = Offset(w * 0.5f, h * 0.16f),
                        color = tint,
                        strokeWidth = stroke
                    )
                }
            }
        }

        if ((type == ManeuverType.ROUNDABOUT || type == ManeuverType.ROTARY) &&
            exitNumber != null && exitNumber in 1..9
        ) {
            Text(
                text = exitNumber.toString(),
                color = tint,
                fontSize = (size.value * 0.32f).sp,
                fontWeight = FontWeight.ExtraBold
            )
        }
    }
}

private fun DrawScope.drawBentArrow(
    stemBottom: Offset,
    elbow: Offset,
    tip: Offset,
    color: Color,
    strokeWidth: Float
) {
    val path = Path().apply {
        moveTo(stemBottom.x, stemBottom.y)
        lineTo(elbow.x, elbow.y)
        lineTo(tip.x, tip.y)
    }
    drawPath(
        path = path,
        color = color,
        style = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round)
    )
    drawArrowHead(from = elbow, tip = tip, color = color, strokeWidth = strokeWidth)
}

private fun DrawScope.drawArrowSegment(
    from: Offset,
    to: Offset,
    color: Color,
    strokeWidth: Float
) {
    drawLine(
        color = color,
        start = from,
        end = to,
        strokeWidth = strokeWidth,
        cap = StrokeCap.Round
    )
    drawArrowHead(from = from, tip = to, color = color, strokeWidth = strokeWidth)
}

private fun DrawScope.drawArrowHead(
    from: Offset,
    tip: Offset,
    color: Color,
    strokeWidth: Float
) {
    val dx = tip.x - from.x
    val dy = tip.y - from.y
    val len = kotlin.math.hypot(dx, dy).coerceAtLeast(1f)
    val ux = dx / len
    val uy = dy / len
    val headLen = size.width * 0.24f
    val wing = headLen * 0.72f

    val leftWing = Offset(
        x = tip.x - ux * headLen - uy * wing,
        y = tip.y - uy * headLen + ux * wing
    )
    val rightWing = Offset(
        x = tip.x - ux * headLen + uy * wing,
        y = tip.y - uy * headLen - ux * wing
    )

    val headPath = Path().apply {
        moveTo(leftWing.x, leftWing.y)
        lineTo(tip.x, tip.y)
        lineTo(rightWing.x, rightWing.y)
    }
    drawPath(
        path = headPath,
        color = color,
        style = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round)
    )
}
