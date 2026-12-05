/**
 * Buddy AI — Full-Stack Backend (Cloudflare Worker + Cloudflare D1)
 *
 * Provides:
 * 1. Secure AI streaming proxy (keeps GEMINI_API_KEY hidden on server).
 * 2. Real cross-device accounts (Email + PBKDF2-SHA256 password hashing + Bearer sessions).
 * 3. Real User Profile, Banking-style App Lock PIN hash storage, and Cloud Workspace Sync
 *    (chats, tasks, memories, preferences) backed by Cloudflare D1 SQLite (binding: DB).
 */

const ALLOWED_ORIGINS = [
  'https://prasanth636.github.io',
  'http://localhost',
  'http://127.0.0.1'
];

const MODEL_MAP = {
  fast: 'gemini-3.5-flash-lite',
  smart: 'gemini-3.5-flash',
  pro: 'gemini-3.5-pro'
};

const SESSION_TTL_MS = 90 * 24 * 60 * 60 * 1000; // 90 days
let schemaInitialized = false;

function corsHeaders(origin) {
  const allowed =
    !origin ||
    origin === 'null' ||
    ALLOWED_ORIGINS.some((o) => origin.startsWith(o))
      ? origin || '*'
      : 'https://prasanth636.github.io';

  return {
    'Access-Control-Allow-Origin': allowed,
    'Access-Control-Allow-Methods': 'GET, POST, PUT, DELETE, OPTIONS',
    'Access-Control-Allow-Headers': 'Content-Type, Authorization',
    'Access-Control-Max-Age': '86400'
  };
}

function jsonRes(data, status, headers) {
  return new Response(JSON.stringify(data), {
    status,
    headers: { ...headers, 'Content-Type': 'application/json' }
  });
}

function bytesToB64(bytes) {
  let bin = '';
  for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
  return btoa(bin);
}

function b64ToBytes(b64) {
  const bin = atob(b64);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}

function randomTokenHex(byteLen = 32) {
  const bytes = new Uint8Array(byteLen);
  crypto.getRandomValues(bytes);
  return Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('');
}

async function sha256Hex(text) {
  const buf = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(text));
  return Array.from(new Uint8Array(buf), (b) => b.toString(16).padStart(2, '0')).join('');
}

async function pbkdf2Hash(secret, saltBytes) {
  const baseKey = await crypto.subtle.importKey(
    'raw',
    new TextEncoder().encode(secret),
    'PBKDF2',
    false,
    ['deriveBits']
  );
  const bits = await crypto.subtle.deriveBits(
    { name: 'PBKDF2', salt: saltBytes, iterations: 100000, hash: 'SHA-256' },
    baseKey,
    256
  );
  return bytesToB64(new Uint8Array(bits));
}

