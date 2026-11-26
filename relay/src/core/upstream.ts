/**
 * Test hook for the Node/Rust parity harness: DITA_RELAY_TEST_UPSTREAM rewrites the origin of every
 * fixed third-party URL (ChatGPT, Codex, Claude voice, Gemini, Spotify, OpenAI/Anthropic/OpenRouter)
 * to a local fake. Never set in production; without it the URL is returned unchanged.
 */
export const upstream = (fixed: string): string => {
  const base = process.env.DITA_RELAY_TEST_UPSTREAM;
  if (!base || !URL.canParse(base)) return fixed;
  const u = new URL(fixed);
  const local = new URL(base);
  if (local.protocol !== 'http:' || local.hostname !== '127.0.0.1' || !local.port ||
      local.username || local.password || local.pathname !== '/' || local.search || local.hash) return fixed;
  const b = local.origin;
  const origin = u.protocol === 'ws:' || u.protocol === 'wss:' ? b.replace(/^https:\/\//, 'wss://').replace(/^http:\/\//, 'ws://') : b;
  return origin + u.pathname + u.search;
};
