package com.github.voxqon.xposed.clipLinkrouter.ui.price

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.github.voxqon.xposed.clipLinkrouter.price.PricePoint
import com.github.voxqon.xposed.clipLinkrouter.price.money
import com.github.voxqon.xposed.clipLinkrouter.price.priceDate
import com.github.voxqon.xposed.clipLinkrouter.price.priceZone
import java.math.BigDecimal
import java.time.Instant
import java.time.format.DateTimeFormatter
import kotlin.math.abs

private val pointTime = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(priceZone)
private val plotInset = 7.dp

@Composable
internal fun PriceChart(points: List<PricePoint>) {
    var selectedIndex by rememberSaveable(points.first().time, points.last().time, points.size) { mutableIntStateOf(-1) }
    val min = remember(points) { points.minOf(PricePoint::amount) }
    val max = remember(points) { points.maxOf(PricePoint::amount) }
    val mid = remember(min, max) { (min + max) / BigDecimal(2) }
    val first = points.first().time
    val last = points.last().time
    val coordinates = remember(points) {
        val range = max - min
        points.map { point ->
            val x = ((point.time - first).toDouble() / (last - first)).toFloat()
            val y = if (range.signum() == 0) 0.5f else ((max - point.amount).toDouble() / range.toDouble()).toFloat()
            Offset(x, y)
        }
    }
    val selected = points.getOrNull(selectedIndex)
    val line = MaterialTheme.colorScheme.primary
    val grid = MaterialTheme.colorScheme.outlineVariant
    val dotInner = MaterialTheme.colorScheme.surface
    val labels = MaterialTheme.typography.labelSmall
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Column(
                modifier = Modifier.height(155.dp),
                horizontalAlignment = Alignment.End,
                verticalArrangement = if (min == max) Arrangement.Center else Arrangement.SpaceBetween,
            ) {
                if (min == max) Text(money(min), style = labels)
                else for (value in listOf(max, mid, min)) Text(money(value), style = labels)
            }
            Canvas(Modifier.weight(1f).height(155.dp)
                .pointerInput(coordinates) {
                    detectTapGestures { position ->
                        val inset = plotInset.toPx()
                        selectedIndex = nearestPoint(coordinates, position, size.width.toFloat(), size.height.toFloat(), inset)
                    }
                }
                .pointerInput(coordinates) {
                    detectHorizontalDragGestures { change, _ ->
                        selectedIndex = nearestPoint(coordinates, change.position, size.width.toFloat(),
                            size.height.toFloat(), plotInset.toPx())
                    }
                }
                .semantics {
                    contentDescription = "价格折线图。横轴为日期，纵轴为价格。点按或横向滑动选择记录。"
                    customActions = listOf(
                        CustomAccessibilityAction("查看上一条价格记录") {
                            selectedIndex = if (selectedIndex < 0) points.lastIndex else (selectedIndex - 1).coerceAtLeast(0)
                            true
                        },
                        CustomAccessibilityAction("查看下一条价格记录") {
                            selectedIndex = (selectedIndex + 1).coerceAtMost(points.lastIndex)
                            true
                        },
                    )
                }) {
                val inset = plotInset.toPx()
                val width = (size.width - 2 * inset).coerceAtLeast(1f)
                val height = (size.height - 2 * inset).coerceAtLeast(1f)
                fun locate(point: Offset) = Offset(inset + point.x * width, inset + point.y * height)
                for (index in 0..2) {
                    val y = inset + index * height / 2
                    drawLine(grid, Offset(inset, y), Offset(inset + width, y), strokeWidth = 1.dp.toPx())
                }
                drawLine(grid, Offset(inset, inset), Offset(inset, inset + height), strokeWidth = 1.dp.toPx())
                val path = Path()
                coordinates.forEachIndexed { index, point ->
                    val (x, y) = locate(point)
                    if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                drawPath(path, line, style = Stroke(width = 2.dp.toPx()))
                if (coordinates.size <= 30) coordinates.forEach { drawCircle(line, 2.dp.toPx(), locate(it)) }
                coordinates.getOrNull(selectedIndex)?.let { point ->
                    val center = locate(point)
                    val dash = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx()))
                    drawLine(line, Offset(center.x, inset), Offset(center.x, inset + height), 1.dp.toPx(), pathEffect = dash)
                    drawLine(line, Offset(inset, center.y), Offset(center.x, center.y), 1.dp.toPx(), pathEffect = dash)
                    drawCircle(line, 5.dp.toPx(), center)
                    drawCircle(dotInner, 2.dp.toPx(), center)
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(priceDate(first).toString(), Modifier.weight(1f), style = labels)
            if (priceDate(first) != priceDate(last)) {
                Text(priceDate(last).toString(), Modifier.weight(1f), style = labels, textAlign = TextAlign.End)
            }
        }
        if (selected == null) {
            Text("点按曲线或横向滑动查看价格记录", style = MaterialTheme.typography.bodySmall)
        } else {
            Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.secondaryContainer) {
                Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                    Text(money(selected.amount), style = MaterialTheme.typography.titleMedium)
                    val time = if (selected.hasTime) pointTime.format(Instant.ofEpochMilli(selected.time))
                        else priceDate(selected.time).toString()
                    Text("$time（北京时间）", style = MaterialTheme.typography.bodySmall)
                    selected.condition?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
            }
        }
    }
}

internal fun nearestPoint(points: List<Offset>, tap: Offset, width: Float, height: Float, inset: Float): Int {
    if (points.isEmpty()) return -1
    val x = ((tap.x - inset) / (width - 2 * inset).coerceAtLeast(1f)).coerceIn(0f, 1f)
    val y = ((tap.y - inset) / (height - 2 * inset).coerceAtLeast(1f)).coerceIn(0f, 1f)
    val match = points.binarySearch { it.x.compareTo(x) }
    val right = if (match >= 0) match else -match - 1
    var best = right.coerceAtMost(points.lastIndex)
    if (right > 0 && abs(points[right - 1].x - x) < abs(points[best].x - x)) best = right - 1
    val horizontalDistance = abs(points[best].x - x)
    val initial = best
    fun check(index: Int) {
        if (abs(points[index].y - y) < abs(points[best].y - y)) best = index
    }
    var index = initial - 1
    while (index >= 0 && abs(points[index].x - x) == horizontalDistance) check(index--)
    index = initial + 1
    while (index <= points.lastIndex && abs(points[index].x - x) == horizontalDistance) check(index++)
    return best
}
