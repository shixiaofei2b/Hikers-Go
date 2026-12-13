# Hikers Go · 指南针 / 轮换备份 / 毛玻璃 / 组队 / 图标优化 · 交接文档

> **交接对象**：下一开发 / 测试项目组
> **基准版本**：`v730`（`HikersGo_v730_gpsfix_20261210_src+handover.zip`）
> **改动范围**：前端交互与样式（`trailmesh/index.html`、`hikers-gps/android/assets/index.html`）、原生备份替换逻辑（`hikers-gps/android/src/com/hikersgps/MainActivity.java`）
> **文档日期**：2026-12-10
> **当前状态**：5 项修改全部完成 · JS 语法检查与无头浏览器渲染通过 · Java 编译与 APK 打包签名通过 · **待真机验证**

---

## 一、需求与改动总览

| # | 需求 | 根因 / 现状 | 修改方案 | 涉及文件 |
| --- | --- | --- | --- | --- |
| 1 | 展开指南针刻度盘数字垂直于半径排布 | `buildCmpDial()` 中 `<text>` 无旋转变换，全部正北朝上排布 | 以每个刻度坐标 `(tx, ty)` 为中心，添加 `dominant-baseline="central"` 与 `transform="rotate(d tx ty)"` | `trailmesh/index.html` |
| 2 | `ABCDE` 五槽轮换自动备份直接替换旧槽位，不再产生 `A(1)` | `MainActivity.deleteBackupVariants()` 仅按精确文件名删 `MediaStore.Downloads` 与 `SAF`，漏删 `MediaStore.Files`、`A(1)`/`A (1)` 变体，导致 `MediaStore.insert()` 自动重命名为 `A(1)` | 新增 `backupSlotPrefix()` / `matchesBackupSlot()`，在 SAF、`MediaStore.Downloads`、`MediaStore.Files` 与文件系统四处按槽位前缀 `HikersGo_自动备份_<X>` 彻底清理旧文件与 `(1)` 变体后再写入 | `MainActivity.java` |
| 3 | 自选背景图片后增加「毛玻璃透明度」拖动条，调节队友界面与轨迹管理界面毛玻璃透明度 | `body.has-wall` 下 `#chat .c-panel` 与 `#tracks .modal` 背景透明度写死在 CSS（深色 `.32` / 浅色 `.20`） | 在设置页「背景图片」下方新增 `#bgGlassWrap`（`#bgGlassRange`，`0%–90%`，默认 `32%`），仅在设置自选壁纸时显示；通过 `--wall-glass-dark` / `--wall-glass-light` CSS 变量实时调节并持久化到 `settings.bgGlass` | `trailmesh/index.html` |
| 4 | 队友界面右上角 `公共房 1/1在线` 加粗加醒目；组队密码输入后常驻密码框，重启 App 不丢失 | ① `#teamSub` 继承 `12px` + `var(--muted)` 过淡；② `syncRoomInput()` 已定义但从未被调用，重启后 `settings.room` 已加载但 `#roomInput` 为空 | ① 新增 `#chat .c-head #teamSub` 样式（`13.5px`、`font-weight:700`、`var(--text)`）；② 在 `bindRoom()` 初始化与 `updateRoomHint()`（非聚焦态）中自动同步 `#roomInput.value = settings.room \|\| ''` | `trailmesh/index.html` |
| 5 | 轨迹管理「开始记录」滑块图标改为音乐播放图标；右上角「生涯」简笔画改为徒步小人简笔画 | `#trStart .sw-knob` 原为双右箭头 `>>`；`#careerBtn` 原图标线条杂乱 | ① `#trStart .sw-knob` 改为圆角实心播放三角（`fill:currentColor`）；② `#careerBtn` 替换为背包 + 登山杖的徒步小人单线简笔画 SVG | `trailmesh/index.html` |

---

## 二、逐项修改明细

### 2.1 指南针刻度盘文字方向（`trailmesh/index.html`）

- **位置**：`buildCmpDial()`
- **改动**：将原先固定朝上的 `<text x=... y=...+4>` 改为以文字中心 `(tx, ty)` 旋转对应方位角 `d`：
  ```js
  const tx=(120+sn*rt).toFixed(1),ty=(120-cs*rt).toFixed(1);
  out.push('<text class="cmp-lab'+(d===0?' card n':'')+'" x="'+tx+'" y="'+ty+'" dominant-baseline="central" transform="rotate('+d+' '+tx+' '+ty+')">'+LAB[d/30]+'</text>');
  ```
- **效果**：`N / 30 / 60 / E / ... / 330` 全部垂直于各自半径方向排列（外沿朝向刻度外圈）。

### 2.2 `ABCDE` 轮换备份替换逻辑（`MainActivity.java`）

- **位置**：`backupSlotPrefix()`、`matchesBackupSlot()`、`deleteBackupVariants()`
- **原因**：Android 10+ 分区存储下，若原槽位文件存在于 `MediaStore.Files`、曾被系统重命名为 `.bin` 或已存在 `A(1)` 残留，旧版 `deleteBackupVariants()` 仅按精确名称查删 `MediaStore.Downloads`，删不干净时 `MediaStore.Downloads.insert()` 会由系统自动改名为 `HikersGo_自动备份_A (1).hgmig` / `A(1).hgmig`。
- **改动**：
  1. 提取槽位前缀（如 `HikersGo_自动备份_A` / `HikersGo_auto-backup_A`）。
  2. `deleteBackupVariants(name)` 同时遍历 **SAF 导出目录**、**`MediaStore.Downloads`**、**`MediaStore.Files`** 及 **`Download/HikersGo` 文件系统目录**，删除所有匹配精确变体或同槽位前缀的旧文件（含 `.bin`、`A(1)`、`A (1)` 等）。
  3. 清理后再创建新文件，确保 `A→B→C→D→E→A` 轮换直接覆盖原槽位。
