// Isolated single-server Folia 26.2 + H2 end-to-end validation for FoliaShop (loopback 127.0.0.1 only).
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { execFileSync, spawn } from 'node:child_process';
import {
  cpSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync,
} from 'node:fs';
import { createRequire } from 'node:module';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';

const projectRoot = resolve(import.meta.dirname, '../..');
const pluginJar = resolve(process.env.FS_PLUGIN_JAR ?? join(projectRoot, 'build/libs/folia_shop-1.4.0.jar'));
const probeJar = resolve(process.env.FS_PROBE_JAR ?? join(projectRoot, 'validation/folia/probe/build/libs/foliashop-validation-probe-1.0.0.jar'));
const h2ToolPath = resolve(join(projectRoot, 'validation/folia/H2Tool.java'));

const foliaJar = resolve(process.env.FS_FOLIA_JAR);
const mojangJar = process.env.FS_MOJANG_JAR ? resolve(process.env.FS_MOJANG_JAR) : null;
const librariesDir = process.env.FS_LIBRARIES_DIR ? resolve(process.env.FS_LIBRARIES_DIR) : null;
const craftEngineJar = resolve(process.env.FS_CRAFTENGINE_JAR);
const craftEngineLibsDir = process.env.FS_CRAFTENGINE_LIBS_DIR ? resolve(process.env.FS_CRAFTENGINE_LIBS_DIR) : null;
const xconomyJar = resolve(process.env.FS_XCONOMY_JAR);
const vaultJar = resolve(process.env.FS_VAULT_JAR);
const nbtApiJar = resolve(process.env.FS_NBTAPI_JAR);
const playerPointsJar = resolve(process.env.FS_PLAYERPOINTS_JAR);
const protocolDir = resolve(process.env.FS_PROTOCOL_DIR);
const port = Number(process.env.FS_PORT ?? 25690);

for (const [label, path] of [
  ['pluginJar', pluginJar], ['probeJar', probeJar], ['foliaJar', foliaJar],
  ['craftEngineJar', craftEngineJar], ['xconomyJar', xconomyJar], ['vaultJar', vaultJar],
  ['nbtApiJar', nbtApiJar], ['playerPointsJar', playerPointsJar], ['protocolDir', protocolDir],
]) {
  assert.ok(existsSync(path), `Missing required artifact ${label}: ${path}`);
}

const require = createRequire(join(protocolDir, 'package.json'));
const mc = require('minecraft-protocol');
const nbt = require('prismarine-nbt');

const sha256 = file => createHash('sha256').update(readFileSync(file)).digest('hex');
const delay = ms => new Promise(r => setTimeout(r, ms));

function offlineUuid(username) {
  const bytes = createHash('md5').update(`OfflinePlayer:${username}`, 'utf8').digest();
  bytes[6] = (bytes[6] & 0x0f) | 0x30;
  bytes[8] = (bytes[8] & 0x3f) | 0x80;
  const hex = bytes.toString('hex');
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
}

function plain(value) {
  const text = value?.type ? nbt.simplify(value) : value;
  if (typeof text === 'string') return text.replace(/\u00a7[0-9a-fk-or]/gi, '');
  if (Array.isArray(text)) return text.map(plain).join('');
  if (text && typeof text === 'object') {
    return [text.text ?? text.translate ?? '', ...(text.with ?? []), ...(text.extra ?? [])].map(plain).join('');
  }
  return '';
}

const serverDir = mkdtempSync(join(tmpdir(), 'foliashop-h2-'));
const pluginsDir = join(serverDir, 'plugins');
const fsDir = join(pluginsDir, 'FoliaShop');
mkdirSync(fsDir, { recursive: true });
mkdirSync(join(pluginsDir, 'XConomy/playerdata'), { recursive: true });
mkdirSync(join(serverDir, 'cache'), { recursive: true });

cpSync(foliaJar, join(serverDir, 'server.jar'));
if (mojangJar && existsSync(mojangJar)) cpSync(mojangJar, join(serverDir, 'cache/mojang_26.2.jar'));
if (librariesDir && existsSync(librariesDir)) cpSync(librariesDir, join(serverDir, 'libraries'), { recursive: true });

cpSync(pluginJar, join(pluginsDir, 'FoliaShop.jar'));
cpSync(probeJar, join(pluginsDir, 'FoliaShopValidationProbe.jar'));
cpSync(craftEngineJar, join(pluginsDir, 'CraftEngine.jar'));
if (craftEngineLibsDir && existsSync(craftEngineLibsDir)) {
  mkdirSync(join(pluginsDir, 'CraftEngine'), { recursive: true });
  cpSync(craftEngineLibsDir, join(pluginsDir, 'CraftEngine/libs'), { recursive: true });
}
cpSync(xconomyJar, join(pluginsDir, 'XConomy.jar'));
cpSync(vaultJar, join(pluginsDir, 'Vault.jar'));
cpSync(nbtApiJar, join(pluginsDir, 'NBTAPI.jar'));
cpSync(playerPointsJar, join(pluginsDir, 'PlayerPoints.jar'));

