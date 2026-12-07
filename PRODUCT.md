# PRODUCT.md · Hikers Go（impeccable 上下文 · 由代码库与会话推断，可再跑 /impeccable teach 校准）

- **Register**: Product（工具型 App UI，设计服务于任务）
- **Users**: 徒步 / 越野 / 外勤人员，进山后无信号环境；戴手套、强光或头灯下单手快速操作
- **Product Purpose**: 安卓单机户外导航：无网蓝牙 Mesh 组队、离线地图与矢量等高线、轨迹记录共享、标点串联引导、SOS 求救。不注册、不联网、不上传位置
- **Brand Personality**: 沉稳、精确、耐候——石墨仪器面板，黄昏山路的一点琥珀（头灯 / 等高线色）
- **Anti-references**: 消费级旅游 App 的大图海报风；SaaS 仪表盘的蓝紫渐变；运动 App 的霓虹激励色
- **Design Principles**:
  1. 颜色只承载信息：语义色=状态、accent=主操作/选中、地图数据色=真实数据，拒绝装饰色
  2. 强光与头灯下可读优先：浅色主题高对比抗眩光，深色主题禁纯黑防泛光
  3. 防误触与手套操作：关键动作拖动/长按确认，触控目标大
  4. 单文件离线交付：一切 UI 由 trailmesh/index.html 承载，不引外部资源
- **Accessibility**: WCAG AA 起步（文字 4.5:1 / UI 3:1），主题令牌实测 text ≥13:1、faint ≥4.5:1；8 套主题全部达标
