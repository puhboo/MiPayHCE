# Hook reference

Target processes: `com.miui.tsmclient` (Xiaomi Smart cards / TSM), `com.android.nfc` / `com.google.android.nfc`  
Framework: libxposed API 102

This document lists every hook installed by MiPayHCE. Each entry documents five elements: **Target class & method** (including obfuscated names and parameter signatures), **Original purpose**, **Hook behavior**, **Impact**, and **Purpose**.

## Cross-process architecture

```text
MiPayHCE App (RemotePreferences / cover files)
  │
  ▼
com.miui.tsmclient
  ├── TsmCardStore + TsmSyntheticCardFactory
  ├── TsmOrphanCardCleaner (set-diff reconciliation and orphan config GC)
  ├── TsmCardManagerHook (CardInfoManager / CardInfo)
  ├── TsmDaemonHook (InternalDaemonService / NfcEventMonitorService) ── persistent=true ──┐
  ├── TsmQuickSwipeHook (SlideView / Preference / k7.n0 / DoubleClickActivity) ── persistent=false ──┤
  └── TsmActivationNotifier ◄──────────────────────────────────────────────────────────────────────┘
        │
        │ ACTION_SET_ACTIVE_HCE
        ▼
com.android.nfc / com.google.android.nfc
  ├── NfcTargetStateManager (dual slots: default / transient)
  ├── NfcRoutingController (HOST routing + Native NCI)
  ├── NfcServiceHook (NfcService / AidRoutingManager / HostEmulationManager)
  │     │
  │     ├── RF_ON (default-only mode) ──► TsmDaemonHook / NfcEventMonitorService
  │     └── APDU
  ▼
HceApduForwarder ◄──► Target HostApduService
```

---

## `com.miui.tsmclient` hooks

### Card management and safety barriers (`TsmCardManagerHook.kt`)

Source: `app/src/main/java/com/puhboo/mipayhce/xposed/tsm/hook/TsmCardManagerHook.kt`

#### 1. `CardInfoManager#hasCard()`
- **Target class & method**: `com.miui.tsmclient.entity.CardInfoManager#hasCard()`
- **Original purpose**: Reports whether the device has at least one issued physical/eSE card locally.
- **Hook behavior**: Returns `true` immediately when `cardStore.getEnabledCards()` or `cardStore.getEnabledEnhancedServices()` is non-empty; otherwise delegates to `chain.proceed()`.
- **Impact**: All Xiaomi Smart cards entry checks and feature gates that depend on card presence.
- **Purpose**: Keeps MiPay swipe and card features usable on devices with no physical eSE cards.

#### 2. `CardInfoManager#getAll(CacheLauncher)`
- **Target class & method**: `com.miui.tsmclient.entity.CardInfoManager#getAll(com.miui.tsmclient.entity.CardInfoManager$CacheLauncher)`
- **Original purpose**: Returns a copy of the cached card list (backed by `mList`) for UI screens, settings, smart selection, and daemon services.
- **Hook behavior**: Proceeds to obtain the original list, then pulls `mContext`, calls `reloadCards()`, `reloadEnhancedServices()`, `refreshEnhancedCards(ctx)`, and `orphanCleaner.attachContext(ctx, classLoader, triggerReconcile = ctx != null)` to schedule background GC. Appends synthetic `MifareCardInfo` instances to a new `merged` copy deduplicated by `mAid` **without mutating `mList`**. Returns the original list if no HCE cards are enabled.
- **Impact**: Default Card settings, Smart Card Selection, geofencing, custom time-slot rules, the double-press picker, and any other consumer of `getAll`.
- **Purpose**: Provides a single read-only injection point across all MiPay screens while keeping remote config synced and triggering orphan-card reconciliation.

#### 3. `CardInfo#getAids()`
- **Target class & method**: `com.miui.tsmclient.entity.CardInfo#getAids()`
- **Original purpose**: Returns the list of AIDs associated with a card for reader matching.
- **Hook behavior**: Reads `this.mAid`. Non-synthetic AIDs (without the `MIPAY_HCE:` prefix) proceed normally. For synthetic AIDs, reads real AIDs from `cardStore.getRealAidsForSyntheticAid(mAid)`, trims, uppercases, strips trailing `*`/`#`, drops blanks, and deduplicates; falls back to `[mAid]` if empty.
- **Impact**: Xiaomi's smart card selection engine (`i5.h#matchAid()`) and any logic reading card AIDs.
- **Purpose**: Maps the synthetic primary-key AID back to the target HCE service's real AIDs so Smart Card Selection can match reader probes.

