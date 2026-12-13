# Hikers Go · 定位与轨迹记录/平滑修复 · 完整交接文档

> **交接对象**：下一开发 / 测试项目组
> **基准版本**：`v730`（源码目录 `HikersGo_source_v730_20261209_2356G`）
> **修复范围**：原生 Android 定位采集与后台保活（`RecService.java`、`AndroidBridge.java`）、前端卡尔曼滤波与轨迹落盘/平滑（`trailmesh/index.html`）
> **文档日期**：2026-12-10
> **当前状态**：代码修复完成 · 语法与运行时验证通过 · APK 已打包签名 · **待真机路测**

---

## 〇、三句话摘要

1. **阶段一（Antigravity）**：定位到 4 类症状（定位抽风 / 不贴合实际定位 / 偶然断录 / 平滑判定诡异）的根因并完成代码级修复，改动 4 个文件。
2. **阶段二（本次接手）**：发现阶段一留下一个**致命语法错误**——`const staleFix` 重复声明，导致整个脚本解析失败、**主界面全黑无法操作**。已修复并验证。
3. **阶段三（本次接手）**：补齐了阶段一未做的 Java 编译验证（javac 通过）、做了真实渲染与运行时断言验证、用原版脚本打包出可直接安装的 APK。

---

## 一、需求背景

### 1.1 原始需求（用户原话）

> 这是一个程序的源码，是一个户外徒步用的软件，这里另一个项目组写的定位轨迹记录逻辑似乎代码有问题，**定位抽风、不贴合实际定位、偶然轨迹断录、轨迹平滑判定很诡异**，你试试能否深度解析排查并修正。
> 把你做的修改整理成 md 文档交接给下一个项目组。

### 1.2 四类症状

| # | 症状 | 用户感知 |
|---|---|---|
| 1 | 定位抽风 | 蓝点来回跳、有毛刺 |
| 2 | 不贴合实际定位 | 位置滞后、转弯时轨迹外飘/内切 |
| 3 | 偶然轨迹断录 | 轨迹莫名缺一段，后台补录丢点 |
| 4 | 轨迹平滑判定诡异 | 弯道被拉直、之字形拐点被吃掉 |

---

## 二、阶段一：Antigravity 的排查与修复

### 2.1 根因总览

| 症状 | 根因定位 | 修复模块 |
|---|---|---|
| **定位抽风** | ① `GPS` / `NETWORK` / `fused` 多源混用无仲裁；② `RecService` 与 `Activity` 双监听重复推送，且前台也向 `bgFixes` 写点；③ `gpsSmooth` 在跳点拒绝前先污染了 `GPF.t` 与 `GPF.ex/ey` | `AndroidBridge.java`<br>`trailmesh/index.html` |
| **不贴合实际定位** | ① `still` 静止锁死阈值过严（`R2 = R*R*7`、`q = 0.012`），慢速步行锁死；② `geo2m` 硬编码四川纬度 `31.03°N`，外地误差达 7%–12%+；③ `smoothRecTail` 默认用 11 点等权滑动平均，把弯道拉直 20–40m | `trailmesh/index.html` |
| **偶然轨迹断录** | ① 原生用墙钟 `currentTimeMillis() - loc.getTime() > 10000` 滤点，无网山区时钟偏差即丢点；② `drainBgFixes` 补录历史点时 `gpsSmooth` 把旧时间戳强行改写为 `Date.now()`，导致 `dt=0.05s` 速度爆炸被拒；③ `addRecPoint` 在 `replay` 模式下误删 `<=10s` 内所有点，且超速/大跳点直接 `return` 死锁 30s+ | `RecService.java`<br>`AndroidBridge.java`<br>`trailmesh/index.html` |
| **轨迹平滑判定诡异** | ① `smoothRecTail` 边算边原地覆盖 `rec.pts[i]`（左侧已平滑、右侧未平滑），导致整体向后向内偏移；② `addRecPoint` 对 `d < 9m` 且夹角 >116° 的点一刀切丢弃，误杀正常之字形山路拐点 | `trailmesh/index.html` |

### 2.2 修改文件清单（阶段一）

