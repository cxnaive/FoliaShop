# FoliaShop 1.4.0 验证记录 (2026-12-07)

验证环境：
- Java 25.0.5.1 / Gradle 9.3.1（产物字节码版本 `69`）
- Folia 26.2 build 7 + CraftEngine 26.9.2 + VaultUnlocked 2.20.1 + XConomy 2.26.3 + NBTAPI 2.16.1 + PlayerPoints 3.3.5 + 原生协议 776
- 数据库矩阵：H2 2.3.232、MySQL 8.4.11（Docker）、MariaDB 10.11.19（Docker，`database.type: mariadb`）

发布产物：`build/libs/folia_shop-1.4.0.jar`

Release SHA-256：`046ea95507dc7ee8ea924ef1566dbfe3fb1d171b5ae57d6ef408b09d2efc49ad`

Folia 26.2 SHA-256：`128a634192261cd38bb4a5dc54075018a0f896fd6c6f529e37dca6e99e32b3b3`

## 验证结果

1. **Gradle 构建与 JUnit 5 + H2 离线单元测试（30 / 30 PASS）**：
   - `./gradlew test shadowJar` 全部通过，0 失败、0 跳过；
   - 覆盖：`DatabaseManagerTest`（3 项，MySQL 与 MariaDB `5.5.5-` 握手前缀 `SKIP LOCKED` 能力识别）、`PlayerActionExecutorTest`（4 项，同 UUID 串行、跨 UUID 并发与队列隔离）、`GlobalShopSessionManagerTest`（2 项，会话覆盖退回与停服转邮箱）、`GlobalShopTransactionsTest`（5 项，双服并发抢购、过期拦截、批量收益领取原子防重与 `SKIP LOCKED` 过期批处理）、`ShopTransactionsTest`（5 项，DB 库存原子扣减、不限量改限量、热重载保库存、相对调库存、H2/MySQL 限购累加）、`GUIListenerTest`（7 项，只读/可编辑 GUI 点击与断线同步归还契约）、`GlobalShopPurchaseManagerTest`（3 项，XConomy 扣退款符号校验）、`ShopItemsGUITest`（1 项，价格/限购展示）。
2. **产物完整性**：确认 `folia_shop-1.4.0.jar` 字节码为 Java 25（major version `69`），不含 JUnit、Mockito、测试类或验证探针类。
3. **H2 单服端到端实服验证（11 / 11 PASS）**：
   - 真实启动隔离 Folia 26.2 + 全套依赖插件，校验 H2 建表与迁移初始化；
   - 系统商店购买校验日限/永久限购与金币+点券混合支付（`DIAMOND:2, EMERALD:1, bal=750, pts=80`）以及底部背包点击防吞物品；
   - 点券兑换经 `PlayerActionExecutor` 与玩家实体调度器完成（`30 pts -> +60 coins, bal=810, pts=50`）；
   - `SellGUI` 放入 `IRON_INGOT:6` 后直接断线，重连确认同步归还完好；
   - 批量出售日限截断（放入 6 个，仅售出 4 个 `+200 金币`，退回 2 个）；
   - 管理 GUI 草稿隔离 + 原子库存 `+10` + `/fshop reload` 保留实时库存；
   - 全球商店会话覆盖确认旧物品 `GOLD_INGOT:5` 完整退回，新物品 `LAPIS_LAZULI:3` 正常上架；
   - 满包购买全球商店商品自动进入待领取箱并通过 `/fshop returns` 领取（`bal=800, LAPIS_LAZULI:3`）；
   - 卖家快速三连击「领取全部收益」精确到账一次（`+190 金币 -> bal=665`）；
   - 停服后 `H2Tool` 离线核验库存与限购落库（`a_limited_diamond=13, c_unlimited_iron=-1, player_limit=2`），服务端日志零报错。
