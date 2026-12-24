# Hook 参考

适用目标进程：`com.miui.tsmclient`（小米智能卡 / TSM）、`com.android.nfc` / `com.google.android.nfc`  
API 框架：libxposed API 102

本文档列出 MiPayHCE 安装的全部 Hook 点。每个条目均包含五个要素：**目标类与方法**（含混淆名与参数签名）、**原方法作用**、**Hook 行为**、**影响范围**与**设计目的**。

## 跨进程架构

```text
MiPayHCE App (RemotePreferences / 封面文件)
  │
  ▼
com.miui.tsmclient
  ├── TsmCardStore + TsmSyntheticCardFactory
  ├── TsmOrphanCardCleaner (集合 Diff 对账与孤儿配置自动回收)
  ├── TsmCardManagerHook (CardInfoManager / CardInfo)
  ├── TsmDaemonHook (InternalDaemonService / NfcEventMonitorService) ── persistent=true ──┐
  ├── TsmQuickSwipeHook (SlideView / Preference / k7.n0 / DoubleClickActivity) ── persistent=false ──┤
  └── TsmActivationNotifier ◄──────────────────────────────────────────────────────────────────────┘
        │
        │ ACTION_SET_ACTIVE_HCE
        ▼
com.android.nfc / com.google.android.nfc
  ├── NfcTargetStateManager (双槽位: default / transient)
  ├── NfcRoutingController (HOST 路由 + Native NCI)
  ├── NfcServiceHook (NfcService / AidRoutingManager / HostEmulationManager)
  │     │
  │     ├── RF_ON (仅纯默认卡模式) ──► TsmDaemonHook / NfcEventMonitorService
  │     └── APDU
  ▼
HceApduForwarder ◄──► 目标 HostApduService
```

---

## `com.miui.tsmclient` Hook 详解

### 卡片管理与安全防线（`TsmCardManagerHook.kt`）

对应文件：`app/src/main/java/com/puhboo/mipayhce/xposed/tsm/hook/TsmCardManagerHook.kt`

#### 1. `CardInfoManager#hasCard()`
- **目标类与方法**：`com.miui.tsmclient.entity.CardInfoManager#hasCard()`
- **原方法作用**：判断当前设备本地是否已开通并存在至少一张实体/eSE 卡片。
- **Hook 行为**：当 `cardStore.getEnabledCards()` 或 `cardStore.getEnabledEnhancedServices()` 非空时直接返回 `true`；否则调用 `chain.proceed()` 走原逻辑。
- **影响范围**：所有依赖“是否已开卡”进行入口显隐或流程判断的小米智能卡逻辑。
- **设计目的**：确保在没有任何实体 eSE 卡的设备上，MiPay 仍允许进入双击刷卡与相关卡片功能。

#### 2. `CardInfoManager#getAll(CacheLauncher)`
- **目标类与方法**：`com.miui.tsmclient.entity.CardInfoManager#getAll(com.miui.tsmclient.entity.CardInfoManager$CacheLauncher)`
- **原方法作用**：返回当前缓存的卡片列表副本（内部数据来源为 `mList`），供 UI 页面、设置页、智能选卡与守护服务读取。
- **Hook 行为**：先放行原方法获取返回列表；随后从 `mContext` 读取上下文，执行 `reloadCards()`、`reloadEnhancedServices()`、`refreshEnhancedCards(ctx)`，并调用 `orphanCleaner.attachContext(ctx, classLoader, triggerReconcile = ctx != null)` 触发异步对账 GC。在原返回列表的副本 `merged` 末尾按 `mAid` 去重追加虚拟 `MifareCardInfo`（**不修改原始 `mList`**）。若无启用卡片则直接返回原列表。
- **影响范围**：默认卡设置页、智能选卡页、地理围栏选卡、自定义时间段选卡以及双击刷卡页等所有通过 `getAll` 读取卡表的入口。
- **设计目的**：以单点只读注入覆盖全部 MiPay 卡片场景，同时在每次刷卡表时保持远程配置同步并触发孤儿配置对账清理。

#### 3. `CardInfo#getAids()`
- **目标类与方法**：`com.miui.tsmclient.entity.CardInfo#getAids()`
- **原方法作用**：返回卡片对应的 AID 列表，供小米智能选卡引擎等模块进行特征匹配。
- **Hook 行为**：读取 `this.mAid`；若非合成 AID（不以 `MIPAY_HCE:` 开头）则放行原方法。若为合成 AID，从 `cardStore.getRealAidsForSyntheticAid(mAid)` 读取真实 AID，逐项执行 `trim().uppercase().trimEnd('*', '#')`、过滤空串并去重；列表非空时返回新 `ArrayList`，否则回退返回 `[mAid]`。
- **影响范围**：小米智能选卡引擎 `i5.h#matchAid()` 等依赖 `getAids()` 读取卡 AID 的逻辑。
- **设计目的**：将对内用作主键的合成 AID 映射回 HCE 服务真实声明的 AID，使小米智能选卡能够按读卡器下发的 AID 特征命中对应的 HCE 虚拟卡。

#### 4. `CardInfoManager$Editor#put(CardInfo)` / `put(List)`
- **目标类与方法**：`com.miui.tsmclient.entity.CardInfoManager$Editor#put(CardInfo)` 及 `put(List)`
- **原方法作用**：通过编辑器对象将单张或批量 `CardInfo` 写入 `CardInfoManager` 的内存缓存（`mList`）并持久化到本地数据库。
- **Hook 行为**：
  - `put(CardInfo)`：若参数 `mAid` 为合成 AID，跳过 `chain.proceed()` 并直接返回 `this`。
  - `put(List)`：过滤掉 `mAid` 为合成 AID 的元素；若全部为原卡则原样放行；若过滤后为空则跳过 `chain.proceed()` 并返回 `this`；否则用过滤后的列表继续调用 `chain.proceed()`。