#### 4. `CardInfoManager$Editor#put(CardInfo)` / `put(List)`
- **Target class & method**: `com.miui.tsmclient.entity.CardInfoManager$Editor#put(CardInfo)` and `put(List)`
- **Original purpose**: Writes one or more `CardInfo` objects through the editor into `mList` and persistent local storage.
- **Hook behavior**:
  - `put(CardInfo)`: Skips `chain.proceed()` and returns `this` when `mAid` is synthetic.
  - `put(List)`: Filters out synthetic entries; proceeds unchanged if none were filtered, returns `this` if all were filtered, or proceeds with the filtered list.
- **Impact**: All editor-backed cache writes and persistence paths (including card conversion paths such as `convert()`).
- **Purpose**: **Write barrier 1** — stops synthetic HCE cards from entering `mList` or polluting Xiaomi's local card database.

#### 5. `CardInfoManager#put(CardInfo)` / `put(List)`
- **Target class & method**: `com.miui.tsmclient.entity.CardInfoManager#put(CardInfo)` and `put(List)`
- **Original purpose**: Writes one or more `CardInfo` objects directly on `CardInfoManager`.
- **Hook behavior**: Applies the same synthetic-AID filter as `Editor#put`; returns `null` when a single synthetic card is blocked or the filtered list is empty.
- **Impact**: Direct write paths that bypass `Editor`.
- **Purpose**: **Double protection for write barrier 1**, sealing direct manager write entry points.

#### 6. `CardInfoManager` write / cloud / eSE operations
- **Target class & method**: The following methods on `com.miui.tsmclient.entity.CardInfoManager` (when present):
  - `updateCards(CardInfo, Bundle)`
  - `updateCards(CardInfo)`
  - `update(CardInfo, Bundle)`
  - `deleteCard(CardInfo, Bundle)`
  - `processCard(CardInfo)`
  - `issue(CardInfo, Bundle)`
  - `transferOut(CardInfo, Bundle)`
  - `returnCard(CardInfo, Bundle)`
- **Original purpose**: Performs card updates, deletion, issuance, transfer-out, return, or sync against the eSE (`IScTerminal`) and Xiaomi Cloud.
- **Hook behavior**: Checks whether arg 0 (`CardInfo`) has a synthetic `mAid`. If so, logs the block, skips `chain.proceed()`, and returns a reflectively constructed `com.miui.tsmclient.model.h(-2, emptyArray)` (unsupported response). Real eSE cards proceed normally.
- **Impact**: All per-card cloud API calls, eSE terminal operations, and lifecycle mutations.
- **Purpose**: **Safety barrier 2** — prevents synthetic cards from ever touching physical eSE hardware or Xiaomi Cloud sync/delete endpoints.

#### Synthetic card construction (`TsmSyntheticCardFactory.kt`)

`app/src/main/java/com/puhboo/mipayhce/xposed/tsm/store/TsmSyntheticCardFactory.kt` constructs `MifareCardInfo` instances with `mCardType = "MIFARE_ENTRANCE"`, `mCardGroupId = 3`, `mMifareCardType = 7` (`CARD_TYPE_ONLINE_CPU`, so `isMiFareCard() == true`, `isM1Card() == false`, and `convert()` skips car-key conversion), `mApplyStatus = "ISSUED"`, `mHasIssue = true`, `mTechType = 7`, and `mCardArt = syntheticAid`. All write/cloud flags (`isSupportBackup`, `isBackedUp`, `isDeletable`, `isSupportDownload`, `isSupportQueryTransRecord`, `isSupportRecharge`, `isCustomizable`, `mIsSupportPersonalArt`) are set to `false`.

---

### Background daemon and `RF_ON` integration (`TsmDaemonHook.kt`)

Source: `app/src/main/java/com/puhboo/mipayhce/xposed/tsm/hook/TsmDaemonHook.kt`

#### 7. `InternalDaemonService$b#e4(CardInfo, long, boolean)`
- **Target class & method**: `com.miui.tsmclient.service.InternalDaemonService$b#e4(CardInfo, long, boolean)` (private `activateCard`)
- **Original purpose**: Executes actual card activation inside the daemon service, calling eSE activation and recording the active card.
- **Hook behavior**:
  - For synthetic AIDs: skips `chain.proceed()`, reloads card and extended-service caches, broadcasts `persistent = true` via `notifier.activateBySyntheticAid(...)`, and on success records `lastActivatedAidInA3` and writes `ActivateRecord.h(aid, "MIFARE_ENTRANCE", timeMs)`. Returns the boolean result.
  - For real eSE cards: calls `notifier.deactivateDefault(ctx)` before proceeding to eSE activation.
- **Impact**: Default-card switching, custom time-slot switching, geofence switching, and activations triggered during `A3`.
- **Purpose**: **Daemon barrier 3** — converts persistent card activations into persistent HCE routing without forwarding synthetic AIDs to the eSE.