4. **MySQL 8.4.11 双服跨服实服验证（11 / 11 PASS）**：
   - 双服（`SERVER_A` / `SERVER_B`）同时接入隔离 MySQL 8.4.11，校验 4 个复合索引到位且双方识别 `支持 SKIP LOCKED`，首次建表无重复列迁移告警；
   - 系统商店 2 人跨服抢 `stock=1` 精确 1 胜 1 败（`A=1000, B=900, dbStock=0`）；**4 人跨双服抢 `stock=2`** 精确 2 胜 2 败（`bals=[1000,1000,920,920], dbStock=0`）；
   - 系统商店 `b_flip_emerald` 从 `-1` 改限量 `1` 后，旧缓存 `SERVER_B` 依然执行 DB 库存真相 `1 -> 0` 且 `reload` 保留 `0`；
   - **跨服购买限额 + 高频连点**：`LimitTraveler` 在 `SERVER_A` 买 1 个日限（`daily-limit=2`）与 1 个永久限购（`player-limit=2`）后切到 `SERVER_B`，分别瞬间连点 5 次 / 4 次，精确各放行 1 次（`daily_limits=2, player_item_limits=2, bal=900`）；
   - **跨服分类日售限额**：`LimitTraveler` 在 `SERVER_B` 出售 `+150` 金币后切 `SERVER_A` 售 4 个（价值 200），按剩余 100 精确截断（`+100` 并退回 `IRON_INGOT:2`），再售触发额度用完拦截并退回，DB `category_daily_sell_limits=250.00`、`f_sell_iron.stock=-1` 未被污染；
   - 全球商店双服抢购同一商品精确 1 胜 1 败（`A=1000, B=700, tx=1`）；卖家 `SERVER_A -> SERVER_B` 切服三连击领收益精确到账一次（`+285`）；
   - **全球商店跨服上架上限 + 下架/购买竞态**：跨服上架 2 件后第 3 件触发 `上架数量已达上限（2个）`（退还 20 上架费并归还 `COAL:4`）；随后 `SERVER_B` 下架与 `SERVER_A` 购买同时触发，严格互斥（本轮 `CANCEL@B` 胜出，买家余额 `1000` 未扣，DB `CANCELLED` + 1 退回 + 0 交易）；
   - 双服并行维护扫描 6 条过期上架，生成恰好 6 条无重复 `EXPIRED` 退回记录；双服日志与 MySQL 容器日志零异常。
5. **MariaDB 10.11.19 双服跨服实服验证（11 / 11 PASS）**：
   - 使用 `database.type: mariadb` 在双服共享 MariaDB 10.11.19 下全项通过（验证中发现并修复了 `DatabaseManager.init()` 未识别 `mariadb` 与 MariaDB `5.5.5-10.11.19-MariaDB` 握手前缀导致 `SKIP LOCKED` 误判的两个真实问题）；
   - 4 个复合索引到位且双服识别 `支持 SKIP LOCKED`；2 人抢 `stock=1`（`A=1000, B=900, dbStock=0`）、4 人抢 `stock=2`（`bals=[1000,1000,920,920], dbStock=0`）、不限量改限量与重载保护、跨服日限/永久限购 + 5x/4x 连点（`daily=2, player=2, bal=900`）、跨服分类日售限额截断与耗尽拦截（`cap=250, ironStock=-1`）、全球商店抢购（`A=1000, B=700, tx=1`）、切服三连击领收益（`+285`）、跨服上架上限 `max=2` + 下架/购买竞态（本轮 `BUY@A` 胜出，`BuyerA` 扣 100 收 `EMERALD:3`，卖家收到 `取消失败`，DB `SOLD` + 0 取消退回 + 1 交易）、双服 `SKIP LOCKED` 过期批处理（6 条唯一 `EXPIRED`）全部通过，双服与 MariaDB 容器日志零异常。

## 清理与边界

- 所有临时 Docker 数据库容器（`foliashop-qa-mysql`、`foliashop-qa-mariadb`）已检查日志并停止删除，`docker ps -a` 无残留，未触碰任何生产服务器或业务库。
- 实服运行证据保留在 `/tmp/foliashop-*` 临时目录（不纳入 Git 仓库）。本轮未覆盖扭蛋机（Aiyatsbus 附魔书扭蛋 / 展示实体）场景。
