package com.alad.app.core.service

import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.compose.animation.core.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.alad.app.data.repository.DubbingSessionRepository
import com.alad.app.ui.theme.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class OverlayWidgetService : LifecycleService() {

    companion object {
        val isWidgetActive = MutableStateFlow(false)
    }

    private lateinit var windowManager: WindowManager
    private lateinit var controllerComposeView: ComposeView
    private lateinit var subtitleComposeView: ComposeView

    private var controllerParams: WindowManager.LayoutParams? = null
    private var subtitleParams: WindowManager.LayoutParams? = null
    private var isSubtitleViewAttached = false

    private val savedStateRegistryOwner by lazy { ServiceSavedStateRegistryOwner(this) }
    private val viewModelStoreOwner by lazy { ServiceViewModelStoreOwner() }

    override fun onCreate() {
        super.onCreate()
        isWidgetActive.value = true
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        val layoutFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val density = resources.displayMetrics.density
        val screenW = resources.displayMetrics.widthPixels
        val screenH = resources.displayMetrics.heightPixels

        // 1. Controller Pill Window Params
        controllerParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutFlag,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            x = 24
            y = 220
        }

        // 2. New Subtitle Window Params (TOP|START for exact drag + 8-direction resize, persisted via SharedPreferences)
        val overlayPrefs = getSharedPreferences("fayrooz_overlay_prefs", Context.MODE_PRIVATE)
        val defaultW = (320 * density).toInt().coerceAtMost((screenW * 0.92f).toInt())
        val defaultH = (120 * density).toInt()
        val initW = overlayPrefs.getInt("sub_w", defaultW).coerceIn((100 * density).toInt(), (screenW * 0.98f).toInt())
        val initH = overlayPrefs.getInt("sub_h", defaultH).coerceIn((56 * density).toInt(), (screenH * 0.85f).toInt())
        val defaultX = ((screenW - initW) / 2).coerceAtLeast(0)
        val defaultY = (screenH - initH - (110 * density).toInt()).coerceAtLeast(0)
        val initX = overlayPrefs.getInt("sub_x", defaultX).coerceIn(0, (screenW - initW).coerceAtLeast(0))
        val initY = overlayPrefs.getInt("sub_y", defaultY).coerceIn(0, (screenH - initH).coerceAtLeast(0))

        subtitleParams = WindowManager.LayoutParams(
            initW,
            initH,
            layoutFlag,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            x = initX
            y = initY
        }

        // Setup Controller ComposeView
        controllerComposeView = ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                ALADTheme {
                    FloatingControllerCapsule(
                        onDrag = { dx, dy ->
                            controllerParams?.let { p ->
                                p.x = (p.x + dx.toInt()).coerceAtLeast(0)
                                p.y = (p.y + dy.toInt()).coerceAtLeast(0)
                                try { windowManager.updateViewLayout(controllerComposeView, p) } catch (_: Exception) {}
                            }
                        },
                        onClose = { stopSelf() },
                        onToggle = { isCurrentlyRunning ->
                            if (isCurrentlyRunning) {
                                val intent = Intent(this@OverlayWidgetService, AudioDubbingForegroundService::class.java).apply {
                                    action = AudioDubbingForegroundService.ACTION_STOP
                                }
                                startService(intent)
                            } else {
                                val intent = Intent(this@OverlayWidgetService, com.alad.app.TransparentCaptureActivity::class.java).apply {
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                startActivity(intent)
                            }
                        }
                    )
                }
            }
        }
        controllerComposeView.setViewTreeLifecycleOwner(this)
        controllerComposeView.setViewTreeSavedStateRegistryOwner(savedStateRegistryOwner)
        controllerComposeView.setViewTreeViewModelStoreOwner(viewModelStoreOwner)

        // Setup New Freeform Subtitle ComposeView
        subtitleComposeView = ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            visibility = View.GONE
            setContent {
                ALADTheme {
                    FloatingCinemaSubtitles(
                        onMove = { dx, dy ->
                            subtitleParams?.let { p ->
                                val maxX = (resources.displayMetrics.widthPixels - p.width).coerceAtLeast(0)
                                val maxY = (resources.displayMetrics.heightPixels - p.height).coerceAtLeast(0)
                                p.x = (p.x + dx.toInt()).coerceIn(0, maxX)
                                p.y = (p.y + dy.toInt()).coerceIn(0, maxY)
                                overlayPrefs.edit().putInt("sub_x", p.x).putInt("sub_y", p.y).commit()
                                try { windowManager.updateViewLayout(subtitleComposeView, p) } catch (_: Exception) {}
                            }
                        },
                        onResizeEdges = { dLeft, dTop, dRight, dBottom ->
                            subtitleParams?.let { p ->
                                val d = resources.displayMetrics.density
                                val minW = (100 * d).toInt()
                                val maxW = (resources.displayMetrics.widthPixels * 0.98f).toInt()
                                val minH = (56 * d).toInt()
                                val maxH = (resources.displayMetrics.heightPixels * 0.85f).toInt()

                                var newX = p.x
                                var newY = p.y
                                var newW = p.width
                                var newH = p.height

                                if (dLeft != 0f) {
                                    val candidateW = (newW - dLeft.toInt()).coerceIn(minW, maxW)
                                    val actualDelta = newW - candidateW
                                    newX = (newX + actualDelta).coerceAtLeast(0)
                                    newW = candidateW
                                }
                                if (dRight != 0f) {
                                    newW = (newW + dRight.toInt()).coerceIn(minW, maxW)
                                }
                                if (dTop != 0f) {
                                    val candidateH = (newH - dTop.toInt()).coerceIn(minH, maxH)
                                    val actualDelta = newH - candidateH
                                    newY = (newY + actualDelta).coerceAtLeast(0)
                                    newH = candidateH
                                }
                                if (dBottom != 0f) {
                                    newH = (newH + dBottom.toInt()).coerceIn(minH, maxH)
                                }

                                p.x = newX
                                p.y = newY
                                p.width = newW
                                p.height = newH
                                overlayPrefs.edit()
                                    .putInt("sub_x", p.x)
                                    .putInt("sub_y", p.y)
                                    .putInt("sub_w", p.width)
                                    .putInt("sub_h", p.height)
                                    .commit()
                                try { windowManager.updateViewLayout(subtitleComposeView, p) } catch (_: Exception) {}
                            }
                        },
                        onDismiss = {
                            DubbingSessionRepository.setSubtitleOverlayVisibility(false)
                        }
                    )
                }
            }
        }
        subtitleComposeView.setViewTreeLifecycleOwner(this)
        subtitleComposeView.setViewTreeSavedStateRegistryOwner(savedStateRegistryOwner)
        subtitleComposeView.setViewTreeViewModelStoreOwner(viewModelStoreOwner)

        windowManager.addView(controllerComposeView, controllerParams)
        try {
            windowManager.addView(subtitleComposeView, subtitleParams)
            isSubtitleViewAttached = true
        } catch (e: Exception) {
            android.util.Log.e("OverlayWidgetService", "Error initially attaching subtitle view", e)
        }

        lifecycleScope.launch {
            combine(
                DubbingSessionRepository.isDubbingRunning,
                DubbingSessionRepository.isSubtitleOverlayVisible,
                DubbingSessionRepository.isSubtitleOverlayLocked
            ) { isRunning, isVisible, isLocked ->
                Triple(isRunning && isVisible, isLocked, isRunning)
            }.collect { (shouldShowSubtitles, isLocked, _) ->
                if (!isSubtitleViewAttached) return@collect
                subtitleParams?.let { params ->
                    if (shouldShowSubtitles) {
                        params.flags = if (isLocked) {
                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        } else {
                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        }
                        subtitleComposeView.visibility = View.VISIBLE
                    } else {
                        params.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        subtitleComposeView.visibility = View.GONE
                    }
                    try {
                        windowManager.updateViewLayout(subtitleComposeView, params)
                    } catch (e: Exception) {
                        android.util.Log.e("OverlayWidgetService", "Error updating subtitle layout", e)
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        isWidgetActive.value = false
        if (::controllerComposeView.isInitialized) {
            try { windowManager.removeView(controllerComposeView) } catch (_: Exception) {}
        }
        if (isSubtitleViewAttached && ::subtitleComposeView.isInitialized) {
            try { windowManager.removeView(subtitleComposeView) } catch (_: Exception) {}
            isSubtitleViewAttached = false
        }
    }
}

@Composable
fun FloatingControllerCapsule(
    onDrag: (Float, Float) -> Unit,
    onClose: () -> Unit,
    onToggle: (Boolean) -> Unit
) {
    val isRunning by DubbingSessionRepository.isDubbingRunning.collectAsState()
    val isSubtitleVisible by DubbingSessionRepository.isSubtitleOverlayVisible.collectAsState()
    val amplitude by DubbingSessionRepository.audioAmplitude.collectAsState()

    val haptic = LocalHapticFeedback.current

    val infiniteTransition = rememberInfiniteTransition(label = "pulse")
    val pulseScale by infiniteTransition.animateFloat(
        initialValue = 1f,
        targetValue = if (isRunning) 1.25f else 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(750, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulseScale"
    )

    Row(
        modifier = Modifier
            .wrapContentSize()
            .clip(CircleShape)
            .background(
                Brush.verticalGradient(listOf(Color(0xEE090E1A), Color(0xF504060C)))
            )
            .border(
                BorderStroke(
                    1.dp,
                    if (isRunning) Brush.linearGradient(listOf(NeonRose, NeonCoral))
                    else Brush.linearGradient(listOf(NeonCyan.copy(alpha = 0.6f), NeonBlue.copy(alpha = 0.3f)))
                ),
                shape = CircleShape
            )
            .padding(horizontal = 6.dp, vertical = 4.dp)
            .pointerInput(Unit) {
                detectDragGestures { change, dragAmount ->
                    change.consume()
                    onDrag(dragAmount.x, dragAmount.y)
                }
            },
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.size(34.dp)) {
            if (isRunning) {
                Box(
                    modifier = Modifier
                        .size((32 * pulseScale).dp)
                        .clip(CircleShape)
                        .background(NeonCoral.copy(alpha = 0.25f))
                )
            }
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(30.dp)
                    .clip(CircleShape)
                    .background(
                        Brush.linearGradient(
                            if (isRunning) listOf(NeonRose, NeonCoral) else listOf(NeonCyan, NeonBlue)
                        )
                    )
                    .clickable {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onToggle(isRunning)
                    }
            ) {
                if (isRunning) {
                    Box(modifier = Modifier.size(10.dp).background(Color.White, shape = RoundedCornerShape(2.dp)))
                } else {
                    Icon(Icons.Default.PlayArrow, contentDescription = "Start", tint = Color.White, modifier = Modifier.size(17.dp))
                }
            }
        }

        Spacer(modifier = Modifier.width(5.dp))

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.5.dp),
            modifier = Modifier.padding(horizontal = 2.dp)
        ) {
            val ampFactor = (amplitude * 1.5f).coerceIn(0.2f, 1f)
            Box(Modifier.width(2.5.dp).height((6 + 10 * ampFactor * pulseScale).dp).clip(RoundedCornerShape(1.dp)).background(NeonCyan))
            Box(Modifier.width(2.5.dp).height((8 + 12 * ampFactor * (2f - pulseScale)).dp).clip(RoundedCornerShape(1.dp)).background(NeonCyan))
            Box(Modifier.width(2.5.dp).height((5 + 8 * ampFactor * pulseScale).dp).clip(RoundedCornerShape(1.dp)).background(NeonCyan))
        }

        Spacer(modifier = Modifier.width(4.dp))

        val isDubbingMuted by DubbingSessionRepository.isDubbingMuted.collectAsState()
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(26.dp)
                .clip(CircleShape)
                .background(if (isDubbingMuted) NeonCoral.copy(alpha = 0.25f) else Color.White.copy(alpha = 0.08f))
                .clickable {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    DubbingSessionRepository.toggleDubbingMute()
                }
        ) {
            Icon(
                imageVector = if (isDubbingMuted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
                contentDescription = "Mute",
                tint = if (isDubbingMuted) NeonCoral else Color.White.copy(alpha = 0.85f),
                modifier = Modifier.size(14.dp)
            )
        }

        Spacer(modifier = Modifier.width(4.dp))

        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(26.dp)
                .clip(CircleShape)
                .background(if (isSubtitleVisible) NeonCyan.copy(alpha = 0.20f) else Color.White.copy(alpha = 0.08f))
                .clickable {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    DubbingSessionRepository.toggleSubtitleOverlayVisibility()
                }
        ) {
            Icon(
                imageVector = if (isSubtitleVisible) Icons.Default.Subtitles else Icons.Default.VisibilityOff,
                contentDescription = "Subtitles",
                tint = if (isSubtitleVisible) NeonCyan else Color.White.copy(alpha = 0.5f),
                modifier = Modifier.size(14.dp)
            )
        }

        Spacer(modifier = Modifier.width(4.dp))

        val isSubtitleLocked by DubbingSessionRepository.isSubtitleOverlayLocked.collectAsState()
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(26.dp)
                .clip(CircleShape)
                .background(if (isSubtitleLocked) NeonCoral.copy(alpha = 0.25f) else Color.White.copy(alpha = 0.08f))
                .clickable {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    DubbingSessionRepository.toggleSubtitleOverlayLock()
                }
        ) {
            Icon(
                imageVector = if (isSubtitleLocked) Icons.Default.Lock else Icons.Default.LockOpen,
                contentDescription = "Lock Subtitles",
                tint = if (isSubtitleLocked) NeonCoral else Color.White.copy(alpha = 0.8f),
                modifier = Modifier.size(13.dp)
            )
        }

        Spacer(modifier = Modifier.width(4.dp))

        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(24.dp)
                .clip(CircleShape)
                .background(Color.White.copy(alpha = 0.08f))
                .clickable {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onClose()
                }
        ) {
            Icon(Icons.Default.Close, contentDescription = "Close", tint = Color.White.copy(alpha = 0.75f), modifier = Modifier.size(13.dp))
        }
    }
}