#### 8. `InternalDaemonService$b#h3(Intent)`
- **Target class & method**: `com.miui.tsmclient.service.InternalDaemonService$b#h3(Intent)` (AIDL `CARD_ACTIVATE`)
- **Original purpose**: Handles external AIDL `CARD_ACTIVATE` intents to switch the active card.
- **Hook behavior**: Loads `card_info` (`Parcelable`) and `extra_time` from `intent.extras` using `cardInfoClass.classLoader`. For synthetic AIDs, reads `ActivateRecord.d()` and deactivates any previously active real eSE card via `k4(ctx, false)` before calling `activateSyntheticCard(..., time)`. Otherwise calls `notifier.deactivateDefault(ctx)` and proceeds.
- **Impact**: Cross-component card switches sent via AIDL `CARD_ACTIVATE`.
- **Purpose**: Enforces mutual exclusion between physical eSE activation and persistent HCE routing for external activation requests.

#### 9. `InternalDaemonService$b#A3(Intent)`
- **Target class & method**: `com.miui.tsmclient.service.InternalDaemonService$b#A3(Intent)` (AIDL `INIT_SE_CARDS`)
- **Original purpose**: Re-initializes and synchronizes eSE/active-card state on default card changes, NFC toggles, device boot, or geofence updates.
- **Hook behavior**: Clears `ThreadLocal` `lastActivatedAidInA3` before proceeding. After the original method returns:
  1. Calls `orphanCleaner.attachContext(ctx, classLoader, triggerReconcile = true)` to schedule orphan config GC.
  2. Checks `ActivateRecord.d()`. If it holds a synthetic AID that was not just activated by `e4` during this `A3` call, calls `activateSyntheticCard(..., System.currentTimeMillis())` to re-broadcast persistent HCE; otherwise calls `notifier.deactivateDefault(ctx)`.
  3. Clears `lastActivatedAidInA3` in `finally`.
- **Impact**: Routing synchronization between `com.miui.tsmclient` and `com.android.nfc` after NFC toggles, reboots, default-card changes, and geofence updates.
- **Purpose**: Fixes lost default HCE routes when `A3` skips `e4` because `ActivateRecord` already matches, while avoiding duplicate broadcasts inside the same `A3` call.

#### 10. `InternalDaemonService$b#k4(Context, boolean)`
- **Target class & method**: `com.miui.tsmclient.service.InternalDaemonService$b#k4(Context, boolean)` (deactivate current card)
- **Original purpose**: Deactivates the currently active eSE card and clears activation state.
- **Hook behavior**: If `ActivateRecord.d()` holds a synthetic AID, calls `notifier.deactivateDefault(ctx)`, clears `ActivateRecord` via `c()`, skips `chain.proceed()`, and returns `true`. Otherwise proceeds normally.
- **Impact**: All paths that deactivate the currently active card (including pre-switch eSE deactivation).
- **Purpose**: Prevents eSE deactivation calls when the active card is synthetic, keeping persistent HCE routing and `ActivateRecord` in sync.

#### 11. `InternalDaemonService$b#j4(Context, String)`
- **Target class & method**: `com.miui.tsmclient.service.InternalDaemonService$b#j4(Context, String)` (deactivate by AID)
- **Original purpose**: Deactivates the eSE card matching the specified AID.
- **Hook behavior**: If arg 1 (`aid`) is synthetic, calls `notifier.deactivateDefault(ctx)`, clears `ActivateRecord` if it matches `aid`, skips `chain.proceed()`, and returns `true`. Otherwise proceeds normally.
- **Impact**: Targeted AID deactivation requests inside the daemon.
- **Purpose**: Blocks eSE calls for synthetic AIDs and releases the corresponding persistent HCE state.

#### 12. `NfcEventMonitorService#q()`
- **Target class & method**: `com.miui.tsmclient.service.NfcEventMonitorService#q()`
- **Original purpose**: Reports whether the device has cards eligible to react to NFC RF events such as `RF_ON`.
- **Hook behavior**: Returns `true` when `cardStore.getEnabledCards()` or `cardStore.getEnabledEnhancedServices()` is non-empty; otherwise proceeds normally.
- **Impact**: Swipe-screen launch and Dynamic Island / Simple Swipe notification handling triggered by `com.miui.nfc.action.RF_ON`.
- **Purpose**: Lets devices without physical eSE cards still trigger Xiaomi's swipe prompt or Dynamic Island notification when tapping a default HCE card.

> Field resolution note: the `WeakReference<Context>` field in `InternalDaemonService$b` appears as `f12145a` in JADX decompilation and `a` at runtime. `TsmDaemonHook.getBinderContext()` resolves it in order: `a`, `f12145a`, then the first declared field assignable to `WeakReference`.

---

### Quick-swipe UI, settings icons, and fingerprint gate (`TsmQuickSwipeHook.kt`)

Source: `app/src/main/java/com/puhboo/mipayhce/xposed/tsm/hook/TsmQuickSwipeHook.kt`