writeFileSync(join(serverDir, 'eula.txt'), 'eula=true\n');
writeFileSync(
  join(serverDir, 'server.properties'),
  [
    'server-ip=127.0.0.1',
    `server-port=${port}`,
    'online-mode=false',
    'enforce-secure-profile=false',
    'view-distance=2',
    'simulation-distance=2',
    'spawn-protection=0',
    'level-type=minecraft:flat',
    'generator-settings={"layers":[{"block":"minecraft:bedrock","height":1},{"block":"minecraft:dirt","height":2},{"block":"minecraft:grass_block","height":1}],"biome":"minecraft:plains"}',
    'generate-structures=false',
    'max-players=6',
  ].join('\n') + '\n',
);
writeFileSync(
  join(serverDir, 'ops.json'),
  JSON.stringify([
    { uuid: offlineUuid('ShopAdmin'), name: 'ShopAdmin', level: 4, bypassesPlayerLimit: false },
    { uuid: offlineUuid('ShopBuyer'), name: 'ShopBuyer', level: 4, bypassesPlayerLimit: false },
    { uuid: offlineUuid('ShopSeller'), name: 'ShopSeller', level: 4, bypassesPlayerLimit: false },
  ], null, 2),
);

writeFileSync(
  join(fsDir, 'config.yml'),
  [
    'database:',
    '  type: h2',
    '  timezone: "Asia/Shanghai"',
    '  h2:',
    '    filename: foliashop',
    'economy:',
    '  enabled: true',
    '  currency-name: "金币"',
    '  currency-format: "{amount} {currency}"',
    '  exchange:',
    '    enabled: true',
    '    rate: 2.0',
    'globalshop:',
    '  enabled: true',
    '  tax-rate: 0.05',
    '  rental-period-days: 7',
    '  listing-fee: 25.0',
    '  max-listings-per-player: 5',
    '  expired-retain-days: 30',
    '  maintenance-enabled: true',
    'gui:',
    '  titles:',
    '    main-menu: "<dark_gray>主菜单"',
    '    shop: "<green>系统商店"',
    '    globalshop: "<dark_purple>全球商店"',
    '    globalshop-submit: "<blue>上架物品"',
    '    globalshop-returns: "<gold>待领取物品"',
    '    globalshop-manage: "<green>我的上架"',
    '  decoration:',
    '    border: { material: "minecraft:black_stained_glass_pane", name: " " }',
    '    close: { material: "minecraft:barrier", name: "<red>关闭" }',
    '    back: { material: "minecraft:arrow", name: "<yellow>返回" }',
    '    next-page: { material: "minecraft:paper", name: "<green>下一页" }',
    '    prev-page: { material: "minecraft:paper", name: "<green>上一页" }',
    '    confirm: { material: "minecraft:lime_wool", name: "<green>确认" }',
    '    cancel: { material: "minecraft:red_wool", name: "<red>取消" }',
    'messages:',
    '  prefix: "<gold>[商店] <reset>"',
    '  no-permission: "<red>无权限"',
    '  feature-disabled: "<red>该功能未启用"',
    '  config-reloaded: "<green>配置已重载"',
    '  purchase-success: "<green>成功购买 {item} x{amount}，花费 {cost} {currency}"',
    '  purchase-success-points: "<green>成功购买 {item} x{amount}，花费 {points} 点券"',
    '  purchase-success-mixed: "<green>成功购买 {item} x{amount}，花费 {cost} {currency} + {points} 点券"',
    '  sell-success-batch: "<green>成功出售 {count} 种共 {total} 个，获得 {reward} {currency}"',
  ].join('\n') + '\n',
);

writeFileSync(
  join(fsDir, 'shop.yml'),
  [
    'enabled: true',
    'title: "系统商店"',
    'allow-sell: true',
    'log-transactions: true',
    'sell-system:',
    '  enabled: true',
    '  add-stock-on-sell: true',
    'categories:',
    '  qa_cat:',
    '    name: "测试分类"',
    '    icon: "minecraft:diamond"',
    '    slot: 10',
    '    daily-sell-limit: 200.0',
    'items:',
    '  a_limited_diamond:',
    '    item: "minecraft:diamond"',
    '    buy-price: 100.0',
    '    sell-price: 50.0',
    '    stock: 5',
    '    category: "qa_cat"',
    '    slot: 10',
    '    daily-limit: 2',
    '    player-limit: 4',
    '  b_mixed_emerald:',
    '    item: "minecraft:emerald"',
    '    buy-price: 50.0',
    '    buy-points: 20',
    '    sell-price: 0',
    '    stock: -1',
    '    category: "qa_cat"',
    '    slot: 11',
    '  c_unlimited_iron:',
    '    item: "minecraft:iron_ingot"',
    '    buy-price: 20.0',
    '    sell-price: 50.0',
    '    stock: -1',
    '    category: "qa_cat"',
    '    slot: 12',
  ].join('\n') + '\n',
);

writeFileSync(
  join(fsDir, 'gacha.yml'),
  [
    'enabled: false',
    'machines: {}',
  ].join('\n') + '\n',
);
writeFileSync(join(fsDir, 'shop_example.yml'), '{}\n');
writeFileSync(join(fsDir, 'gacha_example.yml'), '{}\n');

class ManagedServer {
  constructor(dir) {
    this.dir = dir;
    this.proc = null;
    this.lines = [];
  }

