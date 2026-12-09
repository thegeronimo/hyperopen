async function postJson(fetchImpl, url, body) {
  const response = await fetchImpl(url, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify(body),
  });
  const text = await response.text();
  let parsed;
  try {
    parsed = JSON.parse(text);
  } catch {
    parsed = text;
  }
  if (!response.ok) {
    throw new Error(`HTTP ${response.status} from ${url}: ${typeof parsed === "string" ? parsed : JSON.stringify(parsed)}`);
  }
  return parsed;
}

async function withRetries(attempts, backoff, fn) {
  let lastError;
  for (let attempt = 1; attempt <= attempts; attempt += 1) {
    try {
      return await fn();
    } catch (error) {
      lastError = error;
      if (attempt < attempts) await backoff(attempt);
    }
  }
  throw lastError;
}

const defaultBackoff = (attempt) => new Promise((resolve) => setTimeout(resolve, 400 * attempt));

export function createVenue({ infoUrl, exchangeUrl, fetchImpl = fetch, infoAttempts = 3, backoff = defaultBackoff }) {
  const info = (body) => withRetries(infoAttempts, backoff, () => postJson(fetchImpl, infoUrl, body));
  return {
    clearinghouseState: (user, dex) => info({ type: "clearinghouseState", user, dex }),
    perpDexs: () => info({ type: "perpDexs" }),
    meta: (dex) => info({ type: "meta", dex }),
    l2Book: (coin) => info({ type: "l2Book", coin }),
    userRole: (user) => info({ type: "userRole", user }),
    exchange: (payload) => postJson(fetchImpl, exchangeUrl, payload),
  };
}
