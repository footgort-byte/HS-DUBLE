package com.alad.app.presentation.main

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

/** Saved look of the floating subtitle window (shared by the app and the overlay). */
object OverlaySettings {
    var textSize by mutableStateOf(18)
    var width by mutableStateOf(87)      // % of screen width
    var height by mutableStateOf(14)     // % of screen height
    var widthLand by mutableStateOf(60)   // landscape: % of screen width
    var heightLand by mutableStateOf(25)  // landscape: % of screen height
    var lines by mutableStateOf(3)
    var align by mutableStateOf(1)       // 0 right, 1 center, 2 left
    var textColor by mutableStateOf(0xFFFFD54F)
    var backColor by mutableStateOf(0xFF000000)
    var backAlpha by mutableStateOf(60)
    var textAlpha by mutableStateOf(100)

    fun load(context: Context) {
        val p = context.getSharedPreferences("overlay_box", Context.MODE_PRIVATE)
        textSize = p.getInt("size", 18)
        width = p.getInt("widthPct", 87)
        height = p.getInt("heightPct", 14)
        widthLand = p.getInt("widthLand", 60)
        heightLand = p.getInt("heightLand", 25)
        lines = p.getInt("lines", 3)
        align = p.getInt("align", 1)
        textColor = p.getLong("textColor", 0xFFFFD54F)
        backColor = p.getLong("backColor", 0xFF000000)
        backAlpha = p.getInt("backAlpha", 60)
        textAlpha = p.getInt("textAlpha", 100)
    }

    fun save(context: Context) {
        context.getSharedPreferences("overlay_box", Context.MODE_PRIVATE).edit()
            .putInt("size", textSize).putInt("widthPct", width).putInt("heightPct", height)
            .putInt("widthLand", widthLand).putInt("heightLand", heightLand)
            .putInt("lines", lines).putInt("align", align)
            .putLong("textColor", textColor).putLong("backColor", backColor)
            .putInt("backAlpha", backAlpha).putInt("textAlpha", textAlpha)
            .apply()
    }

    // Right and left are physical sides, the app is used with Arabic text
    fun textAlign() = when (align) {
        0 -> TextAlign.Right
        2 -> TextAlign.Left
        else -> TextAlign.Center
    }
}

@Composable
fun OverlaySettingsCard() {
    val context = LocalContext.current
    remember { OverlaySettings.load(context) }
    val s = OverlaySettings
    fun save() = s.save(context)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(Color(0xFF131D31))
            .padding(16.dp)
    ) {
        Text("إعدادات النافذة العائمة", color = Color.White, fontSize = 16.sp)
        Spacer(Modifier.height(10.dp))

        // Preview
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .fillMaxWidth()
                .height(120.dp)
                .background(Color(0xFF546E8A), RoundedCornerShape(14.dp))
        ) {
            Text(
                "هذا مثال على النص المعروض.",
                color = Color(s.textColor).copy(alpha = s.textAlpha / 100f),
                fontSize = s.textSize.sp,
                textAlign = s.textAlign(),
                modifier = Modifier
                    .fillMaxWidth(s.width / 100f)
                    .background(Color(s.backColor).copy(alpha = s.backAlpha / 100f))
                    .padding(8.dp)
            )
        }

        Setting("حجم النص", s.textSize, "sp", 12..34) { s.textSize = it; save() }
        Setting("العرض (عمودي)", s.width, "%", 30..100) { s.width = it; save() }
        Setting("الارتفاع (عمودي)", s.height, "%", 6..60) { s.height = it; save() }
        Setting("العرض (أفقي)", s.widthLand, "%", 20..100) { s.widthLand = it; save() }
        Setting("الارتفاع (أفقي)", s.heightLand, "%", 10..80) { s.heightLand = it; save() }
        Setting("عدد الأسطر", s.lines, "", 1..12) { s.lines = it; save() }

        Text("محاذاة النص", color = Color.White, fontSize = 13.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("يمين", "وسط", "يسار").forEachIndexed { i, name ->
                FilterChip(
                    selected = s.align == i,
                    onClick = { s.align = i; save() },
                    label = { Text(name) }
                )
            }
        }

        Colors("لون النص", listOf(0xFFFFFFFF, 0xFF4DD0C4, 0xFFFFD54F, 0xFF9CE66F, 0xFFF29BB2), s.textColor) {
            s.textColor = it; save()
        }
        Colors("لون الخلفية", listOf(0xFF000000, 0xFF1E1E20, 0xFF1E2A3D, 0xFF26211D, 0xFFFFFFFF), s.backColor) {
            s.backColor = it; save()
        }
        Setting("عتامة الخلفية", s.backAlpha, "%", 0..100) { s.backAlpha = it; save() }
        Setting("عتامة النص", s.textAlpha, "%", 20..100) { s.textAlpha = it; save() }
    }
}

@Composable
private fun Setting(title: String, value: Int, unit: String, range: IntRange, onChange: (Int) -> Unit) {
    Spacer(Modifier.height(8.dp))
    Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
        Text(title, color = Color.White, fontSize = 13.sp)
        Text("$value$unit", color = Color.Gray, fontSize = 13.sp)
    }
    Slider(
        value = value.toFloat(),
        onValueChange = { onChange(it.roundToInt()) },
        valueRange = range.first.toFloat()..range.last.toFloat()
    )
}

@Composable
private fun Colors(title: String, colors: List<Long>, selected: Long, onPick: (Long) -> Unit) {
    Spacer(Modifier.height(8.dp))
    Text(title, color = Color.White, fontSize = 13.sp)
    Spacer(Modifier.height(6.dp))
    Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
        colors.forEach { c ->
            Box(
                Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(Color(c))
                    .border(if (c == selected) 3.dp else 1.dp, if (c == selected) Color.Cyan else Color.Gray, CircleShape)
                    .clickable { onPick(c) }
            )
        }
    }
}
