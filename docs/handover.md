# Hikers Go · 交接说明（v6.97）

> 给接手的人：这份文档 + `HikersGo_源码包_v6.97_完整版.zip` 就是全部资产。读完这页就能继续干。

---

## 1. 这是什么

一个**安卓单机户外 App**：无网组队（蓝牙 BLE / LoRa / MQTT）、离线地图、矢量等高线（DEM 实时解算）、轨迹记录/导入导出、标定点与串联引导、三维地球、地点搜索。

界面是原生 WebView 里跑的一张网页，打包成 APK。**没有后端、没有账号、不联网也能用**（除地图瓦片、地点搜索、互联网组队）。

- 当前版本：**`6.97`**（versionCode 237）
- 产物：`hikers-gps/Hikers_Go.apk`，729643 字节
- 包名：`com.hikersgps`
- 签名指纹（SHA-256）：`592e57c9263d3b3616413c5b157f6a77f07cb98b0b498a3f9f8ee5c242f78a6e`
  —— 历代 APK 指纹一致，可覆盖安装。**换 keystore 会导致老用户无法升级**，务必保留。
- 最低支持：Android 5.0（minSdk 21），targetSdk 34

---

## 2. 目录结构

```
trailmesh/index.html          ← 整个前端（HTML+CSS+JS 全在这一个文件里，1.37MB）
hikers-gps/
  android/                    ← 原生壳工程
    AndroidManifest.xml       ← 版本号、权限、服务声明
    assets/index.html         ← 由 trailmesh/index.html 拷贝而来（构建时自动，勿手改）
    src/com/hikersgps/
      MainActivity.java       WebView 宿主、权限、待办投递
      AndroidBridge.java      JS ↔ 原生桥（定位、蓝牙、通知、瓦片、迁移…）
      TileStore.java          离线包下载与瓦片存储（多源、并发、熔断）
      RecService.java         轨迹记录前台服务 + 锁屏媒体通知
      RecOverlay.java         桌面浮窗
      NetKeepService.java     组队保活前台服务
      MigServer.java          面对面迁移（BLE 传 ZIP）
      ShareProvider.java      文件共享
    res/
  build-apk.sh                ← 打包脚本（aapt2 + javac + d8 + zipalign + apksigner）
  release.keystore            ← 签名密钥（完整版包内；开源版不含）
  Hikers_Go.apk               ← 最新产物
website/                      ← 官网与 3D 交互爆炸图（含 sitemap.xml）
docs/handover.md              ← 本文档
docs/ui-audit.md              ← 历代改动记录（按版本，含踩过的坑）
devlogs/                      ← 开发日志（2026-11-16 ~ 11-28）
使用说明.md                    ← 源码包说明（完整版 / 开源版差异）
```

`.build_tmp/`、`/c/hb-build/` 是临时目录与工具链，**不用带走**。

---

## 3. 怎么构建

```bash
bash hikers-gps/build-apk.sh
```

脚本依赖本地工具链，路径写死在脚本头部（开源版可读 `HG_TOOLCHAIN` / `HG_JDK` / `HG_KS_PASS` 环境变量覆盖）：

| 变量 | 值 |
|---|---|
| JDK | `/c/hb-build/tc/jdk-17.0.21+9` |
| SDK | `/c/hb-build/tc/sdk`（platform 34 / build-tools 34.0.0） |

换电脑两种做法：

1. **照搬工具链**：把 `C:/hb-build/tc` 整个目录拷过去，脚本原样能跑（脚本用 ASCII 中转目录 `C:/hb-build/app|out` 规避中文路径问题，别改）；
2. **用 Android Studio**：把 `hikers-gps/android` 当普通工程导入，用你的签名配置替换 `build-apk.sh` 里的 apksigner 部分。

**改版本号要同时改两处**（脚本不会自动同步）：
- `trailmesh/index.html`：`let appVer='6.xx'` + 关于页 `<span id="rvVer">v6.xx</span>` + 技术介绍副标题 + 更新日志
- `hikers-gps/android/AndroidManifest.xml`：`android:versionCode` / `android:versionName`

---

## 4. 怎么本地预览 / 验证

```bash
cd trailmesh && python -m http.server 8765
# 浏览器打开 http://127.0.0.1:8765/index.html
```

无头验证（Playwright 移动端视口，改完 UI 一直这么验的）：

```js
const { chromium } = require('playwright');
const b = await chromium.launch();
const ctx = await b.newContext({ viewport: { width: 390, height: 844 }, deviceScaleFactor: 2 });
const p = await ctx.newPage();
const errs = []; p.on('pageerror', e => errs.push(e.message));
await p.goto('file:///D:/ForEngineering/Antigravity Work/HikersGo/trailmesh/index.html');
await p.waitForTimeout(3500);
// 在 p.evaluate() 里改 members / marks / guiding 等全局状态，再 draw() 截图
```

**验收口径**：`pageerror` 必须为 0；截图核对布局；回归脚本覆盖 UI 切换、标定点删除、轨迹页折叠、启动不崩溃。

---

## 5. 代码骨架（改之前先看这几处）

