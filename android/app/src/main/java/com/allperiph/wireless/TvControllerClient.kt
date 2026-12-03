package com.allperiph.wireless

import com.allperiph.shared.proto.ApxFrame
import com.allperiph.shared.util.Log
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * 手机端「TV 控制」客户端：连入 TV 服务端，发送 APX1 控制帧。
 */
class TvControllerClient(
    private val host: String,
    private val port: Int = PORT,
    private val token: String = "",
) {
    @Volatile var ready: Boolean = false; private set
    private var sock: Socket? = null
    private var out: OutputStream? = null
    private val running = AtomicBoolean(false)
    private var seq = 0
    private val writeLock = Any()
    private val txQueue = java.util.concurrent.LinkedBlockingQueue<ByteArray>()
    private var txThread: Thread? = null
    /** 模式状态上报线程（0x31）；见 [startModeStatus] */
    private var modeThread: Thread? = null

    @Volatile var onReverseClipboard: ((String) -> Unit)? = null
    @Volatile var onRemoteInputRequest: ((String, String) -> Unit)? = null
    @Volatile var onRemoteInputText: ((String, Int) -> Unit)? = null
    @Volatile var onRemoteInputDone: (() -> Unit)? = null

    /**
     * 0x36 持久令牌下发（2026-11-26 TV 配对批）：配对码握手通过后被控端回发的
     * 持久令牌，落盘后下次连接免输。回调在 reader 线程，调用方落盘走
     * SharedPreferences（apply 异步写），无需切线程。
     */
    @Volatile var onTokenGrant: ((String) -> Unit)? = null

    /**
     * 对端能力位图（0x33 能力协商，2026-11-11）：对端连接后报上来的支持能力，
     * 见 [com.allperiph.shared.proto.ApxFrame] 的 CAP_* 常量。0 = 未收到（旧版对端没有该
     * 机制，此时能力帧族一律不发）。新会话建立（[openSocket]）时清零重收。
     */
    @Volatile var peerCaps: Long = 0L
        private set

    private val rxLock = Any()
    private var rxBuf = ByteArray(4096)
    private var rxLen = 0

    /** sendControl 断线丢帧日志节流（5s 一条）—— 前端与运行日志此前对丢帧完全无感 */
    @Volatile private var lastDropLogAt = 0L

    /** ping 看护线程句柄（v-fix ping 复活）：openSocket 每次建连检查存活，死了就补一个 */
    @Volatile private var pingThread: Thread? = null
    private var pingErrs = 0

    fun connect(): Boolean {
        if (running.get()) return ready
        running.set(true)
        // v-fix（ping 复活）：ping 线程的启动挪进 openSocket（每次建连检查存活），
        // 自动重连路径同样能复活它；这里不再重复启动。
        val ok = openSocket()
        if (!ok) running.set(false)
        return ok
    }

    /** 建立 socket + 握手 + 启动 reader（connect 与自动重连共用） */
    private fun openSocket(): Boolean = try {
        val s = Socket()
        s.tcpNoDelay = true
        s.keepAlive = true   // 死链路探测：对端悄悄消失时让内核发探测，帮助 reader 尽早退出走重连
        s.connect(InetSocketAddress(host, port), 5000)
        // v-fix（link-hardening）：读超时 —— 此前 soTimeout=0，对端半开（静默消失 / NAT
        // 表过期，没有 FIN/RST）时 reader 永久阻塞、ready 恒为 true，sendControl 表面成功
        // 实际全喰死连接，只能等内核 keepalive（分钟级）或写失败才发现。服务端 ControlServer
        // 早就是 3s×8 口径，客户端现在对齐；正常链路每 1s 有 ping/pong，不会误伤。
        s.soTimeout = READ_TIMEOUT_MS
        sock = s; out = s.getOutputStream()
        val tok = token.toByteArray(Charsets.UTF_8)
        val hdr = ByteArray(4); hdr[0] = (tok.size and 0xFF).toByte(); hdr[1] = ((tok.size ushr 8) and 0xFF).toByte(); hdr[2] = 0; hdr[3] = 0
        out!!.write(hdr); if (tok.isNotEmpty()) out!!.write(tok); out!!.flush()
        ready = true; synchronized(rxLock) { rxLen = 0 }
        // 无线出口变可用：把按键过滤通道挂回来（issue#171 2026-12-03）——
        // 这个方向没有按键可借道自愈，漏了转发会静默失效，必须在翻转点同步。
        com.allperiph.ui.GlobalKeyForwarder.syncKeyFilter()
        thread(name = "tvctrl-reader") { readerLoop(s) }
        startTx()
        startModeStatus()
        // 能力协商（0x33，2026-11-11）：新会话清空上一会话的对端能力，并把本端能力报给对端。
        // 接收侧存 [peerCaps]；不发的话对端学到的永远是 0，能力帧族全被门掉。
        peerCaps = 0L
        sendCapsSync()
        // v223.29.12 热修：会话建立**即刻**上报一帧 0x31，不等 2s 轮询线程。
        // PC 端握手时会把 modeReported_ 清零（「新会话从未上报开始」）；若模式线程恰在
        // disconnect/快速重连的 isAlive 早退竞态里死掉（startModeStatus 里
        // `if (modeThread?.isAlive == true) return` 早退而旧线程随后退出），面板就会
        // 永久停在「手机未上报」。即刻一帧把这扇窗关掉；轮询线程存活时照常补报。
        sendModeStatus(runCatching { ModeStatus.currentFlags() }.getOrDefault(0))
        // 重连后自动重发光标浮层偏好：被控端状态是会话级的，重连即重置，
        // 不重发的话用户上次关掉的浮层又会冒出来
        lastOverlayCursorEnabled?.let { sendControl(byteArrayOf(0x32.toByte(), (if (it) 1 else 0).toByte())) }
        // v-fix（ping 看护复活）：ping 线程此前只在 connect() 首次建连时启动，自动重连
        // 路径（readerLoop → openSocket）从不重启；一旦它意外死亡（无兜底，任何未捕获
        // 异常都会无声带走它），后续所有连接既没有 ping/pong 保活、也没有握手看护 ——
        // 对端 3s×8 读空闲判死，每 ~24s 断连重连一次（v223.36.0 实测：msg1 成了该连接
        // 发出的最后一帧，两端互等超时）。改为每次建连检查并复活，pingLoop 内另有兜底。
        if (pingThread?.isAlive != true) {
            pingThread = thread(name = "tvctrl-ping") { pingLoop() }
        }
        Log.i("TvCtrl", "已连 TV $host:$port")
        true
    } catch (t: Throwable) { Log.e("TvCtrl", "连 TV 失败：${t.message}"); runCatching { s_close() }; false }

    fun disconnect() {
        running.set(false); ready = false
        runCatching { txQueue.clear() }; runCatching { txThread?.interrupt() }; txThread = null; s_close()
        // 出口没了：顺手摘掉按键过滤通道（issue#171 2026-12-03），不靠按键自愈
        com.allperiph.ui.GlobalKeyForwarder.syncKeyFilter()
    }
    private fun s_close() = runCatching { sock?.close() }.also { sock = null; out = null }

    private fun readerLoop(s: Socket) {
        val ins = s.getInputStream(); val buf = ByteArray(4096)
        var idleTimeouts = 0
        while (running.get() && !s.isClosed) {
            val n = try {
                ins.read(buf)
            } catch (_: java.net.SocketTimeoutException) {
                // v-fix（link-hardening）：半开检测 —— 正常链路 ping/pong 每 1s 有字节，
                // 3s 收不到任何数据才计一轮；连续 8 轮（≈24s）判死，走下方自动重连。
                // 镜像服务端 ControlServer.readerLoop 的 3s×8 口径，两端同一把尺。
                if (++idleTimeouts >= READ_TIMEOUT_MAX_MISSES) {
                    Log.w("TvCtrl", "读空闲超时 ${READ_TIMEOUT_MAX_MISSES} 次，判定链路已失效：$host:$port")
                    break
                }
                continue
            } catch (_: Throwable) { -1 }
            idleTimeouts = 0
            if (n <= 0) break
            feed(buf, n)
            for (b in pumpFrames()) handleServerFrame(b)
        }
        ready = false
        // v184：被动断线（对端重启/网络抖动）自动重连 —— 此前断开后 ready=false 且
        // connect() 被 running 短路，副屏/触控板触摸全部静默丢失，只能手动重选设备。
        // 用户主动 disconnect() 会先置 running=false，这里自然不进入。
        if (running.get()) {
            Log.w("TvCtrl", "连接断开，启动自动重连 $host:$port")
            thread(name = "tvctrl-reconn") {
                while (running.get() && !ready) {
                    try { Thread.sleep(2000) } catch (_: InterruptedException) { break }
                    if (!running.get() || ready) break
                    if (openSocket()) break
                }
            }
        }
    }

    private fun feed(data: ByteArray, n: Int) {
        synchronized(rxLock) {
            if (rxLen + n > rxBuf.size) { var c = rxBuf.size * 2; while (c < rxLen + n) c *= 2; rxBuf = rxBuf.copyOf(c) }
            System.arraycopy(data, 0, rxBuf, rxLen, n); rxLen += n
        }
    }

    private fun pumpFrames(): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        synchronized(rxLock) {
            var off = 0
            while (rxLen - off >= ApxFrame.HEADER_SIZE) {
                // v184：magic / 长度异常改为**逐字节重同步**（原 off = rxLen 会因一次错位
                // 丢掉后续全部合法帧）；并补上尾部 CRC32 校验。
                if (!ApxFrame.isMagic(rxBuf, off, rxLen)) { off++; continue }
                val payloadLen0 = ApxFrame.payloadLenAt(rxBuf, off)
                if (payloadLen0 < 0 || payloadLen0 > ApxFrame.MAX_PAYLOAD) { off++; continue }
                val payloadLen = payloadLen0
                val total = ApxFrame.totalSize(payloadLen)
                if (rxLen - off < total) break
                if (!ApxFrame.verify(rxBuf, off, payloadLen)) { off += total; continue }
                if (ApxFrame.streamIdAt(rxBuf, off) == ApxFrame.STREAM_CONTROL) {
                    val body = ApxFrame.bodyAt(rxBuf, off, payloadLen)
                    if (body != null) out.add(body)
                }
                off += total
            }
            if (off > 0) { System.arraycopy(rxBuf, off, rxBuf, 0, rxLen - off); rxLen -= off }
        }
        return out
    }

    private fun handleServerFrame(body: ByteArray) {
        if (body.isEmpty()) return
        when (body[0].toInt() and 0xFF) {
            'p'.code -> { }
            0x21 -> {
                val len = (body.getOrElse(1) { 0 }.toInt() and 0xFF) or ((body.getOrElse(2) { 0 }.toInt() and 0xFF) shl 8)
                if (body.size >= 3 + len && len > 0) { onReverseClipboard?.invoke(String(body.copyOfRange(3, 3 + len), Charsets.UTF_8)) }
            }
            0x25 -> {
                // REQUEST_INPUT: [0x25, hintLen, hint...]
                if (body.size < 2) return
                val hintLen = body[1].toInt() and 0xFF
                if (body.size < 2 + hintLen) return
                val hint = String(body.copyOfRange(2, 2 + hintLen), Charsets.UTF_8)
                val cb = onRemoteInputRequest
                if (cb != null) cb(host, hint) else handleRequestInputFallback(hint)
            }
            0x26 -> {
                // INPUT_TEXT: [0x26, flags, textLen, text...]
                if (body.size < 4) return
                val flags = body[1].toInt() and 0xFF
                val textLen = (body[2].toInt() and 0xFF) or ((body[3].toInt() and 0xFF) shl 8)
                if (body.size < 4 + textLen) return
                val text = String(body.copyOfRange(4, 4 + textLen), Charsets.UTF_8)
                val cb = onRemoteInputText
                if (cb != null) cb(text, flags) else injectRemoteTextFallback(text, flags)
            }
            0x27 -> { onRemoteInputDone?.invoke() }
            // 0x28 特殊键回传（2026-11-14 审查补齐）：对端替本机代输时，编辑键排的特殊键
            // 由被控侧经本帧回传 —— PC 控制端早有接收，手机/TV 控制端一直静默丢弃。
            // 本机侧注入走与代输文本同两条通道（输入法/无障碍）；方向键/Tab 需要焦点
            // 节点级的光标操作，暂不支持、如实打日志不装死。
            0x28 -> {
                if (body.size >= 3) specialKeyFallback(body[1].toInt() and 0xFF, body[2].toInt() and 0xFF)
            }
            // 0x33 能力协商（2026-11-11）：对端报能力位图（u64 小端 8 字节），存进 [peerCaps]。
            0x33 -> {
                if (body.size >= 9) {
                    var caps = 0L
                    for (i in 0 until 8) caps = caps or ((body[1 + i].toLong() and 0xFF) shl (8 * i))
                    peerCaps = caps
                    Log.i("TvCtrl", "对端能力：0x${java.lang.Long.toHexString(caps)}")
                }
            }
            // 0x36 持久令牌下发（2026-11-26 TV 配对批，ApxFrame.CMD_TOKEN_GRANT）：
            // 配对码握手通过后被控端回发持久令牌 [0x36][token UTF-8]。
            // 此前手机控制端无该分支 —— TV 发来会静默丢弃，落盘永远不发生。
            // 空令牌不回调（被控端不会发，防御性兜底）。
            ApxFrame.CMD_TOKEN_GRANT -> {
                if (body.size >= 2) {
                    val tok = String(body.copyOfRange(1, body.size), Charsets.UTF_8)
                    if (tok.isNotEmpty()) onTokenGrant?.invoke(tok)
                }
            }
            // 0x38 查找手机（2026-11-11，能力位 bit2）：手机控 PC / TV 的链路上，PC 托盘
            // 「查找手机」反向让本机响铃。直接落 FindPhoneRinger（app 模块内可见，无需回调
            // 接线；与 0x25 的 callback+fallback 是历史口径不同，这里没有 UI 交互就不需要）。
            // handle 内部切主线程，reader 线程直调安全。
            0x38 -> {
                if (body.size >= 2) com.allperiph.findphone.FindPhoneRinger.handle(body[1].toInt() and 0xFF)
            }
            // 0x41 通知回复（2026-11-14，能力位 bit1）：手机控 PC / TV 的链路上，PC 服务端
            // 气泡点回复反向发来 0x41。落 app 模块 NotificationReply（与 0x44 的 PhoneFiles
            // 同口径直调，无 UI 回调要接）；handle 内部必回 0x43 终态（err 语义见回执常量）。
            0x41 -> {
                if (body.size >= 5) com.allperiph.notify.NotificationReply.handle(0x41, body, ::sendControl)
            }
            // 0x44 浏览本机目录（2026-11-11，能力位 bit3）：手机控 PC / TV 的链路上，对端
            // 也可以浏览本机文件（三端对等）。落 app 模块 PhoneFiles（与 0x38 同口径直调，
            // 无 UI 回调要接）；reply 走本链路 sendControl，对端 IP = 本客户端连的服务端 host。
            0x44 -> {
                if (body.size >= 3) com.allperiph.files.PhoneFiles.handle(0x44, body, ::sendControl, host)
            }
            // 0x46 取走文件：同上，PhoneFiles 内部经 9512 把文件推给对端（host）。
            0x46 -> {
                if (body.size >= 3) com.allperiph.files.PhoneFiles.handle(0x46, body, ::sendControl, host)
            }
            // 0x48/0x4A/0x4B 相册投影（2026-11-12，能力位 bit4）：手机控 PC / TV 的链路上，
            // 对端也可以浏览本机相册（三端对等）。落 app 模块 PhoneAlbum（与 0x44 同口径直调，
            // 无 UI 回调要接）；reply 走本链路 sendControl，对端 IP = 本客户端连的服务端 host。
            0x48 -> {
                if (body.size >= 5) com.allperiph.files.PhoneAlbum.handle(0x48, body, ::sendControl, host)
            }
            0x4A -> {
                if (body.size >= 2) com.allperiph.files.PhoneAlbum.handle(0x4A, body, ::sendControl, host)
            }
            0x4B -> {
                if (body.size >= 5) com.allperiph.files.PhoneAlbum.handle(0x4B, body, ::sendControl, host)
            }
        }
    }

    /**
     * 0x25 兜底（新）：对端输入框获焦 → 请求本机代输。
     * 此前 onRemoteInputRequest 全项目零赋值 —— 帧到了没人弹窗、静默丢弃：
     * 手机控手机 / 手机控 TV 时「对端获焦自动请本机代输」整个是死的
     * （PC 端 Ctrl9511Client 早有接线，手机端漏了这半边）。
     * 回调在 reader 线程，弹窗必须切主线程；Android 10+ 后台启动 Activity 受限，
     * 但收到此帧时用户正在操作控制端（前台），直接启动与被控侧 RemoteInputActivity.start 同口径。
     */
    private fun handleRequestInputFallback(hint: String) {
        val ctx = com.allperiph.App.context
        if (ctx == null) { Log.w("TvCtrl", "收到代输请求，但 App.context 未就绪"); return }
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            runCatching {
                com.allperiph.controlled.RemoteInputActivity.start(ctx, host, hint, fromClient = true)
            }.onFailure { Log.w("TvCtrl", "代输弹窗失败：${it.message}") }
        }
    }

    /**
     * 0x26 兜底（新）：对端替本机打的字落到本机获焦输入框。
     * 与 ControlledService.injectRemoteText 同口径：退格删一格 / 正文走无障碍
     * typeText→paste 兜底；CANCEL 留空（三端都未实现整段撤销，保留帧语义）。
     */
    private fun injectRemoteTextFallback(text: String, flags: Int) {
        val svc = com.allperiph.shared.accessibility.ApxAccessibilityService.instance
        if (svc == null) { Log.w("TvCtrl", "代输没落地：无障碍服务未就绪"); return }
        when {
            flags and ApxFrame.INPUT_FLAG_BACKSPACE != 0 -> svc.deleteChar()
            flags and ApxFrame.INPUT_FLAG_CANCEL != 0 -> Unit
            else -> if (text.isNotEmpty() && !svc.typeText(text) && !svc.paste(text)) {
                Log.w("TvCtrl", "代输注入失败（输入框没聚焦？）")
            }
        }
    }

    /**
     * 0x28 特殊键落地（与 [injectRemoteTextFallback] 同通道）：退格走输入法删除、
     * 无输入连接再退无障碍删一字；回车走输入法提交；Esc 退无障碍全局返回。
     * 其余（方向键/Tab/翻页）需要焦点节点的光标语义，当前通道做不到，打日志。
     */
    private fun specialKeyFallback(mod: Int, vk: Int) {
        val svc = com.allperiph.shared.accessibility.ApxAccessibilityService.instance
        val ok = when (vk) {
            0x08 -> com.allperiph.shared.ime.ApxImeService.delete() || (svc?.deleteChar() == true)
            0x2E -> svc?.deleteChar() == true   // Delete（删光标后一字）：无障碍近似按删前一字处理
            0x0D -> com.allperiph.shared.ime.ApxImeService.key(android.view.KeyEvent.KEYCODE_ENTER, true)
            0x1B -> { svc?.back(); true }
            else -> false
        }
        if (!ok) Log.w("TvCtrl", "代输特殊键未落地（输入框没聚焦？）：vk=0x${vk.toString(16)} mod=$mod")
    }

    private fun pingLoop() {
        while (running.get()) {
            try {
                sendControl("ping".toByteArray(Charsets.UTF_8))
            } catch (t: Throwable) {
                // v-fix：此前无兜底 —— 任何异常都会无声杀死 ping 线程（此后链路没有
                // 保活，只能等对端判死进入重连循环）。记录后继续跑。
                if (pingErrs++ % 50 == 0) Log.w("TvCtrl", "ping 循环异常（忽略继续）：${t.message}")
            }
            try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
        }
    }

    private fun startTx() {
        if (txThread?.isAlive == true) return
        txThread = thread(name = "tvctrl-tx") {
            while (running.get()) {
                val frame = try { txQueue.take() } catch (_: InterruptedException) { break }
                val target = out
                if (target == null) continue
                try { target.write(frame); target.flush() } catch (t: Throwable) {
                    // fix：写失败必须区分「旧连接残留写」与「当前连接真死」。
                    // 旧写法无条件 ready=false —— 自动重连刚把 ready 置回 true 后，
                    // 残留在队列里的旧帧写旧流抛错会把它再次覆盖成 false，而 reader
                    // 侧无异常、永不触发重连 → 链路钉死在「连着但 sendControl 全部
                    // 静默丢帧」：蓝点定格、滑动/点按无反应，直到下次被动断线。
                    if (out === target) {
                        Log.w("TvCtrl", "写出失败：${t.message} → 关闭连接触发自动重连")
                        ready = false
                        runCatching { sock?.close() }   // 借 readerLoop 退出走既有重连路径
                    } else {
                        Log.w("TvCtrl", "忽略旧连接残留写失败：${t.message}")
                    }
                }
            }
        }
    }

    fun sendControl(body: ByteArray): Boolean {
        if (!ready) {
            // 断线期输入帧全部静默丢弃是「功能像坏了但界面毫无提示」的元凶：
            // 这里节流记一条（运行日志可见），链路恢复时另记一条。
            val now = System.currentTimeMillis()
            if (now - lastDropLogAt >= 5000) {
                lastDropLogAt = now
                Log.w("TvCtrl", "连接未就绪，丢弃输入帧（5s 内仅记一次）")
            }
            return false
        }
        val frame = synchronized(writeLock) {
            seq = (seq + 1) and 0x7FFFFFFF
            ApxFrame.build(ApxFrame.STREAM_CONTROL, body, seq)
        }
        // v-fix（同模式排查 2026-11-26）：txQueue 无界、仅在天于 512 时丢最旧 —— 与媒体通道
        // （3518e28c）同款积压病：慢网络下触摸/鼠标 MOVE 按系统事件节拍（约 60Hz）入队，
        // 队列积到 512 帧（60Hz 约 8.5s）才开始丢，输入延迟滚雪球。修法对齐
        // MediaChannel.dropQueuedVideoFrames：纯移动帧入队前先清掉队列里的旧纯移动帧，只留最新。
        // 纯移动 = 0x04/0x06 的 action=TOUCH_MOVE（坐标是绝对值，旧帧无信息量），
        // 或 0x01 鼠标 buttons==0 且 wheel/pan==0（无按键边沿、无滚轮事件）。
        // 事件帧（触摸 DOWN/UP/CANCEL、键盘、按键非零的鼠标帧、滚轮、剪贴板、文件请求等）
        // 永不丢：接收端 onMouse 用 lastButtons 做边沿检测，只丢 buttons==0 的帧不可能吞掉
        // 按下沿，抬起沿由「最新帧必交付」兜底；512 上限保留作事件帧积压的最后防线。
        if (isPureMove(body)) txQueue.removeAll { isPureMove(it) }
        while (txQueue.size > 512) txQueue.poll()
        if (!txQueue.offer(frame)) return false
        return true
    }

    /**
     * 纯移动帧判定（见 [sendControl] 内注释）：可被同队列更新帧安全覆盖的输入流帧。
     * 0x01 鼠标帧布局 `[0x01][buttons][dx][dy][wheel][pan]`（pan 旧端可缺省）；
     * 0x04/0x06 触摸帧布局 `[cmd][action][buttons][x2][y2][0][0]`，action=2 为 MOVE。
     */
    private fun isPureMove(body: ByteArray): Boolean = when {
        body.size >= 9 && (body[0] == 0x04.toByte() || body[0] == 0x06.toByte()) ->
            (body[1].toInt() and 0xFF) == 2   // TOUCH_MOVE（MediaOut.TOUCH_MOVE）
        body.size >= 5 && body[0] == 0x01.toByte() ->
            (body[1].toInt() and 0xFF) == 0 && body[4].toInt() == 0 &&
                (body.size < 6 || body[5].toInt() == 0)
        else -> false
    }

    /** P0-1：dx/dy/wheel 各占一个有符号字节，超出 [-127,127] 会回绕成反向 —— 这里钳位兜底；被钳掉的余数由发送源端（GestureEngine 的 fracX/fracY 亚像素累加器）带入下一帧，不丢位移
     *  第 6 字节 pan（横向滚动，右为正）：v223.1 起无线出口也带上，此前只有 USB/蓝牙出口带。
     *  老 PC 端按 bodyLen>=5 读前 5 字节、忽略多出来的字节；老手机端同理 —— 双向兼容。 */
    fun mouse(buttons: Int, dx: Int, dy: Int, wheel: Int = 0, pan: Int = 0) = sendControl(byteArrayOf(0x01.toByte(), buttons.toByte(), dx.coerceIn(-127, 127).toByte(), dy.coerceIn(-127, 127).toByte(), wheel.coerceIn(-127, 127).toByte(), pan.coerceIn(-127, 127).toByte()))
    fun touch(action: Int, buttons: Int, x: Int, y: Int) = sendControl(byteArrayOf(0x04.toByte(), action.toByte(), buttons.toByte(), (x and 0xFF).toByte(), ((x shr 8) and 0xFF).toByte(), (y and 0xFF).toByte(), ((y shr 8) and 0xFF).toByte(), 0, 0))
    /**
     * 绝对指针帧（0x06，2026-11-13「指哪打哪」第二模式）：触控板页小地图点按/拖动走这条。
     * 载荷与 0x04 副屏触摸同布局（action 0按下/1抬起/2移动 + buttons + x/y 归一化
     * 0..65535 + 保留 2 字节），但 PC 端映射**整个虚拟桌面**（多屏也能点到），
     * Android 被控端映射整屏，语义见 ApxFrame.CAP_ABSOLUTE_POINTER 注释。
     *
     * 能力门控：对端必须报过 0x33 且含 CAP_ABSOLUTE_POINTER（bit5）—— 旧版被控端对
     * 未知帧号安静忽略，但发也是白发，这里提前挡一道；对端没报过 0x33（peerCaps==0，
     * 老版本）照发兜底，同 sendFindPhone 口径。
     */
    fun absoluteTouch(action: Int, buttons: Int, x: Int, y: Int): Boolean {
        if (!ready) return false
        if (peerCaps != 0L && peerCaps and ApxFrame.CAP_ABSOLUTE_POINTER == 0L) return false
        return sendControl(byteArrayOf(0x06.toByte(), action.toByte(), buttons.toByte(), (x and 0xFF).toByte(), ((x shr 8) and 0xFF).toByte(), (y and 0xFF).toByte(), ((y shr 8) and 0xFF).toByte(), 0, 0))
    }
    /** v184：特殊键/组合键（0x28）：mod 位图 1=Ctrl 2=Shift 4=Alt，vk 用 Windows VK 码 */
    fun sendSpecialKey(mod: Int, vk: Int) = sendControl(byteArrayOf(0x28.toByte(), mod.toByte(), vk.toByte()))
    fun keyboard(usage: Int, down: Boolean, mod: Int = 0) = if (down) sendControl(byteArrayOf(0x03.toByte(), mod.toByte(), 0, usage.toByte())) else sendControl(byteArrayOf(0x03.toByte(), 0, 0, 0))
    fun consumer(bitmap: Int) = sendControl(byteArrayOf(0x02.toByte(), ((bitmap and 0xFF).toByte()), ((bitmap ushr 8).toByte())) )
    fun power(action: Int) = sendControl(byteArrayOf(0x22.toByte(), action.toByte()))
    fun gamepad(buttons: Int, x: Int, y: Int, rx: Int, ry: Int) = sendControl(byteArrayOf(0x07.toByte(), (buttons and 0xFF).toByte(), ((buttons ushr 8) and 0xFF).toByte(), x.toByte(), y.toByte(), rx.toByte(), ry.toByte()))
    /**
     * 手柄截图（0x4C，issue#170 #7）：让受控 PC 抓自己屏幕存 PNG。门控同 absoluteTouch
     * —— 对端报过 0x33 且缺 CAP_GAMEPAD_SHOT 位（PC 端还没升级）时跳过返回 false，
     * 手机侧好提示「升级电脑端」；对端没报过 0x33（老版本）照发兜底，未知帧号安静忽略。
     */
    fun gamepadShot(): Boolean {
        if (!ready) return false
        if (peerCaps != 0L && peerCaps and ApxFrame.CAP_GAMEPAD_SHOT == 0L) return false
        return sendControl(byteArrayOf(ApxFrame.CMD_GAMEPAD_SHOT.toByte()))
    }

    /**
     * 副屏远程开关（0x4D，2026-11-14 成宇「能在 App 副屏页加一个按钮一键启用 PC 的
     * 副屏开关吗」）：副屏页右下角入口 → 让受控 PC 插/拔虚拟显示器（热键 screen.toggle
     * 同款动作，含配置落盘）。门控同 gamepadShot —— 对端报过 0x33 且缺
     * CAP_SCREEN_TOGGLE 位（PC 端还没升级）时跳过返回 false，手机侧好提示「升级电脑端」；
     * 对端没报过 0x33（老版本）照发兜底，未知帧号安静忽略。
     */
    fun screenToggle(on: Boolean): Boolean {
        if (!ready) return false
        if (peerCaps != 0L && peerCaps and ApxFrame.CAP_SCREEN_TOGGLE == 0L) return false
        return sendControl(ApxFrame.packScreenToggle(on))
    }
    fun sendClipboard(text: String): Boolean {
        if (text.isEmpty()) return false
        val bytes = text.toByteArray(Charsets.UTF_8); if (bytes.size > 0xFFFF) return false
        val body = ByteArray(3 + bytes.size); body[0] = 0x20.toByte(); body[1] = (bytes.size and 0xFF).toByte(); body[2] = ((bytes.size ushr 8) and 0xFF).toByte(); bytes.copyInto(body, 3)
        return sendControl(body)
    }

    // 远程输入发送
    fun requestInput(hint: String) {
        // v-fix：改走 ApxFrame.packRequestInput —— 旧手写实现 `body[1] = hintBytes.size.toByte()`
        // 不截断，hint 超 255 字节时对端按 u8 hintLen 解析会整体错位（弹出乱码提示）；
        // packer 已按 u8 截断且注明「对齐四处解析」，顺带消掉一处重复组帧实现。
        sendControl(ApxFrame.packRequestInput(hint, 0))
    }

    fun sendInputText(text: String, flags: Int = ApxFrame.INPUT_FLAG_INCREMENTAL): Boolean {
        // v-fix：同 requestInput —— 统一走 ApxFrame.packInputText，消除手写副本。
        // 返回真实结果（断线/队列拒收如实 false）—— RemoteInputActivity 据此入队重推。
        return sendControl(ApxFrame.packInputText(flags, text))
    }

    fun sendInputDone() { sendControl(ApxFrame.packInputDone()) }

    /**
     * 发 0x40 通知推送（2026-11-11，能力位 bit0）：本机通知推给**受控端**（PC 显示托盘
     * 气泡；TV 没有通知中心，但协议上是同一帧，TV 端不接即安静忽略）。调用方是
     * `ApxNotificationListener`（经 NotificationSyncBus 的 controller 通道进来）。
     *
     * 能力门控：对端必须报过 [ApxFrame.CAP_NOTIFY_SYNC]（0x33 能力协商）——
     * 旧版对端安静返回 false，帧族一律不发（前向兼容）。
     */
    fun sendNotificationPush(key: String, title: String, text: String, app: String): Boolean {
        if (!ready) return false
        if (peerCaps and ApxFrame.CAP_NOTIFY_SYNC == 0L) return false
        return sendControl(ApxFrame.packNotifyPush(key, title, text, app) ?: return false)
    }

    /**
     * 发 0x42 通知消除（与 [sendNotificationPush] 配对）：本机通知被划掉/点开时回发。
     * 能力门控同上。
     */
    fun sendNotificationDismiss(key: String): Boolean {
        if (!ready) return false
        if (peerCaps and ApxFrame.CAP_NOTIFY_SYNC == 0L) return false
        return sendControl(ApxFrame.packNotifyDismiss(key) ?: return false)
    }

    /**
     * 光标浮层开关（0x32，v223.10）：关/开**被控端**的光标浮层。
     * 手机控手机 / 手机控 TV 时，被控端会把本端光标画成全局浮层（蓝点）；
     * 有的场景嫌它碍事 —— 控制端给个开关，经控制面告诉被控端收起来。
     * 注意边界：浮层是**被控端全局**的（PC 控手机时同一颗点也走它），关掉对
     * 所有控制端生效，不是「只对我的会话」。
     */
    fun overlayToggle(show: Boolean) =
        sendControl(byteArrayOf(0x32.toByte(), (if (show) 1 else 0).toByte()))

    /**
     * 发 0x33 能力协商（2026-11-11）：把本端能力位图报给对端，连接建立后由 [openSocket]
     * 立即调用一次。命令号按字面量写（0x33），与 ApxFrame.CMD_CAPS_SYNC 及
     * `scripts/check_protocol.py` 的跨端字面量对拍一致 —— 改这里必须三处同步。
     */
    private fun sendCapsSync() {
        // bit1 通知回复：本端通知使用权已开启才报（app 模块直接读 NotificationSyncPref，
        // 2026-11-14 REQ-通知回复.md）。回复的 action 缓存在监听器里，使用权关着必然是空的；
        // App.context 未就绪时按未开启处理（不报 bit1，PC 门控不给回放入口）。
        val appCtx = com.allperiph.App.context
        val replyCap = if (appCtx != null && com.allperiph.notify.NotificationSyncPref.isEnabled(appCtx)) {
            ApxFrame.CAP_NOTIFY_REPLY
        } else 0L
        sendCapsBase(replyCap)
    }

    /** 组 0x33 并发出（[sendCapsSync] 的公共尾部；参数即本端要报的通知回复能力位） */
    private fun sendCapsBase(replyCap: Long) {
        val own = com.allperiph.shared.proto.ApxFrame.CAP_NOTIFY_SYNC or
            replyCap or
            com.allperiph.shared.proto.ApxFrame.CAP_FIND_PHONE or
            com.allperiph.shared.proto.ApxFrame.CAP_PHONE_FILES or
            com.allperiph.shared.proto.ApxFrame.CAP_ALBUM or
            // bit5 绝对指针（0x06）：本端被控时收它落整屏 onTouch，支持即报
            com.allperiph.shared.proto.ApxFrame.CAP_ABSOLUTE_POINTER
        val body = ByteArray(9)
        body[0] = 0x33.toByte()
        for (i in 0 until 8) body[1 + i] = ((own ushr (8 * i)) and 0xFF).toByte()
        sendControl(body)
    }

    /**
     * 模式状态上报（0x31）：[flags] 的位布局见 [ModeStatus] / phone_mode.hpp。
     *
     * 面板侧那三个开关原来只有无线是真的，蓝牙与 USB 是 PC 无从判断的假开关 ——
     * 改成由**知道真相的这一端**（手机）把三条出口的可用性与当前在用哪条报上去。
     */
    fun sendModeStatus(flags: Int): Boolean =
        sendControl(byteArrayOf(0x31.toByte(), (flags and 0xFF).toByte()))

    /**
     * 连上先报一次，之后每 2s 一次。
     *
     * 为什么是轮询而不是「变化时推」：可用性来自三处互相独立的状态（局域网 / 蓝牙开关 /
     * USB gadget），逐个挂监听既不统一也容易漏；2s 的显示延迟对状态行完全够用，
     * 而且是**纯上报**、不参与输入时序。链路断了 sendControl 会如实返回 false（有节流日志）。
     */
    private fun startModeStatus() {
        if (modeThread?.isAlive == true) return
        modeThread = thread(name = "tvctrl-mode") {
            var lastGen = com.allperiph.core.Uplink.generation
            while (running.get()) {
                if (ready) {
                    val flags = runCatching { ModeStatus.currentFlags() }.getOrDefault(0)
                    sendModeStatus(flags)
                }
                // 连接模式刚切换过：不等那 2s，立刻再报一帧，让面板与手机同时改口。
                // 没有这一步，用户切完模式最长要盯 2s 的旧状态，看着就是「没切过去」。
                lastGen = com.allperiph.core.Uplink.generation
                var waited = 0
                while (running.get() && waited < 2000 &&
                    com.allperiph.core.Uplink.generation == lastGen
                ) {
                    try { Thread.sleep(100) } catch (_: InterruptedException) { return@thread }
                    waited += 100
                }
            }
        }
    }

    companion object {
        const val PORT = 9511

        /**
         * 读空闲超时（v-fix link-hardening）：3s 无任何入向字节计一轮，
         * 连续 [READ_TIMEOUT_MAX_MISSES] 轮判链路失效 —— 与服务端 ControlServer
         * 的 READ_TIMEOUT_MS=3s × 8 轮同一把尺。正常链路 ping/pong 每 1s 一轮，
         * 不会误伤；半开链路由此从「内核 keepalive 分钟级」提到 ≈24s。
         */
        private const val READ_TIMEOUT_MS = 3_000
        private const val READ_TIMEOUT_MAX_MISSES = 8

        /**
         * 控制端最近一次的光标浮层偏好（null = 用户没动过）。
         * 在 [openSocket] 成功后自动重发 —— 网络抖动自动重连后，被控端的浮层
         * 不会又冒出来；用户没动过开关就是 null，什么都不发（老行为）。
         */
        @Volatile
        var lastOverlayCursorEnabled: Boolean? = null
    }
}