1. `hikersgo_src/hikers-gps/android/src/com/hikersgps/RecService.java`
2. `hikersgo_src/hikers-gps/android/src/com/hikersgps/AndroidBridge.java`
3. `hikersgo_src/trailmesh/index.html`
4. `hikersgo_src/hikers-gps/android/assets/index.html`（由 `trailmesh/index.html` 同步覆盖，与 `build-apk.sh` 打包行为一致）

> **范围核实结论**：阶段一**只改了上述定位/轨迹相关文件**，未越界改动 UI。diff 中出现的聊天输入栏（`.c-panel` → `.c-input`）、文件夹折叠移除（`v7.34`）等改动来自**更早的会话**，不属于本次修复范围。

### 2.3 逐项改动明细

#### （1）原生服务：`RecService.java`

- **单调时钟新鲜度校验**（`startServiceLocation()`，第 261–282 行，校验逻辑在 272–276 行）
  - 原逻辑：`System.currentTimeMillis() - loc.getTime() > 10000` —— 离线山区若设备墙钟与 GPS UTC 偏差超过 10 秒，**全部点被丢弃**。
  - 现逻辑：优先使用 `SystemClock.elapsedRealtimeNanos() - loc.getElapsedRealtimeNanos()`（放宽至 `<= 15s`、`>= -5s`），仅在 `elapsedRealtimeNanos` 不可用时回退墙钟。

#### （2）原生桥接：`AndroidBridge.java`

| 位置 | 改动 |
|---|---|
| 第 143–146 行 | 新增状态字段 `lastGpsFixElapsedMs` / `lastPushedLocTime` / `lastBgFixTime` |
| 第 289 行 `bestLastKnown()` | 缓存点标记 `cached = true`，只用于 UI 蓝点 |
| 第 455 行 `isFreshFix(Location)` | **新增**：单调时钟判新鲜度（`<= 15s`），`locListener` 与 `oneShot` 统一改用 |
| 第 468 行 `shouldAcceptLiveFix(Location)` | **新增**，三项仲裁：<br>① **Provider 优先级**：GPS 最近 15 秒内有有效点时，屏蔽 `NETWORK_PROVIDER` / `fused`，防止基站/Wi-Fi 或国产 ROM 坐标系（GCJ-02）与 GPS 来回拉扯；<br>② **精度门限**：丢弃 `acc > 65m` 的 GPS 冷漂移点及 `acc > 80m` 的粗劣网络点；<br>③ **双监听去重**：用 `lastPushedLocTime` 拦截 `Activity` 与 `RecService` 的重复/乱序回调 |
| 第 494 行 `pushLocation(Location, boolean cached)` | 新增 `cached` 标记：`bestLastKnown()` / `refreshLastKnown()`（第 1480 行）传入 `cached = true`，**仅更新前端蓝点，不进后台缓存、不进卡尔曼滤波、不落轨迹**；JSON 载荷同时输出 `"speed"` 与 `"sp"`（修复此前前端读 `o.sp` 恒为 `undefined`） |
| 第 550 行 `onServiceFix(Location)` | 前台（`appForeground == true`）**不再往 `bgFixes` 写点**，避免与前台实时轨迹重复及回前台补录乱序；仅当 `locListener` 超过 6 秒无回调时兜底推送 |
| 第 565 行 `collectBgFix(Location, ...)` | 增加 `lastBgFixTime` 严格单调去重与精度过滤（`!isGps && acc > 50f` 或 `isGps && acc > 65f` 丢弃） |
| 第 631 行 `setRecActive(boolean)` | 结束记录时同步清零 `lastBgFixTime` |

#### （3）前端算法与轨迹记录：`trailmesh/index.html`

