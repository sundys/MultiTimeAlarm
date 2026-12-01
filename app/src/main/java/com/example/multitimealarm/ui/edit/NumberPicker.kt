package com.example.multitimealarm.ui.edit

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs

private val PICKER_ITEM_HEIGHT = 44.dp
private const val DEFAULT_VISIBLE_ROWS = 3

/** 内容复制份数：循环滚动时始终锚定在中段，滑到首尾静默回锚 */
private const val COPIES = 5

/**
 * 单列数字滚动选择器，中间行即当前值，停下时回报选中的索引。
 *
 * - 始终循环滚动：内容复制多份并锚定在中段，滑到头自动回绕（23→00、59→00、十二月→正月）。
 * - 外部修改 [value]（例如编辑页回填、父级重置）时会把对应项滚到中间；
 *   用户自己滚动产生的值变化已经居中，不会重复滚动。
 * - [visibleRows] 默认 3（上下各留一行缓冲）；传 1 时只显示当前行。
 */
@Composable
fun NumberPickerColumn(
    value: Int,
    count: Int,
    onValueChange: (Int) -> Unit,
    modifier: Modifier = Modifier,
    label: (Int) -> String = { String.format(java.util.Locale.US, "%02d", it) },
    enabled: Boolean = true,
    visibleRows: Int = DEFAULT_VISIBLE_ROWS,
) {
    val listState = rememberLazyListState()
    val base = count * (COPIES / 2)
    // 只画可见行，上下留 (rows-1)/2 行缓冲，保证选中行落在视口正中
    val rows = visibleRows.coerceAtLeast(1)
    val sidePadding = PICKER_ITEM_HEIGHT * ((rows - 1) / 2)
    var initialized by remember { mutableStateOf(false) }
    var reanchoring by remember { mutableStateOf(false) }

    /** 离视口中心最近的项的下标（含副本偏移） */
    fun centeredIndex(): Int? {
        val info = listState.layoutInfo
        if (info.visibleItemsInfo.isEmpty()) return null
        val center = (info.viewportStartOffset + info.viewportEndOffset) / 2
        return info.visibleItemsInfo
            .minByOrNull { abs(it.offset + it.size / 2 - center) }?.index
    }

    // 等对话框完成布局后再滚动定位（首帧测量前滚动会偏移一格）
    LaunchedEffect(count) {
        androidx.compose.runtime.withFrameNanos { }
        androidx.compose.runtime.withFrameNanos { }
        listState.scrollToItem(value.coerceIn(0, count - 1) + base)
        initialized = true
    }

    // 外部改值时同步滚动到对应项
    LaunchedEffect(value, count) {
        if (!initialized) return@LaunchedEffect
        val centered = centeredIndex() ?: return@LaunchedEffect
        val target = value.coerceIn(0, count - 1)
        if (centered % count != target) {
            listState.scrollToItem(target + base)
        }
    }

    // 滚动停下后，回报"离视口中心最近"的项为选中值（初始定位完成前不回报）
    LaunchedEffect(listState.isScrollInProgress) {
        if (!initialized || listState.isScrollInProgress || reanchoring) return@LaunchedEffect
        val centered = centeredIndex() ?: return@LaunchedEffect

        // 接近首/尾副本时，静默回锚到中段等价位置
        if (centered < count || centered >= count * (COPIES - 1)) {
            reanchoring = true
            listState.scrollToItem(centered % count + base)
            reanchoring = false
        }
        val realValue = centered % count
        if (!reanchoring && realValue != value) onValueChange(realValue)
    }

    // 只显示选中的 visibleRows 行（默认 3 行，上下各留 1 行缓冲）
    Box(modifier.height(PICKER_ITEM_HEIGHT * rows)) {
        // 中间选中行高亮底色
        Box(
            modifier = Modifier
                .align(Alignment.Center)
                .fillMaxWidth()
                .height(PICKER_ITEM_HEIGHT)
                .background(
                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                    RoundedCornerShape(10.dp),
                ),
        )
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxWidth()
                .alpha(if (enabled) 1f else 0.38f),
            flingBehavior = rememberSnapFlingBehavior(lazyListState = listState),
            contentPadding = PaddingValues(vertical = sidePadding),
            horizontalAlignment = Alignment.CenterHorizontally,
            userScrollEnabled = enabled,
        ) {
            items(count * COPIES) { i ->
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(PICKER_ITEM_HEIGHT),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label(i % count),
                        fontSize = 24.sp,
                        fontWeight = FontWeight.Medium,
                        // 农历「十一月」这类较长文本必须单行，换行会顶破固定行高
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }
}