- **影响范围**：所有经过 `Editor` 的卡片缓存写入和落盘路径（包括 `convert()` 等卡片转换流程）。
- **设计目的**：作为**写保护防线一**，阻止虚拟 HCE 卡混入 `mList` 或被持久化到小米本地卡片数据库。

#### 5. `CardInfoManager#put(CardInfo)` / `put(List)`
- **目标类与方法**：`com.miui.tsmclient.entity.CardInfoManager#put(CardInfo)` 及 `put(List)`
- **原方法作用**：直接在 `CardInfoManager` 上写入单张或批量 `CardInfo`。
- **Hook 行为**：过滤逻辑与 `Editor#put` 一致；命中单个合成 AID 或过滤后列表为空时跳过 `chain.proceed()` 并直接返回 `null`。
- **影响范围**：不经过 `Editor`、直接调用 `CardInfoManager.put` 的写入路径。
- **设计目的**：作为**写保护防线一的双保险**，确保所有本地写入口均无法污染真实卡片数据。

#### 6. `CardInfoManager` 写 / 云端 / eSE 操作族
- **目标类与方法**：`com.miui.tsmclient.entity.CardInfoManager` 下的以下方法（若当前版本存在）：
  - `updateCards(CardInfo, Bundle)`
  - `updateCards(CardInfo)`
  - `update(CardInfo, Bundle)`
  - `deleteCard(CardInfo, Bundle)`
  - `processCard(CardInfo)`
  - `issue(CardInfo, Bundle)`
  - `transferOut(CardInfo, Bundle)`
  - `returnCard(CardInfo, Bundle)`
- **原方法作用**：对指定卡片执行本地更新、删卡、开卡、移出、退卡或向 eSE `IScTerminal` 与小米云端发起同步请求。
- **Hook 行为**：检查首个参数（`CardInfo`）的 `mAid` 是否为合成 AID；命中时记录日志，跳过 `chain.proceed()` 并返回反射构造的 `com.miui.tsmclient.model.h(-2, emptyArray)`（不支持响应）。真实 eSE 卡片完全放行。
- **影响范围**：所有针对单张卡片触发的云端接口、eSE 终端通信与卡片生命周期操作。
- **设计目的**：作为**安全防线二**，彻底阻断虚拟卡误触 eSE 硬件或小米云端同步/删除接口，避免影响真实交通卡、门禁卡与云端数据。

#### 虚拟卡构造说明（`TsmSyntheticCardFactory.kt`）

`app/src/main/java/com/puhboo/mipayhce/xposed/tsm/store/TsmSyntheticCardFactory.kt` 构造 `MifareCardInfo` 时设置关键字段：`mCardType = "MIFARE_ENTRANCE"`、`mCardGroupId = 3`、`mMifareCardType = 7`（`CARD_TYPE_ONLINE_CPU`，满足 `isMiFareCard() == true` 且 `isM1Card() == false`，同时避开 `convert()` 中的车钥匙转换）、`mApplyStatus = "ISSUED"`、`mHasIssue = true`、`mTechType = 7`、`mCardArt = syntheticAid`，并将 `isSupportBackup`、`isBackedUp`、`isDeletable`、`isSupportDownload`、`isSupportQueryTransRecord`、`isSupportRecharge`、`isCustomizable`、`mIsSupportPersonalArt` 全部置为 `false`。

---

### 后台守护与 `RF_ON` 联动（`TsmDaemonHook.kt`）

对应文件：`app/src/main/java/com/puhboo/mipayhce/xposed/tsm/hook/TsmDaemonHook.kt`

#### 7. `InternalDaemonService$b#e4(CardInfo, long, boolean)`
- **目标类与方法**：`com.miui.tsmclient.service.InternalDaemonService$b#e4(CardInfo, long, boolean)`（私有 `activateCard`）
- **原方法作用**：守护进程内部的实际切卡实现，负责调用 eSE 激活接口并记录当前激活卡片。
- **Hook 行为**：
  - 若目标 `CardInfo.mAid` 为合成 AID：跳过 `chain.proceed()`，重新加载卡片与扩展服务缓存，调用 `notifier.activateBySyntheticAid(..., persistent = true)` 常驻激活 HCE 路由；激活成功后写入 `lastActivatedAidInA3` 并调用 `ActivateRecord.h(aid, "MIFARE_ENTRANCE", timeMs)` 持久化当前激活记录，返回激活结果 `Boolean`。
  - 若为真实 eSE 卡：先调用 `notifier.deactivateDefault(ctx)` 释放常驻 HCE 槽位，再放行原方法激活 eSE。
- **影响范围**：默认卡切换、自定义时间段切卡、地理围栏切卡以及 `A3` 初始化过程中发起的切卡逻辑。
- **设计目的**：作为**守护层防线三**，把系统级常驻切卡请求拦截并转为常驻 HCE 路由，避免合成 AID 下发到 eSE。