| 位置 | 改动 |
|---|---|
| 第 5885 行 `geoDistM()` | **新增**：按真实纬度余弦计算米制距离，消除 `LATORIG=31.03°` 硬编码在非四川地区的 7%–12%+ 误差。已用于 `recDist()`、`addRecPoint()`、`drainBgFixes()`、`smoothRecTail()` |
| 第 7359 行 `GPF` | 滤波器状态新增 `lng0 / lat0 / mLng`（动态局部原点） |
| 第 7371 行 `gpfToGeo()` | **新增**：滤波器坐标 → 经纬度 |
| 第 7375 行 `gpsSmooth(lng,lat,acc,ts,replay)` | **重构**，见下方明细 |
| 第 7432 行 `window.__onLocation` | 定位回调改造，见下方明细 |
| 第 12500 行 `drainBgFixes()` | 补录调用 `gpsSmooth(..., true)`（第 12532 行），保留原始时间戳 |
| 第 12513 行 `isDup()` | 时空去重窗口由 `±15s` 收紧为 `±3s` 且 `<25m`，改用 `geoDistM()` |
| 第 12628 行 `recDist()` | 改用 `geoDistM()`；用「已定稿」折线重算里程（平滑后每段都变了，累加值必须跟着重算，否则里程虚高） |
| 第 12641 行 `smoothRecTail()` | **重写**：保角限偏高斯滤波，见下方明细 |
| 第 12703 行 `addRecPoint()` | 采点门限重构，见下方明细 |

**`gpsSmooth()` 重构要点**

- **动态局部原点**：每次播种/重播种记录 `GPF.lng0, GPF.lat0, GPF.mLng`，避免跨区域投影畸变。
- **保留补录时间戳**：新增 `replay` 参数；`replay=true` 时保留原始 `ts`，彻底解决补录点被改写为 `Date.now()` 导致速度爆炸的问题。实时点护栏由 5s 放宽到 15s。
- **保护跳点判定顺序**：跳点检测提前到更新 `GPF.t` 与 `GPF.ex/ey` **之前**，单帧毛刺不再污染滤波器；阈值随 `dt` 放宽为 `Math.max(30, Rw*3.5, 15*dt)`。
- **时间倒退保护**：新增 `t < GPF.t` 分支，返回当前滤波位置并标记 `reject`。
- **解除慢速锁死与弯道滞后**：正常移动过程噪声提升至 `q = 0.25 + 0.5*sp0`，`still` 仅适度降权（`R2 = R*R*3`）而非 7 倍锁死；新增 `mdev`（指数平滑位置与滤波器偏差）用于起步解冻与追赶。
- **重播种间隔**：由 8s 放宽到 12s。

**`window.__onLocation` 改造要点**

- `o.cached` 或超过 30s 的旧点仅刷新 UI 蓝点（提前 `return`），不进滤波器、不落轨迹。
- 非 GPS 且 `acc > 50m` 的粗劣网络点不进入轨迹记录。
- 兼容读取 `o.sp ?? o.speed`（修复速度恒为 0）。

**`addRecPoint()` 重构要点**

- **后台补录去重**：`replay` 模式下仅对「时间差 `<= 2.5s` 且距离 `< 25m`」的双流重叠点去重，移除此前「10 秒内一律丢弃」的误杀逻辑。
- **跳点/超速恢复**：速度上限调整为 `28 m/s`（约 100 km/h，兼容景区接驳车/缆车），与 `d > 250m && gapS < 60` 统一走 `farN >= 3` 断段重接（`brk = 1`），消除 30 秒死锁。
- **保留之字形拐弯**：移除 `d < 9m && cos < -0.45` 的误杀逻辑，仅剔除新点直接弹回上上个点 `2.5m` 内的单点毛刺。
- 采点门限：`dMin` 由 `clamp(acc*1.2, 2.5, 14)` 收紧为 `clamp(acc*0.7, 2.5, 10)`；`still` 放行条件由 `(t-last.t) > 25000 && d > 25` 调整为 `> 20000 && d > 15`。

**`smoothRecTail()` 重写要点**

- **快照读 + 写回**：先读取未平滑邻域快照（`orig[]`）再写入，消除原地串行覆盖造成的整条轨迹向后/向内偏移。
- **保角限偏高斯滤波**：半径收敛为 `r = 1..3`（3/5/7 点高斯加权，替代 11 点等权均值），`sigma = r*0.75 + 0.25`。
- **拐角保护**：按转向角 `cosA` 自动衰减平滑权重（`cosA < 0.5` 时 `alpha = clamp((cosA+1)/1.5, 0.15, 1)`）。
- **偏移钳位**：单点最大偏移限制在 `maxShift = clamp(k*0.8, 1.5, 5.0)` 米内，保证贴合实际轨迹。

