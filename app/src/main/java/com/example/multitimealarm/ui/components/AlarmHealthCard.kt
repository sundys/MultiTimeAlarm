package com.example.multitimealarm.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.multitimealarm.notify.AlarmHealthIssue

/**
 * 首页顶部的「响铃保障」提示卡。
 *
 * 只在确有问题时显示，点整张卡进入设置页逐项处理；
 * 影响"能不能响"的问题用错误色，其余（全屏、电池优化等）用中性色，
 * 避免每次打开都像在报警。
 */
@Composable
fun AlarmHealthCard(
    issues: List<AlarmHealthIssue>,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (issues.isEmpty()) return
    val critical = issues.any { it.critical }
    val container = if (critical) {
        MaterialTheme.colorScheme.errorContainer
    } else {
        MaterialTheme.colorScheme.secondaryContainer
    }
    val onContainer = if (critical) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onSecondaryContainer
    }

    Card(
        onClick = onClick,
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = container),
        border = BorderStroke(1.dp, onContainer.copy(alpha = 0.16f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 10.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Filled.WarningAmber,
                contentDescription = null,
                tint = onContainer,
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (critical) "响铃保障未完成" else "响铃保障建议",
                    style = MaterialTheme.typography.titleSmall,
                    color = onContainer,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = summary(issues),
                    style = MaterialTheme.typography.bodySmall,
                    color = onContainer.copy(alpha = 0.85f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = "前往处理",
                tint = onContainer.copy(alpha = 0.7f),
            )
        }
    }
}

/** 一行摘要：只有一项就说清楚，多项时优先说最要紧的那条 */
private fun summary(issues: List<AlarmHealthIssue>): String {
    val first = issues.first()
    return if (issues.size == 1) {
        "${first.title}：${first.detail}"
    } else {
        "${first.title}，另有 ${issues.size - 1} 项待处理"
    }
}