#### 8. `InternalDaemonService$b#h3(Intent)`
- **目标类与方法**：`com.miui.tsmclient.service.InternalDaemonService$b#h3(Intent)`（AIDL `CARD_ACTIVATE`）
- **原方法作用**：接收外部通过 AIDL 发起的 `CARD_ACTIVATE` Intent 请求并执行卡片激活。
- **Hook 行为**：从 `intent.extras` 中按 `cardInfoClass.classLoader` 解析 `card_info`（`Parcelable`）及 `extra_time`。若为合成 AID：先读取当前 `ActivateRecord.d()`；若上一张是真实 eSE 卡，先调用 `k4(ctx, false)` 停用旧 eSE 卡，再调用 `activateSyntheticCard(..., time)` 常驻激活 HCE 并更新 `ActivateRecord`。若为真实 eSE 卡：先调用 `notifier.deactivateDefault(ctx)`，再放行原方法。
- **影响范围**：通过 AIDL `CARD_ACTIVATE` 触发的跨组件切卡路径。
- **设计目的**：确保外部激活请求与默认卡切换同样遵守“先停旧 eSE、再常驻 HCE”或“先清常驻 HCE、再切 eSE”的互斥规则。

#### 9. `InternalDaemonService$b#A3(Intent)`
- **目标类与方法**：`com.miui.tsmclient.service.InternalDaemonService$b#A3(Intent)`（AIDL `INIT_SE_CARDS`）
- **原方法作用**：在默认卡变更、NFC 开关切换、设备重启或围栏刷新时初始化/重新同步 eSE 与当前激活卡。
- **Hook 行为**：调用前清空 `ThreadLocal` `lastActivatedAidInA3`；放行原方法后：
  1. 调用 `orphanCleaner.attachContext(ctx, classLoader, triggerReconcile = true)` 触发孤儿配置对账 GC。
  2. 读取 `ActivateRecord.d()`：若为合成 AID 且本次 `A3` 执行期间 `e4` 未刚刚激活同一 AID，则调用 `activateSyntheticCard(..., System.currentTimeMillis())` 重新广播常驻 HCE；否则调用 `notifier.deactivateDefault(ctx)`。
  3. 在 `finally` 中清理 `lastActivatedAidInA3`。
- **影响范围**：NFC 重启、系统开机、默认卡变更和围栏触发后的守护进程与 `com.android.nfc` 路由同步状态。
- **设计目的**：解决 NFC 开关切换或重启后，小米在 `ActivateRecord` 已匹配时跳过调用 `e4` 导致 `com.android.nfc` 丢失默认 HCE 路由的问题，同时避免同一次 `A3` 内重复广播。

#### 10. `InternalDaemonService$b#k4(Context, boolean)`
- **目标类与方法**：`com.miui.tsmclient.service.InternalDaemonService$b#k4(Context, boolean)`（停用当前卡）
- **原方法作用**：停用当前处于激活状态的 eSE 卡片并清理相关状态。
- **Hook 行为**：读取 `ActivateRecord.d()`；若当前激活的是合成 AID，调用 `notifier.deactivateDefault(ctx)` 释放常驻 HCE 槽位、调用 `ActivateRecord.c()` 清空激活记录，并跳过原方法直接返回 `true`。否则放行原方法。
- **影响范围**：所有请求停用当前激活卡片的路径（含切换至合成卡前主动停用旧卡的流程）。
- **设计目的**：防止停用合成 HCE 卡时误调 eSE 停用接口，并保证常驻路由与 `ActivateRecord` 一致清空。

#### 11. `InternalDaemonService$b#j4(Context, String)`
- **目标类与方法**：`com.miui.tsmclient.service.InternalDaemonService$b#j4(Context, String)`（按 AID 停用）
- **原方法作用**：根据指定 AID 停用对应的 eSE 卡片。
- **Hook 行为**：若第二个参数 `aid` 为合成 AID，调用 `notifier.deactivateDefault(ctx)`；若 `ActivateRecord.d()` 恰好等于该 `aid` 则一并调用 `ActivateRecord.c()` 清空记录；跳过原方法返回 `true`。否则放行原方法。
- **影响范围**：按 AID 精准停用卡片的守护进程请求。
- **设计目的**：阻断按合成 AID 发起的 eSE 停用调用，并同步释放对应的常驻 HCE 状态。

#### 12. `NfcEventMonitorService#q()`
- **目标类与方法**：`com.miui.tsmclient.service.NfcEventMonitorService#q()`
- **原方法作用**：判断当前设备是否存在可用于响应 NFC 射频事件（如 `RF_ON`）的卡片。
- **Hook 行为**：当 `cardStore.getEnabledCards()` 或 `cardStore.getEnabledEnhancedServices()` 非空时直接返回 `true`；否则放行原方法。
- **影响范围**：`com.miui.nfc.action.RF_ON` 广播/服务启动后的弹窗与灵动岛/Simple Swipe 通知响应流程。
- **设计目的**：让没有任何实体 eSE 卡的设备在默认 HCE 卡贴卡触发 `RF_ON` 时，也能正常拉起小米原生刷卡页面或灵动岛通知。

> 字段解析说明：`InternalDaemonService$b` 中持有 `Context` 的 `WeakReference` 字段在反编译输出中被 JADX 重命名为 `f12145a`，真机上为混淆名 `a`。`TsmDaemonHook.getBinderContext()` 按 `a` → `f12145a` → 首个可赋值给 `WeakReference` 的声明字段顺序动态解析。

---

### 刷卡界面、设置页图标与指纹门控（`TsmQuickSwipeHook.kt`）

对应文件：`app/src/main/java/com/puhboo/mipayhce/xposed/tsm/hook/TsmQuickSwipeHook.kt`

