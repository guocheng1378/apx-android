// macOS 托盘实现（NSStatusItem + NSMenu）—— 取代此前的「非 Windows 空实现」。
//
// 为什么需要它（ROADMAP §2.4 待办 ②）：
//   mac 的 `.app` 双击起来后**没有任何退出入口** —— 只能 `pkill -x apxdesktop`，
//   或者去面板里点「退出」。托盘一挂，菜单栏上就有图标：打开面板 / 退出，
//   以及各回调对应的功能项（谁注册了才出谁）。
//
// ## 线程与事件循环（这里的选择与代价，务必先读）
//
// AppKit 的规矩是 NSStatusItem / NSApp 要在主线程。但本项目的主线程被
// `runWebPanelHttp()` 占着（它是个阻塞的 accept 循环），把整条启动路径改成
// 「主线程跑 AppKit + 面板挪到后台线程」是**结构性改动**，而且没法在本机验证
// （没有 mac 真机；CI 只能证明编得过）。所以这里走的是保守方案：
//   **托盘自带一条线程**，在那条线程上建 NSApplication + NSStatusItem，并跑
//   `[NSApp run]` 自己的事件循环；退出时用 `performSelector:onThread:` 把
//   「停」这一步 marshalling 回那条线程（跨线程直接碰 AppKit 对象是未定义行为）。
// 代价说清楚：这条路径**只有在真机上才能确认菜单能否正常弹出/点击**。
// 若在真机上发现图标不出现或菜单点不动，正确的修法是把主线程让给 AppKit、
// 面板移入后台线程 —— 那是另一件事，不要在这里继续打补丁。
//
// ## ARC
//
// 本文件由 CMake 以 `-fobjc-arc` 编译（与 update_check_mac.mm 同）。所以
// 全局/静态的 ObjC 指针是 strong，不需要 retain/release；也不要写 dealloc 里的 release。
#import <AppKit/AppKit.h>
#import <Foundation/Foundation.h>

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdio>
#include <functional>
#include <memory>
#include <mutex>
#include <string>
#include <utility>
#include <vector>

#include "apxpc/log.hpp"
#include "apxpc/tray/tray_win32.hpp"

namespace {

/// 菜单项 → 动作 的注册表。菜单项的 tag 就是这里的下标。
struct MenuAction {
    std::function<void()> fn;
};

std::mutex g_actionsMu;
std::vector<MenuAction> g_actions;

/// 建托盘时用：把回调按固定顺序变成菜单项。
struct MenuPlan {
    std::vector<std::pair<std::string, std::function<void()>>> items;
    std::function<void()> quit;
};

}  // namespace

namespace {
// 真正「贴 tooltip + 发通知」的那一步：只在**主线程**上调（AppKit 规矩，
// issue#47：跨线程碰 AppKit 会抛 NSException → terminate）。
// 前置声明：它的实现排在下面那个匿名 namespace 里，晚于这里的 @implementation。
void deliverNotification(NSString* title, NSString* body);

// notify() 入队的通知在这里（主线程，run() 的泵内）统一发出。
void drainPendingNotifications();
}  // namespace

/// 菜单点击的接收者。唯一的职责：把 tag 翻回 std::function 并调用。
@interface APXTrayTarget : NSObject
- (void)invokeAction:(id)sender;
- (void)requestStop;
- (void)showNotification:(NSArray*)pair;   // [title, body]：notify() 跨线程时用它
@end

@implementation APXTrayTarget

- (void)invokeAction:(id)sender {
    const NSInteger tag = [sender tag];
    std::function<void()> fn;
    {
        std::lock_guard<std::mutex> lk(g_actionsMu);
        if (tag >= 0 && static_cast<size_t>(tag) < g_actions.size()) fn = g_actions[tag].fn;
    }
    if (!fn) {
        APX_LOGW("托盘菜单项 {} 没有对应动作（下标越界？）", static_cast<int>(tag));
        return;
    }
    // 动作里可能开子进程 / 置标志 / 打日志：都在托盘线程上执行，快速返回即可。
    // 若将来出现会阻塞的动作（弹模态框等），要丢回自己的线程或队列，别卡住菜单。
    try {
        fn();
    } catch (const std::exception& e) {
        APX_LOGW("托盘菜单动作抛异常：{}", e.what());
    }
}

