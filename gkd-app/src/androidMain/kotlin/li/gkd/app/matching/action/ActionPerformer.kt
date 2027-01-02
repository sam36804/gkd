package li.gkd.app.matching.action

import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.util.Log
import android.os.PowerManager
import android.os.SystemClock
import android.view.KeyEvent
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import li.gkd.app.app
import li.gkd.app.data.calc
import li.gkd.app.matching.diagnostics.MatchActionOperation
import li.gkd.app.matching.diagnostics.MatchActionTarget
import li.gkd.app.matching.diagnostics.MatchStage
import li.gkd.app.matching.diagnostics.diagnosticText
import li.gkd.app.matching.diagnostics.observeActionOperation
import li.gkd.app.matching.input.topTaskAppId
import li.gkd.app.model.ActionResult
import li.gkd.app.priv.privilegeContextFlow
import li.gkd.app.priv.toHidden
import li.gkd.app.service.A11yService
import li.gkd.app.service.TrackService
import li.gkd.app.settings.SettingsRepository
import li.gkd.app.subscription.PositionCalculationException
import li.gkd.app.subscription.PositionError
import li.gkd.app.subscription.RawSubscription
import li.gkd.app.util.ScreenUtils

private fun a11yGestureFallback(): A11yService? =
    if (SettingsRepository.settings.value.useA11y) A11yService.instance else null

// FlClash 启停：与长按图标快捷方式同款 intent（显式 QuickActionActivity
// + START/STOP + NEW_TASK|MULTIPLE_TASK），无障碍服务上下文后台发送，
// 透明页处理完即 finish，不进主页面。
// mod9 离开触发：flclashStart 命中时登记当前应用并武装离开监视——
// 同一应用会话只发一次启动（应用内节点变化不再重复触发）；
// 前台离开全部已登记应用（切非目标/桌面/锁屏）满设定延迟（设置页可选1/5/10秒，默认1秒）自动发 STOP，
// 延迟内回到任一已登记应用取消暂停，切到另一个已登记应用不暂停。
// 因此只需启动组一条规则，暂停组不要再建（桌面出现变通会误关）。
private suspend fun sendFlClashAction(start: Boolean): Boolean {
    val intent =
        Intent(
            if (start) "com.follow.clash.action.START"
            else "com.follow.clash.action.STOP"
        )
            .setComponent(
                ComponentName("com.follow.clash", "com.follow.clash.QuickActionActivity")
            )
            .addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK
            )
    return try {
        observeActionOperation(
            if (start) "FlClashStart" else "FlClashStop"
        ) {
            // 优先无障碍服务上下文（后台发送不被系统拦），
            // 特权模式无无障碍实例时退回应用上下文。
            (A11yService.instance ?: app).startActivity(intent)
            true
        }
    } catch (e: Exception) {
        Log.w("flclashAction", "send failed start=$start", e)
        false
    }
}

// 离开监视：只在 flclashStart 武装后运行，暂停发出即自停，不常驻轮询。
private object FlClashExitWatcher {
    // 延迟在设置页可选 1/5/10 秒（默认 1），每次离开判定读最新值
    private val exitDelayMs: Long
        get() = (SettingsRepository.settings.value.flclashExitDelaySec
            .takeIf { it == 1 || it == 5 || it == 10 } ?: 1) * 1_000L
    private const val POLL_MS = 250L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val watchedApps = mutableSetOf<String>()
    private var job: Job? = null

    /** 返回 true 表示本次应真正发送 START；已登记应用重复命中返回 false。 */
    @Synchronized
    fun arm(appId: String?): Boolean {
        if (appId.isNullOrEmpty()) return true
        val isNew = watchedApps.add(appId)
        if (job?.isActive != true) {
            job = scope.launch { watch() }
        }
        return isNew
    }

    @Synchronized
    fun disarm() {
        watchedApps.clear()
        job?.cancel()
        job = null
    }

