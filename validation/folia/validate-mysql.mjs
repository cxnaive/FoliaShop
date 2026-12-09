// Isolated two-server Folia 26.2 + MySQL/MariaDB cross-server concurrency validation for FoliaShop (loopback 127.0.0.1 only).
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { execFileSync, spawn } from 'node:child_process';
import {
  cpSync, existsSync, mkdirSync, mkdtempSync, readFileSync, writeFileSync,
} from 'node:fs';
import { createRequire } from 'node:module';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';

const projectRoot = resolve(import.meta.dirname, '../..');
const pluginJar = resolve(process.env.FS_PLUGIN_JAR ?? join(projectRoot, 'build/libs/folia_shop-1.4.0.jar'));
const probeJar = resolve(process.env.FS_PROBE_JAR ?? join(projectRoot, 'validation/folia/probe/build/libs/foliashop-validation-probe-1.0.0.jar'));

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

const dbType = process.env.FS_DB_TYPE ?? 'mysql';
const mysqlCli = process.env.FS_MYSQL_CLI ?? (dbType === 'mariadb' ? 'mariadb' : 'mysql');
const mysqlHost = process.env.FS_MYSQL_HOST ?? '127.0.0.1';
const mysqlPort = Number(process.env.FS_MYSQL_PORT ?? 23328);
const mysqlDb = process.env.FS_MYSQL_DB ?? 'foliashop_qa';
const mysqlUser = process.env.FS_MYSQL_USER ?? 'foliashop_qa';
const mysqlPass = process.env.FS_MYSQL_PASS ?? 'qa_test_only';
const mysqlContainer = process.env.FS_MYSQL_CONTAINER ?? '';

const portA = Number(process.env.FS_PORT_A ?? 25691);
const portB = Number(process.env.FS_PORT_B ?? 25692);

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

function mysqlQuery(sql) {
  const args = mysqlContainer
    ? ['exec', '-e', `MYSQL_PWD=${mysqlPass}`, mysqlContainer, mysqlCli, `-u${mysqlUser}`, mysqlDb, '--batch', '--raw', '-e', sql]
    : ['-h', mysqlHost, '-P', String(mysqlPort), `-u${mysqlUser}`, mysqlDb, '--batch', '--raw', '-e', sql];
  const cmd = mysqlContainer ? 'docker' : mysqlCli;
  const env = mysqlContainer ? process.env : { ...process.env, MYSQL_PWD: mysqlPass };
  const out = execFileSync(cmd, args, { encoding: 'utf8', env }).trim();
  if (!out) return [];
  const lines = out.split(/\r?\n/);
  if (lines.length < 2) return [];
  const headers = lines[0].split('\t').map(h => h.toLowerCase());
  return lines.slice(1).map(line => {
    const vals = line.split('\t');
    const row = {};
    headers.forEach((h, i) => { row[h] = vals[i] ?? ''; });
    return row;
  });
}

function mysqlExec(sql) {
  const args = mysqlContainer
    ? ['exec', '-e', `MYSQL_PWD=${mysqlPass}`, mysqlContainer, mysqlCli, `-u${mysqlUser}`, mysqlDb, '-e', sql]
    : ['-h', mysqlHost, '-P', String(mysqlPort), `-u${mysqlUser}`, mysqlDb, '-e', sql];
  const cmd = mysqlContainer ? 'docker' : mysqlCli;
  const env = mysqlContainer ? process.env : { ...process.env, MYSQL_PWD: mysqlPass };
  execFileSync(cmd, args, { encoding: 'utf8', env });
}

const rootDir = mkdtempSync(join(tmpdir(), `foliashop-${dbType}-`));