### 2.4 阶段一的验证与遗留

**已完成（算法级无头 Chrome 单元测试）**

- 慢速步行（0.7 m/s，北京 40°N，历史补录模式）：未锁死，最大滤波滞后 `1.86m`
- 500m 单帧 GPS 毛刺：成功拦截（`reject=true`），未污染后续点
- 150° 急转之字形山路：7/7 个点全部保留，顶点偏移仅 `0.65m`
- 3 秒间隔后台补录：5/5 个点全部保留
- 300m 连续跳变恢复：连续 3 帧后自动以 `brk=1` 断段重接

**遗留问题**

1. ❌ **Java 改动未编译验证** —— 当时判断环境缺 Android SDK（只查了 `C:\hb-build\tc\sdk`，实际本机 SDK 在 `AppData\Local\Android\Sdk`）。→ **阶段三已补上，javac 编译通过**。
2. ⚠️ **「完整 index.html 加载无异常」是假阳性** —— 该结论当时不成立，详见第三章。

### 2.5 阶段一的中断情况

阶段一在 `16:36:01` 成功写出交接文档（当时的文件名 `docs/gps-track-fix-handover.md`，其内容已完整并入本文档）后，下一步即撞上配额耗尽：

```
Individual quota reached. Please upgrade your subscription to increase your limits.
Resets in 167h29m15s.  RESOURCE_EXHAUSTED (code 429)
```

因此**收尾消息未能发出**，用户当时以为「md 没输出出来」。实际上文件已完整落盘。

---

## 三、阶段二：黑屏事故（本次接手修复）

### 3.1 现象

用阶段一修复后的代码打包 APK，**进入主界面一片漆黑、完全无法操作**。

### 3.2 根因

`window.__onLocation()` 内 **`const staleFix` 在同一函数作用域被声明了两次**：

```js
const staleFix=!!o.cached||(Date.now()-(o.t||Date.now())>30000);  // 阶段一新增（带 o.cached 判断）
if(staleFix){ ...; return; }
...
const staleFix=Date.now()-(o.t||Date.now())>30000;               // 旧声明未删除 ← 致命
if(!o.reject&&!staleFix)recordTrackPoint(o);
```

`const` 重复声明属于 **SyntaxError（解析期错误）**，不是运行时错误：整个约 77 万字符的内联 `<script>` 一次性解析失败 → 页面**任何脚本都不执行** → 界面不渲染、点击无响应。

### 3.3 修复

删除 `trailmesh/index.html` 中 `__onLocation` 末尾那行重复的 `const staleFix` 声明（第 7507 行），保留上方带 `o.cached` 判断的声明（第 7436 行）与提前 `return` 逻辑；`recordTrackPoint` 处（第 7509 行）的 `!staleFix` 判断复用上方变量（该处恒为 `false`，语义不变）。已同步 `android/assets/index.html`。

**修复前后行号偏移**：该处由 2 行变为 3 行，其后内容整体 **+1 行**。本文档所有行号均为**修复后的当前值**。

**备份**：`trailmesh/index.html.bak_before_blackfix_20261210`、`android/assets/index.html.bak_before_blackfix_20261210`

### 3.4 为什么阶段一没发现（重要教训）

阶段一用无头 Chrome `--dump-dom` 做「全量页面加载测试」，并以「命令没报错」判定加载正常。

**但 `--dump-dom` 不会把 JS 语法错误打印到 stdout** —— 页面即使脚本完全没跑起来，命令退出码依然是 0，DOM 也会正常 dump 出静态 HTML 源码。**只看退出码必然漏判此类解析期错误。**

---

## 四、阶段三：接手后的验证与打包

### 4.1 验证矩阵