    private suspend fun watch() {
        var awaySince = 0L
        while (true) {
            delay(POLL_MS)
            val watched = synchronized(this) { watchedApps.toSet() }
            if (watched.isEmpty()) return
            val powerManager =
                app.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val screenOn = powerManager?.isInteractive != false
            val foreground = topTaskAppId
            if (screenOn && foreground in watched) {
                awaySince = 0L
                continue
            }
            val now = SystemClock.uptimeMillis()
            if (awaySince == 0L) {
                awaySince = now
                continue
            }
            if (now - awaySince >= exitDelayMs) {
                synchronized(this) {
                    watchedApps.clear()
                    job = null
                }
                Log.i("flclashAction", "app exit, auto stop watched=$watched fg=$foreground")
                sendFlClashAction(start = false)
                return
            }
        }
    }
}


sealed class ActionPerformer(val action: String) {
    suspend fun perform(
        node: AccessibilityNodeInfo,
        locationProps: RawSubscription.LocationProps,
        captureInputs: Boolean = false,
    ): ActionResult =
        try {
            currentCoroutineContext()[MatchActionOperation]?.let { context ->
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                context.diagnostics.record(
                    context.operation.runId,
                    MatchStage.Action,
                    "action_target",
                    rule = context.operation.rule,
                    sessionId = context.operation.sessionId,
                    actionTarget =
                        MatchActionTarget(
                            node.windowId,
                            node.packageName?.toString(),
                            node.viewIdResourceName,
                            bounds.left,
                            bounds.top,
                            bounds.right,
                            bounds.bottom,
                            node.isVisibleToUser,
                            text = node.text.diagnosticText(),
                        ),
                )
            }
            performAction(node, locationProps, captureInputs)
        } catch (error: PositionCalculationException) {
            ActionResult(action, false, coordinateError = error.error)
        }

    protected abstract suspend fun performAction(
        node: AccessibilityNodeInfo,
        locationProps: RawSubscription.LocationProps,
        captureInputs: Boolean,
    ): ActionResult

    data object ClickNode : ActionPerformer("clickNode") {
        override suspend fun performAction(
            node: AccessibilityNodeInfo,
            locationProps: RawSubscription.LocationProps,
            captureInputs: Boolean,
        ): ActionResult {
            TrackService.addA11yNodePosition(node)
            return ActionResult(
                action = action,
                result =
                    observeActionOperation("AccessibilityNodeInfo.performAction:CLICK") {
                        node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    },
            )
        }
    }

    data object ClickCenter : ActionPerformer("clickCenter") {
        override suspend fun performAction(
            node: AccessibilityNodeInfo,
            locationProps: RawSubscription.LocationProps,
            captureInputs: Boolean,
        ): ActionResult {
            val position = calculateActionPosition(node, locationProps, captureInputs)
            val (x, y) = position
            coordinateBoundsFailure(action, position, "position")?.let {
                return it
            }
            TrackService.addXyPosition(x, y)
            val durationMillis = ViewConfiguration.getTapTimeout().toLong()
            return ActionResult(
                action = action,
                result =
                    privilegeContextFlow.value?.let { privilege ->
                        observeActionOperation("PrivilegedTap") {
                            privilege.tap(x, y, durationMillis)
                        }
                    }
                        ?: run {
                            val service = a11yGestureFallback() ?: return@run false
                            val gestureDescription = GestureDescription.Builder()
                            val path = Path()
                            path.moveTo(x, y)
                            gestureDescription.addStroke(
                                GestureDescription.StrokeDescription(
                                    path,
                                    0,
                                    durationMillis,
                                ),
                            )
                            service.awaitGesture(gestureDescription.build())
                        },
                position = x to y,
            )
        }
    }

    data object Click : ActionPerformer("click") {
        override suspend fun performAction(
            node: AccessibilityNodeInfo,
            locationProps: RawSubscription.LocationProps,
            captureInputs: Boolean,
        ): ActionResult {
            if (node.isClickable) {
                val result = ClickNode.perform(node, locationProps, captureInputs)
                if (result.result) {
                    return result
                }
            }
            return ClickCenter.perform(node, locationProps, captureInputs)
        }
    }

