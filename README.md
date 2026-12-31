# 内网通 Android 客户端（非官方）

针对 Windows 内网通 `3.4.3055` 的第三方 Android 兼容客户端。协议层使用 Go 实现，界面使用原生 Android View，支持同一局域网内与 PC 版内网通直接互通。

> 本项目是非官方兼容实现，与内网通原作者无关，仅用于学习、研究与局域网兼容测试。内网通名称、商标及官方图标归原权利人所有。

## 功能

- 自动发现局域网内网通 `3.4.3055` 设备，支持手动输入 IP 添加
- 单聊文字、图片、普通文件发送与接收，显示送达/已读/文件进度；文件需手动点击下载
- 联系人头像拉取与展示，消息两侧显示发送者头像
- 联系人按「单位 → 部门 → 子部门 → 联系人」树形分组，支持折叠展开
- 联系人资料（单位、部门、签名、头像等）变更实时更新；清空字段和移除头像会同步覆盖旧缓存
- 支持一键清理离线用户并清理对应头像缓存（保留本机聊天记录）
- 原生群聊：接受群邀请、同步成员，支持群文字、群图片、群文件收发
- 群资料推送实时同步（群名、成员变更），单聊和群聊收到新消息自动滚动到底部
- PC 离线消息补发完成后自动确认清理队列，并按消息 UUID 去重
- 每个单聊/群聊会话最多保留并展示最近 200 条消息
- 图片全屏查看与缩放，收到图片自动保存到相册 `Pictures/Nwt`
- 文件点击下载后导出到公共目录 `Download/Nwt`，成功后清理 App 暂存文件，支持调用系统应用打开
- 底部三栏导航：聊天列表（新消息优先）、联系人、群聊
- 聊天记录、未读数、系统通知、前台常驻服务
- 局域网离线更新：Android 设备之间通过 UDP 广播版本并提供本机 HTTP APK 下载，按 `versionCode` 判断新旧
- 官方风格自适应启动图标（Android 8+）

## 界面

| 首页 | 聊天 | 资料 |
| --- | --- | --- |
| ![首页](docs/screenshots/main.png) | ![聊天](docs/screenshots/chat.png) | ![资料](docs/screenshots/profile.png) |

## 安装

推荐从 GitHub Releases 下载最新 APK，或本地构建后安装：

```powershell
adb install -r android\dist\NwtAndroid-1.6.10.apk
```

- 当前版本：`1.6.10`（`versionCode 17`）
- `minSdk 24`（Android 7.0+），`targetSdk 35`
- ABI：`arm64-v8a`、`armeabi-v7a`、`x86_64`
- 首次启动填写昵称；手机和电脑需连接同一局域网，并在电脑上打开内网通
- 路由器屏蔽 UDP 广播时，可点首页「手动添加」输入电脑 IP（默认发现端口 `9011`）

## 协议说明

内网通 `3.4.3055` 使用两套并行通道：

1. **原生私有协议（9011 / 9012 / 9013）**
   - UDP 9011 设备发现，UDP 9012 控制连接，TCP 9012/9013 文件、头像与资料传输
   - 基于 ENet 可靠 UDP + XTEA 加密，负载为 XML 与二进制混合格式
   - 本项目当前实现的就是这条原生通道，可与内网通 `3.4.3055` 互通
2. **IPMSG / 飞秋兼容通道（UDP/TCP 2425）**
   - 用于飞秋、飞鸽、IPMsg 等软件的兼容互通
   - 当前 Android 客户端**尚未实现**这条通道

## 局域网离线更新

- 每个 Android 客户端启动后在 UDP `59887` 广播自身版本，并在本机 HTTP `59888` 提供：
  - `/android-update.json`：应用标识、版本号、版本名、APK 大小和 SHA-256
  - `/NwtAndroid.apk`：当前设备已安装的 APK
- 发现更高 `versionCode` 后，首页显示新版本横幅，点击可下载并拉起系统安装器
- 「我的资料」内提供「检查局域网更新」手动探测入口
- 应用内不比较 APK 签名证书，只按 `versionCode` 判断新旧；下载后校验文件完整性和大小
- Android 系统安装器仍会强制要求新旧 APK 使用同一签名密钥，并需要用户允许「安装未知应用」后确认安装

## 已知限制

