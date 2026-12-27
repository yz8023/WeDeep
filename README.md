<p align="center">
  <img src=".github/logo.png" width="128" alt="WeDeep" />
</p>

<h1 align="center">WeDeep</h1>

<p align="center">
  在本机查看、搜索、导出并编辑自己的微信聊天记录副本
</p>

<p align="center">
  <b>简体中文</b> | <a href="README.zh-Hant.md">繁體中文</a> | <a href="README.en.md">English</a>
</p>

<p align="center">
  基于 <a href="https://github.com/Xocio/ZeroUI">ZeroUI</a> 开发
</p>

<p align="center">
  <a href="https://github.com/yz8023/WeDeep/releases"><img src="https://img.shields.io/badge/%E4%B8%8B%E8%BD%BD-GitHub%20Releases-0A84FF" alt="Download" /></a>
  <a href="https://github.com/yz8023/WeDeep/stargazers"><img src="https://img.shields.io/github/stars/yz8023/WeDeep?style=flat" alt="Stars" /></a>
  <a href="https://github.com/yz8023/WeDeep/commits"><img src="https://img.shields.io/github/last-commit/yz8023/WeDeep" alt="Last commit" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-GPL--3.0-blue" alt="License" /></a>
  <img src="https://img.shields.io/badge/Android-7.0%2B-3DDC84?logo=android&logoColor=white" alt="Android" />
  <img src="https://img.shields.io/badge/Kotlin-Jetpack%20Compose-7F52FF?logo=kotlin&logoColor=white" alt="Kotlin" />
  <img src="https://img.shields.io/badge/JDK-21-ED8B00?logo=openjdk&logoColor=white" alt="JDK 21" />
  <img src="https://img.shields.io/badge/%E6%95%B0%E6%8D%AE-%E4%BB%85%E6%9C%AC%E6%9C%BA%E5%A4%84%E7%90%86-2EA44F" alt="Local only" />
</p>

WeDeep 是一款 Android 应用，用于在本人设备上查看、搜索、导出并（可选）编辑自己的微信聊天记录副本。聊天记录只在本机处理，不会上传到 WeDeep 服务。

> WeDeep 不是微信官方产品，与腾讯公司及微信没有任何隶属、合作或授权关系。读取、解密微信数据库可能违反微信相关服务条款，请仅处理你本人拥有或已获授权的数据，并自行承担使用后果。

## 功能特性

- **账号与解密**：在已 Root 的设备上直接读取微信数据（先做一致性快照备份），或导入账号目录的 zip 包、`EnMicroMsg.db` 文件。解密在本机离线完成；Root 发现支持 `nsenter` 不可用时的回退枚举。
- **聊天浏览**：会话列表、聊天详情、图片、语音、视频与文件，支持搜索文本消息与卡片标题、按日期跳转。
- **导出**：将单个或全部会话导出为 JSON 与 HTML，可附带媒体文件，支持仅导出新消息（增量游标）。
- **时间编辑与写回**：在本机草稿副本上预览并调整消息时间、查看操作记录并恢复；可重新加密后通过 Root 写回微信数据库——写入前备份为 `.wedeep-<时间戳>`、强停微信、安装后按 SHA-256 校验，失败自动还原。非 Root 账号可生成离线安装包（`EnMicroMsg.db + install.sh`），拷贝到设备后以 Root 运行。
- **AI 分析**：把选中的聊天内容发送到你自行配置的模型服务商进行分析，内容不经过 WeDeep 服务。

## 构建变体

默认构建包含完整的本地数据处理实现（`ZeroUI/app/src/private`，含解密与写回）。如需不含解密/编辑能力的占位构建，可传参：

```bash
cd ZeroUI
./gradlew :app:assembleDebug -Pwedeep.stub
```

占位构建（`ZeroUI/app/src/stub`）可以编译和运行，但无法解密账号，也不提供聊天记录编辑。

## 隐私与联网

- 聊天记录、联系人、账号信息、解密密钥与任何文件都不会发送到 WeDeep 服务。
- 从源码构建的版本默认不连接任何服务（未配置 `wedeep.serviceUrl` 时不检查更新、不显示公告、不发送使用统计）。
- AI 分析只连接你自行配置的模型服务商。

## 环境要求

- JDK 21
- Android SDK 37（`platforms;android-37.0`、`build-tools;37.0.0`）
- 运行设备为 Android 7.0（API 24）及以上，部分视觉效果需要 Android 13；直接读取微信数据与写回需要 Root，导入账号目录则不需要

## 安装与使用

1. 在 [Releases](https://github.com/yz8023/WeDeep/releases) 页面下载并安装 `WeDeep-v0.1.0.apk`；
2. 打开 WeDeep，在账号页选择「从 Root 读取」或导入账号 zip / `EnMicroMsg.db`，等待本机解密完成；
3. 进入会话列表浏览、搜索与导出；在聊天页点击编辑进入时间编辑，应用到草稿后可选择「写回微信」（仅 Root 账号）或「生成离线安装包」。

> 写回会强停微信并替换数据库文件。操作前请确保微信已停止同步重要数据；原数据库会备份在微信账号目录下，校验失败时自动还原，也可按备份后缀手动恢复。

## 从源码构建

```bash
cd ZeroUI
./gradlew testDebugUnitTest lintDebug assembleDebug assembleRelease
```

也可以从仓库根目录运行 `./build.sh`（等价于上面的完整构建）。

生成的 APK 位于 `ZeroUI/app/build/outputs/apk/debug/` 与 `ZeroUI/app/build/outputs/apk/release/`。Release 默认未签名；如需签名，请设置环境变量 `WEDEEP_KEYSTORE`、`WEDEEP_KEYSTORE_PASSWORD`、`WEDEEP_KEY_ALIAS`、`WEDEEP_KEY_PASSWORD` 后再构建，CI 也支持同名 Secrets。

只跑核心库测试：

```bash
cd ZeroUI
./gradlew :wedeep-core:test
```

## 目录结构

| 路径 | 内容 |
| --- | --- |
| `ZeroUI/app` | WeDeep 应用：界面、账号与数据通道、导出、AI 分析 |
| `ZeroUI/app/src/private` | 完整本地实现：账号服务、草稿编辑、写回 |
| `ZeroUI/app/src/stub` | 占位实现（`-Pwedeep.stub` 构建使用） |
| `ZeroUI/wedeep-core` | 纯 JVM 核心库：加解密、消息模型、媒体路径、导出 |
| `ZeroUI/kit` | 界面组件库：主题、组件、导航、动效与液态玻璃效果 |
| `ZeroUI/baselineprofile` | Baseline Profile 生成与启动性能测试 |

## 免责声明

本项目仅供个人备份自有聊天记录及 Android 技术学习研究使用。请严格遵守当地法律法规与相关平台用户协议，**严禁**用于任何未经授权的数据窃取、隐私侵犯或商业用途；因使用本项目产生的任何后果均由使用者自行承担。

## 许可

本仓库的源代码以 [GNU General Public License v3.0](LICENSE) 发布。第三方组件的许可见 [ZeroUI/THIRD_PARTY_NOTICES.md](ZeroUI/THIRD_PARTY_NOTICES.md)。