    data object LongClickNode : ActionPerformer("longClickNode") {
        override suspend fun performAction(
            node: AccessibilityNodeInfo,
            locationProps: RawSubscription.LocationProps,
            captureInputs: Boolean,
        ): ActionResult {
            TrackService.addA11yNodePosition(node)
            return ActionResult(
                action = action,
                result =
                    observeActionOperation("AccessibilityNodeInfo.performAction:LONG_CLICK") {
                            node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
                        }
                        .apply {
                            if (this) {
                                delay(LongClickCenter.LONG_DURATION.milliseconds)
                            }
                        },
            )
        }
    }

    data object LongClickCenter : ActionPerformer("longClickCenter") {
        const val LONG_DURATION = 500L

        override suspend fun performAction(
            node: AccessibilityNodeInfo,
            locationProps: RawSubscription.LocationProps,
            captureInputs: Boolean,
        ): ActionResult {
            val position = calculateActionPosition(node, locationProps, captureInputs)
            val (x, y) = position
            // 某些系统的 ViewConfiguration.getLongPressTimeout() 返回 300 , 这将导致触发普通的 click 事件
            coordinateBoundsFailure(action, position, "position")?.let {
                return it
            }
            TrackService.addXyPosition(x, y)
            return ActionResult(
                action = action,
                result =
                    privilegeContextFlow.value?.let { privilege ->
                        observeActionOperation("PrivilegedLongPress") {
                            privilege.tap(x, y, LONG_DURATION)
                        }
                    } ?: (a11yGestureFallback()?.awaitSwipe(x, y, x, y, LONG_DURATION) == true),
                position = x to y,
            )
        }
    }

    data object LongClick : ActionPerformer("longClick") {
        override suspend fun performAction(
            node: AccessibilityNodeInfo,
            locationProps: RawSubscription.LocationProps,
            captureInputs: Boolean,
        ): ActionResult {
            if (node.isLongClickable) {
                val result = LongClickNode.perform(node, locationProps, captureInputs)
                if (result.result) {
                    return result
                }
            }
            return LongClickCenter.perform(node, locationProps, captureInputs)
        }
    }

    data object Back : ActionPerformer("back") {
        override suspend fun performAction(
            node: AccessibilityNodeInfo,
            locationProps: RawSubscription.LocationProps,
            captureInputs: Boolean,
        ): ActionResult {
            return ActionResult(
                action = action,
                result = performActionBack(),
            )
        }
    }

    data object None : ActionPerformer("none") {
        override suspend fun performAction(
            node: AccessibilityNodeInfo,
            locationProps: RawSubscription.LocationProps,
            captureInputs: Boolean,
        ): ActionResult {
            return ActionResult(
                action = action,
                result = true,
            )
        }
    }

    data object MediaNext : ActionPerformer("mediaNext") {
        override suspend fun performAction(
            node: AccessibilityNodeInfo,
            locationProps: RawSubscription.LocationProps,
            captureInputs: Boolean,
        ): ActionResult {
            // Privileged mode has no accessibility service instance, so do
            // not tie this action to A11yService. Prefer privileged key
            // injection when available (its result reports whether the
            // input was actually injected); otherwise dispatch through the
            // application context. dispatchMediaKeyEvent has no return
            // value and there is no media-session permission to verify a
            // track change, so a true result here means "dispatched".
            val privileged =
                privilegeContextFlow.value?.let { privilege ->
                    observeActionOperation("PrivilegedMediaNext") {
                        privilege.keyevent(KeyEvent.KEYCODE_MEDIA_NEXT)
                    }
                }
            if (privileged != null) {
                return ActionResult(action = action, result = privileged)
            }
            val audioManager =
                app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                    ?: return ActionResult(action = action, result = false)
            val now = SystemClock.uptimeMillis()
            val result =
                try {
                    observeActionOperation(
                        "AudioManager.dispatchMediaKeyEvent:MEDIA_NEXT"
                    ) {
                        audioManager.dispatchMediaKeyEvent(
                            KeyEvent(
                                now,
                                now,
                                KeyEvent.ACTION_DOWN,
                                KeyEvent.KEYCODE_MEDIA_NEXT,
                                0,
                            )
                        )
                        audioManager.dispatchMediaKeyEvent(
                            KeyEvent(
                                now,
                                now,
                                KeyEvent.ACTION_UP,
                                KeyEvent.KEYCODE_MEDIA_NEXT,
                                0,
                            )
                        )
                        true
                    }
                } catch (e: Exception) {
                    false
                }
            return ActionResult(action = action, result = result)
        }
    }