#### 13. `SlideView#*(CardInfo)`
- **Target class & method**: The single-parameter `com.miui.tsmclient.entity.CardInfo` method on `com.miui.tsmclient.ui.widget.SlideView`
- **Original purpose**: Binds and renders a card view (art, number, logo, text) in the double-press card picker.
- **Hook behavior**: Checks `cardInfo.mAid`. When matched by `findCardByAid(aid)` or `findEnhancedCardByAid(aid)`, delegates to `renderer.renderInjectedSlideView(...)` or `renderer.renderEnhancedSlideView(...)` and skips the original method (returns `null`). Otherwise proceeds.
- **Impact**: Visual rendering of injected cards inside `DoubleClickActivity`.
- **Purpose**: Displays the user's custom cover cleanly without treating the synthetic AID as a remote asset or showing unrelated physical-card chrome.

#### 14. `ServerIconRadioButtonPreference#f1(String, int)`
- **Target class & method**: `com.miui.tsmclient.ui.widget.ServerIconRadioButtonPreference#f1(String, int)`
- **Original purpose**: Asynchronously loads a card thumbnail icon into a radio-button preference row from the supplied URL/AID key.
- **Hook behavior**: Proceeds for non-synthetic AIDs. For synthetic AIDs, resolves `Context` via `n()` / `getContext()`, builds a rounded thumbnail via `renderer.createSettingsIconDrawable(ctx, aid, cardStore)`, applies it with `C0(Drawable)` (fallback `setIcon(Drawable)`), and returns `null`. Falls back to `chain.proceed()` on failure.
- **Impact**: Injected card icons on the Default Card settings screen.
- **Purpose**: Shows custom covers on the Default Card page instead of failing remote URL loads.

#### 15. `ExtendTextPreference#f1(String, int)`
- **Target class & method**: `com.miui.tsmclient.ui.widget.ExtendTextPreference#f1(String, int)`
- **Original purpose**: Loads a card thumbnail icon into an extended-text preference row.
- **Hook behavior**: Same as `ServerIconRadioButtonPreference#f1`: replaces synthetic-AID loads with a locally rendered rounded thumbnail via `C0(Drawable)` / `setIcon(Drawable)`.
- **Impact**: Injected card icons on the Smart Card Selection settings screen.
- **Purpose**: Keeps custom covers consistent on the Smart Card Selection settings page.

#### 16. `com.miui.tsmclient.util.f3#c(Context, String, f3$c)`
- **Target class & method**: `com.miui.tsmclient.util.f3#c(Context, String, com.miui.tsmclient.util.f3$c)` (`SimpleCardSwipingNotificationUtils`)
- **Original purpose**: Loads a card art URL via Glide into an `Icon` and delivers it through `f3$c#c(Icon)` for Simple Swipe / Dynamic Island notifications.
- **Hook behavior**: When arg 1 (`aid`) is synthetic and `ctx`/`callback` are non-null, reloads caches if the card is not yet cached, builds a rounded `Icon` with `renderer.createNotificationIcon(ctx, aid, cardStore)`, invokes `f3$c#c(Icon)`, and returns `null`. Otherwise proceeds normally.
- **Impact**: Card cover icon shown in Simple Swipe (unlocked tap without full-screen UI) and Dynamic Island notifications.
- **Purpose**: Fixes the fallback default icon caused by Glide attempting to fetch `syntheticAid` as a URL.

#### 17. `com.miui.tsmclient.util.f3#n(Context, CardInfo)`
- **Target class & method**: `com.miui.tsmclient.util.f3#n(Context, com.miui.tsmclient.entity.CardInfo)`
- **Original purpose**: Preloads notification card artwork for a `CardInfo` via Glide using `mCardArt`.
- **Hook behavior**: Skips `chain.proceed()` and returns `null` when `cardInfo.mAid` is synthetic; otherwise proceeds.
- **Impact**: Background notification-icon preloading.
- **Purpose**: Prevents pointless Glide requests and errors when preloading synthetic cards.

#### 18. `k7.n0#E7()`
- **Target class & method**: `k7.n0#E7()` (`SwitchCardFragment`)
- **Original purpose**: Decides whether the currently selected card in the swipe picker requires fingerprint verification before use while locked.
- **Hook behavior**: Reads `H0` (`stackItem`), extracts `CardInfo` via `a()` (fallback field `f14164a`), and checks `mAid`. For standard or enhanced HCE cards, computes `needFp` via `shouldRequireFingerprint(...)` / `shouldRequireFingerprintForEnhanced(...)`, writes both `mIsSecure = needFp` and `mFingerAuthFlag = if (needFp) 0 else 1`, and returns `needFp`. Non-synthetic cards proceed normally.
- **Impact**: Lockscreen fingerprint prompt inside `DoubleClickActivity` and downstream checks against `MifareCardInfo.isSecure()` (`mFingerAuthFlag != 1`).
- **Purpose**: Reuses Xiaomi's native fingerprint prompt while keeping `mIsSecure` and `mFingerAuthFlag` consistent.