- 仅适配内网通 `3.4.3055`，不同版本的握手和报文可能不同
- 暂不支持创建群聊/主动邀请，收到群邀请后自动加入
- 暂不支持群文件夹、群头像、文件夹直传、远程协助、自定义表情包
- 暂不支持飞秋/飞鸽 2425 兼容协议
- Android 7–9 保存图片和导出文件需要存储权限；Android 10+ 使用 MediaStore
- 群文件下载后会导出到公共下载目录，超大文件需要设备有足够空间
- 局域网离线更新仅适合可信局域网；不要在不可信网络启用

## 目录结构

```text
.
├── android/                    Android 客户端
│   ├── AndroidManifest.xml
│   ├── java/                   主界面、聊天页、服务、存储、更新模块
│   ├── res/                    布局、图标与样式资源
│   ├── libs/                   gomobile 构建产物（不入库）
│   ├── dist/                   本地构建 APK（不入库）
│   ├── keys/                   本地签名密钥（不入库）
│   └── package_apk.py          资源 + classes.dex + .so 打包脚本
├── go/                         Go 协议层
│   ├── mobile/nwt.go           gomobile 导出封装
│   ├── internal/neiwangtong/   内网通原生协议实现（源自 GoIM，Apache-2.0）
│   └── cmd/                    联调工具（nwtprobe / nwtgroupcheck / nwtprofilecheck）
├── docs/screenshots/           README 截图
├── scripts/build-go.ps1        构建 AAR 并提取 Java 绑定
├── scripts/build-android.ps1   构建、打包并签名 APK
├── LICENSE                     Apache License 2.0
└── NOTICE                      第三方归属与声明
```

以下本地文件已被 `.gitignore` 忽略，不会提交到仓库：

- 官方安装包、提取文件、参考仓库和调试工具
- `android/build*/`、`android/dist/`、`android/libs/*.aar`、`android/libs/*.jar`
- `android/keys/`、`*.keystore`、`*.jks` 等签名密钥

## 构建

### 环境要求

- Go 1.26+（以 `go/go.mod` 为准）
- `gomobile` 和 Android NDK（r27c 已验证）
- JDK 21（`javac --release 8` 编译 Android 代码）
- Android SDK Platform 35、Build Tools `35.0.0`
- Python 3（仅使用标准库）

默认会读取环境变量 `ANDROID_HOME`、`JAVA_HOME`、`ANDROID_NDK_HOME`；也可通过对应脚本参数传入。

### 1. 构建 Go 协议库

```powershell
.\scripts\build-go.ps1
```

会执行 `go build ./...`，使用 `gomobile bind` 生成 `android/libs/nwt.aar`，并提取 `android/libs/nwt-classes.jar`。

### 2. 生成自己的签名密钥（首次构建）

不要提交签名密钥，本项目仓库不包含任何发布密钥：

```powershell
New-Item -ItemType Directory -Force android\keys | Out-Null
keytool -genkeypair -keystore android\keys\release.keystore -alias nwt `
  -keyalg RSA -keysize 2048 -validity 10000
```

也可以先构建未签名包：

```powershell
.\scripts\build-android.ps1
```

未签名产物输出为 `android/build/aligned.apk`。

### 3. 构建并签名 APK

```powershell
.\scripts\build-android.ps1 `
  -KeyStore android\keys\release.keystore `
  -KeyAlias nwt `
  -KeyStorePass "<你的密码>" `
  -KeyPass "<你的密码>"
```

脚本会从 `android/AndroidManifest.xml` 读取 `versionCode` / `versionName`，输出到：

```text
android\dist\NwtAndroid-<versionName>.apk
```

## 已验证内容

- `go test ./internal/neiwangtong` 通过
- 原版内网通 `3.4.3055` 实际握手、中文消息、送达回执
- Android 模拟器（Android 15 x86_64）单聊文字/图片/文件、相册保存、头像
- 群聊文字、群图片、群文件双向收发及文件哈希校验
- 联系人部门树折叠/展开、底部导航、新消息置顶、未读角标
- 局域网离线更新：`1.6.0 (versionCode 7)` → `1.6.1 (versionCode 8)` 发现、下载、系统安装器升级成功
- 最新本地构建：`NwtAndroid-1.6.10.apk`
  - 大小：36,231,717 字节
  - SHA-256：`44CFAC0DCF373AA70A53D0D043492DF62CA14FECACA007946CB689DBEC7E0259`

## 许可证与声明

- 项目代码采用 [Apache License 2.0](LICENSE)
- `go/internal/neiwangtong` 中协议实现源自 GoIM（Apache-2.0），归属声明见 [NOTICE](NOTICE)
- Go 依赖模块及其许可证见 `go/go.mod`、`go/go.sum`
- `README` 中提到的「内网通」名称、图标和商标归原权利人所有；本项目不是官方发布