    data object FlClashStart : ActionPerformer("flclashStart") {
        override suspend fun performAction(
            node: AccessibilityNodeInfo,
            locationProps: RawSubscription.LocationProps,
            captureInputs: Boolean,
        ): ActionResult {
            // 同一应用会话只发一次；离开监视由 watcher 负责自动暂停。
            if (!FlClashExitWatcher.arm(node.packageName?.toString())) {
                return ActionResult(action = action, result = true)
            }
            return ActionResult(action = action, result = sendFlClashAction(start = true))
        }
    }

    data object FlClashStop : ActionPerformer("flclashStop") {
        override suspend fun performAction(
            node: AccessibilityNodeInfo,
            locationProps: RawSubscription.LocationProps,
            captureInputs: Boolean,
        ): ActionResult {
            FlClashExitWatcher.disarm()
            return ActionResult(action = action, result = sendFlClashAction(start = false))
        }
    }

    data object Swipe : ActionPerformer("swipe") {
        override suspend fun performAction(
            node: AccessibilityNodeInfo,
            locationProps: RawSubscription.LocationProps,
            captureInputs: Boolean,
        ): ActionResult {
            val rect = node.toHidden.boundsInScreen
            val swipeArg =
                locationProps.swipeArg
                    ?: return ActionResult(
                        action = action,
                        result = false,
                    )
            val screenSize = ScreenUtils.getSize()
            val startP = swipeArg.start.calc(rect, "swipeArg.start", captureInputs, screenSize)
            val endP = swipeArg.end?.calc(rect, "swipeArg.end", captureInputs, screenSize) ?: startP
            val startX = startP.first
            val startY = startP.second
            val endX = endP.first
            val endY = endP.second
            coordinateBoundsFailure(action, startP, "swipeArg.start", endP)?.let {
                return it
            }
            coordinateBoundsFailure(action, endP, "swipeArg.end")?.let {
                return it
            }
            TrackService.addSwipePosition(startX, startY, endX, endY, swipeArg.duration)
            val injected =
                privilegeContextFlow.value?.let { privilege ->
                    observeActionOperation("PrivilegedSwipe") {
                        privilege.swipe(startX, startY, endX, endY, swipeArg.duration)
                    }
                }
            return if (injected != null) {
                ActionResult(
                    action = action,
                    result = injected,
                    shell = true,
                    position = endX to endY,
                )
            } else {
                ActionResult(
                    action = action,
                    result =
                        a11yGestureFallback()
                            ?.awaitSwipe(
                                startX,
                                startY,
                                endX,
                                endY,
                                swipeArg.duration,
                            ) == true,
                    position = endX to endY,
                )
            }
        }
    }

    companion object {
        private val allSubObjects by lazy {
            arrayOf(
                ClickNode,
                ClickCenter,
                Click,
                LongClickNode,
                LongClickCenter,
                LongClick,
                Back,
                None,
                MediaNext,
                FlClashStart,
                FlClashStop,
                Swipe,
            )
        }

        fun getAction(action: String?): ActionPerformer {
            return allSubObjects.find { it.action == action } ?: Click
        }
    }
}

private fun calculateActionPosition(
    node: AccessibilityNodeInfo,
    locationProps: RawSubscription.LocationProps,
    captureInputs: Boolean,
): Pair<Float, Float> {
    val rect = node.toHidden.boundsInScreen
    return locationProps.position?.calc(rect, captureInputs = captureInputs)
        ?: (((rect.right + rect.left) / 2f) to ((rect.bottom + rect.top) / 2f))
}

private fun coordinateBoundsFailure(
    action: String,
    position: Pair<Float, Float>,
    field: String,
    resultPosition: Pair<Float, Float> = position,
): ActionResult? =
    if (ScreenUtils.contains(position.first, position.second)) null
    else
        ActionResult(
            action = action,
            result = false,
            position = resultPosition,
            coordinateError = PositionError(field, "COORDINATE_OUT_OF_BOUNDS"),
        )