  async start() {
    this.lines = [];
    this.proc = spawn(
      'java',
      [
        '-Xms256M', '-Xmx1024M', '-XX:ActiveProcessorCount=2',
        '-Dfile.encoding=UTF-8', '-Dfoliashop.validation=true',
        '-jar', 'server.jar', '--nogui',
      ],
      { cwd: this.dir, stdio: ['pipe', 'pipe', 'pipe'] },
    );
    const onData = chunk => {
      for (const line of chunk.toString('utf8').split(/\r?\n/)) {
        if (!line) continue;
        this.lines.push(line);
        if (line.includes('FoliaShop') || line.includes('FSPROBE') || line.includes('ERROR') || line.includes('SEVERE') || line.includes('Exception')) {
          console.log('[SERVER]', line);
        }
      }
    };
    this.proc.stdout.on('data', onData);
    this.proc.stderr.on('data', onData);
    const deadline = Date.now() + 120_000;
    while (Date.now() < deadline) {
      if (this.proc.exitCode !== null) throw new Error(`Server exited early: ${this.proc.exitCode}`);
      if (this.lines.some(l => (l.includes('已加载') && l.includes('个商店商品')) || l.includes('普通商店已禁用，跳过加载与数据库同步'))) {
        assert.ok(this.lines.some(l => l.includes('FoliaShop 插件已启用')), 'FoliaShop did not enable');
        await delay(500);
        return;
      }
      await delay(200);
    }
    throw new Error('Server timed out starting');
  }

  sendConsole(cmd) {
    this.proc.stdin.write(`${cmd}\n`);
  }

  async waitLog(pattern, fromIndex = 0, timeout = 15_000) {
    const deadline = Date.now() + timeout;
    while (Date.now() < deadline) {
      const hit = this.lines.slice(fromIndex).find(l => (typeof pattern === 'string' ? l.includes(pattern) : pattern.test(l)));
      if (hit) return hit;
      await delay(100);
    }
    throw new Error(`Timeout waiting log ${pattern}`);
  }

  async probe(cmd, expectSubstr) {
    const idx = this.lines.length;
    this.sendConsole(`fsprobe ${cmd}`);
    return this.waitLog(expectSubstr, idx, 10_000);
  }

  async bal(player) {
    const line = await this.probe(`bal ${player}`, `FSPROBE bal ${player} `);
    return Number(line.split(`FSPROBE bal ${player} `)[1].trim());
  }

  async points(player) {
    const line = await this.probe(`points ${player}`, `FSPROBE points ${player} `);
    return Number(line.split(`FSPROBE points ${player} `)[1].trim());
  }

  async stop() {
    if (!this.proc || this.proc.exitCode !== null) return;
    this.proc.stdin.write('stop\n');
    const deadline = Date.now() + 30_000;
    while (Date.now() < deadline) {
      if (this.proc.exitCode !== null) return;
      await delay(200);
    }
    this.proc.kill('SIGKILL');
  }
}

const activeBots = [];

class ProtocolBot {
  constructor(username) {
    this.username = username;
    this.messages = [];
    this.windows = [];
    this.current = null;
    this.position = null;
    this.ended = false;
    this.error = null;
    activeBots.push(this);
  }

  async connect() {
    this.client = mc.createClient({
      host: '127.0.0.1',
      port,
      username: this.username,
      version: '26.2',
      auth: 'offline',
      disableChatSigning: true,
      hideErrors: true,
      clientSettings: { locale: 'zh_cn', viewDistance: 2 },
    });
    this.client.on('error', err => { this.error = err; });
    this.client.on('end', () => { this.ended = true; });
    this.client.on('kick_disconnect', pkt => { this.error = new Error(plain(pkt.reason)); });
    this.client.on('position', pkt => {
      const old = this.position ?? { x: 0, y: 0, z: 0, yaw: 0, pitch: 0 };
      this.position = Object.fromEntries(
        ['x', 'y', 'z', 'yaw', 'pitch'].map(k => [k, pkt[k] + (pkt.flags?.[k] ? old[k] : 0)]),
      );
      this.client.write('teleport_confirm', { teleportId: pkt.teleportId });
      this.client.write('player_loaded', {});
      this.client.write('position_look', { ...this.position, flags: { onGround: true, hasHorizontalCollision: false } });
    });
    this.client.on('chunk_batch_finished', () => this.client.write('chunk_batch_received', { chunksPerTick: 16 }));
    this.client.on('system_chat', pkt => {
      const msg = plain(pkt.content);
      this.messages.push(msg);
      console.log(`[CHAT:${this.username}]`, msg);
    });
    this.client.on('open_window', pkt => {
      const w = { id: pkt.windowId, title: plain(pkt.windowTitle), stateId: null, items: null };
      this.windows.push(w);
      this.current = w;
    });
    this.client.on('window_items', pkt => {
      if (pkt.windowId === this.current?.id) {
        this.current.stateId = pkt.stateId;
        this.current.items = pkt.items;
      }
    });
    this.client.on('set_slot', pkt => {
      if (pkt.windowId === this.current?.id && this.current.items) {
        this.current.stateId = pkt.stateId;
        this.current.items[pkt.slot] = pkt.item;
      }
    });
    this.ticker = setInterval(() => {
      if (this.client?.state === 'play' && !this.ended) this.client.write('tick_end', {});
    }, 50);
    await this.wait('spawn', () => this.position !== null, 15_000);
    await delay(300);
  }

