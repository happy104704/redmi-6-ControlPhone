package com.techbao.controlphone.ui.components

/*
 * AppUi —— 通用 UI 组件（1.15.0 深色 + 靛蓝强调）
 *
 * 组件清单（签名保持不变，只换皮）：
 *   ControlPhoneTheme / PageTitle / SubPageTopBar / SectionLabel / FootNote
 *   GroupCard / RowDivider / ListRow / SegmentedSelector / StatusDot / PillButton
 *   AppDialog / DialogButton / InsetPanel / BatteryIcon / PrimaryActionButton
 * 新增：HeroCard（顶部连接状态卡）、TagBadge（「当前」「本机」徽标）、UiToken（设计令牌）
 */

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** 设计令牌（与效果图一致） */
object UiToken {
    val Bg = Color(0xFF06070A)
    val Card = Color(0xFF111319)
    val CardAlt = Color(0xFF171A22)
    val Line = Color(0xFF222733)
    val LineSoft = Color(0xFF1A1E27)
    val Text = Color(0xFFF2F4F8)
    val TextDim = Color(0xFFE4E8F3)
    val Sub = Color(0xFF8B93A6)
    val Hint = Color(0xFF6E7791)
    val Faint = Color(0xFF5F6779)
    val Accent = Color(0xFF6C7CFF)
    val Accent2 = Color(0xFF8A5CFF)
    val Ok = Color(0xFF35D08A)
    val Warn = Color(0xFFF59E0B)
    val Bad = Color(0xFFFF5B5B)
}

private val DarkScheme = darkColorScheme(
    primary = UiToken.Accent,
    onPrimary = Color.White,
    primaryContainer = Color(0xFF1A2040),
    onPrimaryContainer = UiToken.Text,
    secondary = UiToken.Accent2,
    background = UiToken.Bg,
    onBackground = UiToken.Text,
    surface = UiToken.Card,
    onSurface = UiToken.Text,
    surfaceVariant = UiToken.CardAlt,
    onSurfaceVariant = UiToken.Sub,
    outline = UiToken.Line,
    error = UiToken.Bad
)

@Composable
fun ControlPhoneTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = DarkScheme, content = content)
}

@Composable
fun PageTitle(text: String) {
    Text(
        text,
        fontSize = 26.sp,
        fontWeight = FontWeight.Bold,
        color = UiToken.Text,
        letterSpacing = 1.sp,
        modifier = Modifier.padding(top = 6.dp, bottom = 2.dp)
    )
}

@Composable
fun SubPageTopBar(title: String, onBack: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = onBack, contentPadding = PaddingValues(horizontal = 4.dp)) {
            Text("‹", fontSize = 22.sp, color = UiToken.Accent)
        }
        Text(title, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = UiToken.Text)
    }
}

@Composable
fun SectionLabel(text: String) {
    Text(
        text,
        fontSize = 12.sp,
        color = UiToken.Hint,
        letterSpacing = 0.6.sp,
        modifier = Modifier.padding(start = 4.dp, top = 10.dp, bottom = 2.dp)
    )
}

@Composable
fun FootNote(text: String) {
    Text(
        text,
        fontSize = 11.5.sp,
        color = UiToken.Faint,
        lineHeight = 16.sp,
        modifier = Modifier.padding(vertical = 4.dp)
    )
}

@Composable
fun GroupCard(title: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = UiToken.Card,
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, UiToken.Line.copy(alpha = 0.55f), RoundedCornerShape(20.dp))
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
            if (title != null) {
                Text(
                    title,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp,
                    color = UiToken.TextDim,
                    modifier = Modifier.padding(bottom = 8.dp)
                )
            }
            content()
        }
    }
}

@Composable
fun RowDivider() {
    HorizontalDivider(
        Modifier.padding(vertical = 6.dp),
        thickness = 1.dp,
        color = UiToken.LineSoft
    )
}

@Composable
fun ListRow(title: String, subtitle: String? = null, trailing: @Composable () -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp, color = UiToken.TextDim)
            subtitle?.let {
                Text(
                    it,
                    fontSize = 11.5.sp,
                    color = UiToken.Hint,
                    lineHeight = 15.sp,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
        }
        trailing()
    }
}

@Composable
fun SegmentedSelector(options: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.padding(vertical = 2.dp)
    ) {
        options.forEachIndexed { i, label ->
            val active = i == selected
            Box(
                Modifier
                    .background(
                        if (active) UiToken.Accent.copy(alpha = 0.16f) else UiToken.CardAlt,
                        RoundedCornerShape(12.dp)
                    )
                    .border(
                        1.dp,
                        if (active) UiToken.Accent.copy(alpha = 0.5f) else UiToken.Line,
                        RoundedCornerShape(12.dp)
                    )
                    .clickable { onSelect(i) }
            ) {
                Text(
                    label,
                    fontSize = 12.sp,
                    color = if (active) Color(0xFFCDD5FF) else UiToken.Sub,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                )
            }
        }
    }
}

