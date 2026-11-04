// eurus deck: проверка подписки на канал и версии приложения.
// Cloudflare Worker + KV. Инструкция: worker/README.md

const ID_RE = /^[A-F0-9]{12}$/;
const MAX_DEVICES = 3; // сколько телефонов можно привязать к одному Telegram-аккаунту

const json = (o) => new Response(JSON.stringify(o), { headers: { "content-type": "application/json" } });

async function tgApi(env, method, params) {
  const r = await fetch(`https://api.telegram.org/bot${env.BOT_TOKEN}/${method}`, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify(params),
  });
  return r.json();
}

async function isMember(env, userId) {
  const j = await tgApi(env, "getChatMember", { chat_id: env.CHANNEL, user_id: userId });
  if (!j.ok) return false;
  const s = j.result.status;
  return s === "member" || s === "administrator" || s === "creator" || (s === "restricted" && j.result.is_member === true);
}

async function getRelease(env) {
  try { return JSON.parse((await env.KV.get("release")) || "{}"); } catch (e) { return {}; }
}

// Приложение спрашивает: подписан ли владелец этого телефона и какая версия последняя
async function check(url, env) {
  const id = (url.searchParams.get("d") || "").toUpperCase();
  const rel = await getRelease(env);
  const out = { ok: false, latest: rel.latest || 0, name: rel.name || "", min: rel.min || 0, notes: rel.notes || "" };
  if (!ID_RE.test(id)) return json(out);
  const dev = await env.KV.get("dev:" + id, "json");
  if (dev && dev.tg) out.ok = await isMember(env, dev.tg);
  return json(out);
}

async function say(env, chat, text, buttons) {
  const p = { chat_id: chat, text };
  if (buttons) p.reply_markup = { inline_keyboard: [buttons] };
  await tgApi(env, "sendMessage", p);
}

async function onMessage(env, m) {
  const chat = m.chat.id;
  const from = m.from.id;
  const text = (m.text || "").trim();
  const admin = String(from) === String(env.ADMIN_ID);
  const chanUrl = "https://t.me/" + String(env.CHANNEL).replace("@", "");

  // Команды владельца: /release НОМЕР ИМЯ описание   и   /min НОМЕР
  if (admin && text.startsWith("/release")) {
    const [, code, name, ...rest] = text.split(/\s+/);
    if (!Number(code)) return say(env, chat, "Пример: /release 17 1.17 Исправления и улучшения");
    const rel = await getRelease(env);
    rel.latest = Number(code);
    rel.name = name || String(code);
    rel.notes = rest.join(" ");
    await env.KV.put("release", JSON.stringify(rel));
    return say(env, chat, `Опубликована версия ${rel.name} (номер ${rel.latest}). Приложения покажут кнопку «Обновить».`);
  }
  if (admin && text.startsWith("/min")) {
    const n = Number(text.split(/\s+/)[1]);
    if (isNaN(n)) return say(env, chat, "Пример: /min 15 (старые версии перестанут запускаться). /min 0 снимает ограничение.");
    const rel = await getRelease(env);
    rel.min = n;
    await env.KV.put("release", JSON.stringify(rel));
    return say(env, chat, `Минимальная версия: ${n}`);
  }

  if (text.startsWith("/start")) {
    const id = (text.split(/\s+/)[1] || "").toUpperCase();
    if (!ID_RE.test(id)) {
      return say(env, chat, "Нажми «Подписаться и подтвердить» в приложении eurus deck, тогда я смогу привязать твой телефон.");
    }
    const retry = { text: "Проверить", url: `https://t.me/${env.BOT_USERNAME}?start=${id}` };
    if (!(await isMember(env, from))) {
      return say(env, chat, `Сначала подпишись на канал ${env.CHANNEL}, затем нажми «Проверить».`,
        [{ text: "Открыть канал", url: chanUrl }, retry]);
    }
    const list = (await env.KV.get("tg:" + from, "json")) || [];
    if (!list.includes(id)) {
      if (list.length >= MAX_DEVICES) return say(env, chat, `К одному аккаунту можно привязать до ${MAX_DEVICES} телефонов.`);
      list.push(id);
      await env.KV.put("tg:" + from, JSON.stringify(list));
    }
    await env.KV.put("dev:" + id, JSON.stringify({ tg: from, ts: Date.now() }));
    return say(env, chat, "Готово, подписка подтверждена. Вернись в приложение.");
  }
  return say(env, chat, "Открой приложение eurus deck и нажми «Подписаться и подтвердить».");
}

export default {
  async fetch(req, env) {
    const url = new URL(req.url);
    if (url.pathname === "/check") return check(url, env);
    if (url.pathname === "/tg" && req.method === "POST") {
      if (req.headers.get("x-telegram-bot-api-secret-token") !== env.WEBHOOK_SECRET) return new Response("no", { status: 403 });
      const upd = await req.json();
      if (upd.message) await onMessage(env, upd.message);
      return new Response("ok");
    }
    return new Response("eurus deck");
  },
};
