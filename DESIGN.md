# DESIGN.md · Hikers Go 视觉系统（v6.99 起 · impeccable 配色规范）

## 颜色策略
Restrained（产品默认）：低饱和中性色阶 + 唯一琥珀 accent（≤10%，仅主操作/选中/状态）。
物理场景句：正午山脊强光下戴偏光镜扫一眼航向，深夜帐篷头灯下凑近看等高线——浅色主题抗眩光高对比，深色主题禁纯黑（oklch L 12–18%，防头灯泛光）。

## 令牌架构（trailmesh/index.html 顶部 :root）
- **原始层**（每主题重定义）：`--bg / --panel-solid / --card / --sunken`（表面 4 级）、`--text / --muted / --faint`（文字 3 级）、`--accent / --on-accent`、语义 6 色（amber/green/blue/red/pink/violet，仅状态与地图数据）
- **派生层**（全局定义一次，自动跟随主题）：`--panel`（panel-solid 88–94% 透明）、`--line`/`--line2`（text 8%/18%）、`--accent-soft`/`--accent-bd`（accent 13%/33%）
- 颜色在 **OKLCH 空间**设计（scratch/palette.py 负责换算与 WCAG 验证），落盘为 hex；中性色微色度 0.003–0.02 朝主题色相；**全表无纯 #000/#fff**
- 表面层级：深色 sunken(L12)<bg(L16)<panel(L21)<card(L25)；浅色 sunken(L90)>bg(L95)<panel(L98)≈card(L97)

## 8 套主题（原始层 hex 见 index.html 注释）
| 主题 | 色相倾向 | accent |
|---|---|---|
| 深灰（默认） | 暖 80 | 琥珀 #c59d5d |
| 墨蓝 | 冷 250 | 钢蓝 #85a9cc |
| 白色 | 冷 245 微 | 钢青 #41668d |
| 暖砂 | 暖 85 微 | 陶土 #94643a |
| 灰色 | 250 近中性 | 石板 #4a5c74 |
| 咖色 | 暖 60 微 | 烘焙 #885531 |
| 雾蓝 | 冷 245 微 | 海蓝 #296898 |
| 苔绿 | 绿 140 微 | 叶绿 #497032 |

## 对比度基准（Playwright 实测 8/8 通过）
text ≥13:1 · muted ≥5:1 · faint ≥4.5:1 · on-accent ≥4.6:1（均高于 WCAG AA；text 达 AAA）

## 取反 chrome
拖动滑块与底栏选中底板：`background:var(--text); color:var(--bg)`——深色=暖白块深字、浅色=深块浅字，随主题自动着色。
注意：样式表历史规则（如 `body.light #tabInd`）特异性更高，覆盖时需同特异性 + 后置声明。

## 保留的功能色
地图数据色（队友箭头/图例/缩略图/头像）、SOS 实底红（紧急语义）、状态点/角标、地图家具（比例尺、日间地球球体、媒体画布）的功能性黑白。