- (void)showNotification:(NSArray*)pair {
    if ([pair count] < 2) return;
    deliverNotification([pair objectAtIndex:0], [pair objectAtIndex:1]);
}

- (void)requestStop {
    // 必须在这条线程上做：NSStatusItem 的移除与 [NSApp stop:] 都碰 AppKit。
    [NSApp stop:nil];
    // run loop 里没有事件时 stop 不会立刻生效 —— 塞一个空事件把它叫醒。
    NSEvent* wake = [NSEvent otherEventWithType:NSEventTypeApplicationDefined
                                       location:NSZeroPoint
                                  modifierFlags:0
                                      timestamp:0
                                   windowNumber:0
                                        context:nil
                                        subtype:0
                                          data1:0
                                          data2:0];
    [NSApp postEvent:wake atStart:NO];
}

@end

namespace {

/// 托盘的共享状态：quit() 只置 stopped，事件泵（run()，主线程）看到就退出。
/// AppKit 对象全部只在主线程碰（create 在调用方主线程、泵在主线程、
/// 面板线程的 notify 走队列由泵代发）—— 跨线程直接碰 AppKit 就是 issue#47 的根因。
struct MacTrayShared {
    std::atomic<bool> stopped{false};
};

MacTrayShared g_shared;
/// 连接角标请求（面板线程写、泵线程读——同通知队列的跨线程约定）。
std::atomic<bool> g_badgeOn{false};
APXTrayTarget* g_target = nil;     // 菜单接收者（持有到进程结束）
NSStatusItem* g_statusItem = nil;  // 状态栏项
std::string g_createFailReason;    // create 失败/降级原因（status() 回传面板用；成功时清空）

// 面板线程投递的通知队列：notify() 从非主线程只入队（不碰 AppKit），
// run() 的泵每一拍在主线程上取出发出。
std::mutex g_notifyMu;
std::vector<std::pair<NSString*, NSString*>> g_pendingNotifications;

/// 建菜单。所有项都走 APXTrayTarget 的 invokeAction:（tag 索引 g_actions）。
NSMenu* buildMenu(const MenuPlan& plan) {
    NSMenu* menu = [[NSMenu alloc] initWithTitle:@"全能外设"];
    [menu setAutoenablesItems:NO];

    NSInteger idx = 0;
    for (const auto& it : plan.items) {
        {
            std::lock_guard<std::mutex> lk(g_actionsMu);
            g_actions.push_back(MenuAction{it.second});
        }
        NSMenuItem* mi = [[NSMenuItem alloc] initWithTitle:[NSString stringWithUTF8String:it.first.c_str()]
                                                    action:@selector(invokeAction:)
                                             keyEquivalent:@""];
        [mi setTarget:g_target];
        [mi setTag:idx];
        [menu addItem:mi];
        ++idx;
    }

    if (plan.items.empty()) {
        // 一个回调都没注册：至少别给个空菜单（空菜单看起来就是「点了没反应」）。
        NSMenuItem* none = [[NSMenuItem alloc] initWithTitle:@"（没有可用操作）" action:nil keyEquivalent:@""];
        [none setEnabled:NO];
        [menu addItem:none];
    }

    if (plan.quit) {
        {
            std::lock_guard<std::mutex> lk(g_actionsMu);
            g_actions.push_back(MenuAction{plan.quit});
        }
        [menu addItem:[NSMenuItem separatorItem]];
        NSMenuItem* q = [[NSMenuItem alloc] initWithTitle:@"退出全能外设"
                                                   action:@selector(invokeAction:)
                                            keyEquivalent:@"q"];
        [q setTarget:g_target];
        [q setTag:idx];
        [menu addItem:q];
    }
    return menu;
}

/// 状态栏图标：优先用 SF Symbol（模板图，深色菜单栏自动反色）；
/// 拿不到就退回一个文字图标 —— 宁可丑，也不要「菜单栏上什么都不出现」。
void applyStatusIcon(NSStatusItem* item) {
    NSStatusBarButton* button = [item button];
    if (button == nil) {
        // 不检查的话 setImage/setTitle 全是 no-op 且无日志 ——「菜单栏上什么都不出现」最难查
        APX_LOGW("mac 托盘：statusItem.button 为 nil（图标挂不上，菜单仍可用）");
        return;
    }
    if (@available(macOS 11.0, *)) {
        NSImage* img = [NSImage imageWithSystemSymbolName:@"computermouse"
                                 accessibilityDescription:@"全能外设"];
        if (img) {
            [img setTemplate:YES];
            [button setImage:img];
            return;
        }
    }
    [button setTitle:@"🖱"];
}

/// 贴 tooltip + 发一条用户通知。**调用者必须已在托盘线程上**（见 notify()）。
void deliverNotification(NSString* title, NSString* body) {
    if (g_statusItem) {
        // 不管通知能不能弹出来，先把 tooltip 更新 —— 这是**一定**能生效的那条路。
        [g_statusItem.button setToolTip:[NSString stringWithFormat:@"%@：%@", title, body]];
    }
    // NSUserNotification 自 macOS 11 起被标记废弃（新 API 是 UNUserNotificationCenter，
    // 但它要求 bundle + 用户授权，本宿主未必满足）。这里仍用它：能弹就弹，
    // 弹不出来也已经在日志与 tooltip 里留了痕，不静默。
#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wdeprecated-declarations"
    NSUserNotification* n = [[NSUserNotification alloc] init];
    if (n) {
        [n setTitle:title];
        [n setInformativeText:body];
        [[NSUserNotificationCenter defaultUserNotificationCenter] deliverNotification:n];
    }
#pragma clang diagnostic pop
}

// notify() 从非主线程入队的通知由 run() 的泵在这里（主线程）统一发出。
void drainPendingNotifications() {
    std::vector<std::pair<NSString*, NSString*>> pending;
    {
        std::lock_guard<std::mutex> lk(g_notifyMu);
        pending.swap(g_pendingNotifications);
    }
    for (auto& p : pending) deliverNotification(p.first, p.second);
}

/// 连接角标：未连接给状态栏按钮加红点（attributedTitle 与图片并存），连接则清。
/// 主线程专用（AppKit 规矩）——只由 run() 泵每拍调用，绝不从面板线程直调。
void applyBadge() {
    static bool last = false;
    const bool on = g_badgeOn.load();
    if (on == last || !g_statusItem) return;
    last = on;
    NSStatusBarButton* btn = [g_statusItem button];
    if (btn == nil) return;
    if (on) {
        NSDictionary* attrs = @{NSForegroundColorAttributeName : [NSColor systemRedColor]};
        btn.attributedTitle =
            [[NSAttributedString alloc] initWithString:@"●" attributes:attrs];
    } else {
        btn.attributedTitle = [[NSAttributedString alloc] initWithString:@""];
    }
}

}  // namespace

