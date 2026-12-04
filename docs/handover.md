# Hikers Go · 交接说明（v6.60）

> 给接手的人：这份文档 + `HikersGo_全部源码.zip` 就是全部资产。读完这页就能继续干。

---

## 1. 这是什么

一个**安卓单机户外 App**：无网组队（蓝牙 P2P）、离线地图、轨迹记录/导入导出、标定点、三维地球、地点搜索。
界面是原生 WebView 里跑的一张网页，打包成 APK。**没有后端、没有账号、不联网也能用**（除地图瓦片和地点搜索）。

- 当前版本：`6.60`（versionCode 201）
- 产物：`hikers-gps/Hikers_Go.apk`，约 720 KB
- 包名：见 `hikers-gps/android/AndroidManifest.xml`

---

## 2. 目录结构

```
trailmesh/index.html          ← 整个前端（HTML+CSS+JS 全在这一个文件里，1.3MB）
hikers-gps/
  android/                    ← 原生壳工程
    AndroidManifest.xml
    assets/index.html         ← 由 trailmesh/index.html 拷贝而来（构建时自动）
    src/com/hikersgps/        ← MainActivity / AndroidBridge（蓝牙组网、定位、传感器、相机等）
    res/
  build-apk.sh                ← 打包脚本（aapt2 + d8 + zipalign + apksigner）
  release.keystore            ← 签名密钥（口令在脚本里/问原作者）
  Hikers_Go.apk               ← 最新产物
UI审计报告.md                  ← 历代改动记录（按版本，含踩过的坑）
HikersGo_全部源码.zip          ← 交接用总包
```

`.build_tmp/` 是临时目录（预览服务、截图、脚本），**不用带走**。

---

## 3. 怎么构建

```bash
bash hikers-gps/build-apk.sh
```

脚本依赖本地工具链，路径写死在脚本头部：

| 变量 | 值 |
|---|---|
| JDK | `/c/hb-build/tc/jdk-17.0.21+9` |
| SDK | `/c/hb-build/tc/sdk`（platform 34 / build-tools 34.0.0） |

换电脑两种做法：

1. **照搬工具链**：把 `C:\hb-build\tc` 整个目录拷过去，脚本原样能跑（脚本用 ASCII 中转目录 `C:\hb-build\app|out` 规避中文路径问题，别改）；
2. **用 Android Studio**：把 `hikers-gps/android` 当普通工程导入，用你的签名配置替换 `build-apk.sh` 里的 apksigner 部分。

**改版本号要同时改两处**（脚本不会自动同步）：
- `trailmesh/index.html`：`let appVer='6.xx'` + 关于页 `<span id="rvVer">v6.xx</span>` + 更新日志 `rv-log`
- `hikers-gps/android/AndroidManifest.xml`：`android:versionCode` / `android:versionName`

---

## 4. 怎么本地预览 / 验证

```bash
cd trailmesh && python -m http.server 8765
# 浏览器打开 http://127.0.0.1:8765/index.html
```

无头验证（改完 UI 我自己一直这么验的）：

```bash
chrome --headless=new --remote-debugging-port=9222 --window-size=400,900 \
  --user-data-dir=<tmp> http://127.0.0.1:8765/index.html
node cdp.js "(function(){ ... return JSON.stringify({...}); })()"   # 在里面跑 JS 取值
```

---

## 5. 代码骨架（改之前先看这几处）

单文件 1.3MB，结构是：`<style>` → `<body>` 各面板 → 一个 `<script>`（约 1.1 万行）。

| 模块 | 入口 | 说明 |
|---|---|---|
| 地图投影 | `geoToScreen` / `screenToGeo` / `curC` / `curScale` | Web 墨卡托，所有图层/覆盖物都走它 |
| 主绘制 | `draw()` → `drawTiles` / `drawOverlays` | 瓦片 → 等高线层 → 覆盖物（轨迹、箭头、标定点、量尺） |
| 相机 | `cam{lng,lat,z}` + `zoomAtSmooth` / `panBy` / `flyTo` | 平滑缩放动画期间 `cam.z` 不变、`curScale()` 在变 |
| 覆盖物 | `drawArrow` / `drawPin` / `drawTracks` | 箭头朝向是「北为 0°」 |
| 标定点 | `marks[]` + `saveMarks()` | localStorage `trailmesh_marks_v1` |
| 轨迹 | `tracks[]` + `saveTracks()` + 文件夹 `f_import`(外部导入) | 点只存 `{lat,lng,alt,t}` |
| 组网 | `AndroidBridge.sendMessage` / `window.__onMessage` | 控制包以 `\u0001` 开头：`KNK` 敲一敲、`TRQ/TRS/TRK` 实时轨迹 |
| 地点搜索 | `spOpen/spGo/tdtSearch/osmSearch` | 天地图 `v2/search`，失败回退 OSM |
| 设置 | `settings` 对象 + `saveSettings()` | 主题、图层、密钥、成员颜色 `memberColors` |
| UI 状态类 | `body.tabs-hidden` / `body.fab-radial` / `body.an-mode` / `body.panning` | 底栏收起、折叠键展开、分析模式、拖图中 |

