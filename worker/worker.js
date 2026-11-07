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

// ---------- Статистика использования (анонимно: номер установки, число поисков и найденных колод) ----------
// Данные одной установки хранятся в метаданных ключа "st:ID" (до 1 КБ, последние 31 сутки), поэтому /stats читает всё одним запросом list.
// Сутки считаются по московскому времени (UTC+3).
const dayNum = () => Math.floor((Date.now() + 3 * 3600000) / 86400000);

async function stat(req, env) {
  let b;
  try { b = await req.json(); } catch (e) { return new Response("bad", { status: 400 }); }
  const id = String(b.d || "").toUpperCase();
  if (!ID_RE.test(id)) return new Response("bad", { status: 400 });
  const s = Math.min(Math.max(parseInt(b.s) || 0, 0), 5);
  const f = Math.min(Math.max(parseInt(b.f) || 0, 0), 5);
  if (!s && !f) return new Response("ok");
  const key = "st:" + id;
  const today = dayNum();
  const { metadata } = await env.KV.getWithMetadata(key);
  const m = metadata && metadata.d ? metadata : { first: today, d: {} };
  const cur = m.d[today] || [0, 0];
  m.d[today] = [cur[0] + s, cur[1] + f];
  for (const k of Object.keys(m.d)) if (today - Number(k) > 30) delete m.d[k];
  await env.KV.put(key, "1", { metadata: m });
  return new Response("ok");
}

async function statsText(env) {
  const today = dayNum();
  const W = [1, 7, 30];
  const act = { 1: 0, 7: 0, 30: 0 }, ss = { 1: 0, 7: 0, 30: 0 }, ff = { 1: 0, 7: 0, 30: 0 };
  let users = 0, cursor;
  do {
    const r = await env.KV.list({ prefix: "st:", cursor, limit: 1000 });
    for (const k of r.keys) {
      const m = k.metadata;
      if (!m || !m.d) continue;
      users++;
      for (const w of W) {
        let a = false;
        for (const [d, v] of Object.entries(m.d)) {
          if (today - Number(d) < w) { ss[w] += v[0]; ff[w] += v[1]; a = true; }
        }
        if (a) act[w]++;
      }
    }
    cursor = r.list_complete ? undefined : r.cursor;
  } while (cursor);
  const pct = (a, b) => (b ? Math.round((a * 100) / b) + "%" : "—");
  const row = (name, w) => `${name}: пользователей ${act[w]}, поисков ${ss[w]}, найдено ${ff[w]} (${pct(ff[w], ss[w])})`;
  return [
    "📊 Статистика eurus deck",
    `Всего установок со статистикой: ${users}`,
    "",
    row("За сегодня", 1),
    row("За 7 дней", 7),
    row("За 30 дней", 30),
    "",
    "Считаются только версии 1.22 и новее. Сутки по Москве. Один пользователь = одна установка (телефон).",
  ].join("\n");
}

