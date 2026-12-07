# FoliaShop Folia 26.2 自动化验证

## 离线单元测试（JUnit 5 + H2 内存库）

```sh
./gradlew test shadowJar
```

生产产物 `build/libs/folia_shop-1.4.0.jar` 不包含测试代码、测试依赖或验证探针。

## 独立实服探针

`validation/folia/probe/` 为独立 Gradle 工程，仅用于隔离服内的测试夹具准备与独立观测（背包物品汇总、满包填充、XConomy 余额、PlayerPoints 点券、权限设置），不依赖或调用任何 FoliaShop 内部类。探针启用时强制校验 `server-ip=127.0.0.1` 与 `-Dfoliashop.validation=true`。

```sh
./gradlew -p validation/folia/probe build
```

## 单服 H2 端到端实服验证 (`validate.mjs`)

每轮在 `/tmp/foliashop-h2-*` 创建全新隔离 Folia 26.2 服务（仅绑定 `127.0.0.1`），通过原生协议 776 客户端实测：
- 系统商店限购（每日限购 + 永久限购 + 金币/点券混合支付）与底部背包防吞物品；
- 点券兑换通过 `PlayerActionExecutor` + 玩家实体调度器执行（无 `GlobalRegionScheduler` 跨线程问题）；
- `SellGUI` 放入物品后直接断线同步归还背包；
- 批量出售每日上限截断并退回超额物品；
- 管理 GUI 草稿隔离（不污染线上商品）、原子库存增减（`+10`）与 `reload` 不覆盖实时库存；
- 全球商店会话覆盖退回旧物品（防止双 `markConsumed` 吞物品）；
- 全球商店满包购买自动进入待领取列表（`global_shop_returns`），通过 `/fshop returns` 领取；
- 全球商店「领取全部收益」快速三连击防重复发钱（精确到账一次）；
- 停服后通过 `H2Tool.java` 离线直查 H2 库状态与服务端日志零报错校验。

```sh
FS_FOLIA_JAR=/path/to/folia-26.2-7.jar \
FS_MOJANG_JAR=/path/to/mojang_26.2.jar \
FS_LIBRARIES_DIR=/path/to/libraries \
FS_CRAFTENGINE_JAR=/path/to/craft-engine-paper-plugin.jar \
FS_CRAFTENGINE_LIBS_DIR=/path/to/CraftEngine/libs \
FS_XCONOMY_JAR=/path/to/XConomy.jar \
FS_VAULT_JAR=/path/to/VaultUnlocked.jar \
FS_NBTAPI_JAR=/path/to/NBTAPI.jar \
FS_PLAYERPOINTS_JAR=/path/to/PlayerPoints.jar \
FS_PROTOCOL_DIR=/path/to/protocol-dependencies \
FS_PORT=25689 \
node validation/folia/validate.mjs
```

## 双服 MySQL / MariaDB 跨服并发实服验证 (`validate-mysql.mjs`)

在独立隔离数据库上同时启动 `SERVER_A` 与 `SERVER_B` 两台 Folia 26.2 测试服（共享 MySQL / MariaDB 与 XConomy），实测 11 项跨服场景：
- 建表、4 个复合索引创建与 `FOR UPDATE SKIP LOCKED` 能力自动探测（支持 `FS_DB_TYPE=mysql` 与 `FS_DB_TYPE=mariadb`）；
- 系统商店 2 人跨服抢购最后 1 件库存（精确 1 胜 1 败，DB 库存为 0）与 **4 人跨双服同时抢购 `stock=2`**（精确 2 胜 2 败、余额扣款与背包物品严格一致）；
- 系统商店不限量（`-1`）改限量（`1`）后，未重载旧缓存的 `SERVER_B` 依然以 DB 库存为唯一真相，且 `reload` 保留实时库存；
- **跨服切服限购共享 + 高频连点防突破**：`SERVER_A` 买 1 件日限（`daily-limit: 2`）和 1 件永久限购（`player-limit: 2`）→ 切 `SERVER_B` 分别瞬间连点 5 次 / 4 次，验证 MySQL/MariaDB `ON DUPLICATE KEY UPDATE` 与 `PlayerActionExecutor` 严格仅放行剩余 1 次；
- **跨服分类每日出售金额限额（`category_daily_sell_limits`）**：`SERVER_B` 售 150 → 切 `SERVER_A` 尝试售 200（剩余 100）被精确截断并退回超额物品 → 再售直接拦截并退回，不限量回收商品库存保持 `-1`；
- 全球商店同一商品双服同时点击抢购（精确 1 胜 1 败，失败方不扣钱，仅 1 条交易记录）；
- 卖家 `SERVER_A` 上架后切服到 `SERVER_B` 并快速三连击「领取全部收益」，精确到账一次；
- **全球商店跨服最大上架数（`max-listings-per-player: 2`）拦截 + 跨服「下架 vs 购买」并发竞态**：跨服上架 2 件后第 3 件被拦截并退还上架费与物品，随后 `SERVER_B` 点击取消上架与 `SERVER_A` 点击购买同时触发，校验严格互斥；
- 双服并行维护任务使用 `FOR UPDATE SKIP LOCKED` 原子处理 6 条过期上架，生成恰好 6 条无重复 `EXPIRED` 退回记录；
- 双服日志与数据库容器日志零异常检查。

```sh
FS_FOLIA_JAR=/path/to/folia-26.2-7.jar \
FS_MOJANG_JAR=/path/to/mojang_26.2.jar \
FS_LIBRARIES_DIR=/path/to/libraries \
FS_CRAFTENGINE_JAR=/path/to/craft-engine-paper-plugin.jar \
FS_CRAFTENGINE_LIBS_DIR=/path/to/CraftEngine/libs \
FS_XCONOMY_JAR=/path/to/XConomy.jar \
FS_VAULT_JAR=/path/to/VaultUnlocked.jar \
FS_NBTAPI_JAR=/path/to/NBTAPI.jar \
FS_PLAYERPOINTS_JAR=/path/to/PlayerPoints.jar \
FS_PROTOCOL_DIR=/path/to/protocol-dependencies \
FS_DB_TYPE=mariadb \
FS_MYSQL_CLI=mariadb \
FS_MYSQL_HOST=127.0.0.1 \
FS_MYSQL_PORT=23329 \
FS_MYSQL_DB=foliashop_qa \
FS_MYSQL_USER=foliashop_qa \
FS_MYSQL_PASS=qa_test_only \
FS_MYSQL_CONTAINER=foliashop-qa-mariadb \
FS_PORT_A=25693 \
FS_PORT_B=25694 \
node validation/folia/validate-mysql.mjs
```

最新验证记录：[2026-12-07 验证报告](runs/2026-12-07-validation.md)。
