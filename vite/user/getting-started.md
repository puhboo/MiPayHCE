# 快速开始

MiPay HCE 是一个基于 libxposed API 102 和 Material 3 的 LSPosed 模块，把手机里的 Android HCE（`HostApduService`）服务注入小米 MiPay 双击电源键选卡页（`com.miui.tsmclient`）。

## 环境要求

- 小米 HyperOS / MIUI 设备，包含 `com.miui.tsmclient` 与 `com.android.nfc`（或 `com.google.android.nfc`）
- Android 10+（API 29+）
- 支持 libxposed API 102 的 LSPosed 框架

## 安装与启用

1. 从 [GitHub Releases](https://github.com/AkinaHaruka/MiPayHCE/releases) 或 [Xposed Modules Repo](https://github.com/Xposed-Modules-Repo/com.puhboo.mipayhce) 下载安装 APK，自行编译参考[技术说明与构建](/dev/technical-notes)。
2. 在 LSPosed 管理器中启用 MiPay HCE，勾选 `com.miui.tsmclient` 和 `com.android.nfc`（或 `com.google.android.nfc`）两个作用域。
3. 重启这两个作用域进程，或者直接重启手机。

## 添加 HCE 卡面

打开 MiPay HCE，切换到「HCE 服务扫描」：

### 标准添加

适用于所有标准 `HostApduService` 应用：

1. 找到目标服务，点击「添加到 MiPay」。
2. 填写卡片名称，从相册选图（自动裁剪为 `1012×638` JPEG）或选一个渐变主题色。
3. 如果需要固定卡号，可在「已添加卡面」页面配置 4 / 7 / 10 字节十六进制 UID（留空则使用 Android 随机 UID）。

### 扩展模式添加

标注 `扩展 · v2` 的服务可以选择「标准添加」或「添加 (扩展能力)」：

- 扩展服务显示在「已添加卡面」的「扩展 HCE 服务」分区，支持动态卡片预览、手动刷新、启停开关和移除。
- 如果目标服务版本不兼容或接口不可用，列表会显示红色 `Unsupported` 并禁用扩展添加按钮。

## 使用与设置

- 双击电源键打开 MiPay，切到对应 HCE 卡面即可刷卡（卡包为空也能显示）。
- 在小米智能卡设置中，可以把注入的 HCE 卡设为默认卡，或者加入智能选卡、自定义时间段切卡与地理围栏规则。默认卡与智能选卡设置页会直接显示自定义卡面缩略图。
- 设为默认 HCE 卡后，支持息屏和锁屏贴卡刷卡，并可触发小米原生刷卡通知或灵动岛提示。
- 退出双击选卡页、展开卡包、切回真卡或超过 65 秒临时超时后，如果当前设置了默认 HCE 卡会回退到默认卡，否则恢复 eSE 路由。开关 NFC 或重启手机后会自动重新同步默认 HCE 卡路由。
- 在 MiPay HCE「设置」页可以开启锁屏指纹验证（针对 `requireDeviceUnlock="true"` 服务）、指定必须验证指纹的服务（标准与扩展服务都支持），以及查看模块支持的 Extend 协议版本范围。