#### 13. `SlideView#*(CardInfo)`
- **目标类与方法**：`com.miui.tsmclient.ui.widget.SlideView` 中唯一接收单个 `com.miui.tsmclient.entity.CardInfo` 参数的方法
- **原方法作用**：根据 `CardInfo` 绑定并渲染双击刷卡选卡页中的卡面视图（卡图、卡号、Logo、文字等）。
- **Hook 行为**：读取 `cardInfo.mAid`；若在 `cardStore.findCardByAid(aid)` 或 `findEnhancedCardByAid(aid)` 中命中，则分别调用 `renderer.renderInjectedSlideView(...)` 或 `renderer.renderEnhancedSlideView(...)` 渲染自定义卡面，并跳过原方法返回 `null`。否则放行原方法。
- **影响范围**：双击电源键唤起的刷卡选卡界面（`DoubleClickActivity`）中每张注入卡片的视觉展示。
- **设计目的**：用本地自定义卡面替换小米原生渲染，避免把合成 AID 当作线上资源或渲染无关的实体卡装饰元素。

#### 14. `ServerIconRadioButtonPreference#f1(String, int)`
- **目标类与方法**：`com.miui.tsmclient.ui.widget.ServerIconRadioButtonPreference#f1(String, int)`
- **原方法作用**：在单选列表偏好项中按传入的标识（通常为卡面 URL 或 AID）异步加载卡片缩略图标。
- **Hook 行为**：若参数 0 不是合成 AID 则放行原方法。命中合成 AID 时，通过 `n()` / `getContext()` 取上下文，调用 `renderer.createSettingsIconDrawable(ctx, aid, cardStore)` 生成圆角缩略图，并通过 `C0(Drawable)`（回退 `setIcon(Drawable)`）设置图标后返回 `null`；若取图或反射失败则回退放行原方法。
- **影响范围**：“默认卡”设置页面中的注入 HCE 卡片列表图标。
- **设计目的**：在默认卡设置页正常展示自定义卡面缩略图，替代会失败的线上 URL 拉取。

#### 15. `ExtendTextPreference#f1(String, int)`
- **目标类与方法**：`com.miui.tsmclient.ui.widget.ExtendTextPreference#f1(String, int)`
- **原方法作用**：在带扩展文案的列表偏好项中加载卡片缩略图标。
- **Hook 行为**：与 `ServerIconRadioButtonPreference#f1` 完全一致：命中合成 AID 时生成自定义圆角缩略图并通过 `C0(Drawable)` / `setIcon(Drawable)` 设置，跳过原加载逻辑。
- **影响范围**：“智能选卡”等相关设置页面中的注入 HCE 卡片列表图标。
- **设计目的**：保证智能选卡设置页也能准确显示每张 HCE 卡片的自定义封面。

#### 16. `com.miui.tsmclient.util.f3#c(Context, String, f3$c)`
- **目标类与方法**：`com.miui.tsmclient.util.f3#c(Context, String, com.miui.tsmclient.util.f3$c)`（`SimpleCardSwipingNotificationUtils`）
- **原方法作用**：通过 Glide 拉取卡面 URL 生成 `Icon`，再通过回调 `f3$c#c(Icon)` 提供给 Simple Swipe / 灵动岛通知展示。
- **Hook 行为**：若参数 1（`aid` / `mCardArt`）为合成 AID 且 `ctx`、`callback` 非空：若本地缓存未命中则先执行 `reloadCards()`、`reloadEnhancedServices()` 与 `refreshEnhancedCards(ctx)`；随后调用 `renderer.createNotificationIcon(ctx, aid, cardStore)` 生成圆角卡面 `Icon`，反射调用 `f3$c#c(Icon)` 送回图标并跳过原方法返回 `null`。失败或非合成 AID 时放行原方法。
- **影响范围**：Simple Swipe（解锁时贴卡不弹全屏界面）与灵动岛/刷卡通知中的卡面图标。
- **设计目的**：解决 Simple Swipe 通知中因 Glide 无法加载 `syntheticAid` 而退回默认占位图的问题。

#### 17. `com.miui.tsmclient.util.f3#n(Context, CardInfo)`
- **目标类与方法**：`com.miui.tsmclient.util.f3#n(Context, com.miui.tsmclient.entity.CardInfo)`
- **原方法作用**：预加载指定 `CardInfo` 对应的通知卡面资源（底层走 Glide 请求 `mCardArt` URL）。
- **Hook 行为**：读取第二个参数 `CardInfo` 的 `mAid`；若为合成 AID 则直接跳过 `chain.proceed()` 返回 `null`。否则放行原方法。
- **影响范围**：通知工具类在后台预缓存卡面图标的流程。
- **设计目的**：避免预加载流程把合成 AID 当作网络 URL 发起无意义的 Glide 请求与错误日志。

#### 18. `k7.n0#E7()`
- **目标类与方法**：`k7.n0#E7()`（`SwitchCardFragment`）
- **原方法作用**：判断当前选卡界面中选中的卡片在锁屏/未解锁使用时是否要求先通过指纹验证。
- **Hook 行为**：从当前 Fragment 的字段 `H0` 取出 `stackItem`，再调用其 `a()` 方法（回退读取字段 `f14164a`）取得 `CardInfo`。若 `mAid` 命中标准或增强 HCE 卡，分别调用 `cardStore.shouldRequireFingerprint(...)` 或 `shouldRequireFingerprintForEnhanced(...)` 计算 `needFp`，并同步写入 `mIsSecure = needFp` 与 `mFingerAuthFlag = if (needFp) 0 else 1`，最后直接返回 `needFp`。非注入卡放行原方法。
- **影响范围**：双击刷卡页面的指纹验证提示与门控判定，以及依赖 `MifareCardInfo.isSecure()`（判断 `mFingerAuthFlag != 1`）的后续逻辑。
- **设计目的**：完整复用小米原生锁屏指纹验证 UI 与流程，同时保持 `mIsSecure` 与 `mFingerAuthFlag` 字段语义一致。