单文件 1.37MB，结构是：`<style>` → `<body>` 各面板 → 一个 `<script>`（约 1.2 万行）。

| 模块 | 入口 | 说明 |
|---|---|---|
| 地图投影 | `geoToScreen` / `screenToGeo` / `curC` / `curScale` | Web 墨卡托，所有图层/覆盖物都走它 |
| 主绘制 | `draw()` → `drawTiles` / `drawOverlays` | 瓦片 → 等高线层 → 覆盖物（轨迹、箭头、标定点、引导线） |
| 相机 | `cam{lng,lat,z}` + `zoomAtSmooth` / `panBy` / `flyTo` | 平滑缩放动画期间 `cam.z` 不变、`curScale()` 在变 |
| 覆盖物 | `drawArrow` / `drawPin` / `drawTracks` | 箭头朝向是「北为 0°」 |
| 标定点 | `marks[]` + `saveMarks()` | localStorage `trailmesh_marks_v1` |
| 轨迹 | `tracks[]` + `saveTracks()` + 文件夹 `f_import`(外部导入) | 点只存 `{lat,lng,alt,t}` |
| 组网 | `AndroidBridge.sendMessage` / `window.__onMessage` | 控制包以 `` 开头：`KNK` 敲一敲、`TRQ/TRS/TRK` 实时轨迹 |
| 地点搜索 | `spOpen/spGo/tdtSearch/osmSearch` | 天地图 `v2/search`，失败回退 OSM |
| 设置 | `settings` 对象 + `saveSettings()` | 主题、图层、密钥、成员颜色 `memberColors` |
| 引导线 | `guiding` / `guidingMark` / `guideRoute` + `purgeMarkRefs()` | 三类独立状态，只能显式开关 |
| UI 状态类 | `body.tabs-hidden` / `body.fab-radial` / `body.an-mode` / `body.panning` | 底栏收起、折叠键展开、分析模式、拖图中 |

**五个易踩的坑（都踩过了）**
1. `#hud` **不能加 transform**：里面有 `position:fixed` 的比例尺，会被当成包含块、跳到天上。要位移就改 `bottom`。
2. 缩放动画期间 **`cam.z` 不变**，缓存 key 必须用 `curC()+curScale()`，否则等高线/覆盖物不跟着缩放。
3. 删 CSS 别用大范围正则——之前删海拔页样式时把 `body.tabs-hidden` 整段带走了，导致「下滑隐藏底栏」失灵一版。
4. 给底图卡换缩略图时不要把 `<img>` 当覆盖层塞在 `<button>` 最外层加 `z-index`，会压住 `.lg-name`；要塞进 `.lg-art` 内部。
5. **`let` 声明必须在首次调用之前执行**（TDZ）：v6.90 起不来就是 `saveSettings()` 在 `settingsStaging` 声明前被调用。新增全局 `let` 时先确认声明行号 < 调用行号。

---

## 6. v6.90 → v6.97 这段做了什么

| 版本 | 内容 |
|---|---|
| v6.90 | 基线（`handover/HikersGo_源码包_v6.90_完整版.zip`），首次安装会 TDZ 崩溃 |
| v6.91 | 大量 UI 改动，**用户不满意，已全部回滚** |
| v6.92 | 回滚 v6.91，仅保留主界面工具键 T 的新图标 + 修 TDZ 启动崩溃 + 修浅色模式「技术介绍/操作说明」文字看不清 |
| v6.93 | 修轨迹页文件夹展开后点击空白折叠判定不全（改为点击 `#tracks .modal` 并排除按钮/输入/链接/`.tr-info`） |
| v6.94 | 修删除标定点后残留详情卡片、单点引导线、串联引导线（新增 `purgeMarkRefs(mk)` 统一清理四类引用） |
| v6.95 | 引导虚线颜色与目标箭头颜色关联（`gColorOf`） |
| v6.96 | 引导状态下点自己的箭头不再打断引导（`select()` 加 `id!=='me'` 条件） |
| v6.97 | **引导线颜色真正跟随箭头**（修 `hexToRgba` 不认 `hsl()`，认不出就静默退橙色）+ **选中其它对象不再打断引导**（彻底移除 `select`/`selectMark` 里的清理） |

v6.97 同期的官网改动：补齐 description / canonical / 结构化数据 / sitemap（SEO），网站源码在 `website/`。

更早的历史（v6.53–v6.60 底图缩略图、v6.0–v6.52 主题/手势/三维地球）见 `docs/ui-audit.md` 与 `devlogs/`。

---

## 7. 明确待办（按优先级）