| 验证项 | 方法 | 修复前 | 修复后 |
|---|---|---|---|
| 内联脚本语法 | 提取 `<script>` 后 `node --check` | `Identifier 'staleFix' has already been declared` | ✅ 通过 |
| 页面真实渲染 | 无头 Chrome `--dump-dom` + DOM 节点断言 | ❌ **0 div / 0 canvas**（黑屏） | ✅ **811 div / 7 canvas / 113 svg** |
| 启动完成标志 | `window.__bootDone` | `false` | ✅ `true` |
| 控制台错误 / 未捕获异常 | CDP `Runtime.exceptionThrown` + `console.error` | — | ✅ **0** |
| `gpsSmooth()` 链路 | CDP 真实调用 | — | ✅ 10 个正常点全通过；500m 毛刺**正确拦截**；`replay` 正常 |
| 完整链路 | `startRec()` + 25 次 `__onLocation` | — | ✅ 25 点全落盘，`dist=214.9m`，`smoothRecTail()` 正常，**0 异常** |
| Java 编译 | `javac`（阶段一遗留项） | 未验证 | ✅ **8 个 Java 文件全部编译通过** |
| 打包 | 原版 `build-apk.sh` | 未执行 | ✅ 9 步全过 |
| APK 内容 | 解包校验 | — | ✅ `assets/index.html` 与修复后源码 md5 一致、`const staleFix` 仅 1 处；`classes.dex` 含 `shouldAcceptLiveFix` / `isFreshFix` / `lastBgFixTime` / `collectBgFix` / `lastPushedLocTime` |
| APK 签名 | `apksigner verify --print-certs` | — | ✅ 通过，沿用原 `release.keystore`（`CN=Hikers GPS`），**可直接覆盖升级** |

### 4.2 打包过程

本机工具链实际齐全，只是路径与 `build-apk.sh` 预期不符。已建目录联接（未复制文件）：

| 脚本预期路径 | 联接指向 |
|---|---|
| `C:\hb-build\tc\sdk` | `C:\Users\shimingxuan\AppData\Local\Android\Sdk`（build-tools 34.0.0 + platforms/android-34） |
| `C:\hb-build\tc\jdk-17.0.21+9` | `C:\Users\shimingxuan\Tools\jdk\jdk-17.0.21.0.2+1` |

**原版 `build-apk.sh` 一行未改即可跑通**，后续重新打包只需 `bash hikersgo_src/hikers-gps/build-apk.sh`。

> 注：`build-apk.sh` 会自动从 `trailmesh/index.html` 拷贝到 `android/assets/index.html` 再打包，因此**改 `trailmesh/index.html` 即可，不必手动同步 assets**。

---

## 五、交付物

| 交付物 | 路径 | 说明 |
|---|---|---|
| **交付包** | `HikersGo_v730_gpsfix_20261210_src+handover.zip`（2.95 MB，16 条目） | **本文档 + `hikersgo_src/` 源码**，不含 APK |
| **本文档** | `HANDOVER-gps-track-fix-20261210.md`（包根目录） | 完整交接（本文）；**已整合阶段一原始文档的全部内容**，原 `gps-track-fix-handover.md` 已合并后移除 |
| **APK（单独提供）** | `hikersgo_src/hikers-gps/Hikers_Go.apk` | 1,106,473 字节，已签名，可直接安装；**未纳入交付包** |
| 修复前备份 | `hikersgo_src/**/index.html.bak_before_blackfix_20261210` | 2 份，未纳入交付包 |
| 回归验证脚本 | `cdp_test.js` | CDP 驱动的渲染 + 运行时断言脚本，未纳入交付包，需要时单独索取 |

> 项目原有的其他文档（`docs/handover.md` v6.97 项目总交接、`docs/ui-audit.md` UI 审计、`hikers-gps/README.md`、`DESIGN.md`）与本次修复无关，**未纳入本交付包**，仍保留在工程目录中。

---

## 六、接手待办

1. **真机路测（最高优先级，尚未做）**
   - 室内 / 树荫下静止 2 分钟：观察是否还有「毛线团」漂移或起步卡死
   - 锁屏后台记录 15 分钟后亮屏：核对 `drainBgFixes` 补录点数是否连续、无重复与时间倒退
   - 盘山之字形小路（发卡弯）开启默认平滑度录制：核对轨迹与卫星底图/等高线的贴合度
   - 跨省/高纬度地区实测：验证 `geoDistM()` 修复后的里程与速度准确性