  async wait(label, pred, timeout = 15_000) {
    const end = Date.now() + timeout;
    while (Date.now() < end) {
      if (this.error) throw this.error;
      if (this.ended) throw new Error(`${this.username} disconnected waiting for ${label}`);
      if (pred()) return;
      await delay(50);
    }
    throw new Error(`Timeout (${this.username}): ${label}`);
  }

  chat(text) { this.client.chat(text); }

  async waitChat(substr, fromIndex = 0, timeout = 15_000) {
    await this.wait(`chat "${substr}"`, () => this.messages.slice(fromIndex).some(m => m.includes(substr)), timeout);
  }

  async waitWindow(titleSubstr, fromIndex = 0, timeout = 12_000) {
    await this.wait(
      `window "${titleSubstr}"`,
      () => this.windows.slice(fromIndex).some(w => w.title.includes(titleSubstr) && w.items),
      timeout,
    );
    return this.windows.slice(fromIndex).find(w => w.title.includes(titleSubstr) && w.items);
  }

  click(win, slot, mouseButton = 0, mode = 0) {
    this.client.write('window_click', {
      windowId: win.id, stateId: win.stateId ?? 0, slot, mouseButton, mode, changedSlots: [], cursorItem: undefined,
    });
  }

  async closeWindow() {
    if (this.current) {
      this.client.write('close_window', { windowId: this.current.id });
      this.current = null;
      await delay(200);
    }
  }

  async disconnect() {
    if (this.ticker) clearInterval(this.ticker);
    if (this.client && !this.ended) {
      this.client.end('done');
      await delay(300);
    }
  }
}

function queryH2Offline(sql) {
  const h2Jar = join(serverDir, 'libraries/com/h2database/h2/2.3.232/h2-2.3.232.jar');
  assert.ok(existsSync(h2Jar), `H2 jar not found in server libraries: ${h2Jar}`);
  const dbPath = join(fsDir, 'data/foliashop');
  return execFileSync('java', ['-cp', h2Jar, h2ToolPath, dbPath, 'query', sql], { encoding: 'utf8' }).trim();
}

const report = {
  serverDir,
  pluginJarSha256: sha256(pluginJar),
  checks: [],
};
const pass = (name, detail = '') => {
  report.checks.push({ name, detail });
  console.log('PASS', name, detail ? `- ${detail}` : '');
};

const server = new ManagedServer(serverDir);