namespace apxpc::tray {

// 构造/析构**不在本文件**：tray_win32.cpp 里那两个定义在 `#if defined(_WIN32)` 之外
// （共用于所有平台），这里再给一份就是 duplicate symbol —— CI 已经踩过一次。
// 它的 ~TrayIcon() 会调 quit()，正好落到本文件的实现上（幂等，重复调无副作用）。

bool TrayIcon::create(const std::string& tip) {
    // 组装菜单计划：**谁注册了才出谁**。mac 上没有系统文件对话框、也没有 WebView2，
    // 所以文件/剪贴板/远程输入/诊断这些项在 mac 上默认不注册（注册了也做不了事），
    // 只剩「打开面板」与「退出」两项 —— 它们正是这次要补的东西。
    auto plan = std::make_shared<MenuPlan>();
    if (onOpen_)  plan->items.emplace_back("打开面板", onOpen_);
    if (onSendFile_) plan->items.emplace_back("发送文件到手机…", onSendFile_);
    if (onFilePanel_) plan->items.emplace_back("文件传输…", onFilePanel_);
    if (onClipboard_) plan->items.emplace_back("把电脑剪贴板发给手机", onClipboard_);
    if (onInput_) plan->items.emplace_back("让手机帮我输入…", onInput_);
    if (onDiagnose_) plan->items.emplace_back("连接诊断…", onDiagnose_);
    if (onExportDiag_) plan->items.emplace_back("导出诊断包…", onExportDiag_);
    // 查找手机（0x38，2026-11-11）：手机静音也响（闹钟流），30s 自动停。
    // 与 Win 同口径：菜单常驻，没连手机时点了没反应。
    if (onFindPhone_) plan->items.emplace_back("查找手机（手机响铃 30 秒）", onFindPhone_);
    // 签名与授权说明（issue#168 用户反馈）：mac 包是 ad-hoc 签名（无开发者账号，
    // 免费能跑的前提），代价是每次更新换一个 Mach-O 身份，TCC 会把上一个版本
    // 授权给本 bundle id（com.guocheng.alliph，见 .github/workflows/macos.yml
    // 的 Info.plist）的麦克风/系统音频权限一并重置——用户侧表现就是
    // 「更新完突然不能用了」。给个固定说明项把来龙去脉和再授权步骤讲清，
    // 省得每次更新都要翻 issue 找答案。固定常驻（不跟回调注册走）：
    // ad-hoc 是打包既定事实，不是哪个回调可选的。
    plan->items.emplace_back("签名与授权说明…", [] {
        @autoreleasepool {
            // 权限面板名按系统版本分三档（issue#172 追评，报告人实测 macOS 27.3
            // public beta）：27.3+ =「系统与 app 保护覆盖」（且要把「覆盖系统保护」
            // 里列出的权限逐项勾选）；26–27.2 =「设备控制与数据访问」；15 及更早 =
            // 「辅助功能」。文案跟着版本走，别再让新系统用户找不到面板。
            NSOperatingSystemVersion osv = [[NSProcessInfo processInfo] operatingSystemVersion];
            NSString* panelName;
            NSString* panelNote;
            if (osv.majorVersion > 27 || (osv.majorVersion == 27 && osv.minorVersion >= 3)) {
                panelName = @"系统与 app 保护覆盖";
                panelNote = @"（macOS 27.3 起，原来的“设备控制与数据访问”并入这里；需要把“覆盖系统保护”里列出的权限逐项勾选，缺一项对应功能就没权限）";
            } else if (osv.majorVersion >= 26) {
                panelName = @"设备控制与数据访问";
                panelNote = @"（macOS 26 起，“辅助功能”改叫这个名字）";
            } else {
                panelName = @"辅助功能";
                panelNote = @"";
            }
            NSAlert* alert = [[NSAlert alloc] init];
            alert.messageText = @"关于“更新后需要重新授权”";
            // 正文整体走 stringWithFormat：权限面板名与版本注记由上面三档给出
            //（ObjC 里表达式不能与字面量相邻拼接，分段字面量只在 format 串内合并）
            alert.informativeText = [NSString stringWithFormat:
                @"全能外设 macOS 版是 ad-hoc 签名（未公证），这是它不依赖付费开发者账号就能运行的前提。\n\n"
                @"代价：每次更新软件，macOS 都把它当作“新的程序”，上一版授权过的麦克风、系统音频等隐私权限会被重置。所以更新后如果“手机当电脑麦克风”等功能突然没权限，这不是坏了，重新允许一次即可。\n\n"
                @"重新授权：打开 系统设置 → 隐私与安全性 → %@%@，重新勾选“全能外设”；若系统弹窗提示“已阻止”，点“仍要打开”并按提示放行。\n\n"
                @"若勾选无效或选项异常，可在终端执行：\n"
                @"tccutil reset All com.guocheng.alliph\n"
                @"该命令清空本应用的全部隐私授权，下次使用时会重新询问。",
                panelName, panelNote];
            [alert addButtonWithTitle:@"知道了"];
            // 托盘菜单动作本就在主线程（本文件 create/run 都跑在主线程泵上），
            // runModal 自带模态事件泵，弹窗期间外层 0.2s 泵暂停属预期（通知会
            // 在关掉弹窗后下一拍补发）；丢后台线程反而踩跨线程 AppKit 的坑
            // （issue#47 同类），不做。
            [alert runModal];
        }
    });
    // 捕 onQuit_ 的**副本**，不捕 this：菜单由 NSStatusItem 持有，生命周期可能长过
    // TrayIcon 本身（析构 → quit() 摘图标是异步的），捕 this 就是野指针。
    auto quitFn = onQuit_;
    plan->quit = [quitFn] {
        // 菜单里的「退出」= 把这个宿主请下去。真正的收尾在面板线程上按既有顺序做
        // （停 9511 → 停互传 → join 工作线程），所以这里只回调宿主给的那个入口。
        if (quitFn) quitFn();
    };

    {
        // 清空上一轮的动作表：菜单项 tag 是这张表的下标，重复 create 会错位
        // （点「打开面板」结果执行了「退出」这种事最难查）。
        std::lock_guard<std::mutex> lk(g_actionsMu);
        g_actions.clear();
    }
    g_shared.stopped.store(false);   // 允许再次 quit（重复 create 的场景）
    g_createFailReason.clear();      // 上一次失败的描述不再成立

    // ⚠️ AppKit 必须在**进程主线程**上初始化：NSStatusItem/NSApp 在非主线程创建，
    // AppKit 会抛 NSInternalInconsistencyException（NSException，non-std）→ 无人接住
    // → std::terminate。CI macOS 26 实锤（issue#47 第二层根因）：v223.8~v223.10 的
    // 「双击秒退」在 seal 修好后依然存在，就是这里 —— 旧设计（托盘自带 NSThread 上建
    // AppKit）在真机/CI 上都活不过启动。修复 = 调用方把主线程让给 AppKit：
    //   · 本函数在主线程上直接建（不再起 NSThread）；
    //   · run() 在主线程上泵事件（桌面壳把面板挪进后台线程）。
    @try {
        @autoreleasepool {
            // NSApplication 必须先有实例，NSStatusItem 才有落脚点。
            // activationPolicy=Accessory：只在菜单栏出现，不进 Dock、不抢焦点。
            [NSApplication sharedApplication];
            // 返回值要检查：失败（返回 NO）时 app 停留 Regular —— Dock 图标反而会出现，
            // 与「只在菜单栏出现」的设计相反。日志分开写「切换失败」，别和设计行为混为一谈。
            if (![NSApp setActivationPolicy:NSApplicationActivationPolicyAccessory])
                APX_LOGW("mac 托盘：setActivationPolicy(Accessory) 失败（Dock 将显示常规图标）");

            g_target = [[APXTrayTarget alloc] init];
            g_statusItem = [[NSStatusBar systemStatusBar] statusItemWithLength:NSVariableStatusItemLength];
            if (g_statusItem == nil) {
                APX_LOGW("mac 托盘：statusItemWithLength 返回 nil（无法挂状态栏项）");
                g_createFailReason = "statusItemWithLength 返回 nil（无法挂状态栏项）";
                return false;
            }
            applyStatusIcon(g_statusItem);
            [g_statusItem setMenu:buildMenu(*plan)];
            [g_statusItem.button setToolTip:[NSString stringWithUTF8String:tip.c_str()]];

            APX_LOGI("mac 托盘已就绪（菜单栏图标，AppKit 在主线程）");
            return true;
        }
    } @catch (NSException* e) {
        // SSH 无 GUI 会话 / AppKit 拒绝：如实降级为「无托盘」。绝不能让 NSException
        // 逃出去 —— 它是 non-std 异常，main 的 catch(...) 接不住就是 terminate。
        APX_LOGW("mac 托盘：AppKit 初始化失败（{}）——无托盘继续跑",
                 e.reason ? e.reason.UTF8String : "?");
        g_createFailReason = e.reason ? std::string(e.reason.UTF8String)
                                      : std::string("AppKit 初始化失败");
        g_statusItem = nil;
        g_target = nil;
        return false;
    }
}

bool TrayIcon::run(const std::function<bool()>& keepGoing) {
    // 主线程 AppKit 事件泵：不用 [NSApp run]（它阻塞且只能靠 requestStop 唤醒），
    // 改用 0.2s 一拍的事件泵 —— quit() 只置原子标志，下一拍自然退出；
    // SIGINT 这类非 AppKit 路径通过 keepGoing 参与判断。菜单动作与通知都在
    // 本（主）线程分发，跨线程 AppKit 访问为零。
    if (![NSThread isMainThread]) {
        APX_LOGW("mac 托盘：run() 必须在主线程（AppKit 规矩），本次跳过");
        return false;
    }
    if (!g_statusItem) return false;   // create 失败（无托盘）：泵无事可做

    @autoreleasepool {
        while (!g_shared.stopped.load() && (!keepGoing || keepGoing())) {
            @autoreleasepool {
                NSEvent* ev = [NSApp nextEventMatchingMask:NSEventMaskAny
                                                  untilDate:[NSDate dateWithTimeIntervalSinceNow:0.2]
                                                     inMode:NSDefaultRunLoopMode
                                                    dequeue:YES];
                if (ev) [NSApp sendEvent:ev];
                drainPendingNotifications();
                applyBadge();
            }
        }
        // —— 停下来了：把状态栏项摘掉，别留一个点了没反应的图标 ——
        if (g_statusItem) {
            [[NSStatusBar systemStatusBar] removeStatusItem:g_statusItem];
            g_statusItem = nil;
        }
        APX_LOGI("mac 托盘已停止");
    }
    return true;
}

void TrayIcon::quit() {
    // 幂等：析构也会调到这里。只置标志 —— 事件泵（run()，主线程）0.2s 一拍，
    // 看到就退出并摘图标；不再需要跨线程 marshalling（旧设计依赖
    // performSelector:onThread:，泵模型下不可靠也不再需要）。
    if (g_shared.stopped.exchange(true)) return;
    if (onQuit_) onQuit_();
}

void TrayIcon::setQuitCallback(std::function<void()> cb) { onQuit_ = std::move(cb); }
void TrayIcon::setOpenCallback(std::function<void()> cb) { onOpen_ = std::move(cb); }
void TrayIcon::setSendFileCallback(std::function<void()> cb) { onSendFile_ = std::move(cb); }

void TrayIcon::notify(const std::string& title, const std::string& text) {
    @autoreleasepool {
        NSString* t = [NSString stringWithUTF8String:title.c_str()];
        NSString* b = [NSString stringWithUTF8String:text.c_str()];
        if (!t) t = @"";
        if (!b) b = @"";

        // AppKit 对象只能在**主线程**碰（issue#47 的根因就是跨线程 AppKit）：
        //   · 已在主线程（泵的分发路径）→ 直接贴 tooltip / 发通知；
        //   · 面板线程等非主线程 → 入队，由 run() 的泵每一拍在主线程上代发。
        if ([NSThread isMainThread]) {
            deliverNotification(t, b);
        } else {
            std::lock_guard<std::mutex> lk(g_notifyMu);
            g_pendingNotifications.emplace_back(t, b);
        }
        APX_LOGI("托盘通知：{} — {}", title.c_str(), text.c_str());
    }
}

void TrayIcon::setBadge(bool disconnected) {
    // 只置原子量；视觉由 run() 泵每拍在主线程统一上色（同 notify 的队列模式）。
    g_badgeOn.store(disconnected);
}

TrayIcon::TrayStatus TrayIcon::status() const {
    // 跨线程只读指针与原子量（AppKit 对象一个都不碰），面板线程可随时调。
    TrayIcon::TrayStatus t;
    t.created = (g_statusItem != nil);
    t.active = t.created && !g_shared.stopped.load();
    t.reason = g_createFailReason;
    return t;
}

}  // namespace apxpc::tray