#### 19. `k7.n0#Z6(CardInfo)`
- **Target class & method**: `k7.n0#Z6(com.miui.tsmclient.entity.CardInfo)` (fallback: unique `private void *(CardInfo)` method)
- **Original purpose**: Performs transient card activation when the user picks a card inside the double-press picker.
- **Hook behavior**: For standard/enhanced HCE cards, calls `notifier.activateStandardCard(...)` or `notifier.activateEnhancedCard(...)` (broadcasts `persistent = false` and posts `ContactLessPayEvent.ENABLE_PAY`) and returns `null`. For non-synthetic cards, calls `notifier.deactivate(context)` to clear the transient slot before proceeding.
- **Impact**: Transient NFC routing state while switching cards inside the picker.
- **Purpose**: Temporarily routes NFC traffic to the picked HCE card without overwriting the user's configured default card.

#### 20. `CardStackAdapter#onCardsPoppedUp()`
- **Target class & method**: `com.miui.tsmclient.ui.quick.CardStackAdapter#onCardsPoppedUp()`
- **Original purpose**: Callback invoked when the card stack pops up / expands in the double-press picker.
- **Hook behavior**: Calls `notifier.deactivate(mContext)` (`persistent = false`) before proceeding.
- **Impact**: The `transientTarget` slot in `com.android.nfc` when expanding the wallet stack.
- **Purpose**: Releases any transient hijack when no single card is focused (falling back to the default HCE card if set, or eSE otherwise).

#### 21. `DoubleClickActivity#onPause()` / `onDestroy()`
- **Target class & method**: `com.miui.tsmclient.ui.quick.DoubleClickActivity#onPause()` and `onDestroy()`
- **Original purpose**: Lifecycle callbacks when the double-press picker pauses or is destroyed.
- **Hook behavior**: Calls `notifier.deactivate(this)` (`persistent = false`) before proceeding.
- **Impact**: The `transientTarget` slot after leaving the picker.
- **Purpose**: Guarantees transient HCE overrides do not linger once the double-press session ends.

---

## `com.android.nfc` / `com.google.android.nfc` hooks

Source: `app/src/main/java/com/puhboo/mipayhce/xposed/nfc/NfcServiceHook.kt`

> **System default wallet gating**: All NFC-side routing overrides, `RF_ON` wake-ups, APDU forwarding, and custom UID/ATS writes apply only when the real system default wallet is **Mi Wallet** (`ROUTE_ID_SMX = 1`). When switched to **HCE Wallet** (`0`) or any other wallet, the module suspends itself and resets custom UID/ATS back to native Android behavior.

#### 22. `NfcService` constructors
- **Target class & method**: All declared constructors of `com.android.nfc.NfcService`
- **Original purpose**: Initializes the system NFC service, `DeviceHost`, and service context.
- **Hook behavior**: Proceeds with construction, caches `nfcServiceInstance` and `nfcContext` (from constructor args or `mContext`), and idempotently registers the `ACTION_SET_ACTIVE_HCE` receiver (`RECEIVER_EXPORTED` on API 33+). Method handles for `sendData`, `isNfcEnabled`, `getNciVersion`, `computeRoutingParameters`, `commitRouting`, and `applyRouting_ext` are resolved during hook installation.
- **Impact**: Control entry point and IPC broadcast listener inside `com.android.nfc` / `com.google.android.nfc`.
- **Purpose**: Establishes the control channel from TSM and caches handles required for routing commits, discovery toggling, and APDU replies.

#### 23. `NfcService#getDefaultSeSetting()`
- **Target class & method**: `com.android.nfc.NfcService#getDefaultSeSetting()`
- **Original purpose**: Returns the internal default secure-element/wallet route (e.g., Host `0` or eSE `1`).
- **Hook behavior**: Returns `ROUTE_HOST (0)` when `bypassDefaultSeSpoof.get() != true` and `stateManager.currentValidTarget() != null`; otherwise proceeds normally.
- **Impact**: Internal `NfcService` routing decisions (excluding callers wrapped by the `getSeRouting()` bypass flag).
- **Purpose**: Steers internal default routing to Host (DH) while an HCE target is active.

#### 24. `NfcService$*#getSeRouting()`
- **Target class & method**: `getSeRouting()` on any inner class declared in `com.android.nfc.NfcService` (e.g., AIDL binder stub)
- **Original purpose**: Exposes the device's configured default wallet/SE routing to external callers such as Xiaomi Wallet (`MiNfcAdapter.getSeRouting()`).
- **Hook behavior**: Sets `ThreadLocal<Boolean>` `bypassDefaultSeSpoof` to `true` around `chain.proceed()`, clearing it in `finally`.
- **Impact**: Only re-entrant calls to `getDefaultSeSetting()` on the same thread during `getSeRouting()`.
- **Purpose**: Prevents `DoubleClickActivity` from seeing `0` and showing "Set Mi Wallet as your default wallet or payment method first" when a default HCE card is active.

