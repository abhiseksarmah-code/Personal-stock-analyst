package com.abhisek.portfolioalerts;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * For each market (India, US): downloads the plan from the GitHub repo, fetches live prices,
 * works out a Buy / Wait / Hold / Buy more / Sell signal for every stock, and notifies when a
 * stock turns Buy, Buy more or Sell, or when the market dips enough to deploy the reserve.
 */
public final class Engine {
    static final String FEED_URL = "__FEED_URL__";
    static final String FEED_URL_US = "__FEED_URL_US__";
    static final String FEED_URL_CRYPTO = "__FEED_URL_CRYPTO__";
    /** owner/repo whose "latest" release holds the app (replaced at build time). */
    static final String REPO = "__REPO__";
    /** Read-only GitHub token baked in at build time (repo secret APP_READ_TOKEN); empty while the repo is public. */
    static final String GH_TOKEN = "__GH_TOKEN__";

    static boolean hasToken() {
        return GH_TOKEN.length() > 10 && !GH_TOKEN.startsWith("__");
    }

    static boolean isGitHub(String url) {
        return url.startsWith("https://raw.githubusercontent.com/") || url.startsWith("https://api.github.com/");
    }
    static final int UPDATE_ID = 900;
    static final String[] MARKETS = {"india", "us", "crypto"};
    static final String PREFS = "portfolio";
    static final String CHANNEL = "signals";
    static final int JOB_ID = 1001;
    static final long HOUR = 60L * 60L * 1000L;
    /** Price downloads run side by side (8 at a time) instead of one after another. */
    static final ExecutorService NET = Executors.newFixedThreadPool(8, r -> {
        Thread t = new Thread(r, "net");
        t.setDaemon(true);
        return t;
    });

    private Engine() {}

    static boolean isUs(String m) {
        return "us".equals(m);
    }

    static boolean isCrypto(String m) {
        return "crypto".equals(m);
    }

    static String feedUrl(String m) {
        return isCrypto(m) ? FEED_URL_CRYPTO : isUs(m) ? FEED_URL_US : FEED_URL;
    }

    /** Time zone a market's days are counted in (crypto trades 24/7; its days follow Dubai). */
    static String zone(String m) {
        return isCrypto(m) ? "Asia/Dubai" : isUs(m) ? "America/New_York" : "Asia/Kolkata";
    }

    static String label(String m) {
        return isCrypto(m) ? "Crypto" : isUs(m) ? "US" : "India";
    }

    static int idBase(String m) {
        return isCrypto(m) ? 500 : isUs(m) ? 300 : 100;
    }

