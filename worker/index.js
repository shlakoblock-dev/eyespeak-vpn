// eyespeak: сервер кодов подключения (Cloudflare Worker + KV)
// KV-привязка CODES: ключ = код, значение = "-" (свободен) или ID устройства (закреплён)
// переменная GIST_RAW_URL: прямая ссылка на raw-файл конфигов в гисте
export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (request.method !== "POST" || url.pathname !== "/connect") return json({ error: "NOT_FOUND" }, 404);

    let body;
    try { body = await request.json(); } catch { return json({ error: "BAD_REQUEST" }, 400); }
    const code = String(body.code || "").trim().toUpperCase();
    const device = String(body.device || "").trim();
    if (!code) return json({ error: "NO_CODE" }, 400);
    if (!device) return json({ error: "BAD_REQUEST" }, 400);

    const bound = await env.CODES.get(code);
    if (bound === null) return json({ error: "BAD_CODE" }, 403);      // такого кода нет
    if (bound === "-") {
      await env.CODES.put(code, device);                              // первый раз: закрепляем за устройством
    } else if (bound !== device) {
      return json({ error: "USED" }, 403);                            // код уже закреплён за другим устройством
    }

    const upstream = await fetch(env.GIST_RAW_URL, { cf: { cacheTtl: 0 } });
    if (!upstream.ok) return json({ error: "UPSTREAM" }, 502);
    return new Response(await upstream.text(), {
      headers: { "content-type": "text/plain; charset=utf-8" },
    });
  },
};

function json(obj, status = 200) {
  return new Response(JSON.stringify(obj), { status, headers: { "content-type": "application/json" } });
}