#### 19. `k7.n0#Z6(CardInfo)`
- **目标类与方法**：`k7.n0#Z6(com.miui.tsmclient.entity.CardInfo)`（找不到时回退匹配唯一的 `private void *(CardInfo)` 方法）
- **原方法作用**：在双击刷卡选卡页内执行选中卡片的临时激活逻辑。
- **Hook 行为**：读取 `cardInfo.mAid` 与 Fragment `Context`。若命中标准 HCE 卡则调用 `notifier.activateStandardCard(...)`，命中增强 HCE 卡则调用 `notifier.activateEnhancedCard(...)`（二者均发送 `persistent = false` 临时激活广播并 post `ContactLessPayEvent.ENABLE_PAY`），跳过原方法返回 `null`。若非合成卡，先调用 `notifier.deactivate(context)` 清除临时槽位再放行原方法。
- **影响范围**：双击刷卡页面内切换 HCE 卡或切换回真实 eSE 卡时的临时 NFC 路由状态。
- **设计目的**：接管选卡页内的临时切卡，在不覆盖用户“默认卡”配置的前提下临时劫持路由至所选 HCE 服务。

#### 20. `CardStackAdapter#onCardsPoppedUp()`
- **目标类与方法**：`com.miui.tsmclient.ui.quick.CardStackAdapter#onCardsPoppedUp()`
- **原方法作用**：卡包列表在双击刷卡页展开/弹出时触发的回调。
- **Hook 行为**：读取 `this.mContext` 并调用 `notifier.deactivate(ctx)`（`persistent = false`），随后放行原方法。
- **影响范围**：用户在选卡界面展开卡堆时 `com.android.nfc` 内的临时槽位（`transientTarget`）。
- **设计目的**：在不再单卡选中时及时释放临时劫持（若存在常驻默认 HCE 卡则自动回退，否则恢复 eSE）。

#### 21. `DoubleClickActivity#onPause()` / `onDestroy()`
- **目标类与方法**：`com.miui.tsmclient.ui.quick.DoubleClickActivity#onPause()` 及 `onDestroy()`
- **原方法作用**：双击刷卡 Activity 失焦暂停或销毁时的生命周期回调。
- **Hook 行为**：调用 `notifier.deactivate(this)`（`persistent = false`），随后放行原方法。
- **影响范围**：退出双击刷卡页后 `com.android.nfc` 的临时槽位状态。
- **设计目的**：防止双击选卡页面的临时 HCE 劫持在退出后残留，确保临时会话结束即回退至默认 HCE 卡或 eSE。

---

## `com.android.nfc` / `com.google.android.nfc` Hook 详解

对应文件：`app/src/main/java/com/puhboo/mipayhce/xposed/nfc/NfcServiceHook.kt`

> **系统默认钱包联动**：NFC 侧的全部路由劫持、`RF_ON` 联动、APDU 转发与自定义 UID/ATS 仅在系统真实默认钱包为**小米钱包**（`ROUTE_ID_SMX = 1`）时生效；切换到 **HCE 钱包**（`0`）或其他非小米钱包时，模块自动暂停接管并复位自定义 UID/ATS，完全恢复为 Android 原生行为。

#### 22. `NfcService` 所有构造函数
- **目标类与方法**：`com.android.nfc.NfcService` 的全部声明构造函数
- **原方法作用**：初始化系统 NFC 服务实例、底层 `DeviceHost` 与内部上下文。
- **Hook 行为**：先放行原构造函数，随后缓存 `nfcServiceInstance` 与 `nfcContext`（从构造参数或 `mContext` 字段获取），并按 `RECEIVER_EXPORTED`（API 33+）幂等注册 `ACTION_SET_ACTIVE_HCE` 广播接收器；在安装 Hook 时同步解析 `sendData`、`isNfcEnabled`、`getNciVersion`、`computeRoutingParameters`、`commitRouting`、`applyRouting_ext` 方法句柄。
- **影响范围**：整个 `com.android.nfc` / `com.google.android.nfc` 进程内的控制入口与状态广播接收。
- **设计目的**：为 TSM 跨进程广播建立控制通道，并拿到后续执行路由提交、启停 discovery 及回传 APDU 响应所需的反射句柄。

#### 23. `NfcService#getDefaultSeSetting()`
- **目标类与方法**：`com.android.nfc.NfcService#getDefaultSeSetting()`
- **原方法作用**：返回当前默认安全单元 / 钱包路由目标（如 Host `0` 或 eSE `1`）。
- **Hook 行为**：当 `bypassDefaultSeSpoof.get() != true` 且 `stateManager.currentValidTarget() != null` 时直接返回 `ROUTE_HOST (0)`；否则放行原方法。
- **影响范围**：`NfcService` 内部所有查询默认 SE 路由的逻辑（不含被 `getSeRouting()` 旁路标记保护的外部查询）。
- **设计目的**：在激活 HCE 卡时将 NFC 服务内部的默认路由判定切向 Host（DH），防止流量被默认送给 eSE。

#### 24. `NfcService$*#getSeRouting()`
- **目标类与方法**：`com.android.nfc.NfcService` 任意内部类中的 `getSeRouting()`（如 AIDL Binder Stub 实现）
- **原方法作用**：向外部调用方（如小米钱包 `MiNfcAdapter.getSeRouting()`）返回系统当前的默认钱包/SE 路由设置。
- **Hook 行为**：在调用原方法前将 `ThreadLocal<Boolean>` `bypassDefaultSeSpoof` 置为 `true`，在 `finally` 中 `remove()`，原样返回原方法结果。
- **影响范围**：仅限当前线程调用 `getSeRouting()` 期间对 `getDefaultSeSetting()` 的重入读取。
- **设计目的**：修复默认 HCE 卡激活时 `DoubleClickActivity` 误读到 `0` 而弹出“请先将小米钱包设为默认钱包”提示的问题，让外部看到真实的默认钱包设置。