function timingSafeEqual(a, b) {
  if (typeof a !== 'string' || typeof b !== 'string' || a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}

async function verifySecret(secret, saltB64, expectedHashB64) {
  if (!secret || !saltB64 || !expectedHashB64) return false;
  const computed = await pbkdf2Hash(secret, b64ToBytes(saltB64));
  return timingSafeEqual(computed, expectedHashB64);
}

async function ensureSchema(db) {
  if (schemaInitialized) return;
  await db.batch([
    db.prepare(`CREATE TABLE IF NOT EXISTS users (
      id TEXT PRIMARY KEY,
      email TEXT UNIQUE NOT NULL,
      name TEXT NOT NULL,
      bio TEXT DEFAULT '',
      avatar_color TEXT DEFAULT '#2563eb',
      password_salt TEXT NOT NULL,
      password_hash TEXT NOT NULL,
      pin_enabled INTEGER DEFAULT 0,
      pin_length INTEGER DEFAULT 4,
      pin_salt TEXT DEFAULT '',
      pin_hash TEXT DEFAULT '',
      auto_lock_min INTEGER DEFAULT 5,
      lock_on_reopen INTEGER DEFAULT 0,
      created_at INTEGER NOT NULL,
      updated_at INTEGER NOT NULL
    )`),
    db.prepare(`CREATE TABLE IF NOT EXISTS sessions (
      token_hash TEXT PRIMARY KEY,
      user_id TEXT NOT NULL,
      device_label TEXT DEFAULT '',
      created_at INTEGER NOT NULL,
      expires_at INTEGER NOT NULL
    )`),
    db.prepare(`CREATE TABLE IF NOT EXISTS workspaces (
      user_id TEXT PRIMARY KEY,
      data_json TEXT NOT NULL,
      updated_at INTEGER NOT NULL
    )`)
  ]);
  schemaInitialized = true;
}

function sanitizeUser(row) {
  return {
    id: row.id,
    email: row.email,
    name: row.name,
    bio: row.bio || '',
    avatarColor: row.avatar_color || '#2563eb',
    pinEnabled: Boolean(row.pin_enabled),
    pinLength: row.pin_length || 4,
    pinSalt: row.pin_enabled ? (row.pin_salt || '') : '',
    pinHash: row.pin_enabled ? (row.pin_hash || '') : '',
    autoLockMin: Number.isFinite(Number(row.auto_lock_min)) ? Number(row.auto_lock_min) : 5,
    lockOnReopen: Boolean(row.lock_on_reopen),
    createdAt: row.created_at,
    updatedAt: row.updated_at
  };
}

async function getSessionAuth(request, db) {
  const authHeader = request.headers.get('Authorization') || '';
  const match = authHeader.match(/^Bearer\s+(.+)$/i);
  if (!match) return null;
  const rawToken = match[1].trim();
  if (!rawToken) return null;
  const tokenHash = await sha256Hex(rawToken);
  const now = Date.now();
  const sess = await db
    .prepare('SELECT token_hash, user_id, expires_at FROM sessions WHERE token_hash = ? AND expires_at > ?')
    .bind(tokenHash, now)
    .first();
  if (!sess) return null;
  const user = await db.prepare('SELECT * FROM users WHERE id = ?').bind(sess.user_id).first();
  if (!user) return null;
  return { tokenHash, user };
}

async function createSession(db, userId, deviceLabel) {
  const rawToken = randomTokenHex(32);
  const tokenHash = await sha256Hex(rawToken);
  const now = Date.now();
  await db
    .prepare('INSERT INTO sessions (token_hash, user_id, device_label, created_at, expires_at) VALUES (?, ?, ?, ?, ?)')
    .bind(tokenHash, userId, String(deviceLabel || '').slice(0, 80), now, now + SESSION_TTL_MS)
    .run();
  return rawToken;
}

async function readWorkspace(db, userId) {
  const row = await db.prepare('SELECT data_json, updated_at FROM workspaces WHERE user_id = ?').bind(userId).first();
  if (!row) {
    return { chats: [], activeChatId: '', tasks: [], memories: [], prefs: {}, updatedAt: 0 };
  }
  try {
    const parsed = JSON.parse(row.data_json);
    return {
      chats: Array.isArray(parsed.chats) ? parsed.chats : [],
      activeChatId: typeof parsed.activeChatId === 'string' ? parsed.activeChatId : '',
      tasks: Array.isArray(parsed.tasks) ? parsed.tasks : [],
      memories: Array.isArray(parsed.memories) ? parsed.memories : [],
      prefs: parsed.prefs && typeof parsed.prefs === 'object' ? parsed.prefs : {},
      updatedAt: row.updated_at || 0
    };
  } catch {
    return { chats: [], activeChatId: '', tasks: [], memories: [], prefs: {}, updatedAt: row.updated_at || 0 };
  }
}

function normalizeEmail(v) {
  return String(v || '').trim().toLowerCase();
}

function isValidEmail(email) {
  return /^[^\s@]+@[^\s@]+\.[^\s@]{2,}$/.test(email) && email.length <= 160;
}

export default {
  async fetch(request, env) {
    const origin = request.headers.get('Origin') || '';
    const headers = corsHeaders(origin);

    if (request.method === 'OPTIONS') {
      return new Response(null, { status: 204, headers });
    }

    const url = new URL(request.url);
    const path = url.pathname.replace(/\/+$/, '') || '/';

    if (request.method === 'GET' && path === '/health') {
      return jsonRes(
        {
          ok: true,
          configured: Boolean(env.GEMINI_API_KEY),
          dbConfigured: Boolean(env.DB)
        },
        200,
        headers
      );
    }

    // Account, Profile, Security & Sync routes (require D1 binding DB)
    if (path.startsWith('/api/') && path !== '/api/chat') {
      if (!env.DB) {
        return jsonRes(
          { error: { message: 'Cloud database (DB) is not bound on the backend yet.' } },
          503,
          headers
        );
      }
      await ensureSchema(env.DB);

      let body = {};
      if (request.method === 'POST' || request.method === 'PUT' || request.method === 'DELETE') {
        const text = await request.text();
        if (text) {
          try {
            body = JSON.parse(text);
          } catch {
            return jsonRes({ error: { message: 'Invalid JSON body.' } }, 400, headers);
          }
        }
      }

      if (request.method === 'POST' && path === '/api/auth/register') {
        const email = normalizeEmail(body.email);
        const name = String(body.name || '').trim().slice(0, 60);
        const password = String(body.password || '');

        if (!name) return jsonRes({ error: { message: 'Please enter your full name.' } }, 400, headers);
        if (!isValidEmail(email)) return jsonRes({ error: { message: 'Please enter a valid email address.' } }, 400, headers);
        if (password.length < 6) return jsonRes({ error: { message: 'Password must be at least 6 characters.' } }, 400, headers);

        const existing = await env.DB.prepare('SELECT id FROM users WHERE email = ?').bind(email).first();
        if (existing) {
          return jsonRes({ error: { message: 'An account with this email already exists. Please sign in.' } }, 409, headers);
        }

        const userId = 'usr_' + randomTokenHex(12);
        const saltBytes = new Uint8Array(16);
        crypto.getRandomValues(saltBytes);
        const passSalt = bytesToB64(saltBytes);
        const passHash = await pbkdf2Hash(password, saltBytes);
        const now = Date.now();

        await env.DB
          .prepare(
            `INSERT INTO users (id, email, name, bio, avatar_color, password_salt, password_hash, pin_enabled, pin_length, pin_salt, pin_hash, auto_lock_min, lock_on_reopen, created_at, updated_at)
             VALUES (?, ?, ?, '', '#2563eb', ?, ?, 0, 4, '', '', 5, 0, ?, ?)`
          )
          .bind(userId, email, name, passSalt, passHash, now, now)
          .run();

        const initWorkspace = body.initialWorkspace && typeof body.initialWorkspace === 'object'
          ? {
              chats: Array.isArray(body.initialWorkspace.chats) ? body.initialWorkspace.chats : [],
              activeChatId: typeof body.initialWorkspace.activeChatId === 'string' ? body.initialWorkspace.activeChatId : '',
              tasks: Array.isArray(body.initialWorkspace.tasks) ? body.initialWorkspace.tasks : [],
              memories: Array.isArray(body.initialWorkspace.memories) ? body.initialWorkspace.memories : [],
              prefs: body.initialWorkspace.prefs && typeof body.initialWorkspace.prefs === 'object' ? body.initialWorkspace.prefs : {}
            }
          : { chats: [], activeChatId: '', tasks: [], memories: [], prefs: {} };

        await env.DB
          .prepare('INSERT INTO workspaces (user_id, data_json, updated_at) VALUES (?, ?, ?)')
          .bind(userId, JSON.stringify(initWorkspace), now)
          .run();

        const token = await createSession(env.DB, userId, body.deviceLabel);
        const userRow = await env.DB.prepare('SELECT * FROM users WHERE id = ?').bind(userId).first();
        return jsonRes(
          { token, user: sanitizeUser(userRow), workspace: { ...initWorkspace, updatedAt: now } },
          201,
          headers
        );
      }

      if (request.method === 'POST' && path === '/api/auth/login') {
        const email = normalizeEmail(body.email);
        const password = String(body.password || '');
        if (!isValidEmail(email) || !password) {
          return jsonRes({ error: { message: 'Enter both email and password.' } }, 400, headers);
        }

        const userRow = await env.DB.prepare('SELECT * FROM users WHERE email = ?').bind(email).first();
        if (!userRow || !(await verifySecret(password, userRow.password_salt, userRow.password_hash))) {
          return jsonRes({ error: { message: 'Incorrect email or password.' } }, 401, headers);
        }

        const token = await createSession(env.DB, userRow.id, body.deviceLabel);
        const workspace = await readWorkspace(env.DB, userRow.id);
        return jsonRes({ token, user: sanitizeUser(userRow), workspace }, 200, headers);
      }

      // All remaining /api/* routes require a valid Bearer session
      const auth = await getSessionAuth(request, env.DB);
      if (!auth) {
        return jsonRes({ error: { message: 'Session expired. Please sign in again.' } }, 401, headers);
      }

      if (request.method === 'GET' && path === '/api/me') {
        const workspace = await readWorkspace(env.DB, auth.user.id);
        const countRow = await env.DB
          .prepare('SELECT COUNT(*) AS cnt FROM sessions WHERE user_id = ? AND expires_at > ?')
          .bind(auth.user.id, Date.now())
          .first();
        return jsonRes(
          {
            user: sanitizeUser(auth.user),
            workspace,
            activeSessionsCount: countRow ? Number(countRow.cnt || 1) : 1
          },
          200,
          headers
        );
      }

      if (request.method === 'PUT' && path === '/api/profile') {
        const name = String(body.name || auth.user.name).trim().slice(0, 60) || auth.user.name;
        const bio = String(body.bio !== undefined ? body.bio : (auth.user.bio || '')).trim().slice(0, 240);
        const avatarColor = /^#[0-9a-fA-F]{6}$/.test(body.avatarColor || '')
          ? body.avatarColor
          : (auth.user.avatar_color || '#2563eb');
        const autoLockMin = body.autoLockMin !== undefined ? Math.max(0, Math.min(120, Number(body.autoLockMin) || 0)) : auth.user.auto_lock_min;
        const lockOnReopen = body.lockOnReopen !== undefined ? (body.lockOnReopen ? 1 : 0) : auth.user.lock_on_reopen;
        const now = Date.now();

        await env.DB
          .prepare('UPDATE users SET name = ?, bio = ?, avatar_color = ?, auto_lock_min = ?, lock_on_reopen = ?, updated_at = ? WHERE id = ?')
          .bind(name, bio, avatarColor, autoLockMin, lockOnReopen, now, auth.user.id)
          .run();

        const updated = await env.DB.prepare('SELECT * FROM users WHERE id = ?').bind(auth.user.id).first();
        return jsonRes({ user: sanitizeUser(updated) }, 200, headers);
      }

      if (request.method === 'PUT' && path === '/api/security/pin') {
        const enabled = Boolean(body.enabled);
        const now = Date.now();

        if (enabled) {
          const pin = String(body.pin || '');
          const pinLen = Number(body.pinLength) === 6 ? 6 : 4;
          if (!/^\d{4,6}$/.test(pin) || pin.length !== pinLen) {
            return jsonRes({ error: { message: `Please enter a valid ${pinLen}-digit PIN.` } }, 400, headers);
          }
          const saltBytes = new Uint8Array(16);
          crypto.getRandomValues(saltBytes);
          const pinSalt = bytesToB64(saltBytes);
          const pinHash = await pbkdf2Hash(pin, saltBytes);

          await env.DB
            .prepare('UPDATE users SET pin_enabled = 1, pin_length = ?, pin_salt = ?, pin_hash = ?, updated_at = ? WHERE id = ?')
            .bind(pinLen, pinSalt, pinHash, now, auth.user.id)
            .run();
        } else {
          await env.DB
            .prepare("UPDATE users SET pin_enabled = 0, pin_salt = '', pin_hash = '', lock_on_reopen = 0, updated_at = ? WHERE id = ?")
            .bind(now, auth.user.id)
            .run();
        }

        const updated = await env.DB.prepare('SELECT * FROM users WHERE id = ?').bind(auth.user.id).first();
        return jsonRes({ user: sanitizeUser(updated) }, 200, headers);
      }

      if (request.method === 'POST' && path === '/api/security/verify-password-reset-pin') {
        const password = String(body.password || '');
        if (!(await verifySecret(password, auth.user.password_salt, auth.user.password_hash))) {
          return jsonRes({ error: { message: 'Incorrect account password.' } }, 401, headers);
        }
        if (body.disablePin) {
          await env.DB
            .prepare("UPDATE users SET pin_enabled = 0, pin_salt = '', pin_hash = '', lock_on_reopen = 0, updated_at = ? WHERE id = ?")
            .bind(Date.now(), auth.user.id)
            .run();
        }
        const updated = await env.DB.prepare('SELECT * FROM users WHERE id = ?').bind(auth.user.id).first();
        return jsonRes({ ok: true, user: sanitizeUser(updated) }, 200, headers);
      }

      if (request.method === 'POST' && path === '/api/auth/change-password') {
        const currentPassword = String(body.currentPassword || '');
        const newPassword = String(body.newPassword || '');
        if (!(await verifySecret(currentPassword, auth.user.password_salt, auth.user.password_hash))) {
          return jsonRes({ error: { message: 'Current password is incorrect.' } }, 401, headers);
        }
        if (newPassword.length < 6) {
          return jsonRes({ error: { message: 'New password must be at least 6 characters.' } }, 400, headers);
        }
        const saltBytes = new Uint8Array(16);
        crypto.getRandomValues(saltBytes);
        const passSalt = bytesToB64(saltBytes);
        const passHash = await pbkdf2Hash(newPassword, saltBytes);
        await env.DB
          .prepare('UPDATE users SET password_salt = ?, password_hash = ?, updated_at = ? WHERE id = ?')
          .bind(passSalt, passHash, Date.now(), auth.user.id)
          .run();
        return jsonRes({ ok: true }, 200, headers);
      }

      if (request.method === 'PUT' && path === '/api/workspace') {
        const payload = {
          chats: Array.isArray(body.chats) ? body.chats : [],
          activeChatId: typeof body.activeChatId === 'string' ? body.activeChatId : '',
          tasks: Array.isArray(body.tasks) ? body.tasks : [],
          memories: Array.isArray(body.memories) ? body.memories : [],
          prefs: body.prefs && typeof body.prefs === 'object' ? body.prefs : {}
        };
        const serialized = JSON.stringify(payload);
        if (serialized.length > 950000) {
          return jsonRes({ error: { message: 'Workspace exceeds single-sync size limit.' } }, 413, headers);
        }
        const now = Date.now();
        await env.DB
          .prepare(
            `INSERT INTO workspaces (user_id, data_json, updated_at) VALUES (?, ?, ?)
             ON CONFLICT(user_id) DO UPDATE SET data_json = excluded.data_json, updated_at = excluded.updated_at`
          )
          .bind(auth.user.id, serialized, now)
          .run();
        return jsonRes({ ok: true, updatedAt: now }, 200, headers);
      }

      if (request.method === 'POST' && path === '/api/auth/logout') {
        await env.DB.prepare('DELETE FROM sessions WHERE token_hash = ?').bind(auth.tokenHash).run();
        return jsonRes({ ok: true }, 200, headers);
      }

      if (request.method === 'POST' && path === '/api/auth/logout-all') {
        await env.DB.prepare('DELETE FROM sessions WHERE user_id = ?').bind(auth.user.id).run();
        return jsonRes({ ok: true }, 200, headers);
      }

      if (request.method === 'POST' && path === '/api/auth/delete-account') {
        const password = String(body.password || '');
        if (!(await verifySecret(password, auth.user.password_salt, auth.user.password_hash))) {
          return jsonRes({ error: { message: 'Incorrect password.' } }, 401, headers);
        }
        await env.DB.batch([
          env.DB.prepare('DELETE FROM sessions WHERE user_id = ?').bind(auth.user.id),
          env.DB.prepare('DELETE FROM workspaces WHERE user_id = ?').bind(auth.user.id),
          env.DB.prepare('DELETE FROM users WHERE id = ?').bind(auth.user.id)
        ]);
        return jsonRes({ ok: true }, 200, headers);
      }

      return jsonRes({ error: { message: 'Endpoint not found.' } }, 404, headers);
    }

    // AI Chat Proxy Route (POST / or POST /api/chat)
    if (request.method !== 'POST') {
      return new Response('Method Not Allowed', { status: 405, headers });
    }

    if (!env.GEMINI_API_KEY) {
      return jsonRes(
        { error: { message: 'Server secret GEMINI_API_KEY is not configured.' } },
        500,
        headers
      );
    }

    let body;
    try {
      body = await request.json();
    } catch {
      return jsonRes({ error: { message: 'Invalid JSON request body.' } }, 400, headers);
    }

    const modeKey = MODEL_MAP[body.mode] ? body.mode : 'fast';
    const modelId = MODEL_MAP[modeKey];
    const upstreamUrl =
      `https://generativelanguage.googleapis.com/v1beta/models/${encodeURIComponent(modelId)}:streamGenerateContent?alt=sse&key=${encodeURIComponent(env.GEMINI_API_KEY)}`;

    const upstreamPayload = {
      contents: Array.isArray(body.contents) ? body.contents : [],
      generationConfig: body.generationConfig || { temperature: 0.75 }
    };
    if (body.systemInstruction) {
      upstreamPayload.systemInstruction = body.systemInstruction;
    }

    const upstreamRes = await fetch(upstreamUrl, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(upstreamPayload)
    });

    if (!upstreamRes.ok) {
      const errText = await upstreamRes.text();
      return new Response(errText, {
        status: upstreamRes.status,
        headers: { ...headers, 'Content-Type': 'application/json' }
      });
    }

    return new Response(upstreamRes.body, {
      status: 200,
      headers: {
        ...headers,
        'Content-Type': 'text/event-stream; charset=utf-8',
        'Cache-Control': 'no-cache'
      }
    });
  }
};