- **注意**：若用户卸载重装过 App 且旧备份由上一次安装创建，Android 11+ 系统可能因 UID 变更限制当前进程删除旧文件，此时需在设置中授予「所有文件访问」权限（App 已有该引导）或重新授权导出目录，即可正常覆盖。

### 2.3 毛玻璃透明度拖动条（`trailmesh/index.html`）

- **HTML**：在设置页「背景图片」`.field` 内新增 `#bgGlassWrap`（含 `#bgGlassRange`、`#bgGlassVal`）。
- **CSS**：`body.has-wall` 与 `body.light.has-wall` 下 `#chat .c-panel`、`#tracks .modal`（含整页模式 `.pg-team` / `.pg-tracks`）改用 CSS 变量 `var(--wall-glass-dark, rgba(13,16,21,.32))` 与 `var(--wall-glass-light, rgba(255,255,255,.20))`。
- **JS**：
  - 新增 `applyWallGlass()`，在 `applyWall()` 中根据 `settings.bgImg` 是否存在控制 `#bgGlassWrap` 显隐，并同步滑块与 CSS 变量。
  - 滑块范围 `0%–90%`（默认 `32%`），拖动时 `input` 实时预览，松手时 `change` 调用 `persistSettings()` 持久化到 `settings.bgGlass`。

### 2.4 队友界面状态加粗 & 组队密码常驻（`trailmesh/index.html`）

- **状态加粗**：新增 `#chat .c-head #teamSub{font-size:13.5px;font-weight:700;color:var(--text);letter-spacing:.01em}`，提升右上角 `公共房 1/1在线` / `房 xxxx 1/1在线` 的对比度与醒目程度。
- **密码常驻**：
  - `bindRoom()` 初始化末尾调用 `syncRoomInput()`。
  - `updateRoomHint()` 中增加判断：当 `#roomInput` 非当前聚焦元素（`document.activeElement !== inp`）时，自动将 `inp.value` 同步为 `settings.room || ''`，确保冷启动或从原生/备份恢复配置后，密码框始终与实际所在房间一致。

### 2.5 开始记录拖动按钮 & 生涯图标（`trailmesh/index.html`）

- **开始记录拖动按钮（`#trStart .sw-knob`）**：
  - CSS 将 `#trStart .sw-knob svg` 的 `fill:none` 改为 `fill:currentColor`。
  - SVG 替换为圆角实心播放三角形 `▶`（与音乐播放按钮一致）。
- **生涯图标（`#careerBtn`）**：
  - 替换为 `stroke-width="1.9"` 的徒步小人简笔画 SVG（头部、前倾躯干、双肩背包、迈步双腿、手持登山杖）。

---

## 三、验证与打包结果

| 检查项 | 方法 | 结果 |
| --- | --- | --- |
| 内联 JS 语法 | 提取全部 `<script>` 后执行 `node --check` | ✅ `JS_SYNTAX_OK` |
| 页面真实渲染 | 无头 Chrome `--headless=new --dump-dom` | ✅ `EXIT=0`，`809` 个 `div`，全部新增节点均正常存在 |
| Java 编译与 APK 打包 | `aapt2` + `javac`（8 个 Java 文件）+ `d8` + `zipalign` + `apksigner` | ✅ 全部通过，0 错误 |
| APK 签名校验 | `apksigner verify --print-certs Hikers_Go.apk` | ✅ 通过（`CN=Hikers GPS`，沿用原 `release.keystore`，可直接覆盖安装） |

---

## 四、交付物清单

1. **已签名 APK**：`Hikers_Go.apk`（`1,106,473` 字节）
2. **完整源码包**：`HikersGo_v730_ui_backup_20261210_src.zip`（含 `hikersgo_src/` 及本交接文档）
3. **交接文档**：`HANDOVER-ui-backup-fix-20261210.md`

---

## 五、真机测试建议

1. 点击主界面顶部罗盘打开指南针，确认 `N/30/60/E/...` 均垂直于半径排布，转动手机时刻度平滑旋转。
2. 连续触发 6 次以上备份（`A→B→C→D→E→A`），检查 `Download/HikersGo/` 目录仅保留 5 份槽位文件且 `A` 被直接替换，无 `A(1)` 产生。
3. 在设置中选择自选背景图片，确认出现「毛玻璃透明度」拖动条；拖动滑块，分别打开队友界面与轨迹管理界面确认毛玻璃透明度实时变化且重启后保留。
4. 在队友界面确认右上角 `公共房 1/1在线` 加粗醒目；输入组队密码后彻底杀掉 App 重开，确认密码框内仍常驻显示该密码。
5. 打开轨迹管理界面，确认底部「开始记录」滑块为音乐播放三角图标，右上角「生涯」为徒步小人简笔画。