#### 24b. `NfcService$*#setSeRouting(int)`
- **目标类与方法**：`com.android.nfc.NfcService` 任意内部类中的 `setSeRouting(int)`（`MiNfcAdapterService` AIDL 实现）
- **原方法作用**：在系统设置中切换默认钱包（`0 = HCE 钱包`、`1 = 小米钱包/eSE`、`2 = SIM`），写入 `PREF_SET_DEFAULT_ROUTE_ID` 并清空重算/提交 NFCC 路由表。
- **Hook 行为**：调用原方法期间临时将 `walletSwitchBypass` 置为 `true`，确保系统自身的 `setDefaultWallet`、`onNfcEnabled`、`computeRoutingParameters`、`commitRouting` 完全按原生流程执行；在 `finally` 复位后读取真实默认钱包值并调用 `stateManager.onSystemWalletChanged(nowMiWallet)`。切离小米钱包时清空临时槽位与延迟任务、解绑转发器并调用 `resetNativeUidAndAtsIfNeeded()` 复位 UID/ATS；切回小米钱包且无临时目标时自动重新激活已缓存的 `defaultTarget`。
- **影响范围**：系统设置切换默认钱包后的全局 NFC 路由、Discovery、`RF_ON` 弹窗、APDU 转发与自定义 UID/ATS 状态。
- **设计目的**：确保用户选择“使用 HCE 钱包”时 100% 恢复 Android 原生刷卡体验（不再弹 MiPay、不残留自定义 UID/ATS），切回“使用小米钱包”时无缝恢复接管。

#### 25. `NfcService#GetDefaultRouteEntry()`
- **目标类与方法**：`com.android.nfc.NfcService#GetDefaultRouteEntry()`
- **原方法作用**：返回写入 NFCC 路由表的默认路由条目（高字节为路由目标，低字节为电源状态位掩码）。
- **Hook 行为**：存在有效 HCE 目标时直接返回 `HOST_DEFAULT_ROUTE_ENTRY`（`0x0039`，即 `ROUTE_HOST = 0`、`POWER_STATE_HOST_ALL = 0x39`）；否则放行原方法。
- **影响范围**：NFCC 默认路由下发与路由表构建。
- **设计目的**：把默认路由指向 Host，并通过 `0x39`（`0x01 | 0x08 | 0x10 | 0x20`）覆盖亮屏解锁、息屏解锁、亮屏锁屏与息屏锁屏四种电源状态。

#### 26. `NfcService#getConfiguredDefaultRouteEntry()`
- **目标类与方法**：`com.android.nfc.NfcService#getConfiguredDefaultRouteEntry()`
- **原方法作用**：读取系统配置中的默认路由条目，供 `computeAndSetRoutingParameters()` 等流程使用。
- **Hook 行为**：存在有效 HCE 目标时同样返回 `HOST_DEFAULT_ROUTE_ENTRY (0x0039)`；否则放行原方法。
- **影响范围**：路由参数重算流程中的默认路由值来源。
- **设计目的**：与 `GetDefaultRouteEntry()` 保持一致，防止路由参数计算阶段把默认路由写回 eSE。

#### 27. `NfcService#computeAndSetRoutingParameters()`
- **目标类与方法**：`com.android.nfc.NfcService#computeAndSetRoutingParameters()`
- **原方法作用**：计算并向 `mDeviceHost` 写入协议路由与技术路由条目。
- **Hook 行为**：存在有效 HCE 目标时跳过原方法，改为调用 `routingController.applyHostProtocolAndTechRouting(this)`：通过 `mDeviceHost.setRoutingEntry(...)` 将 Protocol ISO-DEP（`2, 1`）与 Tech A/B/F（`1, 7`）路由到 `HOST (0)` 且电源位设为 `0x39`（若 `getNciVersion() == 16` 即 NCI 1.0，同时设置 `(2, 32, 0, 0x39)` 与 `(2, 4, 0, 1)`）。无目标时放行原方法。
- **影响范围**：NFCC 中 ISO-DEP 协议和 Tech A/B/F 的硬件级路由归属。
- **设计目的**：确保射频场激活后通信链路直接落到 Host（DH）而非被 eSE 接管。

#### 28. `NfcService#computeDiscoveryParameters(int)`
- **目标类与方法**：`com.android.nfc.NfcService#computeDiscoveryParameters(int)`
- **原方法作用**：根据传入的 `screenState` 计算 NFCC 的 discovery 参数对象（决定是否开启轮询、监听和 Host 路由）。
- **Hook 行为**：先放行原方法得到结果对象；当 `screenState >= 2`、存在有效 HCE 目标且 `mReaderModeParams == null`（非 ReaderMode）时，强制将结果对象的 `mEnableHostRouting` 字段设为 `true`。
- **影响范围**：锁屏/息屏状态（`screenState >= 2`）下的 NFCC discovery 配置。
- **设计目的**：解决默认 HCE 卡在锁屏/息屏下刷卡时虽能唤醒界面并匹配 UID，却因 `mEnableHostRouting` 为 `false` 导致 APDU 无法转发至 Host 的问题。

