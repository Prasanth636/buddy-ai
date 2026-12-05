/**
 * Buddy AI — Secure Backend Proxy (Cloudflare Worker)
 *
 * Keeps your Gemini API key 100% hidden on the server so no user or browser
 * DevTools can ever see it.
 *
 * Deployment (Free Cloudflare Workers tier):
 * 1. Go to https://dash.cloudflare.com -> Workers & Pages -> Create -> Create Worker
 * 2. Paste this entire file and click Deploy.
 * 3. Go to Worker Settings -> Variables & Secrets -> Add Secret:
 *      Name:  GEMINI_API_KEY
 *      Value: <your Google AI Studio key>
 * 4. Copy your Worker URL (e.g. https://buddy-proxy.yourname.workers.dev)
 *    and set BACKEND_ENDPOINT in index.html (or Owner Setup in About Us).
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

function corsHeaders(origin) {
  const allowed =
    !origin ||
    origin === 'null' ||
    ALLOWED_ORIGINS.some((o) => origin.startsWith(o))
      ? origin || '*'
      : 'https://prasanth636.github.io';

  return {
    'Access-Control-Allow-Origin': allowed,
    'Access-Control-Allow-Methods': 'GET, POST, OPTIONS',
    'Access-Control-Allow-Headers': 'Content-Type',
    'Access-Control-Max-Age': '86400'
  };
}

export default {
  async fetch(request, env) {
    const origin = request.headers.get('Origin') || '';
    const headers = corsHeaders(origin);

    if (request.method === 'OPTIONS') {
      return new Response(null, { status: 204, headers });
    }

    const url = new URL(request.url);
    if (request.method === 'GET' && url.pathname === '/health') {
      return new Response(
        JSON.stringify({ ok: true, configured: Boolean(env.GEMINI_API_KEY) }),
        { status: 200, headers: { ...headers, 'Content-Type': 'application/json' } }
      );
    }

    if (request.method !== 'POST') {
      return new Response('Method Not Allowed', { status: 405, headers });
    }

    if (!env.GEMINI_API_KEY) {
      return new Response(
        JSON.stringify({ error: { message: 'Server secret GEMINI_API_KEY is not configured.' } }),
        { status: 500, headers: { ...headers, 'Content-Type': 'application/json' } }
      );
    }

    let body;
    try {
      body = await request.json();
    } catch {
      return new Response(
        JSON.stringify({ error: { message: 'Invalid JSON request body.' } }),
        { status: 400, headers: { ...headers, 'Content-Type': 'application/json' } }
      );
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