try {
  await server.start();
  pass('h2-server-boot-and-schema-init');

  // 1) ShopBuyer: buy finite stock + daily limit + H2 player_item_limits + mixed coin/points + bottom-slot safety
  const buyer = new ProtocolBot('ShopBuyer');
  await buyer.connect();
  await server.probe('clearinv ShopBuyer', 'FSPROBE clearinv ShopBuyer done');
  await server.probe('setbal ShopBuyer 1000', 'FSPROBE setbal ShopBuyer 1000');
  await server.probe('setpoints ShopBuyer 100', 'FSPROBE setpoints ShopBuyer 100');
  await delay(200);

  {
    let w = buyer.windows.length;
    buyer.chat('/shop');
    const catWin = await buyer.waitWindow('系统商店', w);
    w = buyer.windows.length;
    buyer.click(catWin, 10);
    const itemsWin = await buyer.waitWindow('测试分类', w);

    // Clicking bottom player inventory slot 55 (local slot 10) must NOT buy!
    const mBefore = buyer.messages.length;
    buyer.click(itemsWin, 55);
    await delay(400);
    assert.equal(await server.bal('ShopBuyer'), 1000, 'Bottom inventory click must never trigger purchase');
    assert.equal(buyer.messages.slice(mBefore).filter(m => m.includes('成功购买')).length, 0);

    // Buy 2 finite-stock diamonds (hits daily-limit=2, tests H2 player_item_limits MERGE)
    let m = buyer.messages.length;
    buyer.click(itemsWin, 10);
    await buyer.waitChat('成功购买', m);
    m = buyer.messages.length;
    buyer.click(itemsWin, 10);
    await buyer.waitChat('成功购买', m);

    // 3rd buy must fail daily limit!
    m = buyer.messages.length;
    buyer.click(itemsWin, 10);
    await buyer.waitChat('今日购买限额已满', m);

    // Buy 1 mixed coin+points emerald (50 coins + 20 points)
    m = buyer.messages.length;
    buyer.click(itemsWin, 11);
    await buyer.waitChat('成功购买', m);

    await buyer.closeWindow();
    await delay(300);

    const inv = await server.probe('inv ShopBuyer', 'FSPROBE inv ShopBuyer ');
    assert.ok(inv.includes('DIAMOND:2') && inv.includes('EMERALD:1'), `Unexpected buyer inv: ${inv}`);
    assert.equal(await server.bal('ShopBuyer'), 750);
    assert.equal(await server.points('ShopBuyer'), 80);
    pass('h2-shop-buy-limits-mixed-payment-bottom-slot', 'DIAMOND:2, EMERALD:1, bal=750, pts=80');
  }

  // 2) Points exchange via MainMenu -> Chat -> PlayerActionExecutor (off GlobalRegionScheduler)
  {
    let w = buyer.windows.length;
    buyer.chat('/foliashop');
    const mainWin = await buyer.waitWindow('主菜单', w);
    await delay(300); // allow async points load on player thread
    const m = buyer.messages.length;
    buyer.click(mainWin, 21);
    await buyer.waitChat('请输入要兑换的', m);
    buyer.chat('30');
    await buyer.waitChat('兑换成功', m);
    await delay(200);
    assert.equal(await server.points('ShopBuyer'), 50);
    assert.equal(await server.bal('ShopBuyer'), 810);
    pass('h2-points-exchange-via-player-executor', '30 pts -> +60 coins, bal=810, pts=50');
  }

  // 3) SellGUI: (a) close without confirm while disconnecting synchronously returns items; (b) daily sell limit truncation + unlimited stock protection
  {
    await server.probe('clearinv ShopBuyer', 'FSPROBE clearinv ShopBuyer done');
    await server.probe('give ShopBuyer IRON_INGOT 6', 'FSPROBE give ShopBuyer IRON_INGOT 6 done');
    await delay(200);

    // (a) Put 6 iron into SellGUI, then DISCONNECT immediately without closing first!
    let w = buyer.windows.length;
    buyer.chat('/foliashop sell');
    const sellWin = await buyer.waitWindow('出售物品', w);
    buyer.click(sellWin, 81); // pick up from hotbar 0
    await delay(150);
    buyer.click(sellWin, 10); // place into sell slot 10
    await delay(250);
    // Disconnect while SellGUI is open — synchronous onInventoryClose must save all 6 iron before PlayerData save!
    await buyer.disconnect();
    await delay(500);

    // Reconnect and verify ALL 6 iron ingots survived!
    const buyer2 = new ProtocolBot('ShopBuyer');
    await buyer2.connect();
    const invAfterReconnect = await server.probe('inv ShopBuyer', 'FSPROBE inv ShopBuyer ');
    assert.ok(invAfterReconnect.includes('IRON_INGOT:6'), `SellGUI disconnect must not eat items! got: ${invAfterReconnect}`);
    pass('h2-sell-gui-disconnect-sync-return', 'IRON_INGOT:6 preserved across disconnect');

    // (b) Now sell 6 iron (worth 6*50=300) in category with daily-sell-limit=200 -> sells 4 (+200 coins), returns 2!
    // Also iron has stock=-1 & add-stock-on-sell=true -> DB stock MUST remain -1!
    const balBeforeSell = await server.bal('ShopBuyer');
    w = buyer2.windows.length;
    buyer2.chat('/foliashop sell');
    const sellWin2 = await buyer2.waitWindow('出售物品', w);
    buyer2.click(sellWin2, 81);
    await delay(150);
    buyer2.click(sellWin2, 10);
    await delay(200);
    const m = buyer2.messages.length;
    buyer2.click(sellWin2, 49); // Confirm sell
    await buyer2.waitChat('成功出售', m);
    await delay(500);

    assert.equal(await server.bal('ShopBuyer'), balBeforeSell + 200);
    const invAfterSell = await server.probe('inv ShopBuyer', 'FSPROBE inv ShopBuyer ');
    assert.ok(invAfterSell.includes('IRON_INGOT:2'), `Expected 2 truncated iron returned, got: ${invAfterSell}`);
    pass('h2-sell-daily-limit-truncation-and-return', 'sold 4 (+200), returned 2');

    await buyer2.disconnect();
  }

  // 4) Admin ShopItemEditGUI draft isolation + atomic relative delta + reload stock preservation
  const admin = new ProtocolBot('ShopAdmin');
  await admin.connect();
  {
    let w = admin.windows.length;
    admin.chat('/foliashop admin');
    const adminWin = await admin.waitWindow('商店管理', w);
    await delay(400);
    w = admin.windows.length;
    admin.click(adminWin, 10); // a_limited_diamond (currently stock=3)
    const editWin = await admin.waitWindow('编辑: a_limited_diamond', w);
    // Click +10 then Back WITHOUT saving
    admin.click(editWin, 15);
    await delay(200);
    w = admin.windows.length;
    admin.click(editWin, 18); // Back
    const adminWin2 = await admin.waitWindow('商店管理', w);
    await delay(400);

    // Reopen, click +10, click Save (slot 25)
    w = admin.windows.length;
    admin.click(adminWin2, 10);
    const editWin2 = await admin.waitWindow('编辑: a_limited_diamond', w);
    admin.click(editWin2, 15);
    await delay(200);
    const m = admin.messages.length;
    admin.click(editWin2, 25); // Save -> atomic +10 (3 -> 13)
    await admin.waitChat('已原子调整', m);
    await admin.closeWindow();

    // Run /foliashop reload -> must NOT overwrite stock=13 back to shop.yml stock=5!
    const rIdx = server.lines.length;
    admin.chat('/foliashop reload');
    await server.waitLog('从配置同步:', rIdx, 10_000);
    await delay(400);
    pass('h2-admin-draft-atomic-adjust-and-reload');
  }
  await admin.disconnect();

  // 5) GlobalShop: session override returns old item (no swallow!) + full-bag buy -> mailbox -> /fshop returns + anti-double-claim earnings
  const seller = new ProtocolBot('ShopSeller');
  await seller.connect();
  await server.probe('clearinv ShopSeller', 'FSPROBE clearinv ShopSeller done');
  await server.probe('setbal ShopSeller 500', 'FSPROBE setbal ShopSeller 500');
  await server.probe('give ShopSeller GOLD_INGOT 5', 'FSPROBE give ShopSeller GOLD_INGOT 5 done');
  await server.probe('give ShopSeller LAPIS_LAZULI 3', 'FSPROBE give ShopSeller LAPIS_LAZULI 3 done');
  await delay(200);

  {
    // Start session 1 with GOLD_INGOT:5 (hotbar slot 0 -> raw 81), do NOT type price
    let w = seller.windows.length;
    seller.chat('/foliashop globalshop sell');
    const sub1 = await seller.waitWindow('上架物品', w);
    seller.click(sub1, 81);
    await delay(150);
    seller.click(sub1, 10);
    await delay(150);
    let m = seller.messages.length;
    seller.click(sub1, 49);
    await seller.waitChat('请输入总售价', m);

    // Override with session 2 using LAPIS_LAZULI:3 (hotbar slot 1 -> raw 82) -> GOLD_INGOT:5 MUST be returned!
    w = seller.windows.length;
    seller.chat('/foliashop globalshop sell');
    const sub2 = await seller.waitWindow('上架物品', w);
    seller.click(sub2, 82);
    await delay(150);
    seller.click(sub2, 10);
    await delay(150);
    m = seller.messages.length;
    seller.click(sub2, 49);
    await seller.waitChat('旧物品已退回到你的背包', m);

    // Type price 200 -> lists LAPIS_LAZULI:3, charges listing fee 25 (bal: 500 -> 475)
    m = seller.messages.length;
    seller.chat('200');
    await seller.waitChat('上架成功', m);
    await delay(300);

    const sellerInv = await server.probe('inv ShopSeller', 'FSPROBE inv ShopSeller ');
    assert.ok(sellerInv.includes('GOLD_INGOT:5') && !sellerInv.includes('LAPIS_LAZULI'),
      `Old session item GOLD_INGOT:5 must be returned, LAPIS_LAZULI listed! got: ${sellerInv}`);
    assert.equal(await server.bal('ShopSeller'), 475);
    pass('h2-globalshop-session-override-returns-old-item', 'GOLD_INGOT:5 returned, LAPIS_LAZULI:3 listed');
  }

  // Buyer buys listing with FULL inventory -> item goes to mailbox -> clears inv -> claims via /foliashop returns
  const buyer3 = new ProtocolBot('ShopBuyer');
  await buyer3.connect();
  await server.probe('setbal ShopBuyer 1000', 'FSPROBE setbal ShopBuyer 1000');
  await server.probe('fillinv ShopBuyer COBBLESTONE', 'FSPROBE fillinv ShopBuyer COBBLESTONE done');
  await delay(200);

  {
    let w = buyer3.windows.length;
    buyer3.chat('/foliashop globalshop');
    const browseWin = await buyer3.waitWindow('全球商店', w);
    await delay(400);

    // 1) Click listing -> opens GlobalShopConfirmGUI ("确认购买") -> click Cancel (slot 15) -> returns to "全球商店" without buying!
    w = buyer3.windows.length;
    buyer3.click(browseWin, 10);
    const confirmCancelWin = await buyer3.waitWindow('确认购买', w);
    w = buyer3.windows.length;
    buyer3.click(confirmCancelWin, 15); // Cancel
    const browseWin2 = await buyer3.waitWindow('全球商店', w);
    await delay(400);
    assert.equal(await server.bal('ShopBuyer'), 1000, 'Cancelling purchase confirmation must NOT charge coins');

    // 2) Click listing again -> opens "确认购买" -> click Confirm (slot 11) -> completes purchase!
    w = buyer3.windows.length;
    buyer3.click(browseWin2, 10);
    const confirmBuyWin = await buyer3.waitWindow('确认购买', w);
    const m = buyer3.messages.length;
    buyer3.click(confirmBuyWin, 11); // Confirm buy LAPIS_LAZULI:3 for 200
    await buyer3.waitChat('购买成功', m);
    await buyer3.waitChat('已存入待领取列表', m);
    await delay(300);
    assert.equal(await server.bal('ShopBuyer'), 800);

    // Clear inventory & claim via universal /foliashop returns
    await server.probe('clearinv ShopBuyer', 'FSPROBE clearinv ShopBuyer done');
    await delay(200);
    w = buyer3.windows.length;
    buyer3.chat('/foliashop returns');
    const retWin = await buyer3.waitWindow('待领取物品', w);
    await delay(400);
    const m2 = buyer3.messages.length;
    buyer3.click(retWin, 10);
    await buyer3.waitChat('已领取物品', m2);
    await buyer3.closeWindow();
    await delay(300);

    const buyerInv = await server.probe('inv ShopBuyer', 'FSPROBE inv ShopBuyer ');
    assert.ok(buyerInv.includes('LAPIS_LAZULI:3'), `Expected LAPIS_LAZULI:3 claimed from mailbox, got: ${buyerInv}`);
    pass('h2-globalshop-fullbag-mailbox-and-returns-claim', 'bal=800, LAPIS_LAZULI:3 claimed');
  }
  await buyer3.disconnect();

  // Seller rapid double-clicks "领取全部收益" -> MUST receive +190 (200 * 0.95) ONCE!
  {
    const balBefore = await server.bal('ShopSeller');
    let w = seller.windows.length;
    seller.chat('/foliashop returns');
    const retWin = await seller.waitWindow('待领取物品', w);
    await delay(400);
    const m = seller.messages.length;
    // Rapid triple click slot 48 ("领取全部收益")
    seller.click(retWin, 48);
    seller.click(retWin, 48);
    seller.click(retWin, 48);
    await seller.waitChat('190.00', m);
    await delay(500);
    assert.equal(await server.bal('ShopSeller'), balBefore + 190, 'Rapid clicks must never double-pay earnings');
    await seller.closeWindow();
    pass('h2-globalshop-claim-all-earnings-anti-double-click', `+190 exactly once (bal=${balBefore + 190})`);
  }
  await seller.disconnect();

  // 6) Stop server & verify H2 DB state offline + audit logs
  await server.stop();

  const stockRows = queryH2Offline("SELECT id, stock FROM shop_items ORDER BY id");
  assert.ok(stockRows.includes('id=a_limited_diamond\tstock=13'), `Reload must preserve stock=13: ${stockRows}`);
  assert.ok(stockRows.includes('id=c_unlimited_iron\tstock=-1'), `Sell must never mutate unlimited stock -1: ${stockRows}`);
  const limitRows = queryH2Offline("SELECT item_id, buy_count FROM player_item_limits");
  assert.ok(limitRows.includes('item_id=a_limited_diamond\tbuy_count=2'), `H2 player_item_limits must record 2: ${limitRows}`);
  pass('h2-offline-db-verification', 'a_limited_diamond=13, c_unlimited_iron=-1, player_limit=2');

  const logText = readFileSync(join(serverDir, 'logs/latest.log'), 'utf8');
  const bad = logText.split(/\r?\n/).filter(l =>
    l.includes('Thread failed main thread check')
    || l.includes('IllegalPluginAccessException')
    || (l.includes('[FoliaShop]') && (l.includes('ERROR') || l.includes('SEVERE') || l.includes('Exception'))),
  );
  assert.deepEqual(bad, [], `Unexpected errors in server log:\n${bad.join('\n')}`);
  pass('h2-server-log-clean');

  // 7) Reboot SAME server in Pure GlobalShop Mode (shop.enabled=false, gacha.enabled=false, globalshop.enabled=true)
  //    Verify: no *_example.yml generated, no DB shop_items pollution, disabled commands blocked,
  //    /fshop MainMenuGUI centered GlobalShop layout, and top-level /globalshop (/gs) full roundtrip!
  {
    rmSync(join(fsDir, 'shop_example.yml'), { force: true });
    rmSync(join(fsDir, 'gacha_example.yml'), { force: true });
    writeFileSync(
      join(fsDir, 'shop.yml'),
      [
        'enabled: false',
        'allow-sell: true',
        'sell-system:',
        '  enabled: true',
        'items:',
        '  a_limited_diamond:',
        '    item: "minecraft:diamond"',
        '    buy-price: 9999.0',
        '    stock: 999',
        '    category: "qa_cat"',
        '    slot: 10',
        '  z_should_not_sync:',
        '    item: "minecraft:dirt"',
        '    buy-price: 1.0',
        '    stock: 1',
        '    category: "qa_cat"',
        '    slot: 16',
      ].join('\n') + '\n',
    );
    writeFileSync(
      join(fsDir, 'gacha.yml'),
      [
        'enabled: false',
        'display-entity:',
        '  enabled: true',
        'machines: {}',
      ].join('\n') + '\n',
    );

    await server.start();

    assert.equal(existsSync(join(fsDir, 'shop_example.yml')), false, 'shop_example.yml must NOT be extracted when shop.enabled=false');
    assert.equal(existsSync(join(fsDir, 'gacha_example.yml')), false, 'gacha_example.yml must NOT be extracted when gacha.enabled=false');

    const bootLog = server.lines.join('\n');
    assert.ok(bootLog.includes('普通商店已禁用，跳过加载与数据库同步'), 'Expected shop skip log');
    assert.ok(bootLog.includes('扭蛋系统已禁用，跳过加载'), 'Expected gacha skip log');
    assert.ok(!bootLog.includes('扭蛋机概率显示已改为实际概率'), 'Gacha probability warning must NOT appear when gacha.enabled=false');

    const gsBot = new ProtocolBot('ShopAdmin');
    await gsBot.connect();
    await server.probe('clearinv ShopAdmin', 'FSPROBE clearinv ShopAdmin done');
    await server.probe('setbal ShopAdmin 500', 'FSPROBE setbal ShopAdmin 500');
    await server.probe('give ShopAdmin GOLD_INGOT 2', 'FSPROBE give ShopAdmin GOLD_INGOT 2 done');
    await delay(200);

    // Disabled commands must all be rejected cleanly
    for (const [cmd, expected] of [
      ['/shop', '该功能未启用'],
      ['/foliashop shop', '该功能未启用'],
      ['/foliashop sell', '系统回收功能未启用'],
      ['/gacha', '该功能未启用'],
      ['/foliashop gacha', '该功能未启用'],
      ['/foliashop admin', '该功能未启用'],
    ]) {
      const m = gsBot.messages.length;
      gsBot.chat(cmd);
      await gsBot.waitChat(expected, m);
    }

    // /fshop retains MainMenuGUI with centered GlobalShop layout: slot 11=全球商店, 13=我的上架, 15=待领取
    for (const [slot, expectedTitle] of [
      [11, '全球商店'],
      [13, '我的上架'],
      [15, '待领取物品'],
    ]) {
      let w = gsBot.windows.length;
      gsBot.chat('/fshop');
      const mainWin = await gsBot.waitWindow('主菜单', w);
      w = gsBot.windows.length;
      gsBot.click(mainWin, slot);
      await gsBot.waitWindow(expectedTitle, w);
      await gsBot.closeWindow();
    }

    // Top-level /gs sell -> list GOLD_INGOT:2 for 80 coins
    {
      let w = gsBot.windows.length;
      gsBot.chat('/gs sell');
      const subWin = await gsBot.waitWindow('上架物品', w);
      gsBot.click(subWin, 81);
      await delay(150);
      gsBot.click(subWin, 10);
      await delay(150);
      let m = gsBot.messages.length;
      gsBot.click(subWin, 49);
      await gsBot.waitChat('请输入总售价', m);
      m = gsBot.messages.length;
      gsBot.chat('80');
      await gsBot.waitChat('上架成功', m);
      await delay(300);
    }

    // Top-level /globalshop opens browse GUI
    {
      const w = gsBot.windows.length;
      gsBot.chat('/globalshop');
      await gsBot.waitWindow('全球商店', w);
      await gsBot.closeWindow();
    }

    // Top-level /gs manage -> cancel listing -> top-level /gs returns -> claim GOLD_INGOT:2 back
    {
      const w = gsBot.windows.length;
      gsBot.chat('/gs manage');
      const manageWin = await gsBot.waitWindow('我的上架', w);
      await delay(400);
      const m = gsBot.messages.length;
      gsBot.click(manageWin, 10);
      await gsBot.waitChat('已取消上架', m);
      await delay(400);
      await gsBot.closeWindow();
    }
    {
      const w = gsBot.windows.length;
      gsBot.chat('/gs returns');
      const retWin = await gsBot.waitWindow('待领取物品', w);
      await delay(400);
      const m = gsBot.messages.length;
      gsBot.click(retWin, 10);
      await gsBot.waitChat('已领取物品', m);
      await delay(400);
      await gsBot.closeWindow();
    }
    const reclaimedInv = await server.probe('inv ShopAdmin', 'FSPROBE inv ShopAdmin ');
    assert.ok(reclaimedInv.includes('GOLD_INGOT:2'), `Expected GOLD_INGOT:2 claimed via /gs returns, got ${reclaimedInv}`);

    await gsBot.disconnect();
    await server.stop();

    // Offline H2 check: shop_items MUST be 100% untouched (zero pollution from disabled shop.yml!)
    const afterRows = queryH2Offline("SELECT id, buy_price, stock FROM shop_items ORDER BY id");
    assert.ok(afterRows.includes('id=a_limited_diamond\tbuy_price=100.00\tstock=13'),
      `Pure GlobalShop mode must NOT overwrite existing shop_items! got:\n${afterRows}`);
    assert.ok(!afterRows.includes('z_should_not_sync'),
      `Pure GlobalShop mode must NOT insert disabled shop.yml items! got:\n${afterRows}`);

    const pureLog = readFileSync(join(serverDir, 'logs/latest.log'), 'utf8');
    const pureBad = pureLog.split(/\r?\n/).filter(l =>
      l.includes('Thread failed main thread check')
      || l.includes('IllegalPluginAccessException')
      || (l.includes('[FoliaShop]') && (l.includes('ERROR') || l.includes('SEVERE') || l.includes('Exception'))),
    );
    assert.deepEqual(pureBad, [], `Unexpected errors in pure GlobalShop mode log:\n${pureBad.join('\n')}`);
    pass('h2-pure-globalshop-mode-and-gs-command', '0 DB pollution, 0 example extract, /fshop menu + /globalshop(/gs) PASS');
  }

  report.status = 'PASS';
  writeFileSync(join(serverDir, 'validation-report.json'), JSON.stringify(report, null, 2));
  console.log('\nALL H2 E2E CHECKS PASSED:', report.checks.length);
  console.log('Report saved to:', join(serverDir, 'validation-report.json'));
} catch (err) {
  report.status = 'FAIL';
  report.error = err.stack || String(err);
  writeFileSync(join(serverDir, 'validation-report.json'), JSON.stringify(report, null, 2));
  console.error('\nH2 E2E VALIDATION FAILED:', err);
  console.error('Workspace preserved at:', serverDir);
  process.exitCode = 1;
} finally {
  for (const bot of activeBots) {
    await bot.disconnect().catch(() => {});
  }
  await server.stop().catch(() => {});
}