function prepareServer(name, port) {
  const dir = join(rootDir, name);
  const pluginsDir = join(dir, 'plugins');
  const fsDir = join(pluginsDir, 'FoliaShop');
  const xconomyDir = join(pluginsDir, 'XConomy');
  mkdirSync(fsDir, { recursive: true });
  mkdirSync(xconomyDir, { recursive: true });
  mkdirSync(join(dir, 'cache'), { recursive: true });

  cpSync(foliaJar, join(dir, 'server.jar'));
  if (mojangJar && existsSync(mojangJar)) cpSync(mojangJar, join(dir, 'cache/mojang_26.2.jar'));
  if (librariesDir && existsSync(librariesDir)) cpSync(librariesDir, join(dir, 'libraries'), { recursive: true });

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

  // XConomy shares the isolated MySQL/MariaDB database across both servers
  writeFileSync(
    join(xconomyDir, 'database.yml'),
    [
      'Settings:',
      '  storage-type: MySQL',
      '  usepool: false',
      'MySQL:',
      `  host: ${mysqlHost}`,
      `  port: ${mysqlPort}`,
      `  user: ${mysqlUser}`,
      `  pass: ${mysqlPass}`,
      `  database: ${mysqlDb}`,
      "  table-suffix: ''",
      '  property:',
      '    usessl: false',
      '    encoding: utf8',
      "    timezone: ''",
      '    allowPublicKeyRetrieval: true',
    ].join('\n') + '\n',
  );

  writeFileSync(join(dir, 'eula.txt'), 'eula=true\n');
  writeFileSync(
    join(dir, 'server.properties'),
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
      'max-players=8',
    ].join('\n') + '\n',
  );
  writeFileSync(
    join(dir, 'ops.json'),
    JSON.stringify([
      { uuid: offlineUuid('ShopAdmin'), name: 'ShopAdmin', level: 4, bypassesPlayerLimit: false },
      { uuid: offlineUuid('BuyerA'), name: 'BuyerA', level: 4, bypassesPlayerLimit: false },
      { uuid: offlineUuid('BuyerB'), name: 'BuyerB', level: 4, bypassesPlayerLimit: false },
      { uuid: offlineUuid('BuyerC'), name: 'BuyerC', level: 4, bypassesPlayerLimit: false },
      { uuid: offlineUuid('BuyerD'), name: 'BuyerD', level: 4, bypassesPlayerLimit: false },
      { uuid: offlineUuid('LimitTraveler'), name: 'LimitTraveler', level: 4, bypassesPlayerLimit: false },
      { uuid: offlineUuid('SellerCross'), name: 'SellerCross', level: 4, bypassesPlayerLimit: false },
    ], null, 2),
  );

  writeFileSync(
    join(fsDir, 'config.yml'),
    [
      'database:',
      `  type: ${dbType}`,
      '  timezone: "Asia/Shanghai"',
      '  mysql:',
      `    host: ${mysqlHost}`,
      `    port: ${mysqlPort}`,
      `    database: ${mysqlDb}`,
      `    username: ${mysqlUser}`,
      `    password: ${mysqlPass}`,
      '    pool-size: 6',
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
      '  listing-fee: 20.0',
      '  max-listings-per-player: 2',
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
      '  config-reloaded: "<green>配置已重载"',
      '  purchase-success: "<green>成功购买 {item} x{amount}，花费 {cost} {currency}"',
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
      '    name: "跨服分类"',
      '    icon: "minecraft:diamond"',
      '    slot: 10',
      '    daily-sell-limit: 250.0',
      'items:',
      '  a_race_diamond:',
      '    item: "minecraft:diamond"',
      '    buy-price: 100.0',
      '    sell-price: 50.0',
      '    stock: 1',
      '    category: "qa_cat"',
      '    slot: 10',
      '  b_flip_emerald:',
      '    item: "minecraft:emerald"',
      '    buy-price: 80.0',
      '    sell-price: 0',
      '    stock: -1',
      '    category: "qa_cat"',
      '    slot: 11',
      '  c_multi_gold:',
      '    item: "minecraft:gold_ingot"',
      '    buy-price: 80.0',
      '    sell-price: 0',
      '    stock: 2',
      '    category: "qa_cat"',
      '    slot: 12',
      '  d_daily_limit_apple:',
      '    item: "minecraft:apple"',
      '    buy-price: 20.0',
      '    sell-price: 0',
      '    stock: 100',
      '    daily-limit: 2',
      '    category: "qa_cat"',
      '    slot: 13',
      '  e_player_limit_bread:',
      '    item: "minecraft:bread"',
      '    buy-price: 30.0',
      '    sell-price: 0',
      '    stock: 100',
      '    player-limit: 2',
      '    category: "qa_cat"',
      '    slot: 14',
      '  f_sell_iron:',
      '    item: "minecraft:iron_ingot"',
      '    buy-price: 0',
      '    sell-price: 50.0',
      '    stock: -1',
      '    category: "qa_cat"',
      '    slot: 15',
    ].join('\n') + '\n',
  );

  writeFileSync(join(fsDir, 'gacha.yml'), 'enabled: false\nmachines: {}\n');
  writeFileSync(join(fsDir, 'shop_example.yml'), '{}\n');
  writeFileSync(join(fsDir, 'gacha_example.yml'), '{}\n');
  return dir;
}