2. **回归测试**：在有 Playwright 的环境运行 `verify/v729.js`（注意脚本内 `p.goto(...)` 路径需指向当前工程目录）
3. **确认线上版本基线**：磁盘上另一个 APK（`D:\Antigravity Work\HikersGo\hikers-gps\Hikers_Go.apk`）来自**另一套 1.4MB 代码库**，与本次修复的 v730 源码（1.97MB）不是同一份，交接时需明确以哪套为准。

---

## 七、经验教训与回归自查清单

### 7.1 教训

1. **解析期错误 ≠ 运行时错误**。语法错误会让整段脚本静默失效，页面零渲染但不报任何「命令失败」。
2. **「命令退出码为 0」不能作为页面正常的证据**。必须做**真实渲染断言**（DOM 节点数 / 启动标志）+ **控制台错误捕获**。
3. **AI 代理的「验证通过」结论需要复核**。阶段一的「加载正常」结论就是在语法错误已存在的情况下得出的。
4. **改大文件时注意删除旧代码**。阶段一的根因就是「新增一行、忘记删旧一行」。

### 7.2 建议纳入 CI 的自查清单

1. 每次改动 `index.html` 后：提取内联脚本执行 `node --check` —— **能在打包前拦住致命语法错误**
2. 无头 Chrome 加载后断言：`window.__bootDone === true` 且 `document.querySelectorAll('div').length > 100`
3. 捕获 `Runtime.exceptionThrown` 与 `console.error`，数量必须为 0
4. Java 改动后必须跑一次 `javac`（或完整 `build-apk.sh`），不能只靠静态阅读

---

## 八、附录：关键代码位置索引（当前行号）

### `trailmesh/index.html`

| 行号 | 符号 | 说明 |
|---|---|---|
| 5885 | `geoDistM()` | 按真实纬度算米制距离 |
| 7359 | `GPF` | 卡尔曼滤波器状态（含动态原点） |
| 7371 | `gpfToGeo()` | 滤波坐标 → 经纬度 |
| 7375 | `gpsSmooth(lng,lat,acc,ts,replay)` | 二维卡尔曼滤波（核心） |
| 7432 | `window.__onLocation` | 原生定位回调入口 |
| 7436 | `const staleFix` | 旧点判定（**唯一声明处，黑屏修复点**） |
| 7509 | `recordTrackPoint(o)` 调用 | 落点入口 |
| 12500 | `drainBgFixes()` | 后台补录 |
| 12513 | `isDup()` | 补录时空去重 |
| 12532 | `gpsSmooth(..., true)` | 补录保留原始时间戳 |
| 12628 | `recDist()` | 里程重算 |
| 12641 | `smoothRecTail()` | 保角限偏高斯平滑 |
| 12703 | `addRecPoint()` | 轨迹采点门限 |
| 12775 | `recordTrackPoint()` | 采点包装 |

### `AndroidBridge.java`

| 行号 | 符号 | 说明 |
|---|---|---|
| 143–146 | `lastGpsFixElapsedMs` / `lastPushedLocTime` / `lastBgFixTime` | 仲裁状态字段 |
| 289 | `bestLastKnown()` | 系统缓存点（标记 `cached`） |
| 455 | `isFreshFix()` | 单调时钟新鲜度 |
| 468 | `shouldAcceptLiveFix()` | 多源仲裁 + 精度门限 + 双监听去重 |
| 494 | `pushLocation(loc, cached)` | 推送（含 cached 标记） |
| 550 | `onServiceFix()` | 服务侧定位回调 |
| 565 | `collectBgFix()` | 后台点采集（单调去重） |
| 631 | `setRecActive()` | 记录开关（清零去重状态） |
| 1480 | `refreshLastKnown()` | 回前台刷新缓存点 |

### `RecService.java`

| 行号 | 符号 | 说明 |
|---|---|---|
| 261 | `startServiceLocation()` | 服务定位注册 |
| 272–276 | 单调时钟新鲜度校验 | `elapsedRealtimeNanos`（`<=15s` / `>=-5s`） |
| 277 | `AndroidBridge.onServiceFix(loc)` | 交给桥接层 |