**三个易踩的坑（都踩过了）**
1. `#hud` **不能加 transform**：里面有 `position:fixed` 的比例尺，会被当成包含块、跳到天上。要位移就改 `bottom`。
2. 缩放动画期间 **`cam.z` 不变**，缓存 key 必须用 `curC()+curScale()`，否则等高线/覆盖物不跟着缩放。
3. 删 CSS 别用大范围正则——之前删海拔页样式时把 `body.tabs-hidden` 整段带走了，导致「下滑隐藏底栏」失灵一版。

---

## 6. 这一轮会话做了什么（要点）

从 6.0 一路到 6.52，主要是四块：

1. **视觉统一**：8 套主题（深灰/白/墨蓝/暖砂/灰/咖/雾蓝/苔绿），所有硬编码琥珀色改走 `--accent`；海拔页重做成矢量雪山（跟主题变色）。
2. **手势与面板**：底栏下滑隐藏（HUD/缩放键/定位键联动）、状态灯居中、折叠键隐藏态扁平化。
3. **三维地球页**：海拔页合并进来——大号科技风海拔数字 + 等宽经纬度 + 底部关闭键；点击「海拔」或「经纬度」都进这个页面。
4. **新功能**：地点搜索（放大镜 → 向左展开成胶囊：输入框 + 搜索 + 关闭，结果按相关度从下往上排）；标定点改倒水滴针并可改色；成员卡改「敲一敲 / 轨迹显示隐藏 / 发消息」，支持接收队友实时轨迹（只传点，不传路况照片）。

做过又**撤掉**的：3D 等高线地形（性能与操作都不达标，代码已全部删除，别再捡回来）。

---

## 7. 明确待办（下一轮按这个顺序）

| # | 事 | 位置 | 备注 |
|---|---|---|---|
| 1 | 设置键挪到右上角常驻（与关于键齐平），原位置放放大镜；放大镜按主题变色；点开搜索时四个半圆按钮收起 | 顶部工具列 + `#fabInner` / `body.fab-radial` | **动结构前先把 `#fabInner` 的四个 `--dx/--dy` 和展开状态流转清楚** |
| 2 | 底栏收起时「关于」键一起上滑隐藏、恢复时滑回 | 左侧竖排 `#leftStack` | 与 1 同一块 |
| 3 | 三维地球页真·全屏（隐藏系统状态栏） | `MainActivity` / `AndroidBridge` | 需加原生 `setImmersive(boolean)`（`WindowInsetsController`），JS 里打开/关闭时调用；CSS 改不了系统栏 |
| 4 | 标定点的管理页：像离线地图那样列出全部标定点 + 详情 | 新建面板 | 现在只有单个详情卡 |

---

## 8. 交付渠道

线上安装包（静态页 + APK，扫码/直链）：
`https://hikers-go-apk.app.workbuddy.host/?sharecode=IEQP7DEBZR`

换机器后这个链接仍可用；要换新链接就在新环境重新发布一次静态目录。

---

## 9. 交接清单

- [x] 全部源码（`trailmesh/index.html` + `hikers-gps/android`）
- [x] 构建脚本 + 签名密钥（`release.keystore`）
- [x] 最新 APK（`Hikers_Go.apk`，v6.60 / versionCode 201）
- [x] 改动史（`UI审计报告.md`，按版本记录了每个坑）
- [x] 本交接说明
- [ ] 工具链 `C:\hb-build\tc`（体积大，单独拷；或用 Android Studio 代替）
- [ ] 天地图密钥（`trailmesh/index.html` 里 `DEFAULT_KEY`，浏览器端类型，换域名/换壳需要重新申请）

---

## 10. 6.53–6.60 这段做了什么（底图卡缩略图）

底图选择面板 7 张卡的缩略图，从「内置四姑娘山」换成**玉龙雪山**，最终用的是机主自己截的 7 张图，一一对应：

| 卡片 | 来源 | 备注 |
|---|---|---|
| 中国天地图 | 卫星原图 | |
| 中国天地图+等高线 | 卫星+等高线标注 | |
| 全球公共卫星 Esri | 偏冷色调 | |
| Esri+等高线 | 冷调+等高线 | |
| 网格板 | 暗底网格 | |
| 网格板+等高线 | 暗底等高线 | |
| 中国天地图矢量 | 浅色矢量图 | |

**第 4 个坑（这次踩的）**：给卡片换图时，不要把 `<img>` 当成覆盖层塞在 `<button>` 的最外层再加 `z-index:2`——那会把 `.lg-name` / `.lg-tag` 压在底下，标题直接变成看不见的蓝字。正确做法是塞进 `.lg-art` 内部：

```html
<button class="lg-card" data-layer="sat">
  <span class="lg-art"><img src="data:image/jpeg;base64,..."></span>
  <span class="lg-tag">卫星</span>
  <span class="lg-name">中国天地图</span>
  <span class="lg-tick">✓</span>
</button>
```

**怎么自己核对卡片**：从 HTML 里把这 7 段的 base64 抽出来拼成一张对照图（`.build_tmp/cards2.png` 就是这么来的），比在手机上来回切图层快得多。