@Composable
fun FloatingCinemaSubtitles(
    onMove: (Float, Float) -> Unit,
    onResizeEdges: (Float, Float, Float, Float) -> Unit,
    onDismiss: () -> Unit
) {
    val history by DubbingSessionRepository.subtitleHistory.collectAsState()
    val latest by DubbingSessionRepository.liveSubtitleText.collectAsState()
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("alad_overlay", Context.MODE_PRIVATE) }
    var fontSize by remember { mutableFloatStateOf(prefs.getFloat("font_size", 16f).coerceIn(12f, 28f)) }
    var wordsPerLine by remember { mutableIntStateOf(prefs.getInt("words_per_line", 14).coerceIn(10, 20)) }

    DisposableEffect(prefs) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { shared, key ->
            when (key) {
                "font_size" -> fontSize = shared.getFloat("font_size", 16f).coerceIn(12f, 28f)
                "words_per_line" -> wordsPerLine = shared.getInt("words_per_line", 14).coerceIn(10, 20)
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    val fullText = (if (latest.isNotBlank()) latest else history.joinToString(" ")).trim()
    if (fullText.isEmpty()) return

    // Group words into complete lines strictly according to user's wordsPerLine (10..20)
    // Only the last 2 full lines are displayed so it stays clean in both portrait & landscape.
    val allWords = fullText.split(Regex("\\s+")).filter { it.isNotEmpty() }
    val chunks = allWords.chunked(wordsPerLine).map { it.joinToString(" ") }
    val visibleTwoLines = if (chunks.size <= 2) chunks else chunks.takeLast(2)

    val textStyle = androidx.compose.ui.text.TextStyle(
        color = Color.White,
        fontSize = fontSize.sp,
        lineHeight = (fontSize * 1.48f).sp,
        fontWeight = FontWeight.SemiBold,
        textAlign = TextAlign.Center,
        shadow = androidx.compose.ui.graphics.Shadow(
            color = Color.Black.copy(alpha = 0.95f),
            offset = androidx.compose.ui.geometry.Offset(1f, 2f),
            blurRadius = 6f
        )
    )

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 12.dp),
        contentAlignment = Alignment.BottomCenter
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.Bottom)
        ) {
            visibleTwoLines.forEachIndexed { idx, line ->
                val isNewest = idx == visibleTwoLines.lastIndex
                Text(
                    text = line,
                    style = textStyle.copy(
                        color = if (isNewest) Color.White else Color.White.copy(alpha = 0.85f),
                        fontWeight = if (isNewest) FontWeight.Bold else FontWeight.Medium
                    ),
                    softWrap = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}
