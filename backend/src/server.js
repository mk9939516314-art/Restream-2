const express = require('express');
const cors = require('cors');
const helmet = require('helmet');
const rateLimit = require('express-rate-limit');
const bcrypt = require('bcryptjs');
const jwt = require('jsonwebtoken');
const crypto = require('crypto');
const { Pool } = require('pg');

const { DATABASE_URL, JWT_SECRET, ENCRYPTION_KEY } = process.env;
if (!DATABASE_URL || !JWT_SECRET || !ENCRYPTION_KEY) {
  console.error('Missing DATABASE_URL / JWT_SECRET / ENCRYPTION_KEY');
  process.exit(1);
}
const pool = new Pool({
  connectionString: DATABASE_URL,
  ssl: /\.render\.com/.test(DATABASE_URL) ? { rejectUnauthorized: false } : undefined,
});
const AES_KEY = crypto.createHash('sha256').update(ENCRYPTION_KEY).digest();

// Stream keys are encrypted at rest (AES-256-GCM).
function enc(text) {
  const iv = crypto.randomBytes(12);
  const c = crypto.createCipheriv('aes-256-gcm', AES_KEY, iv);
  const body = Buffer.concat([c.update(text, 'utf8'), c.final()]);
  return Buffer.concat([iv, c.getAuthTag(), body]).toString('base64');
}
function dec(b64) {
  const raw = Buffer.from(b64, 'base64');
  const d = crypto.createDecipheriv('aes-256-gcm', AES_KEY, raw.subarray(0, 12));
  d.setAuthTag(raw.subarray(12, 28));
  return Buffer.concat([d.update(raw.subarray(28)), d.final()]).toString('utf8');
}

async function migrate() {
  await pool.query(`
    CREATE TABLE IF NOT EXISTS users (
      id SERIAL PRIMARY KEY,
      email TEXT UNIQUE NOT NULL,
      password_hash TEXT NOT NULL,
      created_at TIMESTAMPTZ NOT NULL DEFAULT now()
    );
    CREATE TABLE IF NOT EXISTS destinations (
      id SERIAL PRIMARY KEY,
      user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
      name TEXT NOT NULL,
      platform TEXT NOT NULL DEFAULT 'custom',
      rtmp_url TEXT NOT NULL,
      stream_key_enc TEXT NOT NULL,
      created_at TIMESTAMPTZ NOT NULL DEFAULT now()
    );
    CREATE TABLE IF NOT EXISTS audit_log (
      id SERIAL PRIMARY KEY,
      user_id INTEGER,
      action TEXT NOT NULL,
      created_at TIMESTAMPTZ NOT NULL DEFAULT now()
    );`);
}

const app = express();
app.set('trust proxy', 1);
app.use(helmet());
app.use(cors());
app.use(express.json({ limit: '50kb' }));
app.use(rateLimit({ windowMs: 60_000, max: 120 }));
const authLimiter = rateLimit({ windowMs: 15 * 60_000, max: 30 });

const audit = (uid, action) =>
  pool.query('INSERT INTO audit_log(user_id, action) VALUES ($1,$2)', [uid, action]).catch(() => {});
const token = (u) => jwt.sign({ uid: u.id }, JWT_SECRET, { expiresIn: '30d' });
const validEmail = (e) => typeof e === 'string' && /^[^@\s]+@[^@\s]+\.[^@\s]+$/.test(e) && e.length < 255;

function auth(req, res, next) {
  const h = req.headers.authorization || '';
  try {
    req.uid = jwt.verify(h.replace(/^Bearer /, ''), JWT_SECRET).uid;
    next();
  } catch {
    res.status(401).json({ error: 'Unauthorized' });
  }
}

app.get('/health', async (_req, res) => {
  try { await pool.query('SELECT 1'); res.json({ ok: true }); }
  catch { res.status(503).json({ ok: false }); }
});

app.post('/auth/register', authLimiter, async (req, res) => {
  const { email, password } = req.body || {};
  if (!validEmail(email) || typeof password !== 'string' || password.length < 8)
    return res.status(400).json({ error: 'Valid email and password (min 8 chars) required' });
  try {
    const hash = await bcrypt.hash(password, 11);
    const r = await pool.query(
      'INSERT INTO users(email, password_hash) VALUES (lower($1),$2) RETURNING id', [email, hash]);
    audit(r.rows[0].id, 'register');
    res.json({ token: token(r.rows[0]) });
  } catch (e) {
    if (e.code === '23505') return res.status(409).json({ error: 'Email already registered' });
    console.error(e); res.status(500).json({ error: 'Server error' });
  }
});

app.post('/auth/login', authLimiter, async (req, res) => {
  const { email, password } = req.body || {};
  if (!validEmail(email) || typeof password !== 'string')
    return res.status(400).json({ error: 'Invalid credentials' });
  const r = await pool.query('SELECT * FROM users WHERE email = lower($1)', [email]);
  const u = r.rows[0];
  if (!u || !(await bcrypt.compare(password, u.password_hash)))
    return res.status(401).json({ error: 'Wrong email or password' });
  audit(u.id, 'login');
  res.json({ token: token(u) });
});

// List destinations (no stream keys in the list)
app.get('/destinations', auth, async (req, res) => {
  const r = await pool.query(
    'SELECT id, name, platform, rtmp_url FROM destinations WHERE user_id=$1 ORDER BY id', [req.uid]);
  res.json(r.rows);
});

app.post('/destinations', auth, async (req, res) => {
  const { name, platform = 'custom', rtmp_url, stream_key } = req.body || {};
  if (!name || !/^rtmps?:\/\//i.test(rtmp_url || '') || !stream_key)
    return res.status(400).json({ error: 'name, rtmp_url (rtmp:// or rtmps://) and stream_key required' });
  const r = await pool.query(
    'INSERT INTO destinations(user_id,name,platform,rtmp_url,stream_key_enc) VALUES ($1,$2,$3,$4,$5) RETURNING id',
    [req.uid, String(name).slice(0, 80), String(platform).slice(0, 30), rtmp_url.trim(), enc(stream_key.trim())]);
  audit(req.uid, 'destination_add');
  res.json({ id: r.rows[0].id });
});

// Full ingest URL (with key) – only for the owner, only when about to go live
app.get('/destinations/:id/ingest', auth, async (req, res) => {
  const r = await pool.query('SELECT rtmp_url, stream_key_enc FROM destinations WHERE id=$1 AND user_id=$2',
    [req.params.id, req.uid]);
  if (!r.rows[0]) return res.status(404).json({ error: 'Not found' });
  const base = r.rows[0].rtmp_url.replace(/\/+$/, '');
  audit(req.uid, 'go_live');
  res.json({ url: `${base}/${dec(r.rows[0].stream_key_enc)}` });
});

app.delete('/destinations/:id', auth, async (req, res) => {
  await pool.query('DELETE FROM destinations WHERE id=$1 AND user_id=$2', [req.params.id, req.uid]);
  audit(req.uid, 'destination_delete');
  res.json({ ok: true });
});

app.get('/', (_req, res) => res.json({ service: 'restream-api', ok: true }));
app.use((req, res) => res.status(404).json({ error: 'Route not found: ' + req.method + ' ' + req.path }));

const port = process.env.PORT || 10000;
migrate().then(() => app.listen(port, () => console.log('RESTREAM API on', port)))
  .catch((e) => { console.error('Migration failed', e); process.exit(1); });
