// Creates (or updates) the Home Assistant helpers the TV launcher listens to. Idempotent.
//
//   node scripts/ha_setup.mjs            # uses config/common.json + config/rooms/*.json (not *.example.json) + config/secrets.json
//   node scripts/ha_setup.mjs --dry-run
//
// For every room:  input_select.tv_launcher_<room>_screensaver   (options = screensaver mode labels)
// Once:            input_boolean.tv_launcher_allow_restricted      (only if restricted.haControl is true)
//
// Automations can then pick a TV's screensaver mode, unlock restricted titles, or send commands with:
//   action: event  /  event_type: tv_launcher_command  /  event_data: {room: living_room, command: screensaver, mode: pictures}
import fs from 'node:fs';
import path from 'node:path';

const root = path.resolve(path.dirname(new URL(import.meta.url).pathname.replace(/^\/([A-Za-z]:)/, '$1')), '..');
const dry = process.argv.includes('--dry-run');
const read = (p) => JSON.parse(fs.readFileSync(path.join(root, p), 'utf8'));
const common = read('config/common.json');
const secrets = fs.existsSync(path.join(root, 'config/secrets.json')) ? read('config/secrets.json') : {};
const url = (process.env.HA_URL || common.homeAssistant?.url || '').replace(/\/$/, '');
const token = secrets.homeAssistant?.token;
if (!url || !token) { console.error('Need homeAssistant.url in common.json and homeAssistant.token in secrets.json'); process.exit(2); }

const rooms = fs.readdirSync(path.join(root, 'config/rooms')).filter(f => f.endsWith('.json') && !f.endsWith('.example.json')).map(f => read(`config/rooms/${f}`));
const modes = (common.screensaver?.modes || []).map(m => m.label);
const restricted = common.screensaver?.restricted || {};

const ws = new WebSocket(url.replace(/^http/, 'ws') + '/api/websocket');
let id = 1; const waiting = new Map();
const call = (msg) => new Promise((resolve) => { const i = id++; waiting.set(i, resolve); ws.send(JSON.stringify({ ...msg, id: i })); });

ws.onmessage = async (e) => {
  const m = JSON.parse(e.data);
  if (m.type === 'auth_required') return ws.send(JSON.stringify({ type: 'auth', access_token: token }));
  if (m.type === 'auth_invalid') { console.error('Home Assistant rejected the token'); process.exit(1); }
  if (m.type === 'result' && waiting.has(m.id)) { waiting.get(m.id)(m); waiting.delete(m.id); return; }
  if (m.type !== 'auth_ok') return;

  const selects = (await call({ type: 'input_select/list' })).result || [];
  const booleans = (await call({ type: 'input_boolean/list' })).result || [];

  for (const r of rooms) {
    const entity = r.screensaver?.haModeEntity || `input_select.tv_launcher_${r.room}_screensaver`;
    const objectId = entity.split('.')[1];
    const name = `TV launcher ${r.displayName} screensaver`;
    const existing = selects.find(s => s.id === objectId);
    const body = { name, options: modes, icon: 'mdi:television-ambient-light' };
    if (dry) { console.log(existing ? 'would update' : 'would create', entity, modes.length, 'options'); continue; }
    const res = existing
      ? await call({ type: 'input_select/update', input_select_id: objectId, ...body })
      : await call({ type: 'input_select/create', ...body });
    console.log(existing ? 'updated' : 'created', entity, res.success ? 'ok' : JSON.stringify(res.error));
    // A newly created helper gets its id from the name; make sure it matches what the TV config expects.
    if (!existing && res.success && res.result?.id !== objectId) {
      console.warn(`  note: Home Assistant named it input_select.${res.result?.id}; set screensaver.haModeEntity to that in rooms/${r.room}.json`);
    }
  }

  if (restricted.haControl && restricted.haEntity) {
    const objectId = restricted.haEntity.split('.')[1];
    const existing = booleans.find(b => b.id === objectId);
    if (dry) console.log(existing ? 'exists' : 'would create', restricted.haEntity);
    else if (!existing) {
      const res = await call({ type: 'input_boolean/create', name: 'TV launcher allow restricted', icon: 'mdi:lock-open-variant', initial: false });
      console.log('created', `input_boolean.${res.result?.id}`, res.success ? 'ok' : JSON.stringify(res.error));
    } else console.log('exists', restricted.haEntity);
  }
  ws.close(); process.exit(0);
};
ws.onerror = (e) => { console.error('websocket error', e.message || e); process.exit(1); };