#### 24b. `NfcService$*#setSeRouting(int)`
- **Target class & method**: `setSeRouting(int)` on any inner class declared in `com.android.nfc.NfcService` (`MiNfcAdapterService` AIDL implementation)
- **Original purpose**: Switches the system default wallet (`0 = HCE Wallet`, `1 = Mi Wallet / eSE`, `2 = SIM`), updates `PREF_SET_DEFAULT_ROUTE_ID`, and clears/rebuilds/commits the NFCC routing table.
- **Hook behavior**: Temporarily sets `walletSwitchBypass = true` around `chain.proceed()` so `setDefaultWallet`, `onNfcEnabled`, `computeRoutingParameters`, and `commitRouting` execute natively. After resetting the flag in `finally`, reads the real default wallet and calls `stateManager.onSystemWalletChanged(nowMiWallet)`. Switching away from Mi Wallet cancels deferred actions, clears the transient slot, unbinds the forwarder, and calls `resetNativeUidAndAtsIfNeeded()` to restore random UID and default ATS. Switching back to Mi Wallet re-activates any stored `defaultTarget` when no transient target is active.
- **Impact**: Global NFC routing, discovery, `RF_ON` wake-up, APDU forwarding, and custom UID/ATS state across wallet switches.
- **Purpose**: Ensures selecting HCE Wallet in system settings fully restores native Android card emulation (no MiPay popup, no leftover custom UID/ATS), while switching back to Mi Wallet seamlessly resumes hijacking.

#### 25. `NfcService#GetDefaultRouteEntry()`
- **Target class & method**: `com.android.nfc.NfcService#GetDefaultRouteEntry()`
- **Original purpose**: Returns the packed default route entry (route in upper byte, power-state bitmask in lower byte) programmed into the NFCC.
- **Hook behavior**: Returns `HOST_DEFAULT_ROUTE_ENTRY` (`0x0039`, i.e., `ROUTE_HOST = 0` and `POWER_STATE_HOST_ALL = 0x39`) when an HCE target is active; otherwise proceeds.
- **Impact**: Default routing entry programmed into the NFCC.
- **Purpose**: Directs default traffic to Host across all screen/lock power states (`0x39 = 0x01 | 0x08 | 0x10 | 0x20`).

#### 26. `NfcService#getConfiguredDefaultRouteEntry()`
- **Target class & method**: `com.android.nfc.NfcService#getConfiguredDefaultRouteEntry()`
- **Original purpose**: Returns the configured default route entry used by routing calculation routines.
- **Hook behavior**: Returns `HOST_DEFAULT_ROUTE_ENTRY (0x0039)` when an HCE target is active; otherwise proceeds.
- **Impact**: Default route input for `computeAndSetRoutingParameters()`.
- **Purpose**: Stops routing recalculation from reverting the default route back to eSE.

#### 27. `NfcService#computeAndSetRoutingParameters()`
- **Target class & method**: `com.android.nfc.NfcService#computeAndSetRoutingParameters()`
- **Original purpose**: Computes and pushes protocol and technology routing entries to `mDeviceHost`.
- **Hook behavior**: When an HCE target is active, skips the original method and calls `routingController.applyHostProtocolAndTechRouting(this)`, setting Protocol ISO-DEP (`2, 1`) and Tech A/B/F (`1, 7`) to `HOST (0)` with power state `0x39` (plus `(2, 32, 0, 0x39)` and `(2, 4, 0, 1)` when `getNciVersion() == 16`). Otherwise proceeds.
- **Impact**: Hardware-level protocol and technology routing in the NFCC.
- **Purpose**: Ensures RF activation routes directly to Host (DH) rather than being captured by eSE.

#### 28. `NfcService#computeDiscoveryParameters(int)`
- **Target class & method**: `com.android.nfc.NfcService#computeDiscoveryParameters(int)`
- **Original purpose**: Builds discovery parameters for the given `screenState` (polling, listening, and Host routing flags).
- **Hook behavior**: Proceeds to obtain the parameter object; if `screenState >= 2`, an HCE target is active, and `mReaderModeParams == null`, sets `mEnableHostRouting = true`.
- **Impact**: Discovery configuration while locked or screen-off (`screenState >= 2`).
- **Purpose**: Fixes the case where locked/screen-off taps woke the UI with the right UID but failed APDU forwarding because Host routing stayed disabled.