    /** Price, 24h change and all-time high for several coins in one CoinGecko call (no key needed). */
    static java.util.Map<String, JSONObject> coingecko(java.util.Collection<String> ids) throws Exception {
        java.util.Map<String, JSONObject> map = new java.util.HashMap<>();
        if (ids.isEmpty()) return map;
        String url = "https://api.coingecko.com/api/v3/coins/markets?vs_currency=usd&ids="
                + URLEncoder.encode(String.join(",", ids), "UTF-8");
        JSONArray a = new JSONArray(get(url));
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.getJSONObject(i);
            double price = o.getDouble("current_price");
            double chg = o.isNull("price_change_percentage_24h") ? 0 : o.optDouble("price_change_percentage_24h", 0);
            JSONObject q = new JSONObject();
            q.put("price", price);
            q.put("prevClose", price / (1 + chg / 100));
            q.put("changePct", chg);
            q.put("high52", o.optDouble("ath", 0));
            q.put("low52", o.optDouble("atl", 0));
            q.put("time", System.currentTimeMillis());
            q.put("src", "CoinGecko");
            map.put(o.getString("id"), q);
        }
        return map;
    }

    /** Daily closes (UTC date -> price) for the last few weeks, from CoinGecko. */
    static java.util.TreeMap<String, Double> dailyClosesCg(String id) throws Exception {
        return dailyClosesCg(id, 20);
    }

    static java.util.TreeMap<String, Double> dailyClosesCg(String id, int days) throws Exception {
        JSONArray prices = new JSONObject(get("https://api.coingecko.com/api/v3/coins/" + URLEncoder.encode(id, "UTF-8")
                + "/market_chart?vs_currency=usd&days=" + days + "&interval=daily")).getJSONArray("prices");
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        java.util.TreeMap<String, Double> map = new java.util.TreeMap<>();
        for (int i = 0; i < prices.length(); i++) {
            JSONArray p = prices.getJSONArray(i);
            map.put(f.format(new Date(p.getLong(0))), p.getDouble(1));
        }
        return map;
    }

    /** Hourly background refresh, kept across reboots. */
    static void schedule(Context ctx) {
        JobScheduler js = (JobScheduler) ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (js == null) return;
        for (JobInfo j : js.getAllPendingJobs()) {
            if (j.getId() == JOB_ID) return;
        }
        JobInfo info = new JobInfo.Builder(JOB_ID, new ComponentName(ctx, RefreshJob.class))
                .setPeriodic(HOUR)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .build();
        js.schedule(info);
    }

    static String get(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(6000);
        c.setReadTimeout(10000);
        c.setRequestProperty("User-Agent",
                "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36");
        c.setRequestProperty("Accept", "application/json,text/html,*/*");
        c.setRequestProperty("Accept-Language", "en-US,en;q=0.9");
        if (hasToken() && isGitHub(url)) c.setRequestProperty("Authorization", "Bearer " + GH_TOKEN);
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (in != null) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            in.close();
        }
        c.disconnect();
        if (code >= 400) throw new Exception("HTTP " + code);
        return out.toString("UTF-8");
    }

    /** Live quote from Yahoo Finance's chart endpoint (no key needed, tiny response). */
    static JSONObject quote(String symbol) throws Exception {
        String path = "/v8/finance/chart/" + URLEncoder.encode(symbol, "UTF-8") + "?interval=1d&range=1d";
        String body;
        try {
            body = get("https://query1.finance.yahoo.com" + path);
        } catch (Exception e) {
            body = get("https://query2.finance.yahoo.com" + path);
        }
        JSONObject meta = new JSONObject(body).getJSONObject("chart")
                .getJSONArray("result").getJSONObject(0).getJSONObject("meta");
        double price = meta.getDouble("regularMarketPrice");
        double prev = meta.optDouble("chartPreviousClose", meta.optDouble("previousClose", price));
        JSONObject q = new JSONObject();
        q.put("price", price);
        q.put("prevClose", prev);
        q.put("changePct", prev > 0 ? (price / prev - 1) * 100 : 0);
        q.put("high52", meta.optDouble("fiftyTwoWeekHigh", 0));
        q.put("low52", meta.optDouble("fiftyTwoWeekLow", 0));
        q.put("time", meta.optLong("regularMarketTime", 0) * 1000L);
        q.put("src", "Yahoo");
        return q;
    }

    static Matcher googleMatch(String body, String sym, String ex) {
        Matcher m = Pattern.compile("\\[\"" + Pattern.quote(sym) + "\",\"" + Pattern.quote(ex)
                + "\"\\],\"(?:[^\"\\\\]|\\\\.)*\",\\d+,(?:\"[A-Z]{3}\"|null),\\[(-?[0-9.Ee+-]+),(-?[0-9.Ee+-]+),(-?[0-9.Ee+-]+)[^\\]]*\\],null,(-?[0-9.Ee+-]+)")
                .matcher(body);
        return m.find() ? m : null;
    }

    /** Backup source: the quote data Google Finance embeds in its quote page (about 1.2 MB a page). */
    static JSONObject quoteGoogle(String gsym) throws Exception {
        int c = gsym.lastIndexOf(':');
        String sym = gsym.substring(0, c);
        String ex = gsym.substring(c + 1);
        String body = get("https://www.google.com/finance/quote/" + URLEncoder.encode(sym, "UTF-8") + ":" + ex + "?hl=en");
        Matcher m = googleMatch(body, sym, ex);
        if (m == null && sym.contains("&")) m = googleMatch(body, sym.replace("&", "\\u0026"), ex);
        if (m == null) throw new Exception("price not found");
        double price = Double.parseDouble(m.group(1));
        double prev = Double.parseDouble(m.group(4));
        double hi = 0;
        double lo = 0;
        Matcher h = Pattern.compile(">52-wk high</div><div class=\"[^\"]*\">[^0-9<]*([0-9,]+(?:\\.[0-9]+)?)").matcher(body);
        if (h.find()) hi = Double.parseDouble(h.group(1).replace(",", ""));
        Matcher l = Pattern.compile(">52-wk low</div><div class=\"[^\"]*\">[^0-9<]*([0-9,]+(?:\\.[0-9]+)?)").matcher(body);
        if (l.find()) lo = Double.parseDouble(l.group(1).replace(",", ""));
        JSONObject q = new JSONObject();
        q.put("price", price);
        q.put("prevClose", prev);
        q.put("changePct", prev > 0 ? (price / prev - 1) * 100 : 0);
        q.put("high52", hi);
        q.put("low52", lo);
        q.put("time", System.currentTimeMillis());
        q.put("src", "Google");
        return q;
    }

    /** Yahoo first; if Yahoo refuses (HTTP 429), Google for the rest of this run. */
    static JSONObject quoteAny(String yahoo, String yahooAlt, String google, boolean[] yahooOk) throws Exception {
        if (yahooOk[0]) {
            try {
                return quote(yahoo);
            } catch (Exception e) {
                if (String.valueOf(e.getMessage()).contains("429")) yahooOk[0] = false;
                if (yahooAlt != null && !yahooAlt.isEmpty() && yahooOk[0]) {
                    try {
                        return quote(yahooAlt);
                    } catch (Exception ignored) {
                        // fall through to Google
                    }
                }
            }
        }
        return quoteGoogle(google);
    }

    /** India: weekdays 9:00 am to 4:45 pm IST. US: weekdays 9:30 am to 4:15 pm New York time. */
    static boolean marketHours(String m) {
        if (isCrypto(m)) return true;
        Calendar c = Calendar.getInstance(TimeZone.getTimeZone(zone(m)));
        int dow = c.get(Calendar.DAY_OF_WEEK);
        if (dow == Calendar.SATURDAY || dow == Calendar.SUNDAY) return false;
        int mins = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE);
        return isUs(m) ? (mins >= 9 * 60 + 30 && mins <= 16 * 60 + 15) : (mins >= 9 * 60 && mins <= 16 * 60 + 45);
    }

    /** Exact trading hours, for showing open/closed (NSE 9:15–15:30 IST, NYSE 9:30–16:00 ET, crypto always). */
    static boolean tradingNow(String m) {
        if (isCrypto(m)) return true;
        Calendar c = Calendar.getInstance(TimeZone.getTimeZone(zone(m)));
        int dow = c.get(Calendar.DAY_OF_WEEK);
        if (dow == Calendar.SATURDAY || dow == Calendar.SUNDAY) return false;
        int mins = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE);
        return isUs(m) ? (mins >= 9 * 60 + 30 && mins < 16 * 60) : (mins >= 9 * 60 + 15 && mins < 15 * 60 + 30);
    }

    static long atMinute(Calendar day, int mins) {
        Calendar c = (Calendar) day.clone();
        c.set(Calendar.HOUR_OF_DAY, mins / 60);
        c.set(Calendar.MINUTE, mins % 60);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        return c.getTimeInMillis();
    }

    /**
     * Session times for the countdown: phase (open, pre, closed, 24/7) and the next pre-market open,
     * market open and today's close as epoch ms. NSE pre-open 9:00, open 9:15, close 15:30 IST;
     * NYSE pre-market 4:00, open 9:30, close 16:00 ET. Exchange holidays are not known.
     */
    static JSONObject session(String m) {
        JSONObject o = new JSONObject();
        try {
            if (isCrypto(m)) {
                o.put("phase", "24/7");
                return o;
            }
            TimeZone tz = TimeZone.getTimeZone(zone(m));
            boolean us = isUs(m);
            int pre = us ? 4 * 60 : 9 * 60, open = us ? 9 * 60 + 30 : 9 * 60 + 15, close = us ? 16 * 60 : 15 * 60 + 30;
            long now = System.currentTimeMillis(), nextPre = 0, nextOpen = 0, closeAt = 0;
            String phase = "closed";
            for (int k = 0; k < 9 && (nextPre == 0 || nextOpen == 0); k++) {
                Calendar day = Calendar.getInstance(tz);
                day.add(Calendar.DAY_OF_MONTH, k);
                int dow = day.get(Calendar.DAY_OF_WEEK);
                if (dow == Calendar.SATURDAY || dow == Calendar.SUNDAY) continue;
                long tPre = atMinute(day, pre), tOpen = atMinute(day, open), tClose = atMinute(day, close);
                if (k == 0) {
                    if (now >= tPre && now < tOpen) phase = "pre";
                    else if (now >= tOpen && now < tClose) {
                        phase = "open";
                        closeAt = tClose;
                    }
                }
                if (nextPre == 0 && tPre > now) nextPre = tPre;
                if (nextOpen == 0 && tOpen > now) nextOpen = tOpen;
            }
            o.put("phase", phase);
            o.put("preAt", nextPre);
            o.put("openAt", nextOpen);
            o.put("closeAt", closeAt);
        } catch (Exception ignored) {
            // leave whatever was filled
        }
        return o;
    }

    static boolean anyMarketOpen() {
        for (String m : MARKETS) {
            if (marketHours(m)) return true;
        }
        return false;
    }

    static String today(String m) {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone(zone(m)));
        return f.format(new Date());
    }

    static String money(String cs, double v) {
        return cs + String.format(Locale.US, v >= 1000 ? "%,.0f" : "%,.2f", v);
    }

    static String shares(double s, boolean fractional) {
        if (!fractional) return String.valueOf(Math.round(s));
        double a = Math.abs(s);
        String t = String.format(Locale.US, a >= 10 || a == 0 ? "%.2f" : a >= 1 ? "%.3f" : a >= 0.01 ? "%.4f" : "%.6f", s);
        if (t.contains(".") && a < 10) t = t.replaceAll("0+$", "").replaceAll("\\.$", "");
        return t;
    }

    /** Refreshes every market (or only those open now) and returns the combined state. */
    static synchronized JSONObject runAll(Context ctx, boolean notify, boolean onlyOpen) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        // The three markets refresh at the same time, each on its own thread.
        java.util.List<Thread> workers = new java.util.ArrayList<>();
        for (String m : MARKETS) {
            if (onlyOpen && !marketHours(m) && !planChanged(ctx, m)) continue;
            Thread t = new Thread(() -> {
                try {
                    runMarket(ctx, m, notify);
                } catch (Exception e) {
                    try {
                        JSONObject prev = new JSONObject(sp.getString("state_" + m, "{}"));
                        prev.put("error", String.valueOf(e.getMessage()));
                        sp.edit().putString("state_" + m, prev.toString()).apply();
                    } catch (Exception ignored) {
                        // keep going with the other markets
                    }
                }
            }, "market-" + m);
            t.start();
            workers.add(t);
        }
        for (Thread t : workers) {
            try {
                t.join(90000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        return combinedState(ctx);
    }

    static JSONObject combinedState(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        JSONObject all = new JSONObject();
        for (String m : MARKETS) {
            try {
                all.put(m, new JSONObject(sp.getString("state_" + m, "{}")));
            } catch (Exception ignored) {
                // skip a broken saved state
            }
        }
        return all;
    }

    static void runMarket(Context ctx, String m, boolean notify) throws Exception {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        boolean us = isUs(m);
        boolean crypto = isCrypto(m);
        String label = label(m);
        JSONArray errors = new JSONArray();

        JSONObject feed;
        try {
            feed = new JSONObject(get(feedUrl(m) + "?t=" + System.currentTimeMillis()));
            String old = savedFeed(sp, m);
            if (notify && old != null && !old.equals(feed.toString())) {
                try {
                    String changes = planChanges(new JSONObject(old), feed);
                    if (!changes.isEmpty()) {
                        notifyUser(ctx, idBase(m) - 2, label + " \u00B7 Plan updated", changes + ".");
                    }
                } catch (Exception ignored) {
                    // a malformed old copy: just take the new plan
                }
            }
            sp.edit().putString("feed_" + m, feed.toString()).apply();
        } catch (Exception e) {
            String cached = savedFeed(sp, m);
            if (cached == null) throw new Exception("Could not download the " + label + " plan: " + e.getMessage());
            feed = new JSONObject(cached);
            errors.put("Plan not refreshed (" + e.getMessage() + "); using the saved copy");
        }

        String cs = feed.optString("currencySymbol", us ? "$" : "\u20B9");
        boolean fractional = feed.optBoolean("fractional", us);
        JSONObject rules = feed.optJSONObject("rules");
        if (rules == null) rules = new JSONObject();
        double buyBand = rules.optDouble("buyBand", 0.02);
        double buyMoreDrop = rules.optDouble("buyMoreDrop", 0.07);
        double dayDrop = rules.optDouble("dayDrop", 0.07);
        double mktDay = rules.optDouble("marketDayDrop", 0.03);
        double mktHigh = rules.optDouble("marketFromHigh", us ? 0.12 : 0.08);
        double maxWeight = rules.optDouble("maxWeight", 0.12);
        double trimAt = rules.optDouble("trimAt", maxWeight);
        double firstLotShare = rules.optDouble("firstLot", 0.4);
        double nextLotShare = rules.optDouble("nextLot", 0.3);
        String firstPct = Math.round(firstLotShare * 100) + "%";
        String today = today(m);
        double chaseBand = rules.optDouble("chaseBand", 0.10);
        double ceiling = rules.optDouble("ceiling", 0.15);
        int deadlineDays = rules.optInt("deadlineDays", 2);
        JSONArray tranches = feed.optJSONArray("tranches");
        int windowIdx = -1;
        String windowEnd = "";
        if (tranches != null) {
            for (int t = 0; t < tranches.length(); t++) {
                JSONObject tr = tranches.optJSONObject(t);
                if (tr == null) continue;
                String from = tr.optString("from", ""), to = tr.optString("to", "");
                if (!from.isEmpty() && !to.isEmpty() && today.compareTo(from) >= 0 && today.compareTo(to) <= 0) {
                    windowIdx = t;
                    windowEnd = to;
                }
            }
        }
        boolean deadline = windowIdx >= 0 && daysBetween(today, windowEnd) < deadlineDays;
        double capital = feed.optDouble("capital", us ? 10892 : 700000);
        int idBase = idBase(m);

        String savedSignals = sp.getString("signals_" + m, us ? "{}" : sp.getString("signals", "{}"));
        JSONObject prev = new JSONObject(savedSignals);
        JSONObject next = new JSONObject();
        boolean[] yahooOk = {true};
        JSONObject mkCfgEarly = feed.optJSONObject("market");
        java.util.Map<String, JSONObject> cg = new java.util.HashMap<>();
        if (crypto) {
            java.util.Set<String> ids = new java.util.LinkedHashSet<>();
            JSONArray hs = feed.optJSONArray("holdings");
            for (int i = 0; hs != null && i < hs.length(); i++) {
                String id = hs.getJSONObject(i).optString("coingecko", "");
                if (!id.isEmpty()) ids.add(id);
            }
            if (mkCfgEarly != null && !mkCfgEarly.optString("coingecko", "").isEmpty()) ids.add(mkCfgEarly.optString("coingecko"));
            try {
                cg = coingecko(ids);
            } catch (Exception e) {
                errors.put("CoinGecko unavailable (" + e.getMessage() + "); trying Yahoo");
            }
        }
        double pfInvested = 0;
        double pfValue = 0;
        double pfPrevValue = 0;
        int pfOwned = 0;
        int pfPriced = 0;
        JSONArray out = new JSONArray();
        JSONArray holdings = feed.optJSONArray("holdings");
        if (holdings == null) holdings = new JSONArray();

        // Cash: what has been put in, what is invested, the reserve kept aside, and what is left to invest.
        double reservePct = rules.optDouble("reservePct", 0.05);
        double minBuy = rules.optDouble("minBuy", 0);
        double reserveAmt = rules.has("reservePct") ? capital * reservePct : feed.optDouble("reserve", 0);
        double investedCost = 0;
        int nH = holdings.length();
        double[] cost = new double[nH], gap = new double[nH];
        for (int i = 0; i < nH; i++) {
            JSONObject h = holdings.getJSONObject(i);
            // Tracked-only holdings (the ETF core, bought with separate money) sit outside the plan's cash.
            if (h.optBoolean("trackOnly", false)) continue;
            double b = h.optDouble("boughtShares", 0);
            double av = h.isNull("avgCost") ? 0 : h.optDouble("avgCost", 0);
            cost[i] = b * (av > 0 ? av : h.optDouble("entry", 0));
            investedCost += cost[i];
            double target = h.has("targetWeight") ? h.optDouble("targetWeight") * capital
                    : h.optDouble("plannedShares", 0) * h.optDouble("entry", 0);
            gap[i] = Math.max(0, target - cost[i]);
        }
        double available = capital - investedCost - reserveAmt;
        // Group caps (for example AI chips at 35%): shrink that group's buys to what the cap still allows.
        JSONObject groupCaps = rules.optJSONObject("groupCaps");
        if (groupCaps != null) {
            java.util.Iterator<String> it = groupCaps.keys();
            while (it.hasNext()) {
                String g = it.next();
                double allowed = groupCaps.optDouble(g) * capital, held = 0, want = 0;
                for (int i = 0; i < nH; i++) {
                    if (!g.equals(holdings.getJSONObject(i).optString("group"))) continue;
                    held += cost[i];
                    want += gap[i];
                }
                double room = Math.max(0, allowed - held);
                if (want > room && want > 0) {
                    for (int i = 0; i < nH; i++) {
                        if (g.equals(holdings.getJSONObject(i).optString("group"))) gap[i] *= room / want;
                    }
                }
            }
        }
        // Not enough cash for every planned buy: scale them all down in proportion.
        double wanted = 0;
        for (int i = 0; i < nH; i++) {
            if (gap[i] < minBuy) gap[i] = 0;
            wanted += gap[i];
        }
        double scale = wanted > 0 ? Math.max(0, Math.min(1, available / wanted)) : 0;
        double toDeploy = 0;
        for (int i = 0; i < nH; i++) {
            gap[i] *= scale;
            if (gap[i] < minBuy) gap[i] = 0;
            toDeploy += gap[i];
        }

        // Start every price download now, in parallel; the loop below picks each one up.
        final boolean usF = us, cryptoF = crypto;
        final java.util.Map<String, JSONObject> cgF = cg;
        java.util.List<Future<JSONObject>> quotes = new java.util.ArrayList<>();
        for (int i = 0; i < nH; i++) {
            final JSONObject hq = holdings.getJSONObject(i);
            quotes.add(NET.submit(() -> {
                String s = hq.optString("symbol");
                JSONObject r = cgF.get(hq.optString("coingecko", "-"));
                if (r != null) return r;
                return quoteAny(hq.optString("yahoo", usF || cryptoF ? s : s + ".NS"), hq.optString("yahooAlt", ""),
                        hq.optString("google", usF ? s + ":NASDAQ" : s + ":NSE"), yahooOk);
            }));
        }
        final JSONObject mkCfgQ = mkCfgEarly == null ? new JSONObject() : mkCfgEarly;
        final JSONObject feedQ = feed;
        Future<JSONObject> indexQuote = NET.submit(() -> {
            JSONObject r = cgF.get(mkCfgQ.optString("coingecko", "-"));
            if (r != null) return r;
            return quoteAny(mkCfgQ.optString("yahoo", usF ? "^GSPC" : "^NSEI"), "",
                    mkCfgQ.optString("google", feedQ.optString("marketGoogle", usF ? ".INX:INDEXSP" : "NIFTY_50:INDEXNSE")), yahooOk);
        });

        for (int i = 0; i < holdings.length(); i++) {
            JSONObject h = new JSONObject(holdings.getJSONObject(i).toString());
            String name = h.optString("name");
            String sym = h.optString("symbol");
            double entry = h.optDouble("entry", 0);
            double avg = h.isNull("avgCost") ? 0 : h.optDouble("avgCost", 0);
            double bought = h.optDouble("boughtShares", 0);
            // Planned size follows the cash: shares owned + what the available balance funds at the entry price.
            boolean trackOnly = h.optBoolean("trackOnly", false);
            double planned = trackOnly ? h.optDouble("boughtShares", 0) : h.has("targetWeight") || rules.has("reservePct")
                    ? bought + (entry > 0 ? gap[i] / entry : 0) : h.optDouble("plannedShares", 0);
            h.put("plannedShares", planned);
            h.put("toBuy", gap[i]);
            // Already well above its target size: dips are not a reason to add more.
            boolean overTarget = h.has("targetWeight") && cost[i] > h.optDouble("targetWeight") * capital * 1.25;
            String tag = h.isNull("analystTag") ? "" : h.optString("analystTag", "");
            boolean thesisOk = h.optBoolean("thesisOk", true);
            String nextBuyFrom = h.optString("nextBuyFrom", "");
            boolean owned = bought > 1e-6;
            if (owned) pfOwned++;

            JSONObject q = null;
            try {
                q = quotes.get(i).get(40, TimeUnit.SECONDS);
            } catch (Exception e) {
                errors.put(name + ": live price unavailable");
            }

            String signal;
            String reason;
            if (q == null) {
                signal = prev.optString(name, owned ? "Hold" : "Wait");
                reason = "No live price right now; showing the last signal";
            } else {
                double p = q.getDouble("price");
                double day = q.getDouble("changePct") / 100.0;
                h.put("price", p);
                h.put("prevClose", q.getDouble("prevClose"));
                h.put("changePct", q.getDouble("changePct"));
                h.put("high52", q.getDouble("high52"));
                h.put("quoteTime", q.getLong("time"));
                if (owned) {
                    pfValue += p * bought;
                    pfPrevValue += q.getDouble("prevClose") * bought;
                    pfInvested += (avg > 0 ? avg : entry) * bought;
                    pfPriced++;
                }
                double weight = owned && !trackOnly ? p * bought / capital : 0;
                h.put("value", p * bought);
                h.put("weight", weight * 100);
                if (owned && avg > 0) h.put("gainPct", (p / avg - 1) * 100);
                double firstLot = planned * firstLotShare;
                double left = Math.max(0, planned - bought);
                double nextLot = Math.min(left, planned * nextLotShare);
                String firstText = fractional
                        ? "Buy about " + money(cs, firstLot * entry) + " (" + shares(firstLot, true) + " shares, first " + firstPct + ")"
                        : "Buy about " + Math.max(1, Math.round(firstLot)) + " shares (first " + firstPct + ")";
                String nextText = fractional
                        ? "buy about " + money(cs, nextLot * entry) + " more (" + shares(nextLot, true) + " shares)"
                        : "buy about " + Math.max(1, Math.round(nextLot)) + " more";

                if (trackOnly) {
                    signal = "Sell".equals(tag) ? "Sell" : "Hold";
                    reason = h.optString("note", "Long-term core holding, tracked only");
                } else if ("Sell".equals(tag)) {
                    signal = "Sell";
                    reason = h.optString("note", "Latest review: thesis broken");
                } else if (!owned) {
                    if (!thesisOk || "Wait".equals(tag)) {
                        signal = "Wait";
                        reason = "Paused by the latest review";
                    } else if (planned <= 1e-9) {
                        signal = "Wait";
                        reason = "No cash left in the plan for it; it gets a share of the next money you add";
                    } else if (entry > 0 && p <= entry * (1 + buyBand)) {
                        signal = "Buy";
                        reason = "Within " + Math.round(buyBand * 100) + "% of entry " + money(cs, entry) + ". "
                                + firstText + ", limit " + money(cs, entry);
                    } else if (deadline && entry > 0 && p <= entry * (1 + chaseBand)) {
                        double half = planned * (windowIdx == 0 ? firstLotShare : nextLotShare) * 0.5;
                        signal = "Buy";
                        reason = "Buying window closes " + windowEnd + " and it is "
                                + String.format(Locale.US, "%.1f%% above entry. ", (p / entry - 1) * 100)
                                + "Buy half the tranche: " + lotText(cs, half, entry, fractional)
                                + ", limit " + money(cs, entry * (1 + chaseBand)) + "; the rest rolls to the next window";
                    } else if (entry > 0 && p > entry * (1 + ceiling)) {
                        signal = "Wait";
                        reason = String.format(Locale.US, "%.1f%% above entry ", (p / entry - 1) * 100) + money(cs, entry)
                                + ", past the " + Math.round(ceiling * 100) + "% ceiling: not chasing; its money goes to names still in range";
                    } else {
                        signal = "Wait";
                        reason = String.format(Locale.US, "%.1f%% above entry ", (p / entry - 1) * 100) + money(cs, entry)
                                + (windowIdx >= 0 ? "; if still within " + Math.round(chaseBand * 100) + "% when the window closes ("
                                + windowEnd + "), buy half the tranche" : "");
                    }
                } else {
                    if (weight > trimAt) {
                        signal = "Sell";
                        reason = String.format(Locale.US, "Trim: %.1f%% of portfolio, above the %.0f%% trim line; sell back to about its target",
                                weight * 100, trimAt * 100);
                    } else if (weight > maxWeight) {
                        signal = "Hold";
                        reason = String.format(Locale.US, "%.1f%% of portfolio, above the %.0f%% cap: no more buys", weight * 100, maxWeight * 100)
                                + (trimAt > maxWeight ? String.format(Locale.US, "; trim only above %.0f%%", trimAt * 100) : "");
                    } else if (overTarget && (avg > 0 && p <= avg * (1 - buyMoreDrop) || day <= -dayDrop)) {
                        signal = "Hold";
                        reason = (avg > 0 && p < avg ? String.format(Locale.US, "%.1f%% below your cost ", (1 - p / avg) * 100) + money(cs, avg)
                                : String.format(Locale.US, "Down %.1f%% today", -day * 100))
                                + String.format(Locale.US, ", but it is already %.1f%% of the plan vs a %.1f%% target, so no more buys",
                                cost[i] / capital * 100, h.optDouble("targetWeight") * 100);
                    } else if (thesisOk && avg > 0 && p <= avg * (1 - buyMoreDrop)) {
                        signal = "Buy more";
                        reason = String.format(Locale.US, "%.1f%% below your cost ", (1 - p / avg) * 100) + money(cs, avg) + "; thesis intact";
                    } else if (thesisOk && day <= -dayDrop) {
                        signal = "Buy more";
                        reason = String.format(Locale.US, "Down %.1f%% today; thesis intact", -day * 100);
                    } else if (thesisOk && left > 1e-6 && today.compareTo(nextBuyFrom) >= 0
                            && entry > 0 && p <= entry * (1 + buyBand)) {
                        signal = "Buy more";
                        reason = "Next tranche due: " + nextText + " (" + shares(bought, fractional) + " of "
                                + shares(planned, fractional) + " owned), limit " + money(cs, entry);
                    } else if (thesisOk && left > 1e-6 && today.compareTo(nextBuyFrom) >= 0 && deadline
                            && entry > 0 && p <= entry * (1 + chaseBand)) {
                        double half = Math.min(left, planned * nextLotShare * 0.5);
                        signal = "Buy more";
                        reason = "Buying window closes " + windowEnd + ": buy half this tranche, "
                                + lotText(cs, half, entry, fractional) + ", limit " + money(cs, entry * (1 + chaseBand));
                    } else if ("Buy more".equals(tag)) {
                        signal = "Buy more";
                        reason = h.optString("note", "Latest review says add");
                    } else {
                        signal = "Hold";
                        reason = left > 1e-6
                                ? shares(bought, fractional) + " of " + shares(planned, fractional) + " shares owned"
                                        + (nextBuyFrom.isEmpty() ? "" : "; next lot from " + nextBuyFrom)
                                : "Thesis intact";
                    }
                }
            }
            h.put("signal", signal);
            if (crypto) reason = reason.replace(" shares", " coins").replace("shares)", "coins)");
            h.put("reason", reason);
            next.put(name, signal);

            String before = prev.optString(name, "");
            boolean actionable = signal.equals("Buy") || signal.equals("Buy more") || signal.equals("Sell");
            if (notify && actionable && !signal.equals(before)) {
                String priceText = q != null ? " Now " + money(cs, q.getDouble("price")) + "." : "";
                notifyUser(ctx, idBase + i, label + " \u00B7 " + signal.toUpperCase(Locale.US) + ": " + name,
                        reason + "." + priceText);
            }
            out.put(h);
        }

        JSONObject mkCfg = feed.optJSONObject("market");
        if (mkCfg == null) mkCfg = new JSONObject();
        String mkName = mkCfg.optString("name", us ? "S&P 500" : "Nifty 50");
        JSONObject market = new JSONObject();
        try {
            JSONObject n = indexQuote.get(40, TimeUnit.SECONDS);
            double p = n.getDouble("price");
            double hi = n.getDouble("high52");
            double day = n.getDouble("changePct") / 100.0;
            boolean dip = day <= -mktDay || (hi > 0 && p <= hi * (1 - mktHigh));
            market = n;
            market.put("dip", dip);
            if (hi > 0) market.put("fromHighPct", (p / hi - 1) * 100);
            if (dip && notify && !today.equals(sp.getString("lastDip_" + m, ""))) {
                String text = String.format(Locale.US, "%s %,.0f (%+.1f%% today, %.1f%% below its 52-week high). ",
                        mkName, p, day * 100, hi > 0 ? (1 - p / hi) * 100 : 0)
                        + "Deploy the " + money(cs, reserveAmt) + " reserve, value names first.";
                notifyUser(ctx, idBase - 1, label + " \u00B7 MARKET DIP: deploy reserve", text);
                sp.edit().putString("lastDip_" + m, today).apply();
            }
        } catch (Exception e) {
            errors.put(mkName + ": live level unavailable");
        }
        market.put("name", mkName);

        JSONObject portfolio = new JSONObject();
        portfolio.put("owned", pfOwned);
        portfolio.put("priced", pfPriced);
        if (pfPriced > 0) {
            portfolio.put("value", pfValue);
            portfolio.put("invested", pfInvested);
            portfolio.put("dayChange", pfValue - pfPrevValue);
            portfolio.put("dayPct", pfPrevValue > 0 ? (pfValue / pfPrevValue - 1) * 100 : 0);
            portfolio.put("gain", pfValue - pfInvested);
            portfolio.put("gainPct", pfInvested > 0 ? (pfValue / pfInvested - 1) * 100 : 0);
        }

        JSONObject history = null;
        try {
            history = history(sp, m, out, market, portfolio, crypto ? mkCfg.optString("coingecko", "bitcoin")
                    : mkCfg.optString("yahoo", us ? "^GSPC" : "^NSEI"), today, firstContribution(feed, today));
        } catch (Exception e) {
            // the chart is optional; never let it break the refresh
        }

        JSONObject state = new JSONObject();
        state.put("id", m);
        state.put("label", label);
        state.put("currencySymbol", cs);
        state.put("fractional", fractional);
        state.put("fx", feed.optDouble("fx", 0));
        state.put("localCurrency", feed.optString("localCurrency", ""));
        // Conversion to AED for the Overview tab (AED is pegged at 3.6725 per US dollar).
        if (us || crypto) {
            state.put("toAed", feed.optDouble("fx", 3.6725));
        } else {
            double usdinr = 0;
            try {
                JSONObject fq = quoteAny("INR=X", "", "USD-INR", yahooOk);
                usdinr = fq.optDouble("price", 0);
            } catch (Exception ignored) {
                // fall back to the last known rate
            }
            if (usdinr > 50 && usdinr < 200) sp.edit().putFloat("usdinr", (float) usdinr).apply();
            else usdinr = sp.getFloat("usdinr", (float) feed.optDouble("usdinr", 92.0));
            state.put("usdinr", usdinr);
            state.put("toAed", 3.6725 / usdinr);
        }
        state.put("fetchedAt", System.currentTimeMillis());
        state.put("planUpdated", feed.optString("updated", ""));
        state.put("summary", feed.optString("summary", ""));
        state.put("docUrl", feed.optString("docUrl", ""));
        state.put("reserve", reserveAmt);
        state.put("capital", capital);
        JSONObject cash = new JSONObject();
        cash.put("capital", capital);
        cash.put("invested", investedCost);
        cash.put("reserve", reserveAmt);
        cash.put("available", available);
        cash.put("planned", toDeploy);
        cash.put("reservePct", reservePct * 100);
        state.put("cash", cash);
        state.put("portfolio", portfolio);
        state.put("market", market);
        state.put("holdings", out);
        if (history != null) state.put("history", history);
        state.put("errors", errors);
        state.put("source", crypto && !cg.isEmpty() ? "CoinGecko" : yahooOk[0] ? "Yahoo Finance" : "Google Finance");
        state.put("open", marketHours(m));
        sp.edit().putString("signals_" + m, next.toString()).putString("state_" + m, state.toString()).apply();
    }

    static final int CHART_DAYS = 7;

    /** Daily closes (date in the market's time zone -> close) for the last month, from Yahoo Finance. */
    static java.util.TreeMap<String, Double> dailyCloses(String symbol, String tz) throws Exception {
        return dailyCloses(symbol, tz, "1mo");
    }

    static java.util.TreeMap<String, Double> dailyCloses(String symbol, String tz, String range) throws Exception {
        String path = "/v8/finance/chart/" + URLEncoder.encode(symbol, "UTF-8") + "?interval=1d&range=" + range;
        String body;
        try {
            body = get("https://query1.finance.yahoo.com" + path);
        } catch (Exception e) {
            body = get("https://query2.finance.yahoo.com" + path);
        }
        JSONObject r = new JSONObject(body).getJSONObject("chart").getJSONArray("result").getJSONObject(0);
        JSONArray ts = r.getJSONArray("timestamp");
        JSONArray cl = r.getJSONObject("indicators").getJSONArray("quote").getJSONObject(0).getJSONArray("close");
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone(tz));
        java.util.TreeMap<String, Double> outMap = new java.util.TreeMap<>();
        for (int i = 0; i < ts.length() && i < cl.length(); i++) {
            if (!cl.isNull(i)) outMap.put(f.format(new Date(ts.getLong(i) * 1000L)), cl.getDouble(i));
        }
        return outMap;
    }

    static String histId(JSONObject h, boolean crypto) {
        return crypto ? h.optString("coingecko", h.optString("symbol")) : h.optString("yahoo", h.optString("symbol"));
    }

    static JSONObject mapToJson(java.util.Map<String, Double> map) throws Exception {
        JSONObject o = new JSONObject();
        for (java.util.Map.Entry<String, Double> e : map.entrySet()) o.put(e.getKey(), e.getValue());
        return o;
    }

    static java.util.TreeMap<String, Double> jsonToMap(JSONObject o) {
        java.util.TreeMap<String, Double> map = new java.util.TreeMap<>();
        if (o == null) return map;
        java.util.Iterator<String> it = o.keys();
        while (it.hasNext()) {
            String k = it.next();
            map.put(k, o.optDouble(k));
        }
        return map;
    }

    static String firstContribution(JSONObject feed, String fallback) {
        JSONArray c = feed.optJSONArray("contributions");
        String first = "";
        for (int i = 0; c != null && i < c.length(); i++) {
            String d = c.optJSONObject(i) == null ? "" : c.optJSONObject(i).optString("date", "");
            if (!d.isEmpty() && (first.isEmpty() || d.compareTo(first) < 0)) first = d;
        }
        return first.isEmpty() ? fallback : first;
    }

    /** One purchase: the day it was registered, shares and price paid. */
    static class Lot {
        final String date;
        final double shares, price;

        /** Bought on a date we don't know: the "date" is when it was recorded, not when it was bought. */
        boolean undated;

        Lot(String date, double shares, double price) {
            this.date = date;
            this.shares = shares;
            this.price = price;
        }
    }

    /** A holding's purchases from its "lots"; any shares without a dated lot count from the plan's start. */
    static java.util.List<Lot> lots(JSONObject h, String fallbackDate) {
        java.util.List<Lot> out = new java.util.ArrayList<>();
        JSONArray a = h.optJSONArray("lots");
        double counted = 0, countedCost = 0;
        for (int i = 0; a != null && i < a.length(); i++) {
            JSONObject l = a.optJSONObject(i);
            if (l == null) continue;
            double sh = l.optDouble("shares", 0), pr = l.optDouble("price", 0);
            if (!(sh > 0) || !(pr > 0)) continue;
            Lot lot = new Lot(l.optString("date", fallbackDate), sh, pr);
            lot.undated = l.optBoolean("undated", false);
            out.add(lot);
            counted += sh;
            countedCost += sh * pr;
        }
        double bought = h.optDouble("boughtShares", 0);
        double avg = h.isNull("avgCost") ? 0 : h.optDouble("avgCost", 0);
        if (bought - counted > 1e-6 && avg > 0) {
            double rest = bought - counted;
            double pr = (bought * avg - countedCost) / rest;
            out.add(new Lot(fallbackDate, rest, pr > 0 ? pr : avg));
        }
        return out;
    }

    /**
     * Line chart data for the last 7 trading days (day-over-day %) and a lifetime
     * comparison. Each purchase counts only from the day it was registered: on its first day it moves from
     * the price paid to that day's close. Lifetime compares your gain with what the same money would have
     * made in the index if each purchase had bought the index on the same day.
     */
    static JSONObject history(SharedPreferences sp, String m, JSONArray holdings, JSONObject market,
                              JSONObject portfolio, String indexSymbol, String today, String startDate) throws Exception {
        String tz = zone(m);
        boolean crypto = isCrypto(m);

        java.util.List<JSONObject> owned = new java.util.ArrayList<>();
        java.util.List<java.util.List<Lot>> ownedLots = new java.util.ArrayList<>();
        String first = today;
        StringBuilder key = new StringBuilder(indexSymbol);
        for (int i = 0; i < holdings.length(); i++) {
            JSONObject h = holdings.getJSONObject(i);
            if (h.optDouble("boughtShares", 0) <= 1e-6) continue;
            java.util.List<Lot> ls = lots(h, startDate);
            if (ls.isEmpty()) continue;
            owned.add(h);
            ownedLots.add(ls);
            for (Lot l : ls) if (l.date.compareTo(first) < 0) first = l.date;
            key.append('|').append(histId(h, crypto));
        }
        long since = Math.max(0, daysBetween(first, today));
        final String range = since < 20 ? "1mo" : since < 80 ? "3mo" : since < 170 ? "6mo" : since < 350 ? "1y"
                : since < 710 ? "2y" : since < 1800 ? "5y" : "10y";
        final int cgDays = (int) Math.max(20, Math.min(3650, since + 10));
        key.append('#').append(crypto ? String.valueOf(cgDays / 30) : range);

        JSONObject cache = new JSONObject(sp.getString("hist2_" + m, "{}"));
        long now = System.currentTimeMillis();
        boolean stale = !key.toString().equals(cache.optString("key")) || now - cache.optLong("fetchedAt", 0) > 2 * HOUR;
        if (stale) {
            try {
                JSONObject fresh = new JSONObject();
                fresh.put("key", key.toString());
                fresh.put("fetchedAt", now);
                Future<java.util.TreeMap<String, Double>> idxF = NET.submit(() ->
                        crypto ? dailyClosesCg(indexSymbol, cgDays) : dailyCloses(indexSymbol, tz, range));
                java.util.Map<String, Future<java.util.TreeMap<String, Double>>> futs = new java.util.LinkedHashMap<>();
                for (JSONObject h : owned) {
                    final String y = histId(h, crypto);
                    final String alt = h.optString("yahooAlt", "");
                    futs.put(y, NET.submit(() -> {
                        try {
                            return crypto ? dailyClosesCg(y, cgDays) : dailyCloses(y, tz, range);
                        } catch (Exception e) {
                            if (alt.isEmpty()) throw e;
                            return dailyCloses(alt, tz, range);
                        }
                    }));
                }
                fresh.put("index", mapToJson(idxF.get(40, TimeUnit.SECONDS)));
                JSONObject syms = new JSONObject();
                for (java.util.Map.Entry<String, Future<java.util.TreeMap<String, Double>>> e : futs.entrySet()) {
                    try {
                        syms.put(e.getKey(), mapToJson(e.getValue().get(40, TimeUnit.SECONDS)));
                    } catch (Exception ignored) {
                        // that stock is left out of the chart
                    }
                }
                fresh.put("syms", syms);
                cache = fresh;
                sp.edit().putString("hist2_" + m, cache.toString()).apply();
            } catch (Exception e) {
                // keep the old cache, if any
            }
        }

        boolean live = marketHours(m);
        // The app's own daily record (index % and portfolio %), used if Yahoo's daily closes can't be reached.
        JSONObject snaps = new JSONObject(sp.getString("snaps_" + m, "{}"));
        if (live && market.has("changePct") && portfolio.has("dayPct") && !owned.isEmpty()) {
            snaps.put(today, new JSONArray().put(market.getDouble("changePct")).put(portfolio.getDouble("dayPct")));
            java.util.TreeMap<String, Double> order = jsonToMap(new JSONObject());
            java.util.Iterator<String> it = snaps.keys();
            while (it.hasNext()) order.put(it.next(), 0.0);
            while (order.size() > 30) snaps.remove(order.pollFirstEntry().getKey());
            sp.edit().putString("snaps_" + m, snaps.toString()).apply();
        }

        java.util.TreeMap<String, Double> index = jsonToMap(cache.optJSONObject("index"));
        if (index.size() < 2) {
            java.util.TreeMap<String, Double> order = new java.util.TreeMap<>();
            java.util.Iterator<String> it = snaps.keys();
            while (it.hasNext()) order.put(it.next(), 0.0);
            if (order.size() < 2) return null;
            java.util.List<String> sd = new java.util.ArrayList<>(order.keySet());
            JSONArray dates = new JSONArray(), idx = new JSONArray(), mine = new JSONArray();
            for (int k = Math.max(0, sd.size() - CHART_DAYS); k < sd.size(); k++) {
                JSONArray v = snaps.getJSONArray(sd.get(k));
                dates.put(sd.get(k));
                idx.put(v.getDouble(0));
                mine.put(v.getDouble(1));
            }
            JSONObject res = new JSONObject();
            res.put("dates", dates);
            res.put("index", idx);
            res.put("mine", mine);
            res.put("owned", owned.size());
            res.put("partial", false);
            res.put("source", "the app's own daily record (Yahoo daily closes unavailable)");
            return res;
        }
        // Today's session: live price while open; after the close, the closing quote fills the day
        // if Yahoo's daily series doesn't have it yet.
        String sess = sessionDate(m);
        boolean fill = false;
        if (market.has("price") && !live && !index.containsKey(sess) && market.optLong("time", 0) > 0) {
            SimpleDateFormat qf = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
            qf.setTimeZone(TimeZone.getTimeZone(tz));
            fill = sess.equals(qf.format(new Date(market.optLong("time"))));  // the quote is from that session (not a holiday)
        }
        if (market.has("price") && (live || fill)) index.put(live ? today : sess, market.getDouble("price"));
        JSONObject syms = cache.optJSONObject("syms");
        java.util.List<java.util.TreeMap<String, Double>> series = new java.util.ArrayList<>();
        boolean partial = false;
        for (JSONObject h : owned) {
            java.util.TreeMap<String, Double> map = jsonToMap(syms == null ? null : syms.optJSONObject(histId(h, crypto)));
            if (h.has("price") && (live || (fill && !map.isEmpty() && !map.containsKey(sess)))) map.put(live ? today : sess, h.getDouble("price"));
            if (map.isEmpty()) {
                partial = true;
                series.add(null);
            } else {
                series.add(map);
            }
        }

        // Day-over-day % change for the last 7 trading days. A purchase counts from its buy day:
        // that day it moves from the price paid to the close; days before it, it is left out.
        java.util.List<String> days = new java.util.ArrayList<>(index.keySet());
        int n = days.size();
        JSONArray dates = new JSONArray(), idx = new JSONArray(), mine = new JSONArray();
        for (int k = Math.max(1, n - CHART_DAYS); k < n; k++) {
            String d = days.get(k), dp = days.get(k - 1);
            dates.put(d);
            idx.put((index.get(d) / index.get(dp) - 1) * 100);
            double num = 0, den = 0;
            for (int j = 0; j < owned.size(); j++) {
                java.util.TreeMap<String, Double> map = series.get(j);
                if (map == null) continue;
                java.util.Map.Entry<String, Double> ce = map.floorEntry(d), pe = map.floorEntry(dp);
                for (Lot l : ownedLots.get(j)) {
                    if (l.undated || l.date.compareTo(dp) <= 0) {
                        if (ce == null || pe == null) continue;
                        num += l.shares * (ce.getValue() - pe.getValue());
                        den += l.shares * pe.getValue();
                    } else if (l.date.compareTo(d) <= 0) {
                        if (ce == null) continue;
                        num += l.shares * (ce.getValue() - l.price);
                        den += l.shares * l.price;
                    }
                }
            }
            if (den > 0) mine.put(num / den * 100);
            else mine.put(JSONObject.NULL);
        }

        JSONObject res = new JSONObject();
        res.put("dates", dates);
        res.put("index", idx);
        res.put("mine", mine);
        res.put("owned", owned.size());
        res.put("partial", partial);
        res.put("source", crypto ? "CoinGecko daily prices" : "Yahoo Finance daily closes");

        // Invested vs value, every trading day since the first purchase (for the Net worth trend).
        JSONArray wDates = new JSONArray(), wInv = new JSONArray(), wVal = new JSONArray();
        for (String d : days) {
            if (d.compareTo(first) < 0) continue;
            double inv = 0, val = 0;
            boolean any = false;
            for (int j = 0; j < owned.size(); j++) {
                java.util.TreeMap<String, Double> map = series.get(j);
                java.util.Map.Entry<String, Double> ce = map == null ? null : map.floorEntry(d);
                for (Lot l : ownedLots.get(j)) {
                    if (l.date.compareTo(d) > 0) continue;
                    any = true;
                    inv += l.shares * l.price;
                    // the day it was bought before any close exists, or with no history, it counts at the price paid
                    val += l.shares * (ce != null && ce.getKey().compareTo(l.date) >= 0 ? ce.getValue() : l.price);
                }
            }
            if (!any) continue;
            wDates.put(d);
            wInv.put(Math.round(inv * 100) / 100.0);
            wVal.put(Math.round(val * 100) / 100.0);
        }
        JSONObject worth = new JSONObject();
        worth.put("dates", wDates);
        worth.put("invested", wInv);
        worth.put("value", wVal);
        res.put("worth", worth);

        // Lifetime: since the first purchase, against the index bought on the same days with the same money.
        double idxNow = market.has("price") ? market.getDouble("price") : index.lastEntry().getValue();
        double cost = 0, val = 0, idxVal = 0;
        for (int j = 0; j < owned.size(); j++) {
            JSONObject h = owned.get(j);
            double price = h.has("price") ? h.getDouble("price")
                    : series.get(j) != null ? series.get(j).lastEntry().getValue() : Double.NaN;
            if (Double.isNaN(price)) {
                partial = true;
                continue;
            }
            for (Lot l : ownedLots.get(j)) {
                if (l.undated) continue;  // no buy date, so no fair index comparison
                java.util.Map.Entry<String, Double> e = index.floorEntry(l.date);
                if (e == null) e = index.ceilingEntry(l.date);
                if (e == null) continue;
                cost += l.shares * l.price;
                val += l.shares * price;
                idxVal += l.shares * l.price * idxNow / e.getValue();
            }
        }
        if (cost > 0) {
            JSONObject life = new JSONObject();
            life.put("since", first);
            life.put("cost", cost);
            life.put("minePct", (val / cost - 1) * 100);
            life.put("idxPct", (idxVal / cost - 1) * 100);
            life.put("mineGain", val - cost);
            life.put("idxGain", idxVal - cost);
            res.put("lifetime", life);
        }
        res.put("partial", partial);
        return res;
    }

    /** Date of the latest trading session: today once the market has opened, else the previous weekday. */
    static String sessionDate(String m) {
        if (isCrypto(m)) return today(m);
        Calendar c = Calendar.getInstance(TimeZone.getTimeZone(zone(m)));
        int mins = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE);
        int open = isUs(m) ? 9 * 60 + 30 : 9 * 60 + 15;
        if (mins < open) c.add(Calendar.DAY_OF_MONTH, -1);
        while (c.get(Calendar.DAY_OF_WEEK) == Calendar.SATURDAY || c.get(Calendar.DAY_OF_WEEK) == Calendar.SUNDAY) {
            c.add(Calendar.DAY_OF_MONTH, -1);
        }
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        f.setTimeZone(c.getTimeZone());
        return f.format(c.getTime());
    }

    /** Whole days from a to b (yyyy-MM-dd); negative if b is earlier. */
    static long daysBetween(String a, String b) {
        try {
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
            f.setTimeZone(TimeZone.getTimeZone("UTC"));
            return (f.parse(b).getTime() - f.parse(a).getTime()) / (24L * HOUR);
        } catch (Exception e) {
            return Long.MAX_VALUE;
        }
    }

    static String lotText(String cs, double sharesN, double price, boolean fractional) {
        return fractional
                ? "about " + money(cs, sharesN * price) + " (" + shares(sharesN, true) + " shares)"
                : "about " + Math.max(1, Math.round(sharesN)) + " shares";
    }

    static String savedFeed(SharedPreferences sp, String m) {
        return sp.getString("feed_" + m, isUs(m) ? null : sp.getString("feed", null));
    }

    /** Cheap check (one small download) for a closed market: has the plan changed since the last run? */
    static boolean planChanged(Context ctx, String m) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        try {
            String now = new JSONObject(get(feedUrl(m) + "?t=" + System.currentTimeMillis())).toString();
            return !now.equals(savedFeed(sp, m));
        } catch (Exception e) {
            return false;
        }
    }

    static java.util.LinkedHashMap<String, JSONObject> bySymbol(JSONObject feed) {
        java.util.LinkedHashMap<String, JSONObject> map = new java.util.LinkedHashMap<>();
        JSONArray a = feed.optJSONArray("holdings");
        if (a == null) return map;
        for (int i = 0; i < a.length(); i++) {
            JSONObject h = a.optJSONObject(i);
            if (h != null) map.put(h.optString("symbol"), h);
        }
        return map;
    }

    static String tagOf(JSONObject h) {
        return h.isNull("analystTag") ? "" : h.optString("analystTag", "");
    }

    /** Plain-language list of what changed between two versions of a plan ("" if nothing that matters). */
    static String planChanges(JSONObject oldF, JSONObject newF) {
        String cs = newF.optString("currencySymbol", "");
        boolean fr = newF.optBoolean("fractional", false);
        java.util.LinkedHashMap<String, JSONObject> a = bySymbol(oldF), b = bySymbol(newF);
        java.util.List<String> parts = new java.util.ArrayList<>();
        java.util.List<String> added = new java.util.ArrayList<>(), removed = new java.util.ArrayList<>(),
                resized = new java.util.ArrayList<>();
        for (String k : b.keySet()) if (!a.containsKey(k)) added.add(b.get(k).optString("name", k));
        for (String k : a.keySet()) if (!b.containsKey(k)) removed.add(a.get(k).optString("name", k));
        for (String k : b.keySet()) {
            JSONObject o = a.get(k), n = b.get(k);
            if (o == null) continue;
            String name = n.optString("name", k);
            double ob = o.optDouble("boughtShares", 0), nb = n.optDouble("boughtShares", 0);
            if (nb > ob + 1e-6) {
                String avg = n.isNull("avgCost") ? "" : ", avg cost " + money(cs, n.optDouble("avgCost", 0));
                parts.add("Buy recorded: " + name + ", now " + shares(nb, fr) + " shares" + avg);
            } else if (nb < ob - 1e-6) {
                parts.add("Sale recorded: " + name + ", now " + shares(nb, fr) + " shares");
            }
            String ot = tagOf(o), nt = tagOf(n);
            if (!ot.equals(nt)) parts.add(nt.isEmpty() ? name + ": review flag cleared" : name + ": review says " + nt);
            if (Math.abs(o.optDouble("plannedShares", 0) - n.optDouble("plannedShares", 0)) > 1e-6) resized.add(name);
        }
        if (!added.isEmpty()) parts.add(0, "Added " + String.join(", ", added));
        if (!removed.isEmpty()) parts.add(added.isEmpty() ? 0 : 1, "Removed " + String.join(", ", removed));
        if (!resized.isEmpty()) parts.add("New target size: " + String.join(", ", resized));
        return String.join("; ", parts);
    }

    static void ensureChannel(Context ctx) {
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        if (nm == null || nm.getNotificationChannel(CHANNEL) != null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL, "Buy and sell signals",
                NotificationManager.IMPORTANCE_HIGH);
        ch.setDescription("Alerts when a stock turns Buy, Buy more or Sell, and on market dips");
        nm.createNotificationChannel(ch);
    }

    static void notifyUser(Context ctx, int id, String title, String text) {
        Intent i = new Intent(ctx, MainActivity.class);
        i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        i.putExtra("market", title.startsWith("US") ? "us" : title.startsWith("Crypto") ? "crypto" : "india");
        PendingIntent pi = PendingIntent.getActivity(ctx, id, i,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        notifyUser(ctx, id, title, text, pi);
    }

    static void notifyUser(Context ctx, int id, String title, String text, PendingIntent pi) {
        ensureChannel(ctx);
        Notification n = new Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_notify)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build();
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        try {
            if (nm != null) nm.notify(id, n);
        } catch (SecurityException ignored) {
            // Notifications not allowed; the signal still shows in the app.
        }
    }
}
