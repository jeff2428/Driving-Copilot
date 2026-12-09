import mileageIndex from "./thb_mileage_index.json";

const TDX_TOKEN_URL =
  "https://tdx.transportdata.tw/auth/realms/TDXConnect/protocol/openid-connect/token";
const TDX_HIGHWAY_NEWS_URL =
  "https://tdx.transportdata.tw/api/basic/v2/Road/Traffic/Live/News/Highway?$format=JSON";

let cachedToken = null;
let cachedTokenExpiresAt = 0;

function getTaipeiParts(nowMs = Date.now()) {
  const tw = new Date(nowMs + 8 * 3600 * 1000);
  return {
    year: tw.getUTCFullYear(),
    month: tw.getUTCMonth() + 1,
    day: tw.getUTCDate(),
    hour: tw.getUTCHours(),
    minute: tw.getUTCMinutes(),
    dayOfWeek: tw.getUTCDay(), // 0 = Sun, 6 = Sat
    iso: `${tw.getUTCFullYear()}-${String(tw.getUTCMonth() + 1).padStart(2, "0")}-${String(
      tw.getUTCDate()
    ).padStart(2, "0")}T${String(tw.getUTCHours()).padStart(2, "0")}:${String(
      tw.getUTCMinutes()
    ).padStart(2, "0")}:${String(tw.getUTCSeconds()).padStart(2, "0")}+08:00`,
  };
}

function parseRoadAndMileage(text) {
  const roadMatch = text.match(/(台\d+[甲乙丙丁戊]?線)/);
  if (!roadMatch) return null;
  const roadName = roadMatch[1];

  // Match e.g. 48K+300, 41.2K, 39K
  const kmRegex = /(\d+(?:\.\d+)?)\s*[Kk](?:\+(\d+))?/g;
  const kms = [];
  let m;
  while ((m = kmRegex.exec(text)) !== null) {
    const base = parseFloat(m[1]);
    const plusM = m[2] ? parseInt(m[2], 10) / 1000 : 0;
    if (Number.isFinite(base)) kms.push(base + plusM);
  }
  if (kms.length === 0) return { roadName, km: null };
  // Use the start mileage (first marker) as primary alert location
  return { roadName, km: kms[0] };
}

function lookupCoordinate(roadName, km) {
  const pts = mileageIndex[roadName];
  if (!pts || pts.length === 0 || km == null) return null;

  if (km <= pts[0][0]) {
    return pts[0][0] - km <= 15 ? { lat: pts[0][1], lng: pts[0][2] } : null;
  }
  const last = pts[pts.length - 1];
  if (km >= last[0]) {
    return km - last[0] <= 15 ? { lat: last[1], lng: last[2] } : null;
  }

  for (let i = 0; i < pts.length - 1; i++) {
    const a = pts[i];
    const b = pts[i + 1];
    if (km >= a[0] && km <= b[0]) {
      const span = b[0] - a[0];
      const t = span > 0 ? (km - a[0]) / span : 0;
      return {
        lat: Number((a[1] + (b[1] - a[1]) * t).toFixed(5)),
        lng: Number((a[2] + (b[2] - a[2]) * t).toFixed(5)),
      };
    }
  }
  return null;
}

function parseDirection(text) {
  if (/雙向/.test(text)) return "雙向";
  if (/南下|南向/.test(text)) return "南下";
  if (/北上|北向/.test(text)) return "北上";
  if (/東行|東向/.test(text)) return "東行";
  if (/西行|西向/.test(text)) return "西行";
  return "";
}

function dateNum(y, m, d) {
  return y * 10000 + m * 100 + d;
}

/**
 * Evaluate whether a THB construction news item is currently active or starting within 2 hours.
 * Returns { include: boolean, isActiveNow: boolean, scheduleNote: string }.
 */