#### 29. `AidRoutingManager#configureRouting(HashMap, boolean)`
- **目标类与方法**：`com.android.nfc.cardemulation.AidRoutingManager#configureRouting(java.util.HashMap, boolean)`
- **原方法作用**：接收待下发的 AID 路由表与 `force` 标志，将其同步到 NFCC。
- **Hook 行为**：存在有效 HCE 目标时构造新 `modifiedMap`：
  1. 仅保留原表中 `isOnHost == true` 的条目，并强制修改为 `route = 0`、`power = 0x39`。
  2. 为目标 HCE 服务的每一个真实 AID 新建 `AidEntry`（`isOnHost = true`、`offHostSE = null`、`route = 0`、`power = 0x39`），按后缀 `*` / `#` 分别标注 `AID_INFO_PREFIX (0x10)`、`AID_INFO_SUBSET (0x20)` 或 `AID_INFO_EXACT (0x00)` 后写入 `modifiedMap`。
  3. 透传原始 `force` 参数调用 `chain.proceed(arrayOf(modifiedMap, force))`，避免把后台 `updateRoutingLocked(false)` 强行变成 `force = true` 从而误触发 `commitRouting()` 掐断正在进行的 RF 会话。无目标时放行原方法。
- **影响范围**：NFCC 的 AID 硬件路由表及多应用 AID 仲裁结果。
- **设计目的**：过滤掉会抢占请求的 off-host（eSE）AID 路由，并强制将目标 HCE 服务的真实 AID 路由到 Host 且支持全电源状态。

#### 30. `HostEmulationManager#onHostEmulationActivated()`
- **目标类与方法**：`com.android.nfc.cardemulation.HostEmulationManager#onHostEmulationActivated()`
- **原方法作用**：当读卡器选中 Host 路由并建立卡模拟会话时由系统回调。
- **Hook 行为**：若存在有效 HCE 目标：置 `sessionIntercepted = true`，调用 `ensureForwarder(target).prepareBind()` 预绑定目标 `HostApduService`；若当前处于纯默认卡模式（`defaultTarget != null && transientTarget == null`），带 2 秒防抖向 `com.miui.tsmclient` 发送 `com.miui.nfc.action.RF_ON`（附带 `event_source = "key_rf_on"`）的 `startService` Intent。无目标时复位 `sessionIntercepted = false`。最后放行原方法。
- **影响范围**：APDU 会话初始化时机、目标 `HostApduService` 的绑定预热，以及选卡页外刷卡时小米钱包前台/灵动岛的拉起。
- **设计目的**：提前完成跨用户服务绑定以降低首条 APDU 延迟，并在默认卡贴卡时复用小米原生的 `RF_ON` 联动体验。

#### 31. `HostEmulationManager#onHostEmulationData(byte[])`
- **目标类与方法**：`com.android.nfc.cardemulation.HostEmulationManager#onHostEmulationData(byte[])`
- **原方法作用**：在 Host 卡模拟会话中接收读卡器下发的每条 APDU 指令并分发给系统默认/选定的 HCE 服务。
- **Hook 行为**：存在有效 HCE 目标且 `apdu` 非空时：置 `sessionIntercepted = true`，调用 `ensureForwarder(target).forwardApdu(apdu)` 将指令转发至目标 `HostApduService`（响应通过 `NfcService.sendData(byte[])` 回传 NFCC），并跳过原方法返回 `null`。无目标时放行原方法。
- **影响范围**：激活期间所有到达 Host 的读卡器 APDU 流量。
- **设计目的**：绕过 Android 系统原生 `AidCache` 的服务选择限制，把 APDU 精准转发给 MiPay 中当前选中的目标 HCE 服务。

#### 32. `HostEmulationManager#onHostEmulationDeactivated()`
- **目标类与方法**：`com.android.nfc.cardemulation.HostEmulationManager#onHostEmulationDeactivated()`
- **原方法作用**：在射频场断开或读卡器切换协议结束当前 Host 卡模拟会话时回调。
- **Hook 行为**：若 `sessionIntercepted == true`，调用 `forwarder?.onDeactivated()`（向目标服务发送 `MSG_DEACTIVATED` / `DEACTIVATION_LINK_LOSS`）并将 `sessionIntercepted` 复位为 `false`，随后放行原方法。
- **影响范围**：目标 `HostApduService` 的会话结束通知与内部状态复位。
- **设计目的**：保持被代理的 `HostApduService` 生命周期与原生直连 HCE 完全一致。

---

## 孤儿配置自动回收（`TsmOrphanCardCleaner`）

对应文件：`app/src/main/java/com/puhboo/mipayhce/xposed/tsm/store/TsmOrphanCardCleaner.kt`

`TsmOrphanCardCleaner` 不是独立的 Hook 类，而是由 `TsmCardStore`（配置变更回调 `onCardsChanged`）、`TsmCardManagerHook#getAll` 与 `TsmDaemonHook#A3` 共同驱动的后台单线程（`MiPayHCE-GC`）对账器，带 500ms 防抖。对账时通过集合 Diff 区分“已删除”与“已停用或已删除”两类合成 AID（增强服务仅在当前会话 `get_cards` 确认成功后才清理缺失的子卡）：

- **地理围栏清理**：读取 `com.miui.tsmclient.geofence.b#k(Context)` 中的围栏 Map，对已删除合成 AID 调用 `com.miui.tsmclient.geofence.g#p().i(aid)` 移除对应围栏。
- **自定义时间段清理**：读取 `RfCardsCustomTimeManager#getInstance(Context).getCustomTimeCards()`，对已删除合成 AID 调用 `delete(aid)`。
- **默认卡与快捷选卡清理**：通过 `com.miui.tsmclient.util.r2` 检查默认射频卡（`h`/`v`）与智能快捷卡（`j`/`t`，键名 `key_rf_intelligent_quick_card_aid`），命中已停用或已删除合成 AID 时清空偏好。
- **激活记录与路由释放**：检查 `InternalDaemonService$a#d()`，命中时调用 `c()` 清空并执行 `notifier.deactivateDefault(context)` 交还路由；以上任一状态发生变更时，最后调用 `DaemonService#i(Context)` 触发 `INIT_SE_CARDS` 重新同步。