class ManagedServer {
  constructor(name, dir, port) {
    this.name = name;
    this.dir = dir;
    this.port = port;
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
          console.log(`[${this.name}]`, line);
        }
      }
    };
    this.proc.stdout.on('data', onData);
    this.proc.stderr.on('data', onData);
    const deadline = Date.now() + 120_000;
    while (Date.now() < deadline) {
      if (this.proc.exitCode !== null) throw new Error(`${this.name} exited early: ${this.proc.exitCode}`);
      if (this.lines.some(l => l.includes('已加载') && l.includes('个商店商品'))) {
        assert.ok(this.lines.some(l => l.includes('FoliaShop 插件已启用')), `${this.name}: FoliaShop did not enable`);
        assert.ok(this.lines.some(l => l.includes('支持 SKIP LOCKED')), `${this.name}: expected SKIP LOCKED capability`);
        await delay(500);
        return;
      }
      await delay(200);
    }
    throw new Error(`${this.name}: timed out starting`);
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
    throw new Error(`${this.name}: timeout waiting log ${pattern}`);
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
  constructor(username, port) {
    this.username = username;
    this.port = port;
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
      port: this.port,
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
      console.log(`[CHAT:${this.username}@${this.port}]`, msg);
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
    throw new Error(`Timeout (${this.username}@${this.port}): ${label}`);
  }

  chat(text) { this.client.chat(text); }

  async waitChat(substr, fromIndex = 0, timeout = 15_000) {
    await this.wait(`chat "${substr}"`, () => this.messages.slice(fromIndex).some(m => m.includes(substr)), timeout);
  }

  async waitAnyChat(substrs, fromIndex = 0, timeout = 15_000) {
    await this.wait(
      `any chat ${JSON.stringify(substrs)}`,
      () => this.messages.slice(fromIndex).some(m => substrs.some(s => m.includes(s))),
      timeout,
    );
    return this.messages.slice(fromIndex).find(m => substrs.some(s => m.includes(s)));
  }

  async waitChatCount(substrs, count, fromIndex = 0, timeout = 15_000) {
    await this.wait(
      `${count} chats matching ${JSON.stringify(substrs)}`,
      () => this.messages.slice(fromIndex).filter(m => substrs.some(s => m.includes(s))).length >= count,
      timeout,
    );
    return this.messages.slice(fromIndex).filter(m => substrs.some(s => m.includes(s)));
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

const report = {
  rootDir,
  db: { type: dbType, host: mysqlHost, port: mysqlPort, database: mysqlDb },
  pluginJarSha256: sha256(pluginJar),
  checks: [],
};
const pass = (name, detail = '') => {
  report.checks.push({ name, detail });
  console.log('PASS', name, detail ? `- ${detail}` : '');
};

const dirA = prepareServer('serverA', portA);
const dirB = prepareServer('serverB', portB);
const serverA = new ManagedServer('SERVER_A', dirA, portA);
const serverB = new ManagedServer('SERVER_B', dirB, portB);

try {
  // 1) Boot both servers against shared MySQL/MariaDB & verify all 4 composite indexes + SKIP LOCKED
  await serverA.start();
  await serverB.start();

  const listingIdx = mysqlQuery('SHOW INDEX FROM global_shop_listings').map(r => r.key_name);
  const returnIdx = mysqlQuery('SHOW INDEX FROM global_shop_returns').map(r => r.key_name);
  for (const idx of ['idx_gs_listing_status_created', 'idx_gs_listing_seller_status_created', 'idx_gs_listing_status_expire']) {
    assert.ok(listingIdx.includes(idx), `Missing index ${idx} in global_shop_listings`);
  }
  assert.ok(returnIdx.includes('idx_gs_return_claimed_created'), 'Missing index idx_gs_return_claimed_created');
  pass(`${dbType}-dual-boot-indexes-and-skip-locked`, '4 composite indexes + SKIP LOCKED verified');

  // Connect BuyerA on SERVER_A and BuyerB on SERVER_B
  const buyerA = new ProtocolBot('BuyerA', portA);
  const buyerB = new ProtocolBot('BuyerB', portB);
  await Promise.all([buyerA.connect(), buyerB.connect()]);
  await serverA.probe('clearinv BuyerA', 'FSPROBE clearinv BuyerA done');
  await serverB.probe('clearinv BuyerB', 'FSPROBE clearinv BuyerB done');
  await serverA.probe('setbal BuyerA 1000', 'FSPROBE setbal BuyerA 1000');
  await serverB.probe('setbal BuyerB 1000', 'FSPROBE setbal BuyerB 1000');
  await delay(250);

  // 2) Cross-server simultaneous race for last 1 finite shop item (a_race_diamond, stock=1)
  {
    const openItems = async (bot) => {
      let w = bot.windows.length;
      bot.chat('/shop');
      const cat = await bot.waitWindow('系统商店', w);
      w = bot.windows.length;
      bot.click(cat, 10);
      return bot.waitWindow('跨服分类', w);
    };
    const [winA, winB] = await Promise.all([openItems(buyerA), openItems(buyerB)]);
    const mA = buyerA.messages.length;
    const mB = buyerB.messages.length;

    // Fire BOTH purchase clicks simultaneously across the 2 servers!
    buyerA.click(winA, 10);
    buyerB.click(winB, 10);

    const [resA, resB] = await Promise.all([
      buyerA.waitAnyChat(['成功购买', '库存不足'], mA),
      buyerB.waitAnyChat(['成功购买', '库存不足'], mB),
    ]);
    await Promise.all([buyerA.closeWindow(), buyerB.closeWindow()]);
    await delay(400);

    const wins = [resA, resB].filter(m => m.includes('成功购买')).length;
    const fails = [resA, resB].filter(m => m.includes('库存不足')).length;
    assert.equal(wins, 1, `Exactly 1 buyer must win last stock! resA="${resA}", resB="${resB}"`);
    assert.equal(fails, 1, `Exactly 1 buyer must fail out-of-stock! resA="${resA}", resB="${resB}"`);

    const balA = await serverA.bal('BuyerA');
    const balB = await serverB.bal('BuyerB');
    assert.equal(balA + balB, 1900, `Total money across buyers must drop by exactly 100: A=${balA}, B=${balB}`);

    const stockRow = mysqlQuery("SELECT stock FROM shop_items WHERE id='a_race_diamond'");
    assert.equal(Number(stockRow[0].stock), 0, 'DB stock must be exactly 0 (never negative)');
    pass(`${dbType}-cross-server-shop-stock-race`, `1 win / 1 fail, A=${balA}, B=${balB}, dbStock=0`);
  }

  // 2b) 4-buyer cross-server simultaneous race for c_multi_gold (stock=2): 2 on SERVER_A + 2 on SERVER_B
  {
    const buyerC = new ProtocolBot('BuyerC', portA);
    const buyerD = new ProtocolBot('BuyerD', portB);
    await Promise.all([buyerC.connect(), buyerD.connect()]);
    await Promise.all([
      serverA.probe('clearinv BuyerA', 'FSPROBE clearinv BuyerA done'),
      serverA.probe('clearinv BuyerC', 'FSPROBE clearinv BuyerC done'),
      serverB.probe('clearinv BuyerB', 'FSPROBE clearinv BuyerB done'),
      serverB.probe('clearinv BuyerD', 'FSPROBE clearinv BuyerD done'),
      serverA.probe('setbal BuyerA 1000', 'FSPROBE setbal BuyerA 1000'),
      serverA.probe('setbal BuyerC 1000', 'FSPROBE setbal BuyerC 1000'),
      serverB.probe('setbal BuyerB 1000', 'FSPROBE setbal BuyerB 1000'),
      serverB.probe('setbal BuyerD 1000', 'FSPROBE setbal BuyerD 1000'),
    ]);
    await delay(250);

    const openItems = async (bot) => {
      let w = bot.windows.length;
      bot.chat('/shop');
      const cat = await bot.waitWindow('系统商店', w);
      w = bot.windows.length;
      bot.click(cat, 10);
      return bot.waitWindow('跨服分类', w);
    };
    const [wA, wC, wB, wD] = await Promise.all([
      openItems(buyerA), openItems(buyerC), openItems(buyerB), openItems(buyerD),
    ]);
    const idxA = buyerA.messages.length;
    const idxC = buyerC.messages.length;
    const idxB = buyerB.messages.length;
    const idxD = buyerD.messages.length;

    // Fire ALL 4 buy clicks simultaneously across both servers!
    buyerA.click(wA, 12);
    buyerC.click(wC, 12);
    buyerB.click(wB, 12);
    buyerD.click(wD, 12);

    const results = await Promise.all([
      buyerA.waitAnyChat(['成功购买', '库存不足'], idxA),
      buyerC.waitAnyChat(['成功购买', '库存不足'], idxC),
      buyerB.waitAnyChat(['成功购买', '库存不足'], idxB),
      buyerD.waitAnyChat(['成功购买', '库存不足'], idxD),
    ]);
    await Promise.all([buyerA.closeWindow(), buyerC.closeWindow(), buyerB.closeWindow(), buyerD.closeWindow()]);
    await delay(400);

    const wins = results.filter(m => m.includes('成功购买')).length;
    const fails = results.filter(m => m.includes('库存不足')).length;
    assert.equal(wins, 2, `Exactly 2 of 4 buyers must win stock=2! results=${JSON.stringify(results)}`);
    assert.equal(fails, 2, `Exactly 2 of 4 buyers must fail! results=${JSON.stringify(results)}`);

    const bals = await Promise.all([
      serverA.bal('BuyerA'), serverA.bal('BuyerC'), serverB.bal('BuyerB'), serverB.bal('BuyerD'),
    ]);
    assert.equal(bals.reduce((a, b) => a + b, 0), 3840, `Total money across 4 buyers must drop by 160 (2*80): ${JSON.stringify(bals)}`);
    assert.equal(bals.filter(b => b === 920).length, 2, `Exactly 2 buyers must pay 80: ${JSON.stringify(bals)}`);
    assert.equal(bals.filter(b => b === 1000).length, 2, `Exactly 2 buyers must pay 0: ${JSON.stringify(bals)}`);

    const invs = await Promise.all([
      serverA.probe('inv BuyerA', 'FSPROBE inv BuyerA '),
      serverA.probe('inv BuyerC', 'FSPROBE inv BuyerC '),
      serverB.probe('inv BuyerB', 'FSPROBE inv BuyerB '),
      serverB.probe('inv BuyerD', 'FSPROBE inv BuyerD '),
    ]);
    assert.equal(invs.filter(i => i.includes('GOLD_INGOT:1')).length, 2, `Exactly 2 buyers must hold GOLD_INGOT:1: ${JSON.stringify(invs)}`);

    const multiStock = mysqlQuery("SELECT stock FROM shop_items WHERE id='c_multi_gold'");
    assert.equal(Number(multiStock[0].stock), 0, 'c_multi_gold DB stock must be 0');
    await Promise.all([buyerC.disconnect(), buyerD.disconnect()]);
    pass(`${dbType}-cross-server-4player-multi-stock-race`, `2 win / 2 fail, bals=${JSON.stringify(bals)}, dbStock=0`);
  }

  // 3) Cross-server Admin flips unlimited (-1) -> limited (1) on SERVER_A; SERVER_B (stale memory -1) MUST enforce DB stock & reload must NOT overwrite!
  {
    const admin = new ProtocolBot('ShopAdmin', portA);
    await admin.connect();
    let w = admin.windows.length;
    admin.chat('/foliashop admin');
    const adminWin = await admin.waitWindow('商店管理', w);
    await delay(400);
    w = admin.windows.length;
    admin.click(adminWin, 11); // b_flip_emerald (alphabetical 2nd item -> slot 11)
    const editWin = await admin.waitWindow('编辑: b_flip_emerald', w);
    // Click Clear (0) then +1 -> draft = 1, then Save (slot 25)
    admin.click(editWin, 21);
    await delay(150);
    admin.click(editWin, 14);
    await delay(150);
    const m = admin.messages.length;
    admin.click(editWin, 25);
    await admin.waitChat('已保存', m);
    await admin.closeWindow();
    await admin.disconnect();
    await delay(300);

    // SERVER_B's memory STILL thinks b_flip_emerald has stock=-1!
    let wB = buyerB.windows.length;
    buyerB.chat('/shop');
    const catB = await buyerB.waitWindow('系统商店', wB);
    wB = buyerB.windows.length;
    buyerB.click(catB, 10);
    const itemsB = await buyerB.waitWindow('跨服分类', wB);

    // 1st buy on SERVER_B succeeds (stock 1 -> 0)
    let mB = buyerB.messages.length;
    buyerB.click(itemsB, 11);
    await buyerB.waitChat('成功购买', mB);

    // 2nd buy on SERVER_B MUST FAIL even though SERVER_B booted with stock=-1!
    mB = buyerB.messages.length;
    buyerB.click(itemsB, 11);
    await buyerB.waitChat('库存不足', mB);
    await buyerB.closeWindow();

    // Reload SERVER_B (shop.yml still has stock: -1) -> DB stock MUST remain 0!
    const rIdx = serverB.lines.length;
    serverB.sendConsole('foliashop reload');
    await serverB.waitLog('从配置同步:', rIdx, 15_000);
    await delay(400);
    const flipStock = mysqlQuery("SELECT stock FROM shop_items WHERE id='b_flip_emerald'");
    assert.equal(Number(flipStock[0].stock), 0, 'SERVER_B reload must NOT overwrite DB stock 0 back to YAML -1');
    pass(`${dbType}-cross-server-unlimited-to-limited-and-reload-safe`, 'SERVER_B enforced DB stock=1->0 and reload preserved 0');
  }

  // 3b) Cross-server shared buy limits (daily-limit=2, player-limit=2) + same-player rapid spam clicks (MySQL/MariaDB ON DUPLICATE KEY UPDATE)
  {
    const travelerUuid = offlineUuid('LimitTraveler');
    const openItems = async (bot) => {
      let w = bot.windows.length;
      bot.chat('/shop');
      const cat = await bot.waitWindow('系统商店', w);
      w = bot.windows.length;
      bot.click(cat, 10);
      return bot.waitWindow('跨服分类', w);
    };

    // On SERVER_A: buy 1 d_daily_limit_apple (20 coins) + 1 e_player_limit_bread (30 coins)
    const travA = new ProtocolBot('LimitTraveler', portA);
    await travA.connect();
    await serverA.probe('clearinv LimitTraveler', 'FSPROBE clearinv LimitTraveler done');
    await serverA.probe('setbal LimitTraveler 1000', 'FSPROBE setbal LimitTraveler 1000');
    await delay(200);

    const winA = await openItems(travA);
    let m = travA.messages.length;
    travA.click(winA, 13); // d_daily_limit_apple
    await travA.waitChat('成功购买', m);
    m = travA.messages.length;
    travA.click(winA, 14); // e_player_limit_bread
    await travA.waitChat('成功购买', m);
    await travA.closeWindow();
    await delay(300);

    // Verify initial DB rows on MySQL/MariaDB
    const dailyAfterA = mysqlQuery(`SELECT buy_count FROM daily_limits WHERE player_uuid='${travelerUuid}' AND item_id='d_daily_limit_apple'`);
    const playerAfterA = mysqlQuery(`SELECT buy_count FROM player_item_limits WHERE player_uuid='${travelerUuid}' AND item_id='e_player_limit_bread'`);
    assert.equal(Number(dailyAfterA[0]?.buy_count), 1, 'SERVER_A must record daily_limits=1');
    assert.equal(Number(playerAfterA[0]?.buy_count), 1, 'SERVER_A must record player_item_limits=1');

    // Switch LimitTraveler SERVER_A -> SERVER_B!
    await travA.disconnect();
    await delay(400);

    const travB = new ProtocolBot('LimitTraveler', portB);
    await travB.connect();
    await serverB.probe('clearinv LimitTraveler', 'FSPROBE clearinv LimitTraveler done');
    await delay(200);

    const winB = await openItems(travB);

    // Fire 5 RAPID back-to-back clicks on d_daily_limit_apple (remaining daily-limit = 1)!
    const mDaily = travB.messages.length;
    for (let i = 0; i < 5; i++) travB.click(winB, 13);
    const dailyReplies = await travB.waitChatCount(['成功购买', '今日购买限额已满'], 5, mDaily);
    await delay(400);
    const dailyAll = travB.messages.slice(mDaily);
    assert.equal(dailyAll.filter(x => x.includes('成功购买')).length, 1, `Daily rapid spam must allow exactly 1 more buy! replies=${JSON.stringify(dailyReplies)}`);
    assert.equal(dailyAll.filter(x => x.includes('今日购买限额已满')).length, 4, `Daily rapid spam must reject 4! replies=${JSON.stringify(dailyReplies)}`);

    // Fire 4 RAPID back-to-back clicks on e_player_limit_bread (remaining player-limit = 1)!
    const mPlayer = travB.messages.length;
    for (let i = 0; i < 4; i++) travB.click(winB, 14);
    const playerReplies = await travB.waitChatCount(['成功购买', '您已购买过该物品'], 4, mPlayer);
    await delay(400);
    const playerAll = travB.messages.slice(mPlayer);
    assert.equal(playerAll.filter(x => x.includes('成功购买')).length, 1, `Player-limit rapid spam must allow exactly 1 more buy! replies=${JSON.stringify(playerReplies)}`);
    assert.equal(playerAll.filter(x => x.includes('您已购买过该物品')).length, 3, `Player-limit rapid spam must reject 3! replies=${JSON.stringify(playerReplies)}`);

    await travB.closeWindow();
    await delay(300);

    // Verify exact XConomy balance (1000 - 2*20 - 2*30 = 900), SERVER_B inventory (1 apple + 1 bread), and DB counts (=2 each)
    const travBal = await serverB.bal('LimitTraveler');
    assert.equal(travBal, 900, `LimitTraveler balance must be 900 after 2 apples + 2 bread, got ${travBal}`);
    const travInvB = await serverB.probe('inv LimitTraveler', 'FSPROBE inv LimitTraveler ');
    assert.ok(travInvB.includes('APPLE:1') && travInvB.includes('BREAD:1'), `Expected APPLE:1 and BREAD:1 on SERVER_B, got ${travInvB}`);

    const dailyFinal = mysqlQuery(`SELECT buy_count FROM daily_limits WHERE player_uuid='${travelerUuid}' AND item_id='d_daily_limit_apple'`);
    const playerFinal = mysqlQuery(`SELECT buy_count FROM player_item_limits WHERE player_uuid='${travelerUuid}' AND item_id='e_player_limit_bread'`);
    assert.equal(Number(dailyFinal[0]?.buy_count), 2, 'DB daily_limits must be exactly 2');
    assert.equal(Number(playerFinal[0]?.buy_count), 2, 'DB player_item_limits must be exactly 2');
    pass(`${dbType}-cross-server-buy-limits-and-rapid-spam`, 'A->B daily(5x spam)=2, player(4x spam)=2, bal=900');

    // 3c) Cross-server shared category_daily_sell_limits (qa_cat cap=250.0, f_sell_iron=50 each, stock=-1)
    await serverB.probe('clearinv LimitTraveler', 'FSPROBE clearinv LimitTraveler done');
    await serverB.probe('setbal LimitTraveler 500', 'FSPROBE setbal LimitTraveler 500');
    await serverB.probe('give LimitTraveler IRON_INGOT 3', 'FSPROBE give LimitTraveler IRON_INGOT 3 done');
    await delay(200);

    // Sell 3 iron on SERVER_B (+150 coins -> 150 / 250 used)
    {
      const w = travB.windows.length;
      travB.chat('/foliashop sell');
      const sellWin = await travB.waitWindow('出售物品', w);
      travB.click(sellWin, 81);
      await delay(150);
      travB.click(sellWin, 10);
      await delay(200);
      const mSell = travB.messages.length;
      travB.click(sellWin, 49);
      await travB.waitChat('成功出售', mSell);
      await delay(400);
    }
    assert.equal(await serverB.bal('LimitTraveler'), 650, 'Expected +150 coins on SERVER_B');
    const catAfterB = mysqlQuery(`SELECT sell_amount FROM category_daily_sell_limits WHERE player_uuid='${travelerUuid}' AND category_id='qa_cat'`);
    assert.equal(Number(catAfterB[0]?.sell_amount), 150, 'DB category_daily_sell_limits must be 150 after SERVER_B');

    // Switch LimitTraveler SERVER_B -> SERVER_A and sell 4 iron (worth 200, only 100 remaining -> truncates to 2 sold + 2 returned!)
    await travB.disconnect();
    await delay(400);
    const travA2 = new ProtocolBot('LimitTraveler', portA);
    await travA2.connect();
    await serverA.probe('clearinv LimitTraveler', 'FSPROBE clearinv LimitTraveler done');
    await serverA.probe('give LimitTraveler IRON_INGOT 4', 'FSPROBE give LimitTraveler IRON_INGOT 4 done');
    await delay(200);

    {
      const w = travA2.windows.length;
      travA2.chat('/foliashop sell');
      const sellWin = await travA2.waitWindow('出售物品', w);
      travA2.click(sellWin, 81);
      await delay(150);
      travA2.click(sellWin, 10);
      await delay(200);
      const mSell = travA2.messages.length;
      travA2.click(sellWin, 49);
      await travA2.waitChat('成功出售', mSell);
      await delay(400);
    }
    assert.equal(await serverA.bal('LimitTraveler'), 750, 'Expected +100 truncated coins on SERVER_A (total 250 cap)');
    const invTrunc = await serverA.probe('inv LimitTraveler', 'FSPROBE inv LimitTraveler ');
    assert.ok(invTrunc.includes('IRON_INGOT:2'), `Expected 2 truncated iron returned on SERVER_A, got ${invTrunc}`);

    // Now try selling the remaining 2 iron -> cap fully exhausted (250/250) -> rejected & all 2 returned!
    {
      const w = travA2.windows.length;
      travA2.chat('/foliashop sell');
      const sellWin = await travA2.waitWindow('出售物品', w);
      travA2.click(sellWin, 81);
      await delay(150);
      travA2.click(sellWin, 10);
      await delay(200);
      const mSell = travA2.messages.length;
      travA2.click(sellWin, 49);
      await travA2.waitChat('今日出售额度已用完', mSell);
      await delay(400);
    }
    assert.equal(await serverA.bal('LimitTraveler'), 750, 'Exhausted cap must pay 0');
    const invExhausted = await serverA.probe('inv LimitTraveler', 'FSPROBE inv LimitTraveler ');
    assert.ok(invExhausted.includes('IRON_INGOT:2'), `Exhausted cap must return IRON_INGOT:2, got ${invExhausted}`);

    const catFinal = mysqlQuery(`SELECT sell_amount FROM category_daily_sell_limits WHERE player_uuid='${travelerUuid}' AND category_id='qa_cat'`);
    assert.equal(Number(catFinal[0]?.sell_amount), 250, 'DB category_daily_sell_limits must equal exact cap 250');
    const ironStock = mysqlQuery("SELECT stock FROM shop_items WHERE id='f_sell_iron'");
    assert.equal(Number(ironStock[0]?.stock), -1, 'Unlimited sell item stock must remain -1 on MySQL/MariaDB');

    await travA2.disconnect();
    pass(`${dbType}-cross-server-category-daily-sell-limit`, 'B(150)->A(trunc +100, ret 2)->exhausted(0), cap=250, ironStock=-1');
  }

  // 4) Simultaneous cross-server race on SAME GlobalShop listing + cross-server switch claim earnings
  const sellerA = new ProtocolBot('SellerCross', portA);
  await sellerA.connect();
  await serverA.probe('clearinv SellerCross', 'FSPROBE clearinv SellerCross done');
  await serverA.probe('setbal SellerCross 500', 'FSPROBE setbal SellerCross 500');
  await serverA.probe('give SellerCross GOLD_INGOT 8', 'FSPROBE give SellerCross GOLD_INGOT 8 done');
  await delay(200);

  {
    let w = sellerA.windows.length;
    sellerA.chat('/foliashop globalshop sell');
    const subWin = await sellerA.waitWindow('上架物品', w);
    sellerA.click(subWin, 81);
    await delay(150);
    sellerA.click(subWin, 10);
    await delay(150);
    let m = sellerA.messages.length;
    sellerA.click(subWin, 49);
    await sellerA.waitChat('请输入总售价', m);
    m = sellerA.messages.length;
    sellerA.chat('300');
    await sellerA.waitChat('上架成功', m);
    await delay(300);

    // Prepare both buyers with 1000 coins & clean inv, open GlobalShopBrowseGUI on BOTH servers
    await serverA.probe('clearinv BuyerA', 'FSPROBE clearinv BuyerA done');
    await serverB.probe('clearinv BuyerB', 'FSPROBE clearinv BuyerB done');
    await serverA.probe('setbal BuyerA 1000', 'FSPROBE setbal BuyerA 1000');
    await serverB.probe('setbal BuyerB 1000', 'FSPROBE setbal BuyerB 1000');
    await delay(200);

    const openConfirm = async (bot) => {
      let idx = bot.windows.length;
      bot.chat('/foliashop globalshop');
      const win = await bot.waitWindow('全球商店', idx);
      await delay(400);
      idx = bot.windows.length;
      bot.click(win, 10);
      return bot.waitWindow('确认购买', idx);
    };
    const [cWinA, cWinB] = await Promise.all([openConfirm(buyerA), openConfirm(buyerB)]);
    const mA = buyerA.messages.length;
    const mB = buyerB.messages.length;

    // Simultaneous confirm-buy clicks (slot 11) across SERVER_A and SERVER_B!
    buyerA.click(cWinA, 11);
    buyerB.click(cWinB, 11);

    const [gsResA, gsResB] = await Promise.all([
      buyerA.waitAnyChat(['购买成功', '已售出', '已被他人购买'], mA),
      buyerB.waitAnyChat(['购买成功', '已售出', '已被他人购买'], mB),
    ]);
    await delay(500);

    const gsWins = [gsResA, gsResB].filter(x => x.includes('购买成功')).length;
    assert.equal(gsWins, 1, `Exactly 1 buyer must win GlobalShop listing! A="${gsResA}", B="${gsResB}"`);

    const balA2 = await serverA.bal('BuyerA');
    const balB2 = await serverB.bal('BuyerB');
    assert.equal(balA2 + balB2, 1700, `Exactly 300 coins spent across both buyers: A=${balA2}, B=${balB2}`);

    const invA = await serverA.probe('inv BuyerA', 'FSPROBE inv BuyerA ');
    const invB = await serverB.probe('inv BuyerB', 'FSPROBE inv BuyerB ');
    const gotGold = [invA, invB].filter(i => i.includes('GOLD_INGOT:8')).length;
    assert.equal(gotGold, 1, `Exactly 1 buyer must receive GOLD_INGOT:8! A="${invA}", B="${invB}"`);

    const txRows = mysqlQuery('SELECT COUNT(*) AS cnt FROM global_shop_transactions');
    assert.equal(Number(txRows[0].cnt), 1, 'Must have exactly 1 transaction row');
    pass(`${dbType}-cross-server-globalshop-listing-race`, `1 win / 1 fail, A=${balA2}, B=${balB2}, tx=1`);
  }

  // 5) Seller switches SERVER_A -> SERVER_B and rapid-clicks "领取全部收益" -> +285 exactly once
  await sellerA.disconnect();
  await delay(500);
  {
    const sellerB = new ProtocolBot('SellerCross', portB);
    await sellerB.connect();
    const balBefore = await serverB.bal('SellerCross');
    const w = sellerB.windows.length;
    sellerB.chat('/foliashop returns');
    const retWin = await sellerB.waitWindow('待领取物品', w);
    await delay(400);
    const m = sellerB.messages.length;
    sellerB.click(retWin, 48);
    sellerB.click(retWin, 48);
    sellerB.click(retWin, 48);
    await sellerB.waitChat('285.00', m);
    await delay(500);

    const balAfter = await serverB.bal('SellerCross');
    assert.equal(balAfter, balBefore + 285, `Expected +285 on SERVER_B, got ${balAfter - balBefore}`);
    const unclaimed = mysqlQuery(`SELECT COUNT(*) AS cnt FROM global_shop_returns WHERE owner_uuid='${offlineUuid('SellerCross')}' AND claimed=FALSE`);
    assert.equal(Number(unclaimed[0].cnt), 0);
    await sellerB.closeWindow();
    await sellerB.disconnect();
    pass(`${dbType}-cross-server-switch-claim-earnings`, `SERVER_A->SERVER_B +285 exactly once`);
  }

  // 5b) Cross-server max-listings-per-player (=2) limit + simultaneous cross-server Cancel (SERVER_B) vs Buy (SERVER_A) race
  {
    const listItem = async (bot, server, material, amount, price, expectedMsg) => {
      await server.probe(`clearinv ${bot.username}`, `FSPROBE clearinv ${bot.username} done`);
      await server.probe(`give ${bot.username} ${material} ${amount}`, `FSPROBE give ${bot.username} ${material} ${amount} done`);
      await delay(200);
      const w = bot.windows.length;
      bot.chat('/foliashop globalshop sell');
      const subWin = await bot.waitWindow('上架物品', w);
      bot.click(subWin, 81);
      await delay(150);
      bot.click(subWin, 10);
      await delay(150);
      let m = bot.messages.length;
      bot.click(subWin, 49);
      await bot.waitChat('请输入总售价', m);
      m = bot.messages.length;
      bot.chat(String(price));
      await bot.waitChat(expectedMsg, m);
      await delay(300);
    };

    // List #1 (DIAMOND:3) on SERVER_A
    const sellerA2 = new ProtocolBot('SellerCross', portA);
    await sellerA2.connect();
    await serverA.probe('setbal SellerCross 500', 'FSPROBE setbal SellerCross 500');
    await delay(150);
    await listItem(sellerA2, serverA, 'DIAMOND', 3, 100, '上架成功');
    await sellerA2.disconnect();
    await delay(500);

    // Switch SellerCross SERVER_A -> SERVER_B, list #2 (EMERALD:3) -> active=2
    const sellerB2 = new ProtocolBot('SellerCross', portB);
    await sellerB2.connect();
    await listItem(sellerB2, serverB, 'EMERALD', 3, 100, '上架成功');

    // Attempt listing #3 (COAL:4) on SERVER_B -> MUST be blocked by cross-server max-listings-per-player=2, fee refunded & COAL:4 returned!
    const balBeforeLimit = await serverB.bal('SellerCross');
    await listItem(sellerB2, serverB, 'COAL', 4, 50, '上架数量已达上限（2个）');
    await delay(300);
    const balAfterLimit = await serverB.bal('SellerCross');
    assert.equal(balAfterLimit, balBeforeLimit, `Rejected 3rd listing must refund 20 fee! before=${balBeforeLimit}, after=${balAfterLimit}`);
    const coalInv = await serverB.probe('inv SellerCross', 'FSPROBE inv SellerCross ');
    assert.ok(coalInv.includes('COAL:4'), `Rejected 3rd listing must return COAL:4, got ${coalInv}`);

    // Now test simultaneous cross-server Cancel (SellerCross@SERVER_B) vs Buy (BuyerA@SERVER_A) on listing #2 (EMERALD:3, newest -> slot 10 in both GUIs!)
    const targetRow = mysqlQuery("SELECT id FROM global_shop_listings WHERE item_key='minecraft:emerald' AND status='ACTIVE' ORDER BY id DESC LIMIT 1");
    assert.equal(targetRow.length, 1, 'Expected active EMERALD listing');
    const targetListingId = Number(targetRow[0].id);

    await serverA.probe('clearinv BuyerA', 'FSPROBE clearinv BuyerA done');
    await serverA.probe('setbal BuyerA 1000', 'FSPROBE setbal BuyerA 1000');
    await delay(200);

    const openManage = async (bot) => {
      const idx = bot.windows.length;
      bot.chat('/foliashop globalshop manage');
      const win = await bot.waitWindow('我的上架', idx);
      await delay(400);
      return win;
    };
    const openConfirm = async (bot) => {
      let idx = bot.windows.length;
      bot.chat('/foliashop globalshop');
      const win = await bot.waitWindow('全球商店', idx);
      await delay(400);
      idx = bot.windows.length;
      bot.click(win, 10);
      return bot.waitWindow('确认购买', idx);
    };

    const [manageWin, confirmWin] = await Promise.all([openManage(sellerB2), openConfirm(buyerA)]);
    const mCancel = sellerB2.messages.length;
    const mBuy = buyerA.messages.length;

    // Fire Cancel on SERVER_B (slot 10) and Confirm-Buy on SERVER_A (slot 11) simultaneously!
    sellerB2.click(manageWin, 10);
    buyerA.click(confirmWin, 11);

    const [cancelReply, buyReply] = await Promise.all([
      sellerB2.waitAnyChat(['已取消上架', '取消失败'], mCancel),
      buyerA.waitAnyChat(['购买成功', '已售出', '已被他人购买', '不存在'], mBuy),
    ]);
    await delay(500);

    const cancelWon = cancelReply.includes('已取消上架');
    const buyWon = buyReply.includes('购买成功');
    assert.notEqual(cancelWon, buyWon, `Cancel and Buy MUST be mutually exclusive! cancel="${cancelReply}", buy="${buyReply}"`);

    const listingStatus = mysqlQuery(`SELECT status FROM global_shop_listings WHERE id=${targetListingId}`)[0].status;
    const cancelRetCount = Number(mysqlQuery(`SELECT COUNT(*) AS cnt FROM global_shop_returns WHERE listing_id=${targetListingId} AND reason='CANCELLED'`)[0].cnt);
    const txCount = Number(mysqlQuery(`SELECT COUNT(*) AS cnt FROM global_shop_transactions WHERE listing_id=${targetListingId}`)[0].cnt);
    const buyerABal = await serverA.bal('BuyerA');
    const buyerAInv = await serverA.probe('inv BuyerA', 'FSPROBE inv BuyerA ');

    if (cancelWon) {
      assert.equal(listingStatus, 'CANCELLED');
      assert.equal(cancelRetCount, 1, 'Cancel win must insert exactly 1 CANCELLED return');
      assert.equal(txCount, 0, 'Cancel win must produce 0 transactions');
      assert.equal(buyerABal, 1000, 'Losing buyer must not be charged');
      assert.ok(!buyerAInv.includes('EMERALD'), `Losing buyer must not receive EMERALD: ${buyerAInv}`);
    } else {
      assert.equal(listingStatus, 'SOLD');
      assert.equal(cancelRetCount, 0, 'Buy win must produce 0 CANCELLED returns');
      assert.equal(txCount, 1, 'Buy win must produce exactly 1 transaction');
      assert.equal(buyerABal, 900, 'Winning buyer must pay 100');
      assert.ok(buyerAInv.includes('EMERALD:3'), `Winning buyer must receive EMERALD:3: ${buyerAInv}`);
    }

    await sellerB2.closeWindow();
    await buyerA.closeWindow();
    await sellerB2.disconnect();
    pass(
      `${dbType}-cross-server-gs-max-listings-and-cancel-vs-buy-race`,
      `max=2 enforced (fee refunded + COAL:4 returned), race winner=${cancelWon ? 'CANCEL@B' : 'BUY@A'}`,
    );
  }

  // 6) Dual-server concurrent FOR UPDATE SKIP LOCKED expiry sweep (insert 6 overdue listings, wait for sweep)
  {
    const expSellerUuid = offlineUuid('SellerCross');
    const past = Date.now() - 120_000;
    const sampleDataRow = mysqlQuery('SELECT HEX(item_data) AS h FROM global_shop_listings LIMIT 1');
    const hexData = sampleDataRow[0].h;
    for (let i = 1; i <= 6; i++) {
      mysqlExec(
        `INSERT INTO global_shop_listings (seller_uuid, seller_name, item_data, item_key, item_display_name, amount, price, status, created_at, expire_at) ` +
        `VALUES ('${expSellerUuid}', 'SellerCross', UNHEX('${hexData}'), 'minecraft:gold_ingot', 'ExpItem${i}', 1, 50.00, 'ACTIVE', ${past - 1000}, ${past})`,
      );
    }

    // Both servers run expiry sweep on jittered 60s schedule; wait up to 100s for all 6 to expire
    const deadline = Date.now() + 100_000;
    let remainingActive = 6;
    while (Date.now() < deadline) {
      const r = mysqlQuery(`SELECT COUNT(*) AS cnt FROM global_shop_listings WHERE status='ACTIVE' AND expire_at < ${Date.now()}`);
      remainingActive = Number(r[0].cnt);
      if (remainingActive === 0) break;
      await delay(1000);
    }
    assert.equal(remainingActive, 0, 'All 6 overdue listings must be expired by SKIP LOCKED sweep');
    const expReturns = mysqlQuery(`SELECT COUNT(*) AS cnt, COUNT(DISTINCT listing_id) AS uniq FROM global_shop_returns WHERE reason='EXPIRED'`);
    assert.equal(Number(expReturns[0].cnt), 6, 'Must create exactly 6 EXPIRED return rows (zero missing, zero duplicate)');
    assert.equal(Number(expReturns[0].uniq), 6);
    pass(`${dbType}-dual-server-skip-locked-expiry-atomic`, '6 overdue listings -> 6 unique EXPIRED returns');
  }

  await Promise.all([buyerA.disconnect(), buyerB.disconnect()]);

  // 7) Clean shutdown & log audit on BOTH servers
  await Promise.all([serverA.stop(), serverB.stop()]);

  for (const [label, dir] of [['serverA', dirA], ['serverB', dirB]]) {
    const logText = readFileSync(join(dir, 'logs/latest.log'), 'utf8');
    const bad = logText.split(/\r?\n/).filter(l =>
      l.includes('Thread failed main thread check')
      || l.includes('IllegalPluginAccessException')
      || (l.includes('[FoliaShop]') && (l.includes('ERROR') || l.includes('SEVERE') || l.includes('Exception'))),
    );
    assert.deepEqual(bad, [], `Unexpected errors in ${label} log:\n${bad.join('\n')}`);
  }
  pass(`${dbType}-both-server-logs-clean`);

  report.status = 'PASS';
  writeFileSync(join(rootDir, `${dbType}-validation-report.json`), JSON.stringify(report, null, 2));
  console.log(`\nALL ${dbType.toUpperCase()} CROSS-SERVER CHECKS PASSED:`, report.checks.length);
  console.log('Report saved to:', join(rootDir, `${dbType}-validation-report.json`));
} catch (err) {
  report.status = 'FAIL';
  report.error = err.stack || String(err);
  writeFileSync(join(rootDir, `${dbType}-validation-report.json`), JSON.stringify(report, null, 2));
  console.error(`\n${dbType.toUpperCase()} CROSS-SERVER VALIDATION FAILED:`, err);
  console.error('Workspace preserved at:', rootDir);
  process.exitCode = 1;
} finally {
  for (const bot of activeBots) {
    await bot.disconnect().catch(() => {});
  }
  await Promise.all([serverA.stop().catch(() => {}), serverB.stop().catch(() => {})]);
}