@Composable
fun StatusDot(ok: Boolean) {
    Box(
        Modifier.size(9.dp).background(
            if (ok) UiToken.Ok else UiToken.Warn,
            RoundedCornerShape(50)
        )
    )
}

/** 绿色「当前」/ 蓝色「本机」徽标 */
@Composable
fun TagBadge(text: String, ok: Boolean = false) {
    val fg = if (ok) Color(0xFF8EF0C3) else Color(0xFFCDD5FF)
    val bg = if (ok) UiToken.Ok.copy(alpha = 0.12f) else UiToken.Accent.copy(alpha = 0.14f)
    val bc = if (ok) UiToken.Ok.copy(alpha = 0.32f) else UiToken.Accent.copy(alpha = 0.30f)
    Box(
        Modifier
            .background(bg, RoundedCornerShape(14.dp))
            .border(1.dp, bc, RoundedCornerShape(14.dp))
    ) {
        Text(
            text,
            fontSize = 11.sp,
            color = fg,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
        )
    }
}

@Composable
fun PillButton(text: String, onClick: () -> Unit = {}) {
    Box(
        Modifier
            .background(UiToken.Accent.copy(alpha = 0.16f), RoundedCornerShape(22.dp))
            .border(1.dp, UiToken.Accent.copy(alpha = 0.32f), RoundedCornerShape(22.dp))
            .clickable { onClick() }
    ) {
        Text(
            text,
            fontSize = 12.sp,
            color = Color(0xFFC7CEFF),
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp)
        )
    }
}

@Composable
fun InsetPanel(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = UiToken.Accent.copy(alpha = 0.08f),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, UiToken.Accent.copy(alpha = 0.20f), RoundedCornerShape(16.dp))
    ) { Column(Modifier.padding(14.dp), content = content) }
}

@Composable
fun AppDialog(title: String, onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = UiToken.CardAlt,
        title = { Text(title, color = UiToken.Text) },
        text = { Column(content = content) },
        confirmButton = {}
    )
}

@Composable
fun DialogButton(text: String, primary: Boolean = false, onClick: () -> Unit) {
    if (primary) Button(onClick = onClick) { Text(text) } else TextButton(onClick = onClick) { Text(text) }
}

/** 顶部连接状态卡：绿点 + 状态标题 + 名字/电量/IP 一行 + 渐变主按钮 */
@Composable
fun HeroCard(
    ok: Boolean,
    title: String,
    subtitle: String,
    buttonText: String,
    onButton: () -> Unit
) {
    Box(
        Modifier
            .fillMaxWidth()
            .background(
                Brush.linearGradient(listOf(Color(0xFF1A2040), Color(0xFF131626), Color(0xFF12141B))),
                RoundedCornerShape(24.dp)
            )
            .border(1.dp, Color(0xFF232A46), RoundedCornerShape(24.dp))
    ) {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(9.dp).background(if (ok) UiToken.Ok else UiToken.Warn, RoundedCornerShape(50)))
                Spacer(Modifier.width(11.dp))
                Column(Modifier.weight(1f)) {
                    Text(title, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = UiToken.Text)
                    Text(
                        subtitle,
                        fontSize = 11.5.sp,
                        color = Color(0xFF94A0BC),
                        letterSpacing = 0.4.sp,
                        modifier = Modifier.padding(top = 5.dp)
                    )
                }
            }
            Spacer(Modifier.height(14.dp))
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .background(
                        Brush.linearGradient(listOf(Color(0xFF5B6BFF), Color(0xFF8A5CFF))),
                        RoundedCornerShape(26.dp)
                    )
                    .clickable { onButton() },
                contentAlignment = Alignment.Center
            ) {
                Text(buttonText, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
            }
        }
    }
}

/** 主页主行动按钮（保留旧签名，内部换成渐变胶囊） */
@Composable
fun PrimaryActionButton(text: String, onClick: () -> Unit) {
    Box(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .background(
                Brush.linearGradient(listOf(Color(0xFF5B6BFF), Color(0xFF8A5CFF))),
                RoundedCornerShape(26.dp)
            )
            .clickable { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Text(text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
    }
}

@Composable
fun BatteryIcon(level: Int, charging: Boolean) {
    Text(
        buildString {
            append(if (charging) "⚡" else "")
            append("$level%")
        },
        fontSize = 12.sp,
        color = UiToken.Sub
    )
}
