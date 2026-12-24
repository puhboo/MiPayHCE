# MiPay HCE

[![Build](https://github.com/AkinaHaruka/MiPayHCE/actions/workflows/build.yml/badge.svg)](https://github.com/AkinaHaruka/MiPayHCE/actions/workflows/build.yml)
[![Release](https://github.com/AkinaHaruka/MiPayHCE/actions/workflows/release.yml/badge.svg)](https://github.com/AkinaHaruka/MiPayHCE/releases)

[English](README.md) | 简体中文

MiPay HCE 是一个 LSPosed 模块，可以把手机里的 Android HCE 应用添加到小米 MiPay 双击电源键选卡页、默认卡和智能选卡中刷卡使用。

## Wallet Hush（本分支新增）

本分支内置 **Wallet Hush**，让 Google Wallet 非接触支付拥有小米钱包的原生体验：

- 隐藏 Google Wallet 支付界面，同时保留系统指纹验证弹窗。
- 静音 Google Wallet 自带支付音效。
- 检测到 NFC 刷卡时自动打开小米钱包选卡页，无需双击电源键。
- 解析 EMV APDU 交换过程，播放合成的 `paid` / `landed` 音效与振动反馈。
- 在卡片周围绘制流光覆盖层与 Paid 成功动画，随后以小米钱包原生上滑动画关闭选卡页。
- 支付完成约 1.65 秒后显示小米钱包原生灵动岛 / Simple Swipe 通知，展开 2 秒，包含卡面、Swiped successfully 与支付金额。

以上功能均可在 **设置 → Google Wallet 刷卡体验** 中分别开关。本分支使用 `com.puhbu.wallethush` 作为应用 ID，可与上游 MiPay HCE 共存，并在 LSPosed 作用域中额外勾选 `com.google.android.apps.walletnfcrel`。

## 能做什么

- 扫描手机里已安装的 HCE 应用并注入 MiPay 双击电源键选卡页、默认卡与智能选卡（支持定时切卡与地理围栏），即使真实 MiPay 卡包为空也能显示。
- 设为默认 HCE 卡后支持息屏和锁屏贴卡刷卡，可触发小米原生刷卡通知或灵动岛提示，默认卡与智能选卡设置页也会显示自定义卡面缩略图。
- 自定义卡片名称和卡面，支持从相册选图裁剪或使用 Material 3 渐变色。
- 为单张卡片设置 4 / 7 / 10 字节固定 UID，留空则使用 Android 默认随机 UID。
- 支持接入扩展 HCE 协议的第三方应用，自动同步多张卡片、卡面图片、单卡 UID 与自定义 ATS。
- 复用小米原生指纹验证，支持锁屏验证与按服务强制要求指纹。
- 卡片激活期间直接转发 ISO-DEP APDU，兼容不发送 `SELECT AID` 的智能卡系统。
- 双槽位路由恢复：退出双击选卡页、切回真卡或超过 65 秒临时超时后，有默认 HCE 卡则回退到默认卡，否则恢复 eSE 路由。虚拟卡仅只读注入，不会写入 MiPay 数据库、小米云端或 eSE，也不修改系统默认钱包配置。
- 支持 Android 12+ 动态取色、浅色/深色主题和简体中文 / 英文界面。

## 环境要求

- 小米 HyperOS / MIUI 设备（包含 `com.miui.tsmclient` 与 `com.android.nfc` 或 `com.google.android.nfc`）
- Google Wallet（`com.google.android.apps.walletnfcrel`），用于 Wallet Hush 功能
- Android 10+（API 29+）
- 支持 libxposed API 102 的 LSPosed 框架

## 怎么用

1. 从 [Releases](https://github.com/AkinaHaruka/MiPayHCE/releases) 或 [Xposed Modules Repo](https://github.com/Xposed-Modules-Repo/com.akinachan.mipayhce) 下载安装 APK。
2. 在 LSPosed 管理器中启用 MiPay HCE，在作用域中勾选 `com.miui.tsmclient`、`com.android.nfc`（或 `com.google.android.nfc`）以及 `com.google.android.apps.walletnfcrel`。
3. 重启这两个作用域进程，或者直接重启手机。
4. 打开 MiPay HCE，进入「HCE 服务扫描」：
   - 普通 HCE 应用：点击「添加到 MiPay」设置卡面名称和图片（自定义 UID 在「已添加卡面」页面配置）。
   - 标注 `扩展 · v2` 的应用：可选择「标准添加」或「添加 (扩展能力)」。扩展应用会显示在「已添加卡面」的「扩展 HCE 服务」分区，支持卡片预览、手动刷新、启停开关和移除。
5. 双击电源键打开 MiPay 选卡页滑到对应 HCE 卡面刷卡，或在小米智能卡设置中将其设为默认卡 / 加入智能选卡。

## 文档与开发者参考

扩展 HCE 协议规范、底层原理与本地编译说明见[文档站点](https://mipayhce.akinachan.com/)：

- 用户手册：[mipayhce.akinachan.com/user/getting-started](https://mipayhce.akinachan.com/user/getting-started)
- 开发者总则：[mipayhce.akinachan.com/dev/overview](https://mipayhce.akinachan.com/dev/overview)
- 扩展 HCE 协议（v2）：[mipayhce.akinachan.com/dev/enhance-protocol](https://mipayhce.akinachan.com/dev/enhance-protocol)
- 技术说明与构建：[mipayhce.akinachan.com/dev/technical-notes](https://mipayhce.akinachan.com/dev/technical-notes)
- Hook 参考：[mipayhce.akinachan.com/dev/hook-reference](https://mipayhce.akinachan.com/dev/hook-reference)
- 扩展能力样板项目：[AkinaHaruka/HCE-Emulator](https://github.com/AkinaHaruka/HCE-Emulator)