#### 29. `AidRoutingManager#configureRouting(HashMap, boolean)`
- **Target class & method**: `com.android.nfc.cardemulation.AidRoutingManager#configureRouting(java.util.HashMap, boolean)`
- **Original purpose**: Commits the AID routing table and `force` flag to the NFCC.
- **Hook behavior**: When an HCE target is active, builds a new `modifiedMap` that retains only `isOnHost == true` entries forced to `route = 0, power = 0x39`, appends new `AidEntry` objects for each real AID of the target service (exact `0x00`, `*` prefix `0x10`, `#` subset `0x20`, all on-host with `power = 0x39`), and calls `chain.proceed(arrayOf(modifiedMap, force))` preserving the original `force` flag so background `updateRoutingLocked(false)` calls do not spuriously trigger `commitRouting()` and drop an active RF session. Otherwise proceeds normally.
- **Impact**: Hardware AID routing table and AID conflict resolution.
- **Purpose**: Eliminates off-host eSE AID preemption and ensures all target service AIDs route to Host across all power states.

#### 30. `HostEmulationManager#onHostEmulationActivated()`
- **Target class & method**: `com.android.nfc.cardemulation.HostEmulationManager#onHostEmulationActivated()`
- **Original purpose**: Invoked when a reader selects Host routing and starts a card-emulation session.
- **Hook behavior**: If an HCE target is active, sets `sessionIntercepted = true` and calls `ensureForwarder(target).prepareBind()`. In default-only mode (`defaultTarget != null && transientTarget == null`), starts `com.miui.tsmclient` with `com.miui.nfc.action.RF_ON` (`event_source = "key_rf_on"`) using a 2-second debounce. Otherwise clears `sessionIntercepted = false`. Always proceeds afterward.
- **Impact**: Service bind latency at session start and Xiaomi's foreground/Dynamic Island wake-up when tapping outside the picker.
- **Purpose**: Pre-warms cross-user `HostApduService` binding and triggers native `RF_ON` UX for default HCE cards.

#### 31. `HostEmulationManager#onHostEmulationData(byte[])`
- **Target class & method**: `com.android.nfc.cardemulation.HostEmulationManager#onHostEmulationData(byte[])`
- **Original purpose**: Dispatches each incoming APDU byte array during a Host card-emulation session.
- **Hook behavior**: When an HCE target is active and `apdu` is non-null, sets `sessionIntercepted = true`, calls `ensureForwarder(target).forwardApdu(apdu)` (responses return via `NfcService.sendData(byte[])`), skips `chain.proceed()`, and returns `null`. Otherwise proceeds.
- **Impact**: All incoming APDU traffic while an HCE target is active.
- **Purpose**: Bypasses Android's default `AidCache` routing to deliver APDUs directly to the selected MiPay HCE service.

#### 32. `HostEmulationManager#onHostEmulationDeactivated()`
- **Target class & method**: `com.android.nfc.cardemulation.HostEmulationManager#onHostEmulationDeactivated()`
- **Original purpose**: Invoked when the RF field drops or the reader leaves Host card emulation.
- **Hook behavior**: If `sessionIntercepted == true`, calls `forwarder?.onDeactivated()` (sending `MSG_DEACTIVATED` / `DEACTIVATION_LINK_LOSS`) and resets `sessionIntercepted = false`, then proceeds.
- **Impact**: Session teardown notification and state reset on the proxied `HostApduService`.
- **Purpose**: Preserves standard `HostApduService` lifecycle semantics.

---

## Orphan config garbage collection (`TsmOrphanCardCleaner`)

Source: `app/src/main/java/com/puhboo/mipayhce/xposed/tsm/store/TsmOrphanCardCleaner.kt`

`TsmOrphanCardCleaner` runs on a single background thread (`MiPayHCE-GC`) with a 500ms debounce, triggered by `TsmCardStore` (`onCardsChanged`), `TsmCardManagerHook#getAll`, and `TsmDaemonHook#A3`. Using set-diff reconciliation, it distinguishes *deleted* vs *disabled-or-deleted* synthetic AIDs (extended-service sub-cards are only removed after `get_cards` succeeds in the current session):

- **Geofences**: Reads the fence map from `com.miui.tsmclient.geofence.b#k(Context)` and invokes `com.miui.tsmclient.geofence.g#p().i(aid)` for deleted synthetic AIDs.
- **Custom time-slot rules**: Reads `RfCardsCustomTimeManager#getInstance(Context).getCustomTimeCards()` and calls `delete(aid)` for deleted synthetic AIDs.
- **Default & quick-pick prefs**: Checks `com.miui.tsmclient.util.r2` default RF card (`h`/`v`) and `key_rf_intelligent_quick_card_aid` (`j`/`t`), clearing entries that point to disabled or deleted synthetic AIDs.
- **Active record & route release**: Checks `InternalDaemonService$a#d()`, clears matching records via `c()`, and calls `notifier.deactivateDefault(context)`. If any state changed, invokes `DaemonService#i(Context)` (`INIT_SE_CARDS`) to resync.

