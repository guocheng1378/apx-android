package com.allperiph.shared.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.InputMethodManager
import com.allperiph.shared.util.Log

/**
 * 系统级输入注入（无障碍服务）。
 * 由 [TvInjector] 调用，把手机发来的光标/点击/文本落到被控 Android 系统。
 *
 * 安卓限制（无 root / 无 adb）：
 *  - 不能自由移动系统鼠标光标（需 INJECT_EVENTS），故光标仅用全局浮层可视化；
 *  - 点击 / 滑动用 GestureDescription.dispatchGesture（无障碍允许，无需 root）；
 *  - 文本用 ACTION_SET_TEXT 写入当前聚焦输入框；删除用截断后回写；
 *  - 返回/主页/多任务用 performGlobalAction（无障碍允许）。
 * 音量键用 AudioManager（见 [TvInjector]），无需本服务。
 */
class ApxAccessibilityService : AccessibilityService() {

    private var mainHandler: Handler? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        mainHandler = Handler(Looper.getMainLooper())
        // 按键过滤通道动态开关（issue#171 2026-12-03 反馈）：服务被系统重新拉起时
        // onServiceConnected 是唯一能拿到实例的时机 —— 此刻按 App 注册的判据重设一次，
        // 进程被杀重启后过滤通道不会一直空转（详见 [setKeyFilterActive]）。
        filterStateProvider?.let { setKeyFilterActive(it()) }
        Log.i("APX", "无障碍服务已连接")
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_FOCUSED -> {
                if (remoteInputMode) return
                val node = event.source ?: return
                val className = node.className?.toString() ?: return
                if (className.contains("EditText") || className.contains("AutoCompleteTextView")) {
                    // ④（双弹）：这次获焦是**远端注入 tap** 造成的（控制端刚点进来）——
                    // 打字在对端进行，本机自己的输入法不该再叠上来（用户报的“控制端弹
                    // 输入界面、这边也弹输入法”）。时间戳由 ControlledService 在
                    // pressDown/pressUp 盖章；本地点击不盖章，照常弹本机 IME。
                    if (android.os.SystemClock.uptimeMillis() - lastRemotePressAtMs < REMOTE_TAP_HIDE_IME_MS) {
                        hideIme()
                    }
                    val hint = event.text?.toString() ?: node.contentDescription?.toString() ?: ""
                    Log.i("APX", "检测到输入框获焦: $hint")
                    onFocusDetected?.invoke(hint)
                }
            }
        }
    }

    /** 收起本机软键盘：无障碍服务自身无窗口，借一层临时无障碍浮层取 windowToken */
    fun hideIme() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val view = View(this)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSPARENT,
        )
        try {
            wm.addView(view, lp)
            imm.hideSoftInputFromWindow(view.windowToken, 0)
            view.postDelayed({
                try {
                    wm.removeView(view)
                } catch (_: Exception) {
                }
            }, 500)
        } catch (e: Exception) {
            Log.w("APX", "收起输入法失败: $e")
        }
    }

    override fun onInterrupt() {}

    /**
     * 物理键盘全局转发的入口钩子（issue #52 建议 6）。
     *
     * ⚠️ 为什么是钩子而不是直接调转发器：本类在 `:shared` 模块，转发器在 `:app`
     * （要碰 HidKeys/Uplink/AgentController），而 `:app` 依赖 `:shared`、反向不可。
     * 与 [onFocusDetected] 同一模式 —— 由 `:app` 的 App.onCreate 注册实现。
     * 未注册（或用户未开启）时 [onKeyEvent] 返回 false，按键照常给本地。
     */
    override fun onKeyEvent(event: android.view.KeyEvent?): Boolean {
        if (event == null) return false
        return keyForwarder?.invoke(event) ?: false
    }

    /**
     * 按键过滤通道的动态开关（issue#171 2026-12-03 反馈）。
     *
     * 清单里静态声明的 flagRequestFilterKeyEvents 会让**所有**物理键盘按键同步路过本进程 ——
     * 哪怕转发开关没开、App 已被杀。用户「结束 App 和服务进程」后系统仍会把无障碍服务
     * 重新拉起（系统绑定行为，关不掉），此后每颗键都要进这个后台进程绕一圈：
     * ROM 激进后台管理（冻结/反复重启进程）下表现就是打字延迟、输入粘滞、一次按键识别多次。
     *
     * 所以转发用不上时（开关没开或没有可用出口）把过滤旗标摘掉，按键完全不进本进程；
     * 需要转发时再挂回来。flags 是官方允许运行期修改的属性
     * （[AccessibilityService.setServiceInfo]，XML 属性名是 accessibilityFlags、运行时字段叫 flags），改完即时生效、无需重绑。
     *
     * @param active true = 恢复过滤（转发链路要用）；false = 摘掉过滤（纯本机键盘，零打扰）
     */
    fun setKeyFilterActive(active: Boolean) {
        val info = serviceInfo ?: return
        // 注意：运行时字段是 flags（XML 属性才叫 accessibilityFlags，见 AOSP AccessibilityServiceInfo 源码）
        val has = info.flags and
            android.accessibilityservice.AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS != 0
        if (active == has) return   // 幂等：状态没变不动 serviceInfo，避免无谓的 binder 往返
        info.flags = if (active) {
            info.flags or
                android.accessibilityservice.AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
        } else {
            info.flags and
                android.accessibilityservice.AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS.inv()
        }
        try {
            setServiceInfo(info)
            Log.i("APX", "按键过滤通道 ${if (active) "已挂回" else "已摘除"}（转发${if (active) "可用" else "不需要"}）")
        } catch (t: Throwable) {
            // 个别 ROM 对运行期改旗标有限制：失败只影响「不转发时省一次进程往返」，
            // 转发功能本身不受影响（静态清单旗标仍在），如实记日志即可。
            Log.w("APX", "切换按键过滤通道失败: ${t.message}")
        }
    }

    private fun post(action: () -> Unit) {
        val h = mainHandler
        if (h != null && Looper.myLooper() != Looper.getMainLooper()) h.post(action) else action()
    }

    /** 在 (x,y) 处点击 */
    fun tap(x: Float, y: Float): Boolean {
        if (Build.VERSION.SDK_INT < 24) return false
        val p = Path()
        p.moveTo(x, y)
        p.lineTo(x + 1f, y + 1f)
        val stroke = GestureDescription.StrokeDescription(p, 0, 12)
        val gb = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gb, null, null)
    }

    /** 从 (x1,y1) 滑到 (x2,y2)，耗时 durMs */
    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durMs: Long): Boolean {
        if (Build.VERSION.SDK_INT < 24) return false
        val p = Path()
        p.moveTo(x1, y1)
        p.lineTo(x2, y2)
        val stroke = GestureDescription.StrokeDescription(p, 0, durMs.coerceAtLeast(10))
        val gb = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gb, null, null)
    }

    /** 把文本写入当前聚焦的输入框（追加到末尾） */
    fun typeText(text: String): Boolean {
        if (text.isEmpty()) return false
        val root = rootInActiveWindow ?: return false
        try {
            val node = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
            val cur = node.text?.toString() ?: ""
            val args = Bundle().apply {
                putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    cur + text,
                )
            }
            return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                .also { node.recycle() }
        } finally {
            root.recycle()
        }
    }

    /** 删除当前聚焦输入框最后一个字符 */
    fun deleteChar(): Boolean {
        val root = rootInActiveWindow ?: return false
        try {
            val node = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
            val cur = node.text?.toString() ?: ""
            if (cur.isEmpty()) return false
            // ⑥-4：按**码点**删 —— 旧实现 dropLast(1) 按 UTF-16 单位，emoji（代理对）
            // 会删一半留乱码：对端按码点发退格，这边必须按码点退，两端才对得上。
            val end = cur.length
            val start = if (end >= 2 && Character.isLowSurrogate(cur[end - 1]) &&
                Character.isHighSurrogate(cur[end - 2])
            ) end - 2 else end - 1
            val args = Bundle().apply {
                putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    cur.substring(0, start),
                )
            }
            return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                .also { node.recycle() }
        } finally {
            root.recycle()
        }
    }

    /**
     * 兜底输入：写剪贴板 + 对当前聚焦输入框执行 ACTION_PASTE。
     * 部分盒子 / 电视 ROM 会拒绝 ACTION_SET_TEXT，却允许粘贴 —— 所以 SET_TEXT 失败后必须退到这里，
     * 否则用户看到的就是"打字没反应"。
     */
    fun paste(text: String): Boolean {
        if (text.isEmpty()) return false
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        cm.setPrimaryClip(ClipData.newPlainText("APX", text))
        val root = rootInActiveWindow ?: return false
        return try {
            val node = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
            val ok = node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            node.recycle()
            ok
        } finally {
            root.recycle()
        }
    }

    /** 长按：同一位置按住 600ms（以前被控端没有这个能力，长按菜单/拖拽全废） */
    fun longPress(x: Float, y: Float): Boolean {
        if (Build.VERSION.SDK_INT < 24) return false
        val p = Path()
        p.moveTo(x, y)
        p.lineTo(x + 1f, y + 1f)
        val stroke = GestureDescription.StrokeDescription(p, 0, 600)
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    /** 锁屏（无 root 时的电源键替代；API 28+） */
    fun lockScreen(): Boolean =
        if (Build.VERSION.SDK_INT >= 28) performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN) else false

    fun back() = performGlobalAction(GLOBAL_ACTION_BACK)
    fun home() = performGlobalAction(GLOBAL_ACTION_HOME)
    fun recents() = performGlobalAction(GLOBAL_ACTION_RECENTS)

    companion object {
        @Volatile
        var instance: ApxAccessibilityService? = null

        /**
         * 焦点检测回调：本机 EditText 获焦时触发（参数是输入框的提示文字）。
         *
         * ⚠️ 必须是**静态**的：无障碍服务由系统拉起，实例随时会被系统重建，
         * 回调挂在实例上会在重建后丢失 —— 这也是它长期零注册的原因之一（没人能可靠注册它）。
         */
        @Volatile
        var onFocusDetected: ((String) -> Unit)? = null

        /**
         * 物理键盘转发钩子（issue #52 建议 6）：`:app` 侧注册全局转发器的 forward。
         * 返回 true = 已转发/已消费（本地不再响应这颗键）。
         *
         * 必须是**静态**的：无障碍服务由系统随时重建，挂在实例上会在重建后丢失。
         * 默认 null = 不转发（零行为变化），只有用户在设置页显式开启并注册实现后才生效。
         */
        @Volatile
        var keyForwarder: ((android.view.KeyEvent) -> Boolean)? = null

        /**
         * 按键过滤通道判据（issue#171 2026-12-03 反馈）：`:app` 侧注册，
         * 返回「此刻是否需要过滤按键」（转发开关开 且 有可用出口）。
         *
         * 必须是**静态**的，理由同 [keyForwarder]：服务重建后 onServiceConnected 要靠它
         * 重设过滤通道。null = 未注册（旧版 App），保持静态清单旗标原样，零行为变化。
         */
        @Volatile
        var filterStateProvider: (() -> Boolean)? = null

        /**
         * 防环：本机正在替对端做远程输入（RemoteInputActivity / RemoteInputOverlay 显示中）时置 true。
         * 此时本机输入框获焦**不能**再发 0x25 请求对端 —— 否则两边来回弹输入法。
         */
        @Volatile
        var remoteInputMode = false

        /**
         * ④（双弹）：远端注入 press 的时间戳 —— ControlledService 的 pressDown/pressUp 盖章，
         * [REMOTE_TAP_HIDE_IME_MS] 窗口内的输入框获焦视为“控制端点进来的”，
         * 收起本机输入法（只留对端的输入界面）。静态字段：焦点事件由系统随时重建的服务实例接收。
         */
        @Volatile
        var lastRemotePressAtMs = 0L

        /** 远端 tap 后判定“本次获焦由远端造成”的窗口（毫秒） */
        const val REMOTE_TAP_HIDE_IME_MS = 800L

        fun isReady(): Boolean = instance != null
    }
}