| # | 事 | 位置 | 备注 |
|---|---|---|---|
| 1 | **作废并重新申请天地图密钥** | [天地图开放平台](https://lbs.tianditu.gov.cn/) | 见下方「安全」一节，**最优先** |
| 2 | 等高线解算卡顿 | `contourTile()` | 单张 78–108ms，一屏 10–30 张时连续多帧阻塞，表现为「卡死 1–3 秒」。需把行循环改成分片（generator/多帧）。已定位，**未改**（用户要求别乱改） |
| 3 | localStorage 配额约 5MB | `saveTracks()` | 60 条 × 2000 点轨迹即 `QuotaExceededError`。App 内失败会 toast「轨迹保存失败」。**用户说目前没发现保存问题，未改** |
| 4 | 位置数据出境 | `nominatim.openstreetmap.org`、公共 MQTT broker | 地点搜索把坐标发到境外；互联网组队走境外公共 broker（位置/消息出境）。上架国内商店前须换境内服务 |
| 5 | 高危权限评估 | `AndroidManifest.xml` | `MANAGE_EXTERNAL_STORAGE` 上架大概率被拒，建议改 Scoped Storage；`BACKGROUND_LOCATION`/`SYSTEM_ALERT_WINDOW`/`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` 需在隐私政策里写清用途 |
| 6 | GitHub Release 挂 APK | github.com/shixiaofei2b/Hikers-Go | 本机无 `gh` CLI，未做；可在网页手动创建 Release 上传 |

---

## 8. 交付渠道

- **官网（含 APK 直链）**：`https://hikers-go.app.workbuddy.host/?sharecode=YYRSZ2OSUC`
- **开源仓库（PolyForm Noncommercial，密钥已脱敏为占位符）**：`https://github.com/shixiaofei2b/Hikers-Go`

⚠️ **官网链接必须带 `?sharecode=YYRSZ2OSUC`**：裸域名返回 403 + `noindex`。任何外链（GitHub README、酷安、知乎…）都要带 sharecode，否则用户点进去是 403 页，搜索引擎也只抓到禁止收录页。

要换新链接就在新环境重新发布一次静态目录；发布后记得更新 README 与本节。

---

## 9. 安全（交接必读）

**天地图密钥曾经泄露过，必须作废换新。**

- 现象：同步 v6.97 时把带真实 `DEFAULT_KEY` 的 `trailmesh/index.html` 推进了公开仓库，随提交 `87b993f` 公开约 15 分钟。
- 已做：HEAD 已脱敏为 `YOUR_TIANDITU_KEY`；已重写 git 历史（`c429b1c` + `22661e9`）并 force-push；源码包开源版已重做。
- **仍未解决**：旧提交 `87b993f` 在 GitHub 上仍可按 SHA 直接访问（`/commit/<sha>` 与 `raw.githubusercontent.com/<sha>/...` 都返回 200，GitHub 不会立刻 GC 悬空对象）。所以**换密钥是唯一真正的修复**，历史重写只是清理门面。
- 另有两个更早的旧密钥 `a2bb7028…` / `7ad05650…`（前 8 位）（老版本迁移用）也在公开仓库里，建议一并作废。

**以后同步到 GitHub / 生成开源版压缩包，必须先脱敏**：

```bash
sed "s/const DEFAULT_KEY='<真密钥>';/const DEFAULT_KEY='YOUR_TIANDITU_KEY';/" trailmesh/index.html
# 开源版 zip 的 index.html 一律取「GitHub 仓库工作区」那份，不要取工程那份
```

其余注意：
- `release.keystore` 与口令只在完整版包里，**不要外传、不要上传任何公开仓库**（`.gitignore` 已排除）。
- 完整版包含真实天地图密钥；开源版是占位符。两者除密钥外逐字节一致。

---

## 10. 上架国内商店（简要）

1. **硬门槛**：App 备案（工信部，须通过境内云厂商提交）+ 软著 + 网站 ICP 备案 + 隐私政策。周期预留 2–3 个月。
2. **名称三处必须逐字一致**：备案系统 / 软著证书 / 商店上架名。先定死名字再办证。
3. **个人可上**：酷安（门槛最低、户外用户多，建议先上）、应用宝、vivo、华为（安卓 APK 侧口径不一）。**小米、OPPO 只接受企业主体**。
4. **本 App 特有卡点**：`MANAGE_EXTERNAL_STORAGE` 高危权限、地图审图号（Esri/AWS 境外数据源无审图号，默认底图建议改天地图）、位置数据出境（见待办 #4）、后台定位+悬浮窗需写清用途。
5. **上架后被搜到**：名称带品牌词+功能词（如「Hikers Go 户外导航」）、副标题铺功能词、关键词字段、下载量与评分、保持 2–4 周更新、争取新品推荐位。

---

## 11. 交接清单

- [x] 全部源码（`trailmesh/index.html` + `hikers-gps/android`）
- [x] 构建脚本 `build-apk.sh` + 签名密钥 `release.keystore`（完整版包内）
- [x] 最新 APK（`Hikers_Go.apk`，v6.97 / versionCode 237）
- [x] 改动史（`docs/ui-audit.md` + `devlogs/`，按版本记录了每个坑）
- [x] 本交接说明 + `使用说明.md`
- [x] 官网源码（`website/`，含 sitemap.xml）
- [ ] 工具链 `C:/hb-build/tc`（体积大，单独拷；或用 Android Studio 代替）
- [ ] **天地图新密钥**（旧的已泄露，须作废重申请后填进 `DEFAULT_KEY`，并重新构建 APK）
- [ ] GitHub Release 挂 APK（可选）