export function evaluateSchedule(text, nowMs = Date.now()) {
  const tw = getTaipeiParts(nowMs);
  const todayNum = dateNum(tw.year, tw.month, tw.day);
  const nowMin = tw.hour * 60 + tw.minute;

  // Holiday skip check
  if (/例假日不施工|國定假日及例假日不施工|假日不施工/.test(text)) {
    if (tw.dayOfWeek === 0 || tw.dayOfWeek === 6) {
      return { include: false, isActiveNow: false, scheduleNote: "" };
    }
  }

  // Extract ROC dates (e.g. 115年12月9日)
  const dateRegex = /(\d{2,3})年(\d{1,2})月(\d{1,2})日/g;
  const dates = [];
  let dm;
  while ((dm = dateRegex.exec(text)) !== null) {
    const y = parseInt(dm[1], 10) + 1911;
    const mo = parseInt(dm[2], 10);
    const da = parseInt(dm[3], 10);
    dates.push(dateNum(y, mo, da));
  }

  if (dates.length >= 2) {
    const startDate = dates[0];
    const endDate = dates[dates.length - 1];
    if (todayNum < startDate || todayNum > endDate) {
      return { include: false, isActiveNow: false, scheduleNote: "" };
    }
  } else if (dates.length === 1) {
    const onlyDate = dates[0];
    const spansNextDay = /隔日|次日/.test(text);
    const tomorrowTw = getTaipeiParts(nowMs + 24 * 3600 * 1000);
    const yesterdayTw = getTaipeiParts(nowMs - 24 * 3600 * 1000);
    const yesterdayNum = dateNum(yesterdayTw.year, yesterdayTw.month, yesterdayTw.day);
    const tomorrowNum = dateNum(tomorrowTw.year, tomorrowTw.month, tomorrowTw.day);

    if (todayNum !== onlyDate) {
      // Allow overnight construction that started yesterday
      if (!(spansNextDay && yesterdayNum === onlyDate)) {
        // Also check if tomorrow's early-morning start is within 2 hours (e.g. 23:00 checking 00:30)
        if (!(tomorrowNum === onlyDate && nowMin >= 22 * 60)) {
          return { include: false, isActiveNow: false, scheduleNote: "" };
        }
      }
    }
  }

  // Extract time window (e.g. 8時至17時, 9時起至18時止, 8時30分至17時30分, 20時至隔日7時)
  const timeMatch = text.match(
    /(\d{1,2})\s*[時點](?:(\d{1,2})\s*分)?\s*(?:起)?\s*[至到~－-]\s*(隔日|次日)?\s*(\d{1,2})\s*[時點](?:(\d{1,2})\s*分)?/
  );
  if (!timeMatch) {
    // No explicit daily clock window; within date range -> treat as active
    return { include: true, isActiveNow: true, scheduleNote: "" };
  }

  const startH = parseInt(timeMatch[1], 10);
  const startM = timeMatch[2] ? parseInt(timeMatch[2], 10) : 0;
  const isOvernight = Boolean(timeMatch[3]);
  const endH = parseInt(timeMatch[4], 10);
  const endM = timeMatch[5] ? parseInt(timeMatch[5], 10) : 0;

  const startMin = startH * 60 + startM;
  const endMin = endH * 60 + endM;

  let active = false;
  if (isOvernight || endMin <= startMin) {
    active = nowMin >= startMin || nowMin < endMin;
  } else {
    active = nowMin >= startMin && nowMin < endMin;
  }

  if (active) {
    return { include: true, isActiveNow: true, scheduleNote: "" };
  }

  // Check if starting within next 120 minutes
  let diffMin = startMin - nowMin;
  if (diffMin < 0) diffMin += 24 * 60;
  if (diffMin > 0 && diffMin <= 120) {
    const hh = String(startH).padStart(2, "0");
    const mm = String(startM).padStart(2, "0");
    return { include: true, isActiveNow: false, scheduleNote: `即將施工 ${hh}:${mm}` };
  }

  return { include: false, isActiveNow: false, scheduleNote: "" };
}

function classifySeverity(text) {
  if (/全線封閉|道路封閉|封閉|中斷|坍方|落石阻斷|單線雙向|交通管制/.test(text)) {
    return "CLOSURE";
  }
  return "CONSTRUCTION";
}