// Ссылка t.me/БОТ?start=download отдаёт только последний загруженный APK (новый файл заменяет старый)
async function sendApk(env, chat) {
  // Если задана переменная APK_URL (ссылка на последний релиз GitHub), отдаём её: файл всегда актуальный, загружать вручную не нужно
  if (env.APK_URL) {
    const rel0 = await getRelease(env);
    return say(env, chat, `eurus deck ${rel0.name || ""}`.trim() +
      "\n\nНажми кнопку, скачай файл, открой его, разреши установку из этого источника и нажми «Установить». Обновляй поверх старой версии.",
      [{ text: "Скачать APK", url: env.APK_URL }]);
  }
  const apk = await env.KV.get("apk", "json");
  if (!apk || !apk.file_id) return say(env, chat, `Файл пока не загружен. Загляни в канал ${env.CHANNEL}.`);
  const rel = await getRelease(env);
  const caption = `eurus deck ${rel.name || ""}`.trim() +
    "\n\nУстановка: открой файл, разреши установку из этого источника и нажми «Установить». Обновляй поверх старой версии.";
  const r = await tgApi(env, "sendDocument", { chat_id: chat, document: apk.file_id, caption });
  if (!r || !r.ok) await say(env, chat, `Не удалось отправить файл. Напиши владельцу или загляни в канал ${env.CHANNEL}.`);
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

  // Владелец присылает боту APK-файл: он сохраняется и отдаётся по ссылке t.me/БОТ?start=download (хранится только последний)
  if (admin && m.document && /\.apk$/i.test(m.document.file_name || "")) {
    const apk = { file_id: m.document.file_id, name: m.document.file_name, size: m.document.file_size || 0, ts: Date.now() };
    await env.KV.put("apk", JSON.stringify(apk));
    return say(env, chat, `APK сохранён: ${apk.name} (${(apk.size / 1048576).toFixed(1)} МБ). Прежний файл заменён.\nСсылка для скачивания: https://t.me/${env.BOT_USERNAME}?start=download`);
  }
  if (admin && text.startsWith("/apk")) {
    if (env.APK_URL) return say(env, chat, `По ссылке скачивания отдаётся: ${env.APK_URL}`);
    const apk = await env.KV.get("apk", "json");
    return say(env, chat, apk ? `Сейчас по ссылке отдаётся: ${apk.name} (${(apk.size / 1048576).toFixed(1)} МБ).` : "APK ещё не загружен: пришли файл .apk сообщением в этот чат.");
  }

  // Команды владельца: /release НОМЕР ВЕРСИЯ описание (порядок номера и версии любой, описание можно писать строками)  и  /min НОМЕР
  if (admin && /^\/release(@\w+)?(\s|$)/.test(text)) {
    const mm = text.match(/^\/release(?:@\w+)?[ \t]+(\S+)(?:[ \t]+(\S+))?([\s\S]*)$/);
    let code = mm && mm[1], name = mm && mm[2];
    if (mm && mm[2] && mm[1].includes(".") && !mm[2].includes(".")) { code = mm[2]; name = mm[1]; }
    if (!mm || !/^\d+$/.test(String(code)) || !Number(code)) {
      return say(env, chat, "Пример:\n/release 22 1.22 Что нового\n— пункт 1\n— пункт 2\n\n(номер сборки и версию можно писать в любом порядке)");
    }
    const rel = await getRelease(env);
    rel.latest = Number(code);
    rel.name = name || String(code);
    rel.notes = (mm[3] || "").trim();
    await env.KV.put("release", JSON.stringify(rel));
    return say(env, chat, `Опубликована версия ${rel.name} (номер ${rel.latest}). Приложения покажут кнопку «Обновить».` + (rel.notes ? `\n\n${rel.notes}` : ""));
  }
  if (admin && text.startsWith("/min")) {
    const n = Number(text.split(/\s+/)[1]);
    if (isNaN(n)) return say(env, chat, "Пример: /min 15 (старые версии перестанут запускаться). /min 0 снимает ограничение.");
    const rel = await getRelease(env);
    rel.min = n;
    await env.KV.put("release", JSON.stringify(rel));
    return say(env, chat, `Минимальная версия: ${n}`);
  }
  if (admin && text.startsWith("/stats")) return say(env, chat, await statsText(env));
  if (admin && text.startsWith("/min")) {
    const n = Number(text.split(/\s+/)[1]);
    if (isNaN(n)) return say(env, chat, "Пример: /min 15 (старые версии перестанут запускаться). /min 0 снимает ограничение.");
    const rel = await getRelease(env);
    rel.min = n;
    await env.KV.put("release", JSON.stringify(rel));
    return say(env, chat, `Минимальная версия: ${n}`);
  }

  if (text.startsWith("/start")) {
    const arg = text.split(/\s+/)[1] || "";
    if (arg.toLowerCase() === "download") return sendApk(env, chat);
    const id = arg.toUpperCase();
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
    if (url.pathname === "/stat" && req.method === "POST") return stat(req, env);
    if (url.pathname === "/tg" && req.method === "POST") {
      if (req.headers.get("x-telegram-bot-api-secret-token") !== env.WEBHOOK_SECRET) return new Response("no", { status: 403 });
      const upd = await req.json();
      if (upd.message) await onMessage(env, upd.message);
      return new Response("ok");
    }
    return new Response("eurus deck");
  },
};