---

## Native / NCI 底层参数控制

- **JNI 入口**：`com.puhboo.mipayhce.xposed.nfc.NciNativeBridge`。因为 `app/src/main/native/jni/nci_jni_bridge.cpp` 使用静态 JNI 符号名，该类固定保留在 `xposed.nfc` 包下。
- **符号解析**：`app/src/main/native/nci/nci_symbol_resolver.cpp` 通过 `dl_iterate_phdr` 遍历内存中 `PT_DYNAMIC` 的 `DT_GNU_HASH` / `DT_HASH`（要求 `st_shndx != SHN_UNDEF`）定位 `NFA_SetConfig`，兼容 `NQNfcNci-v1.apk` 内非零偏移 `mmap` 加载的 `.so`。
- **更新时机**：`NfcRoutingController.reapplyNfccRouting()` 在 `isActivate` 时先发送 `MSG_TECH_AUTO_RECOVERY (1001)`，完成 `commitRouting()` 后暂停 discovery（`applyRouting_ext(false)`），写入 NCI 参数，等待 30ms 再恢复 discovery（`applyRouting_ext(true)`）。

| 参数名 | NCI PMID | 用途与恢复策略 |
| :--- | :--- | :--- |
| `LA_NFCID1` | `0x33` | 自定义 4/7/10 字节 UID；使用默认 UID 或恢复 eSE 时显式传入 `len=0` 复位为随机 UID |
| `LI_A_RATS_TB1` | `0x58` | 自定义 ATS 的 TB1；恢复默认值 `0x41` |
| `LA_HIST_BY` | `0x59` | 自定义 ATS Historical Bytes（最多 15 字节）；恢复时清空 |
| `LI_A_RATS_TC1` | `0x5C` | 自定义 ATS 的 TC1；恢复默认值 `0x00` |

---

## 双槽位状态机

对应文件：`app/src/main/java/com/puhboo/mipayhce/xposed/nfc/state/NfcTargetStateManager.kt`

| 接收广播 | `transientTarget` 状态 | 行为 |
| :--- | :--- | :--- |
| `active=true, persistent=true` | 为空 | 更新 `defaultTarget`；若当前已劫持且路由配置与目标一致则跳过 NFCC 重置，否则应用常驻路由 |
| `active=true, persistent=true` | 非空 | 仅更新 `defaultTarget`，不打断当前双击选卡临时会话 |
| `active=false, persistent=true` | 为空 | 清空 `defaultTarget` 并恢复 eSE 路由 |
| `active=false, persistent=true` | 非空 | 仅清空 `defaultTarget`，保持当前临时会话 |
| `active=true, persistent=false` | 任意 | 更新 `transientTarget` 并重置 65s TTL；若与当前路由配置一致则跳过 NFCC 重置 |
| `active=false, persistent=false`（或 TTL 到期） | 任意 | 清空 `transientTarget`；若存在 `defaultTarget` 且配置不同则切回默认卡，配置相同则保持当前路由不重置；无 `defaultTarget` 时恢复 eSE |

---

## `xposed/` 目录结构

```text
app/src/main/java/com/puhboo/mipayhce/xposed/
├── MiPayHceModule.kt                  # libxposed 入口，按进程分派 TSM / NFC Hook
├── common/
│   └── ReflectUtils.kt                # 反射读写字段与 JSON 工具
├── nfc/
│   ├── NciNativeBridge.kt             # JNI 桥接（包名固定以匹配静态 JNI 符号）
│   ├── NfcServiceHook.kt              # NfcService / AidRoutingManager / HostEmulationManager Hook
│   ├── forward/
│   │   └── HceApduForwarder.kt        # 跨用户 bind 目标 HostApduService 并转发 APDU
│   ├── routing/
│   │   └── NfcRoutingController.kt    # Host 协议/技术路由、commitRouting、NCI UID/ATS 下发
│   └── state/
│       ├── ActiveHceTarget.kt         # 目标卡数据模型（含 persistent 与 TTL 判断）
│       └── NfcTargetStateManager.kt   # 双槽位状态机与同配置免重置判定
└── tsm/
    ├── TsmClientHook.kt               # TSM Hook 总装配入口
    ├── bridge/
    │   └── TsmActivationNotifier.kt   # ACTION_SET_ACTIVE_HCE 广播与 EventBus 通知
    ├── hook/
    │   ├── TsmCardManagerHook.kt      # CardInfoManager 只读注入、真实 AID 与写/云端拦截
    │   ├── TsmDaemonHook.kt           # InternalDaemonService 与 NfcEventMonitorService.q() Hook
    │   └── TsmQuickSwipeHook.kt       # SlideView、设置页图标、指纹门控与双击生命周期
    ├── render/
    │   └── TsmSlideViewRenderer.kt    # 封面缓存、SlideView 渲染与设置页缩略图标生成
    └── store/
        ├── TsmCardStore.kt            # 远程配置监听、标准/增强卡缓存与 AID 反查
        ├── TsmOrphanCardCleaner.kt    # 集合 Diff 对账与孤儿围栏/时间段/默认卡自动 GC
        └── TsmSyntheticCardFactory.kt # MifareCardInfo (CPU 门禁卡) 安全工厂
```