async function getTdxToken(env) {
  const now = Date.now();
  if (cachedToken && now < cachedTokenExpiresAt - 60_000) {
    return cachedToken;
  }
  if (!env.TDX_CLIENT_ID || !env.TDX_CLIENT_SECRET) {
    throw new Error("Missing TDX_CLIENT_ID or TDX_CLIENT_SECRET");
  }
  const body = new URLSearchParams({
    grant_type: "client_credentials",
    client_id: env.TDX_CLIENT_ID,
    client_secret: env.TDX_CLIENT_SECRET,
  });
  const res = await fetch(TDX_TOKEN_URL, {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: body.toString(),
  });
  if (!res.ok) {
    throw new Error(`TDX token HTTP ${res.status}`);
  }
  const json = await res.json();
  cachedToken = json.access_token;
  cachedTokenExpiresAt = now + (json.expires_in || 86400) * 1000;
  return cachedToken;
}

async function buildRoadworksPayload(env) {
  const token = await getTdxToken(env);
  const res = await fetch(TDX_HIGHWAY_NEWS_URL, {
    headers: {
      Authorization: `Bearer ${token}`,
      Accept: "application/json",
    },
  });
  if (!res.ok) {
    throw new Error(`TDX highway news HTTP ${res.status}`);
  }
  const raw = await res.json();
  const newses = Array.isArray(raw.Newses) ? raw.Newses : [];
  const nowMs = Date.now();
  const tw = getTaipeiParts(nowMs);

  const events = [];
  for (const item of newses) {
    const title = String(item.Title || "").trim();
    const desc = String(item.Description || "").trim();
    const combined = `${title} ${desc}`;
    if (!combined.trim()) continue;

    // Skip non-traffic / non-impact notices that explicitly state no lane occupation unless closure
    const sched = evaluateSchedule(combined, nowMs);
    if (!sched.include) continue;

    const rm = parseRoadAndMileage(combined);
    if (!rm) continue;
    const coord = lookupCoordinate(rm.roadName, rm.km);
    if (!coord) continue;

    const updateTime = String(item.UpdateTime || raw.UpdateTime || "");
    const hhmm = updateTime.length >= 16 ? updateTime.slice(11, 16) : tw.iso.slice(11, 16);

    events.push({
      uid: `THB-${item.NewsID || events.length}`,
      roadName: rm.roadName,
      direction: parseDirection(combined),
      lat: coord.lat,
      lng: coord.lng,
      title,
      comment: desc || title,
      severity: classifySeverity(combined),
      isActiveNow: sched.isActiveNow,
      scheduleNote: sched.scheduleNote,
      happenTime: hhmm,
      sourceDetail: "公路局 168",
    });
  }

  return {
    source: "交通部公路局 TDX",
    updatedAt: raw.UpdateTime || tw.iso,
    count: events.length,
    events,
  };
}

export default {
  async fetch(request, env, ctx) {
    const url = new URL(request.url);
    const corsHeaders = {
      "Access-Control-Allow-Origin": "*",
      "Access-Control-Allow-Methods": "GET, OPTIONS",
      "Content-Type": "application/json; charset=utf-8",
    };

    if (request.method === "OPTIONS") {
      return new Response(null, { status: 204, headers: corsHeaders });
    }

    if (url.pathname === "/" || url.pathname === "/health") {
      return new Response(
        JSON.stringify({
          service: "thb-roadworks-proxy",
          status: "ok",
          endpoint: "/api/roadworks",
        }),
        { status: 200, headers: corsHeaders }
      );
    }

    if (url.pathname !== "/api/roadworks") {
      return new Response(JSON.stringify({ error: "Not Found" }), {
        status: 404,
        headers: corsHeaders,
      });
    }

    const ttlSec = Math.max(60, parseInt(env.CACHE_TTL_SECONDS || "180", 10) || 180);
    const cache = caches.default;
    const cacheKey = new Request(url.origin + "/api/roadworks", { method: "GET" });

    const cached = await cache.match(cacheKey);
    if (cached) {
      return cached;
    }

    try {
      const payload = await buildRoadworksPayload(env);
      const response = new Response(JSON.stringify(payload), {
        status: 200,
        headers: {
          ...corsHeaders,
          "Cache-Control": `public, max-age=${ttlSec}`,
        },
      });
      ctx.waitUntil(cache.put(cacheKey, response.clone()));
      return response;
    } catch (err) {
      return new Response(
        JSON.stringify({
          error: "Upstream TDX fetch failed",
          detail: err instanceof Error ? err.message : String(err),
        }),
        { status: 502, headers: corsHeaders }
      );
    }
  },
};