---

## Native / NCI parameter control

- **JNI bridge**: `com.puhboo.mipayhce.xposed.nfc.NciNativeBridge`. It stays in the `xposed.nfc` package to match static JNI symbol names in `app/src/main/native/jni/nci_jni_bridge.cpp`.
- **Symbol lookup**: `app/src/main/native/nci/nci_symbol_resolver.cpp` uses `dl_iterate_phdr` to scan `PT_DYNAMIC` `DT_GNU_HASH` / `DT_HASH` tables (requiring `st_shndx != SHN_UNDEF`) for `NFA_SetConfig`, working with non-zero offset `mmap` libraries inside `NQNfcNci-v1.apk`.
- **Update sequence**: in `NfcRoutingController.reapplyNfccRouting()`, activation sends `MSG_TECH_AUTO_RECOVERY (1001)` before `commitRouting()`. Afterwards it pauses discovery (`applyRouting_ext(false)`), writes NCI parameters, sleeps 30ms, and resumes discovery (`applyRouting_ext(true)`).

| Parameter | NCI PMID | Behavior and restore value |
| :--- | :--- | :--- |
| `LA_NFCID1` | `0x33` | Custom 4-, 7-, or 10-byte UID; passes `len=0` for default UID or eSE restore |
| `LI_A_RATS_TB1` | `0x58` | Custom ATS TB1; restores to `0x41` |
| `LA_HIST_BY` | `0x59` | Custom ATS Historical Bytes (up to 15 bytes); cleared on restore |
| `LI_A_RATS_TC1` | `0x5C` | Custom ATS TC1; restores to `0x00` |

---

## Dual-slot state machine

Source: `app/src/main/java/com/puhboo/mipayhce/xposed/nfc/state/NfcTargetStateManager.kt`

| Broadcast | `transientTarget` | Behavior |
| :--- | :--- | :--- |
| `active=true, persistent=true` | Empty | Updates `defaultTarget`; skips NFCC reset if already hijacked with the same routing config, otherwise applies persistent routing |
| `active=true, persistent=true` | Active | Updates `defaultTarget` only, leaving the active double-press session intact |
| `active=false, persistent=true` | Empty | Clears `defaultTarget` and restores eSE routing |
| `active=false, persistent=true` | Active | Clears `defaultTarget` only, keeping the transient session |
| `active=true, persistent=false` | Any | Updates `transientTarget` and resets the 65s TTL; skips NFCC reset if it matches the active routing config |
| `active=false, persistent=false` (or TTL expired) | Any | Clears `transientTarget`; switches back to `defaultTarget` if present and different, keeps current routing if identical, or restores eSE if no `defaultTarget` is set |

---

## `xposed/` directory layout

```text
app/src/main/java/com/puhboo/mipayhce/xposed/
├── MiPayHceModule.kt                  # libxposed entry point, dispatches TSM / NFC hooks
├── common/
│   └── ReflectUtils.kt                # Reflection field helpers and JSON utilities
├── nfc/
│   ├── NciNativeBridge.kt             # JNI bridge (fixed package for static JNI symbols)
│   ├── NfcServiceHook.kt              # NfcService / AidRoutingManager / HostEmulationManager hooks
│   ├── forward/
│   │   └── HceApduForwarder.kt        # Cross-user HostApduService binding and APDU forwarding
│   ├── routing/
│   │   └── NfcRoutingController.kt    # HOST protocol/tech routing, commitRouting, NCI UID/ATS writes
│   └── state/
│       ├── ActiveHceTarget.kt         # Target card model (persistent flag and TTL check)
│       └── NfcTargetStateManager.kt   # Dual-slot state machine and same-config skip logic
└── tsm/
    ├── TsmClientHook.kt               # TSM hook entry point
    ├── bridge/
    │   └── TsmActivationNotifier.kt   # ACTION_SET_ACTIVE_HCE broadcasts and EventBus events
    ├── hook/
    │   ├── TsmCardManagerHook.kt      # Read-only CardInfoManager injection, real AIDs, write/cloud barriers
    │   ├── TsmDaemonHook.kt           # InternalDaemonService and NfcEventMonitorService.q() hooks
    │   └── TsmQuickSwipeHook.kt       # SlideView, settings icons, fingerprint gate, double-press lifecycle
    ├── render/
    │   └── TsmSlideViewRenderer.kt    # Cover cache, SlideView rendering, settings thumbnails
    └── store/
        ├── TsmCardStore.kt            # RemotePreferences listener, standard/extended caches, AID lookup
        ├── TsmOrphanCardCleaner.kt    # Set-diff reconciliation and orphan geofence/time/default GC
        └── TsmSyntheticCardFactory.kt # Safe MifareCardInfo (CPU access card) factory
```
