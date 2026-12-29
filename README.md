# GeoGebra 计算器套件 · 离线移植版（Android）

把官方桌面离线版 **GeoGebra Calculator Suite 6.0.940.0** 移植为 Android 离线应用：原生 WebView 容器 + 内置官方 3D 图形引擎（web3d）离线资源，**安装即用、完全离线**，并针对手机和平板做了布局与交互适配。

> 非官方项目。GeoGebra 及其相关资源、商标归 GeoGebra GmbH 所有，本项目与官方无关。

## 功能特点

- **100% 离线**：网页资源全部打包在 APK 的 `assets/suite/` 中，通过虚拟域名 `https://appassets.androidplatform.net` 由 `shouldInterceptRequest` 本地读取，任何外网请求一律返回 404，不联网也能完整使用计算器套件（图形、几何、CAS、表格、概率等）。
- **桌面引擎原样移植**：使用官方桌面离线包的 web3d 引擎，功能与电脑离线版一致（不是手机网页版）。
- **手机 / 平板适配**：
  - 全屏沉浸式（edge-to-edge）+ 系统栏 insets 适配，竖屏手机、横屏平板均可用；
  - 返回键逐层关闭：主菜单 → 对话框 → 设置侧滑面板 → 网页后退 → 双击退出；
  - 隐藏点击高亮、禁用过度滚动回弹、细化滚动条等触控优化。
- **本地文件读写**：导出 `.ggb` / 图片 / PDF 等直接保存到 `Downloads/GeoGebra`（MediaStore，Android 10+ 免存储权限）；支持从文件管理器或聊天软件用「打开方式 / 分享」直接载入 `.ggb`、`.ggs`、`.ggt`。
- **打印**：调用系统打印服务（可打印或另存为 PDF）。
- **界面净化**：隐藏登录、分享、在线保存、分发等联网入口，主菜单「打开」改为系统文件选择器。
- **外链处理**：网页里的外部链接交给系统浏览器打开。
- **轻量**：APK 约 11.4 MB，minSdk 24（Android 7.0+），targetSdk 36，仅内置中文（简/繁）与英文界面资源。
- 包名 `com.geogebra.suite.offline`，版本 `6.0.940.0`（versionCode `6000940`）。

## 屏幕与操作

详细操作说明见 [docs/使用说明.md](docs/使用说明.md)，实现细节（返回键状态机、JS 桥、资源修补规则等）见 [docs/开发说明.md](docs/开发说明.md)。

## 仓库结构

```
app/
  build.gradle.kts                     # 应用模块构建脚本（AGP 8.13.2 / Kotlin 2.2.20）
  src/main/AndroidManifest.xml
  src/main/java/com/geogebra/suite/offline/
      MainActivity.kt                  # 全屏 WebView 容器、资源拦截、返回键、文件选择器
      WebBridge.kt                     # JS 桥：保存/打印/文件选择/外链
  src/main/assets/ggb_suite_enhance.js # 注入的增强脚本（导出、打印、菜单净化）
  src/main/res/...                     # 布局、主题、颜色、字符串、矢量图标
tools/
  prepare_suite_assets.py              # 从官方离线包生成 app/src/main/assets/suite/（含修补）
  android_platform.js                  # Android 版 platform.js（替换桌面 Electron 版本）
  make_icons.py                        # 程序化生成应用图标（需 Pillow）
  verify_suite_offline.py              # 离线资源完整性自检脚本
docs/
  使用说明.md
  开发说明.md
.github/workflows/android.yml          # CI：下载官方包 → 生成资源 → 构建 Release APK
```

> 仓库**不包含** GeoGebra 官方网页资源、生成的 PNG 图标和签名密钥：它们分别由 `tools/prepare_suite_assets.py`、`tools/make_icons.py` 在构建前生成，以及由 CI 用 `keytool` 临时生成。

## 构建

### 方式一：GitHub Actions（推荐，自动出包）

- 推送到 `main` 或在 Actions 页面手动触发 `Build Release APK`：自动下载官方 `GeoGebra_Calculator-6.0.9400-full.nupkg`、生成离线资源与图标、构建并上传 APK 产物（Artifacts）。
- 推送形如 `v6.0.940.0` 的 tag：除构建外还会自动创建 GitHub Release 并附上 APK 与 `SHA256SUMS.txt`。

### 方式二：本地构建

环境：JDK 17、Android SDK（platform 36、build-tools 36.0.0）、Gradle 8.14.3、Python 3 + Pillow。

```bash
# 1. 下载官方桌面离线包（约 175 MB）
curl -fL -o /tmp/suite.nupkg \
  https://download.geogebra.org/installers/6.0/suite/GeoGebra_Calculator-6.0.9400-full.nupkg

# 2. 提取并修补离线网页资源 -> app/src/main/assets/suite/
python3 tools/prepare_suite_assets.py --nupkg /tmp/suite.nupkg

# 3. 生成图标
python3 tools/make_icons.py

# 4. 生成 Release 签名（示例口令，与 app/build.gradle.kts 中一致）
mkdir -p keystore
keytool -genkeypair -keystore keystore/geogebra-suite.jks -storetype JKS \
  -storepass geogebra123 -keypass geogebra123 \
  -alias geogebra -keyalg RSA -keysize 2048 -validity 10000 \
  -dname "CN=GeoGebra Suite Offline, O=Community, C=CN"

# 5. 构建
gradle assembleRelease
# 产物：app/build/outputs/apk/release/app-release.apk
```

`prepare_suite_assets.py` 也可直接读取已解包的 `app.asar` 或 `html/` 目录（`--asar` / `--html`）。

## 免责声明

- 本项目仅为个人学习与技术研究用途的第三方移植，**非 GeoGebra 官方发布**；GeoGebra 名称、商标、软件及网页资源版权归 GeoGebra GmbH 所有。
- 本仓库代码采用 [MIT License](LICENSE)；该许可不涵盖构建时下载的 GeoGebra 官方资源，使用这些资源请遵守 GeoGebra 的许可条款（非商业使用等）。
- 本应用未上架任何应用商店，请勿用于商业分发。
