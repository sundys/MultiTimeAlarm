package com.example.multitimealarm

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.multitimealarm.ui.AlarmViewModel
import com.example.multitimealarm.ui.components.CategorySwitcher
import com.example.multitimealarm.ui.edit.AlarmEditScreen
import com.example.multitimealarm.ui.history.AlarmHistoryScreen
import com.example.multitimealarm.ui.list.AlarmListPage
import com.example.multitimealarm.ui.settings.SettingsScreen
import com.example.multitimealarm.ui.theme.BrandBlue
import com.example.multitimealarm.ui.theme.MultiTimeAlarmTheme
import com.example.multitimealarm.ui.theme.ThemeStore
import com.example.multitimealarm.ui.timer.CountdownCreateDialog
import com.example.multitimealarm.ui.timer.TimerPage
import kotlinx.coroutines.launch

/** 编辑页"新建闹钟"模式的哨兵 id（0 和正数是真实任务 id，null 表示列表页） */
private const val NEW_TASK_ID = -1L

class MainActivity : ComponentActivity() {

    override fun onResume() {
        super.onResume()
        // 最近任务卡片的隐藏状态跟随设置；任务被系统重建后标记会丢失，每次回到前台重新应用
        com.example.multitimealarm.util.RecentsStore.apply(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 内容延伸到系统栏下，系统栏底色由页面自身 surface 承担
        enableEdgeToEdge()
        setContent {
            val context = LocalContext.current
            // 主题状态由 Activity 层持有，切换后整个界面即时重组
            var themeMode by rememberSaveable { mutableIntStateOf(ThemeStore.themeMode(context)) }
            var dynamicColor by rememberSaveable { mutableStateOf(ThemeStore.dynamicColor(context)) }

            MultiTimeAlarmTheme(themeMode = themeMode, dynamicColor = dynamicColor) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    AlarmApp(
                        themeMode = themeMode,
                        onThemeModeChange = { mode ->
                            themeMode = mode
                            ThemeStore.setThemeMode(context, mode)
                        },
                        dynamicColor = dynamicColor,
                        onDynamicColorChange = { enabled ->
                            dynamicColor = enabled
                            ThemeStore.setDynamicColor(context, enabled)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun AlarmApp(
    viewModel: AlarmViewModel = viewModel(),
    themeMode: Int = 0,
    onThemeModeChange: (Int) -> Unit = {},
    dynamicColor: Boolean = false,
    onDynamicColorChange: (Boolean) -> Unit = {},
) {
    // 导航状态：列表(null) / 新建(-1) / 编辑(>0)；旋转后保留
    var editingTaskId by rememberSaveable { mutableStateOf<Long?>(null) }
    val allTasks by viewModel.tasks.collectAsState()
    val history by viewModel.history.collectAsState()
    val countdownTasks by viewModel.countdownTasks.collectAsState()
    val timerRunning by viewModel.timerRunning.collectAsState()
    val timerRemaining by viewModel.timerRemaining.collectAsState()
    // 倒计时任务归「计时」Tab；旧版"小憩"条目已在升级时并入普通闹钟，这里一并展示
    val alarmTasks = allTasks.filter { !it.data.task.isCountdown }

    var showHistory by rememberSaveable { mutableStateOf(false) }
    var showSettings by rememberSaveable { mutableStateOf(false) }
    var showCountdownDialog by rememberSaveable { mutableStateOf(false) }
    // 不为空时弹窗进入"编辑倒计时"模式；存 id 以便旋转后仍能定位到原任务
    var countdownEditingId by rememberSaveable { mutableStateOf<Long?>(null) }
    val countdownEditing = countdownEditingId?.let { id ->
        countdownTasks.firstOrNull { it.data.task.id == id }
    }
    var alarmListScrolling by remember { mutableStateOf(false) }
    var timerScrolling by remember { mutableStateOf(false) }

    // 列表开关：开启时若闹钟已无效（单次已过期 / 无可用时间点），直接跳到编辑页让用户修正
    val toggleTaskEnabled: (Long, Boolean) -> Unit = { taskId, enabled ->
        viewModel.toggleTaskEnabled(taskId, enabled) { needEditId ->
            editingTaskId = needEditId
        }
    }

    val pagerState = rememberPagerState(initialPage = 0) { 2 }
    val scope = rememberCoroutineScope()

    // 系统返回键：历史/设置/编辑页返回到首页，而不是退出应用
    BackHandler(enabled = showHistory || showSettings || editingTaskId != null) {
        when {
            showHistory -> showHistory = false
            showSettings -> showSettings = false
            else -> editingTaskId = null
        }
    }

    // Android 13+ 申请通知权限（安静发起，无需横幅；已授权或永久拒绝时不再重复发起）
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }
    val permContext = LocalContext.current
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33 &&
            androidx.core.content.ContextCompat.checkSelfPermission(
                permContext, Manifest.permission.POST_NOTIFICATIONS
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    // 每次回到前台补发「下个闹钟」常驻通知：它可能被 ROM 清理或被用户划掉，重新发一次即可；
    // 同时刷新「响铃保障」自检结果（用户可能刚在系统设置里改了权限/渠道）
    var healthIssues by remember { mutableStateOf<List<com.example.multitimealarm.notify.AlarmHealthIssue>>(emptyList()) }
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                viewModel.refreshNextAlarmNotification()
                healthIssues = runCatching {
                    com.example.multitimealarm.notify.AlarmHealth.issues(permContext)
                }.getOrDefault(emptyList())
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    if (showHistory) {
        AlarmHistoryScreen(
            history = history,
            onClear = viewModel::clearHistory,
            onBack = { showHistory = false },
        )
        return
    }

    if (showSettings) {
        SettingsScreen(
            themeMode = themeMode,
            onThemeModeChange = onThemeModeChange,
            dynamicColor = dynamicColor,
            onDynamicColorChange = onDynamicColorChange,
            onBack = { showSettings = false },
            onClearAll = viewModel::clearAllAlarms,
            onExportJson = viewModel::exportAlarmsJson,
            onRestoreJson = { json, onResult -> viewModel.restoreAlarmsJson(json, onResult) },
        )
        return
    }

    if (editingTaskId != null) {
        AlarmEditScreen(
            taskId = editingTaskId?.takeIf { it > 0 },
            loadTask = { viewModel.loadTask(it) },
            onSave = { task, times, removed -> viewModel.saveTask(task, times, removed) },
            onBack = { editingTaskId = null },
        )
        return
    }

    Scaffold(
        floatingActionButton = {
            val fabColor = if (dynamicColor) MaterialTheme.colorScheme.primary else BrandBlue
            if (pagerState.currentPage == 0) {
                ScrollingFab(
                    hidden = alarmListScrolling,
                    contentDescription = "新建闹钟",
                    containerColor = fabColor,
                    onClick = { editingTaskId = NEW_TASK_ID },
                )
            } else {
                ScrollingFab(
                    hidden = timerScrolling,
                    contentDescription = "创建倒计时",
                    containerColor = fabColor,
                    onClick = {
                        countdownEditingId = null
                        showCountdownDialog = true
                    },
                )
            }
        },
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            // 顶部同一行：分类胶囊居中，设置入口靠右；不再显示应用名
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            ) {
                CategorySwitcher(
                    labels = listOf("闹钟", "计时"),
                    selectedIndex = pagerState.currentPage,
                    onSelect = { index ->
                        scope.launch { pagerState.animateScrollToPage(index) }
                    },
                    modifier = Modifier.align(Alignment.Center),
                    // 开启动态取色时跟随主题主色；否则保持品牌蓝
                    selectedColor = if (dynamicColor) MaterialTheme.colorScheme.primary else BrandBlue,
                )
                IconButton(
                    onClick = { showHistory = true },
                    modifier = Modifier.align(Alignment.CenterStart),
                ) {
                    Icon(Icons.Filled.History, contentDescription = "响铃历史")
                }
                IconButton(
                    onClick = { showSettings = true },
                    modifier = Modifier.align(Alignment.CenterEnd),
                ) {
                    Icon(Icons.Filled.Settings, contentDescription = "设置")
                }
            }
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize(),
            ) { page ->
                if (page == 0) {
                    AlarmListPage(
                        tasks = alarmTasks,
                        onScrollingChanged = { alarmListScrolling = it },
                        onToggleTask = toggleTaskEnabled,
                        onDeleteTask = viewModel::deleteTask,
                        onEditTask = { editingTaskId = it },
                        onCreate = { editingTaskId = NEW_TASK_ID },
                        healthIssues = healthIssues,
                        onOpenSettings = { showSettings = true },
                    )
                } else {
                    TimerPage(
                        countdownTasks = countdownTasks,
                        running = timerRunning,
                        remainingMillis = timerRemaining,
                        onStart = { total -> viewModel.startTimer(total) },
                        onStop = viewModel::stopTimer,
                        onReset = viewModel::resetTimer,
                        onTimeChanged = viewModel::onTimerTimeChanged,
                        onDeleteTask = viewModel::deleteTask,
                        onEditTask = { item ->
                            countdownEditingId = item.data.task.id
                            showCountdownDialog = true
                        },
                        onCreate = {
                            countdownEditingId = null
                            showCountdownDialog = true
                        },
                        onScrollingChanged = { timerScrolling = it },
                    )
                }
            }
        }
    }

    if (showCountdownDialog) {
        CountdownCreateDialog(
            initial = countdownEditing,
            onDismiss = {
                showCountdownDialog = false
                countdownEditingId = null
            },
            onConfirm = { name, dateEpochDay, hour, minute, note ->
                val editing = countdownEditing
                showCountdownDialog = false
                countdownEditingId = null
                if (editing == null) {
                    viewModel.createCountdownTask(name, dateEpochDay, hour, minute, note)
                } else {
                    viewModel.updateCountdownTask(
                        editing.data.task.id, name, dateEpochDay, hour, minute, note,
                    )
                }
            },
        )
    }
}

/** 圆形 + 号浮动按钮：列表滚动时隐藏，停下后显示 */
@Composable
private fun ScrollingFab(
    hidden: Boolean,
    contentDescription: String,
    containerColor: Color,
    onClick: () -> Unit,
) {
    // 用可见性而不是透明度：隐藏时按钮不参与点击，避免挡住列表右下角
    AnimatedVisibility(visible = !hidden, enter = fadeIn(), exit = fadeOut()) {
        FloatingActionButton(
            onClick = onClick,
            shape = CircleShape,
            containerColor = containerColor,
            // 浅色主色（动态取色的暗色主题）下用深色图标保证可读性
            contentColor = if (containerColor.luminance() > 0.5f) Color(0xFF1A1C1E) else Color.White,
        ) {
            Icon(Icons.Default.Add, contentDescription = contentDescription)
        }
    }
}
