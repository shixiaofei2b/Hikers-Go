# Hikers Go

安卓单机户外 App：离线地图、等高线、轨迹记录、无网组队。

界面是原生 WebView 里跑的一张网页（`trailmesh/index.html`），用 `build-apk.sh` 手工打包成签名 APK，
没有 Gradle 依赖。

- 官网：https://hikers-go.app.workbuddy.host/?sharecode=YYRSZ2OSUC

## 功能

| 模块 | 说明 |
|---|---|
| 离线地图 | 按中心点 + 半径下载离线包，支持天地图卫星、全球卫星、网格板 |
| 等高线 | 基于 Terrarium 地形高程瓦片实时解算，可离线；海拔与累计爬升同源 |
| 轨迹记录 | 前台服务 + 独立定位监听，锁屏常驻通知，桌面浮窗；后台点缓存 + 回前台补录 |
| 无网组队 | 蓝牙 BLE 组队（位置广播、实时轨迹共享、消息、照片、面对面迁移） |
| 互联网组队 | MQTT over WebSocket，房间号加入 |
| 导入导出 | KML / GPX / 两步路 KMZ，可导出分享海报 |
| 其它 | 标定点、地点搜索、三维地球、数据备份与迁移 |

## 目录结构

```
hikers-gps/
  build-apk.sh              手工构建脚本（aapt2 + javac + d8 + apksigner）
  android/
    AndroidManifest.xml
    res/mipmap-xxxhdpi/ic_launcher.png
    src/com/hikersgps/
      MainActivity.java     WebView 宿主、权限、待办投递
      AndroidBridge.java    JS ↔ 原生桥（定位、蓝牙、通知、瓦片、迁移…）
      TileStore.java        离线包下载与瓦片存储（多源、并发、熔断）
      RecService.java       轨迹记录前台服务 + 锁屏媒体通知
      RecOverlay.java       桌面浮窗
      NetKeepService.java   组队保活前台服务
      MigServer.java        面对面迁移（BLE 传 ZIP）
      ShareProvider.java    文件共享
trailmesh/index.html        前端单文件（地图、UI、全部业务逻辑）
website/                    官网与 3D 交互爆炸图
docs/                       UI 设计审计、交接说明
```

## 构建 APK

需要（脚本不负责安装）：

- JDK 17
- Android SDK：`build-tools/34.0.0`、`platforms/android-34`
- Git Bash（Windows）或任意 bash 环境

工具链位置通过环境变量指定，默认 `/c/hb-build/tc`：

```bash
export HG_TOOLCHAIN=/path/to/toolchain     # 下面要有 jdk-17.x/ 和 sdk/
export HG_JDK="$HG_TOOLCHAIN/jdk-17.0.21+9"

cd hikers-gps
bash build-apk.sh
# 产物：hikers-gps/Hikers_Go.apk
```

脚本会把 `../trailmesh/index.html` 同步成 `android/assets/index.html`，所以**不要手动改 assets 里的副本**，
改 `trailmesh/index.html`。

### 签名

脚本在 `hikers-gps/release.keystore` 不存在时会自动生成一个，并使用固定口令 `hikersgps2026`。
**这个默认密钥只适合本地调试。** 正式发布请换成你自己的密钥：

```bash
export HG_KS_PASS='你的强口令'
# 删掉自动生成的 release.keystore 后重新构建，或用 keytool 自己生成一个
```

密钥文件已被 `.gitignore` 排除，不会进入仓库。

## 配置天地图密钥

仓库里的天地图密钥已替换为占位符。克隆后需要自己申请一个（[天地图开放平台](https://lbs.tianditu.gov.cn/)），
然后二选一：

1. **改代码**：`trailmesh/index.html` 里的 `const DEFAULT_KEY='YOUR_TIANDITU_KEY'`
2. **App 内改**：打开 App → 设置 → 天地图密钥，填入后保存

不配置也能用：全球卫星底图、网格板、等高线都不依赖天地图密钥。

## 安全提示

- 互联网组队默认连的是**公共 MQTT broker**（`broker.emqx.io` / `broker.hivemq.com` / `test.mosquitto.org`）。
  公共 broker 上 topic 是公开可猜的，任何人都能连同一个房间看到位置、冒充队友。
  真实使用请自行部署 broker，并修改 `trailmesh/index.html` 里的 broker 地址。
- 蓝牙组队不经过任何服务器，但 BLE 广播本身不加密，同一区域内的设备可被扫描到。

## 数据来源

- 天地图（卫星影像，需密钥）
- Esri World Imagery（全球卫星）
- [AWS Terrain Tiles / Terrarium](https://registry.opendata.aws/terrain-tiles/)（地形高程，用于等高线与海拔）

## 已知限制

- Terrarium 高程数据原生分辨率约 30m，密林、陡崖、高楼处与真实海拔可能差 10~30m。
- 等高线瓦片源在部分网络下访问缓慢（单连接只有几 KB/s），已做多源自动切换 + 熔断 + 高并发缓解。
- 仅支持 Android 5.0+。

## License

[PolyForm Noncommercial 1.0.0](LICENSE) —— 源码公开，**仅允许非商业用途**。

**允许**：个人使用、研究、实验、测试、爱好项目、业余活动；慈善组织、教育机构、公共研究机构、
公共安全/健康组织、环保组织、政府机构（无论资金来源）。

**禁止**：任何商业用途 —— 出售、商业部署、商业分发、集成进盈利产品。

需要商业授权请单独联系作者。

> 本项目属于「源码可用」（source-available），**不是 OSI 定义下的开源软件**，因为它限制了使用领域。
> GitHub 会把它显示为 "Other license"，而不是某项开源协议。

