# WatchClash

基于 [mihomo (Clash.Meta)](https://github.com/MetaCubeX/mihomo) 内核的 Android 智能手表 / 手机 VPN 客户端。
支持圆屏手表、方屏手表与手机自选布局，32/64 位通用包（arm64-v8a + armeabi-v7a）。

## 功能

- 代理协议：SS / SSR / VMess / VLESS / Trojan / Hysteria / Hysteria2 / TUIC / SSH / Snell / Naive / WireGuard
- 订阅配置导入（扫码 / URL / 文件）、一键更新节点、删除配置
- 节点选择、节点测速、失效节点自动剔除、DoH 解析落地域名
- 全局 / 规则 / 直连三种代理模式
- 剩余流量显示、检测更新、内置下载安装、配置与日志导出
- 界面布局：自动识别 / 手机 / 圆屏手表 / 方屏手表

> 节点测速仅供参考，能否使用请以实际连接为准。

## 下载

现成 APK（含两套内核与离线 GeoIP/GeoSite 数据）可从以下位置下载：

- 蓝奏云下载（备用）：http://wwbka.iyiy7.com/ifXOW4kk26fi?pwd=93z5
- GitHub Releases：https://github.com/nim661585-bit/WatchClash/releases
- 官网 / 下载页：https://aeeee7c87813854d1.app.workbuddy.host/index.html?sharecode=SLH2TS5GWT

## 源码说明

本仓库只包含文本源码（Kotlin / XML / Gradle / 脚本）。出于体积与合规原因，以下二进制文件**未包含**：

- mihomo 内核：`core/`、`app/src/main/jniLibs/`（见对应目录 README）
- GeoIP / GeoSite 数据库：`app/src/main/assets/geodata/`（见对应目录 README）
- 签名密钥：`keystore/`

### 自行编译

1. 用 Android Studio / Gradle 打开工程（AGP 8.5.2，Kotlin 1.9.24，compileSdk 34，minSdk 21）。
2. 将 mihomo v1.19.34 内核按架构放入 `app/src/main/jniLibs/{arm64-v8a,armeabi-v7a}/libmihomo.so`。
3. 将 GeoIP/GeoSite 数据放入 `app/src/main/assets/geodata/`。
4. 签名：把你自己的 `release.jks` 放到 `keystore/`，并在 `gradle.properties`（**不要提交**）中配置：
   ```
   WC_STORE_PASSWORD=你的库密码
   WC_KEY_ALIAS=你的别名
   WC_KEY_PASSWORD=你的密钥密码
   ```
5. `./gradlew assembleRelease` 构建。

### 错误上报（可选）

`report-relay/server.py` 是一个可选的 SMTP 错误邮件中转服务。
发信凭据放在**服务端** `config.json`（已加入 .gitignore，切勿提交）。
APK 内不含任何邮箱授权码。

## 免责声明

本软件仅供学习、研究和技术交流之用，请勿用于任何违反所在国家或地区法律法规的用途。
使用代理功能请遵守相关法律法规；因使用本软件产生的任何后果，均由使用者自行承担。
