package com.muse.android.tv.api.loader;

import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;

import com.github.catvod.crawler.DebugLogStore;
import com.github.catvod.crawler.diagnostics.LogCategory;
import com.github.catvod.net.OkHttp;
import com.muse.android.tv.server.Server;
import com.muse.android.tv.server.process.PushMaster;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * push v43/v25（Liu 2026-11-24 批准）：浏览器推送「升级为多画质」。
 * 探针认正片的结果一字不动；拿到推送地址后，在交给播放器前多走一步（后台线程、短超时、带推送原本的请求头）：
 *   1. 推送地址本身已是多画质主清单（≥2 条 #EXT-X-STREAM-INF）→ 原样播；
 *   2. 是单档子清单 → 先试页面声明的主清单（如 MissAV 脚本 source= 的 playlist.m3u8），再试同目录规律
 *      （子清单所在目录名是分辨率，如 720p、842x480，就试上一级 playlist.m3u8 / master.m3u8）；
 *      取回核实：≥2 档，且其中一档正是推送地址，才用；
 *   3. 站方把各分辨率给成独立地址（P站 mediaDefinitions 多条 hls）→ 逐档取回，合成本机多画质主清单
 *      （BANDWIDTH/RESOLUTION/CODECS 取自子清单，取不到按文件名/高度补），站方默认档排第一；
 *   4. 都不成 → 原地址照旧推，不报错。
 * 不按时长/段数判断；智能去广告仍由播放器对每个子清单各自生效（主清单无 #EXT-X-ENDLIST，HlsAdsParser 原样放行）。
 *
 * push v49/v33（Liu 2026-11-25 批准，123av Referer 修法 A）：浏览器推送登记了几套候选请求头时（原样嗅到的头 →
 * Referer=当前页 → 不带 Referer），取推送地址这一步（原本就有的第一次取清单）按序试，首个 2xx 且以 #EXTM3U 开头的
 * 那套即为选中头：后续找主清单/合成都用它，并交回播放器（Exo、MPV 的子清单/分片/key 请求都走这套头）。
 * 不另起网络往返；单次超时 5 秒、几套合计不超过 7 秒（沿用现值）；都不成照原头。记一行「播放」日志（选中第几套、各套状态码）。
 *
 * youzidj 修（2026-12-13，通用不认站名）：候选头第一套改为「新鲜 Cookie + Referer=当前页」
 * （WPA offerPushHeaderSets 登记，选中后 chosenHeaders 交播放器、分片同头）；取清单全部尝试
 * 都回 401/403 且非清单时同样判 STALE 交播放页现解——凭证类站点无 grant cookie 时清单地址
 * 回 403 JSON，原判只认 2xx 非清单，失效地址直交播放器报 Manifest Malformed。口径收紧：
 * 只有全部尝试都 401/403 才判；混有 2xx 非清单维持原判（不判）；网络失败（-1）不判。
 * 风险：真 403 防盗链站会多走一次播放页现解，现解失败照原地址起播（既有回落），不播错集。
 *
 * getav 类站修（2026-12-21，通用不认站名）：各档独立地址的站（档位表在页面脚本、
 * 每档是数百 KB 媒体清单）合成失败回落单档的修法——fetch 补 Accept-Language/Accept、
 * Range 只取清单头 128KB 并读满头部（行锚定标签判定，媒体形不再 16KB 早停，hybrid
 * 形在头部内必被看见）、截断按形态分流（JSON/主清单/ENDLIST 已在头部/形态未明回落
 * 全量取上限 4MB，纯媒体形接受头部，截断未取全的主清单档剔除、decl 候选不用，不
 * 静默降档/不绕 MEDIA abort；partial 206 须 Content-Range 证明完整才不算截断，
 * evidenceEnough 先 JSON 后 ENDLIST）、Range 回 400/401/403/405/406/416/501 回落
 * 普通取一次（凭证类普通取失败保留原码）、逐档 5xx/429/408/网络错重试一次（总等待
 * 10s 有界）、2160 档 BANDWIDTH 估计抬到实测之上、日志记各档状态码。4k 档保留
 * 可选、默认档仍 ≤1080（WPA d 标记），不改播放器全局选档。
 *
 * query 漂移身份放宽已撤回（2026-12-21）：曾放宽合成 contains 到同 host+path
 * （query 签名漂移容忍），三轮审计收紧强身份段/弱形排除/挥发数值门后仍有整类
 * 漏判（hd1080i/128kbps slug、分隔符日期挥发等），认形面追不完；且实测 getav
 * t 参数两次抓取完全一致，漂移非必需。故合成 contains 恢复基线逐字相等，
 * associates 恢复基线 suffix/urlset 原行为（youzidj v11 query 身份参数门），
 * 探针/filterTierDefs 同步 exact。表内地址与推送地址只差 query 时不合成、
 * 回落单档（安全方向，不播错集）。
 */
public final class PushMultiRes {

    public interface Callback {
        void onResult(String url);
    }

    private static final String TAG = "PushMultiRes";
    private static final long TIMEOUT_MS = 5000;
    // getav 类站修（2026-12-21，通用不认站名）：合成总等待 7s→10s（逐档失败重试一次，
    // 见 synthesize）；取清单试头合计仍 7s 不变（HEAD_WAIT_MS），不拖慢既有站起播。
    private static final long SYNTH_WAIT_MS = 10000;
    private static final long HEAD_WAIT_MS = 7000;
    private static final int MAX_BYTES = 512 * 1024;
    // 清单只取头部证据：Range 请求前 128KB 并读满头部（审计 P1-2：媒体形 16KB
    // 早停会漏看其后 MEDIA/STREAM 的 hybrid 形）；JSON/主清单/形态未明被截断时
    // 回落全量取，上限 FULL_MAX_BYTES。证据完整性见 evidenceEnough/needsComplete。
    private static final int FETCH_HEAD_BYTES = 131072;
    private static final int FULL_MAX_BYTES = 4 * 1024 * 1024;
    private static final int MAX_DEFS = 6;
    private static final Pattern RES_DIR = Pattern.compile("(?i)^(\\d{3,4}p|\\d{3,4}x\\d{3,4}|\\d{3,4}p_\\d+k)$");
    private static final Pattern ATTR_BW = Pattern.compile("(?i)(?:^|,)BANDWIDTH=(\\d+)");
    private static final Pattern ATTR_RES = Pattern.compile("(?i)(?:^|,)RESOLUTION=(\\d+)x(\\d+)");
    private static final Pattern FILE_KBPS = Pattern.compile("(?i)[_/-](\\d{3,5})K[_./-]");
    private static final Pattern FILE_HEIGHT = Pattern.compile("(?i)[_/-](\\d{3,4})P[_./-]");
    // 2026-11-29 B：Akamai urlset（如 spankbang hls-uranus.sb-cd.com/hls/1/7/17001845-,240p,480p,.mp4.urlset/master.m3u8）
    // 与同片单档直链（vdownload…/1/7/17001845-480p.mp4）：前缀、片子编号、档位集合。
    private static final Pattern URLSET_PATH = Pattern.compile("(?i)^(.*/)([^/,]+)-,([^/]*?),?\\.(mp4|m4v)\\.urlset(?:/.*)?$");
    private static final Pattern GRADE_MP4_PATH = Pattern.compile("(?i)^(.*/)([^/,]+)-(\\d{3,4}p|4k)\\.(mp4|m4v)$");

    private static final ExecutorService EXEC = Executors.newFixedThreadPool(4);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Map<String, Offer> OFFERS = lru(16);
    private static final Map<String, String> DONE = lru(32);
    private static final Map<String, List<Map<String, String>>> HEADER_SETS = lru(16);
    private static final Map<String, Map<String, String>> CHOSEN = lru(32);
    // 2026-11-30 A（麦田 NB 推送第一集）：取推送地址时每套头都是「2xx 但不是 m3u8」（限时地址已失效，站方回文字页）→ 记为失效，
    // 推送落地据此改用播放页现解（VideoActivity），不把失效地址交播放器。只看这一次取回的结构，不认站名。
    // youzidj 修：全部尝试都 401/403 非清单（凭证缺失/过期）同判失效，口径见类注释。
    private static final Map<String, Boolean> STALE = lru(16);

    private PushMultiRes() {
    }

    private static <V> Map<String, V> lru(int max) {
        return Collections.synchronizedMap(new LinkedHashMap<String, V>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, V> eldest) {
                return size() > max;
            }
        });
    }

    private static final class Def {
        final String url;
        final int height;
        final boolean def;

        Def(String url, int height, boolean def) {
            this.url = url;
            this.height = height;
            this.def = def;
        }
    }

    private static final class Offer {
        final List<Def> defs;
        final String declMaster;

        Offer(List<Def> defs, String declMaster) {
            this.defs = defs;
            this.declMaster = declMaster;
        }
    }

    private static final class Fetched {
        final int code;
        final String text;
        final String finalUrl;
        boolean rangeFallback; // Range 请求回 403/406/416 后已回落普通取（日志用）
        int rangeFallbackCode;
        boolean truncated; // 正文未读至 EOF/被截断（媒体形接受，主清单形不收/回落全量）
        boolean truncatedFallback; // 截断后已回落全量取（日志用）
        boolean capped; // 首取已触 FULL_MAX_BYTES 上限停读（不再二次全量取）

        Fetched(int code, String text, String finalUrl) {
            this.code = code;
            this.text = text;
            this.finalUrl = finalUrl;
        }

        boolean ok() {
            return code >= 200 && code < 300 && isPlaylistText(text);
        }
    }

    private static final class Variant {
        final String attrs;
        final String uri;
        final int height;
        final boolean def;

        Variant(String attrs, String uri, int height, boolean def) {
            this.attrs = attrs;
            this.uri = uri;
            this.height = height;
            this.def = def;
        }
    }

    /** 浏览器推送前登记本页探针带回的候选（各档 hls 列表 JSON、页面声明的主清单），按推送地址记。主线程调用。 */
    public static void offer(String stream, String hlsDefsJson, String declMaster) {
        if (TextUtils.isEmpty(stream)) return;
        List<Def> defs = new ArrayList<>();
        try {
            if (!TextUtils.isEmpty(hlsDefsJson)) {
                JSONArray arr = new JSONArray(hlsDefsJson);
                for (int i = 0; i < arr.length() && defs.size() < MAX_DEFS; i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    String u = o.optString("u", "");
                    if (!u.startsWith("http")) continue;
                    defs.add(new Def(u, o.optInt("h", 0), o.optInt("d", 0) == 1));
                }
            }
        } catch (Throwable ignored) {
        }
        STALE.remove(stream);
        CHOSEN.remove(stream); // youzidj v4：offer 同清 CHOSEN，与声明对齐
        DONE.remove(stream); // youzidj v3：重推必重试头，不吃旧 DONE
        String dm = declMaster == null ? "" : declMaster;
        if (defs.isEmpty() && dm.isEmpty()) {
            OFFERS.remove(stream);
            return;
        }
        OFFERS.put(stream, new Offer(defs, dm));
        DONE.remove(stream);
    }

    /**
     * push v49/v33：登记推送地址的候选请求头（按试的顺序：新鲜 Cookie+Referer=当前页 → 原样嗅到的头 → 新鲜 Cookie 不带 Referer；
     * 重复的已由调用方去掉）。主线程调用。只登记、不联网；upgrade 取推送地址那一步按序试。
     */
    public static void offerHeaders(String stream, List<Map<String, String>> sets) {
        if (TextUtils.isEmpty(stream)) return;
        CHOSEN.remove(stream);
        STALE.remove(stream);
        DONE.remove(stream); // youzidj v3：候选不足 2 套也清 DONE，重推重试
        if (sets == null || sets.size() < 2) {
            HEADER_SETS.remove(stream);
            return;
        }
        List<Map<String, String>> copy = new ArrayList<>();
        for (Map<String, String> m : sets) copy.add(m == null ? new LinkedHashMap<>() : new LinkedHashMap<>(m));
        HEADER_SETS.put(stream, copy);
        DONE.remove(stream);
    }

    /** push v49/v33：upgrade 试出来的选中头（没登记候选、或几套都不成时为 null——调用方照原头）。 */
    public static Map<String, String> chosenHeaders(String url) {
        if (TextUtils.isEmpty(url)) return null;
        Map<String, String> h = CHOSEN.get(url);
        return h == null ? null : new LinkedHashMap<>(h);
    }

    /** 2026-11-30 A + youzidj 修：upgrade 取推送地址时全部尝试都回「2xx 但不是 m3u8」，或全部都回
     * 401/403 非清单（地址已失效/凭证缺失）。没取过、混有其他状态、或有一套取到清单时为 false。 */
    public static boolean isStale(String url) {
        return !TextUtils.isEmpty(url) && STALE.containsKey(url);
    }

    /** 2026-11-30 A：推送落地改道现解时记一行「播放」日志（与本类同一标签）。 */
    public static void note(String message) {
        log(message);
    }

    /** push v45：该地址是否登记过多画质候选（网页源全局搜索播放据此决定要不要走升级，没登记的不联网、不多等）。 */
    public static boolean hasOffer(String url) {
        return !TextUtils.isEmpty(url) && OFFERS.containsKey(url);
    }

    /** 播放前升级；结果在主线程回调（失败也回调原地址）。只对 http(s) 的 m3u8 或登记过候选的地址联网。 */
    public static void upgrade(String url, Map<String, String> headers, Callback cb) {
        if (cb == null) return;
        if (TextUtils.isEmpty(url) || !(url.startsWith("http://") || url.startsWith("https://")) || PushMaster.isLocalMaster(url)) {
            cb.onResult(url);
            return;
        }
        String done = DONE.get(url);
        if (done != null) {
            cb.onResult(done);
            return;
        }
        Offer offer = OFFERS.get(url);
        List<Map<String, String>> sets = HEADER_SETS.get(url);
        if (offer == null && sets == null && !isM3u8(url)) {
            cb.onResult(url);
            return;
        }
        Map<String, String> h = headers == null ? Collections.emptyMap() : new LinkedHashMap<>(headers);
        try {
            EXEC.execute(() -> {
                String out = url;
                try {
                    out = doUpgrade(url, h, offer, sets);
                } catch (Throwable e) {
                    log("多画质升级异常，照原地址播放：" + e.getClass().getSimpleName());
                }
                if (TextUtils.isEmpty(out)) out = url;
                DONE.put(url, out);
                final String r = out;
                MAIN.post(() -> cb.onResult(r));
            });
        } catch (Throwable e) {
            cb.onResult(url);
        }
    }

    private static String doUpgrade(String url, Map<String, String> headers, Offer offer, List<Map<String, String>> sets) {
        Fetched self;
        STALE.remove(url);
        if (sets != null && sets.size() >= 2) {
            // push v49/v33：候选头按序试取推送地址（就是原本这一次取清单），首个 2xx + #EXTM3U 的那套即选中头。
            long deadline = System.currentTimeMillis() + HEAD_WAIT_MS;
            StringBuilder codes = new StringBuilder();
            Fetched got = null;
            Fetched firstBody = null; // bika v9 P1-1：多头全非清单时保留首个 2xx 正文供 JSON 解包
            int pick = -1;
            int tried = 0;
            int notM3u8 = 0;
            int authFail = 0; // youzidj 修：全部尝试都 401/403 非清单同判失效
            for (int i = 0; i < sets.size(); i++) {
                long left = deadline - System.currentTimeMillis();
                if (codes.length() > 0) codes.append("，");
                if (left <= 300) {
                    codes.append("第").append(i + 1).append("套 超时未试");
                    continue;
                }
                Fetched f = fetch(url, sets.get(i), Math.min(TIMEOUT_MS, left));
                tried++;
                if (f.code >= 200 && f.code < 300 && !f.ok()) { notM3u8++; if (firstBody == null) firstBody = f; }
                if (isAuthFail(f)) authFail++;
                codes.append("第").append(i + 1).append("套 ").append(f.code < 0 ? "失败" : String.valueOf(f.code)).append(f.code >= 200 && f.code < 300 && !f.ok() ? "(非m3u8)" : "")
                        .append("[cookie:").append(cookieNamesOf(sets.get(i))).append("]");
                if (f.ok()) {
                    got = f;
                    pick = i;
                    break;
                }
            }
            if (got != null) {
                headers = new LinkedHashMap<>(sets.get(pick));
                CHOSEN.put(url, new LinkedHashMap<>(headers));
                log("取清单试头：选中第" + (pick + 1) + "套（" + headerSetName(sets.get(pick)) + "）；" + codes);
                self = got;
            } else {
                log("取清单试头：" + sets.size() + " 套都不成，照原头播放；" + codes);
                if (tried == sets.size() && notM3u8 == tried) {
                    STALE.put(url, Boolean.TRUE);
                    log("推送地址已失效（各套都回 2xx 但不是清单），交播放页现解");
                } else if (tried == sets.size() && authFail == tried) {
                    // youzidj 修：全套 401/403 非清单——凭证缺失/过期，交播放页现解；
                    // 混有 2xx 非清单或网络失败时 authFail<tried，不判（维持原判）。
                    STALE.put(url, Boolean.TRUE);
                    log("推送地址凭证失效（各套都回 401/403 且不是清单），交播放页现解");
                }
                self = firstBody != null ? firstBody : new Fetched(-1, "", url);
            }
        } else {
            self = fetch(url, headers);
            if (self.code >= 200 && self.code < 300 && !self.ok()) {
                STALE.put(url, Boolean.TRUE);
                log("推送地址已失效（回 2xx 但不是清单），交播放页现解");
            } else if (isAuthFail(self)) {
                // youzidj 修：单套头（无候选登记）取清单 401/403 非清单同判失效交现解；
                // 网络失败 code=-1 不判。
                STALE.put(url, Boolean.TRUE);
                log("推送地址凭证失效（回 401/403 且不是清单），交播放页现解");
            }
        }
        // bika v8：签名接口形假直链（取回 JSON {"url":"/m3v/…m3u8"} 不是清单）——
        // 解出 JSON 里的真清单地址交播放器；解不出照原路（失效判定/原地址）。
        // bika v10 P1-2：仅 2xx 可解包——403/500 错误体带 url 也不当真清单、不清 STALE。
        if (!self.ok() && self.code >= 200 && self.code < 300) {
            String unwrapped = unwrapJsonStream(self.text, self.finalUrl.isEmpty() ? url : self.finalUrl, url, headers);
            if (!unwrapped.isEmpty()) {
                log("签名接口 JSON 解出真清单：" + shortUrl(unwrapped));
                STALE.remove(url);
                return unwrapped;
            }
        }
        if (self.ok()) {
            int n = countVariants(self.text);
            if (n >= 2) {
                log("推送地址已是多画质主清单（" + n + " 档），原样播放");
                return url;
            }
        }
        // 2. 找主清单：页面声明 → 同目录规律；核实 ≥2 档且含推送地址。
        List<String[]> cands = new ArrayList<>();
        if (offer != null && isM3u8(offer.declMaster) && !offer.declMaster.equals(url)) cands.add(new String[]{offer.declMaster, "页面声明"});
        for (String g : guessMasters(url)) {
            boolean dup = false;
            for (String[] c : cands) if (c[0].equals(g)) dup = true;
            if (!dup) cands.add(new String[]{g, "同目录"});
        }
        for (String[] c : cands) {
            Fetched m = fetch(c[0], stripCrossHostCreds(headers, url, c[0]));
            if (!m.ok()) continue;
            if (m.truncated && needsComplete(m)) {
                // 复审 P1-2：候选主清单截断且全量回落未成——头部变体表可能不全
                // （真变体/MEDIA 在界后），用它即静默降档/绕 abort，宁不用。
                log("候选主清单（" + c[1] + "）截断未取全，不用");
                continue;
            }
            int n = countVariants(m.text);
            if (n < 2) continue;
            if (!associates(m.text, m.finalUrl, url)) {
                log("候选主清单（" + c[1] + "）有 " + n + " 档但不含推送地址，不用");
                continue;
            }
            log("找到主清单（" + c[1] + "），" + n + " 档，默认交播放器按清单选：" + shortUrl(c[0]));
            return c[0];
        }
        // 3. 站方各档独立地址 → 合成本机主清单。
        if (offer != null && offer.defs.size() >= 2) {
            boolean contains = false;
            for (Def d : offer.defs) if (d.url.equals(url)) contains = true;
            if (!contains) {
                log("站方多档列表不含推送地址，不合成，照原地址播放");
                return url;
            }
            String local = synthesize(offer.defs, headers);
            if (local != null) return local;
            return url;
        }
        log("未找到多画质来源，照原地址播放（单档）");
        return url;
    }

    /**
     * bika v8/v10/v11/v12：响应体是 JSON 且带流字段指向流地址时解出绝对地址，否则空。
     * 仅 2xx 可解包（调用方门）；键优先级 stream/m3u8/play* 在通用 url 之前。
     * v11 身份门（退回单）：验清单只证真清单、不证目标集，不得覆盖身份——
     * 改名真集验清单路已砍，宁等不播错集。两遍扫描：第一遍收集全部候选，
     * 第二遍只放行名干对应者（边界匹配、排除通用名、只认路径文件名段，
     * 不认 query/host/目录子串）；无对应者不解，照原址/等待。
     * 身份命中后再取回查 finalUrl：重定向终局文件名段名干不对应则拒，
     * 不看终局状态码（403/404/500 终局别集同拒，v12）；取回失败终局未知
     * （finalUrl=候选本身）不据此拒，身份已成立，交播放器原路重试。
     */
    private static String unwrapJsonStream(String text, String base, String target, Map<String, String> headers) {
        try {
            if (text == null) return "";
            String t = text.trim();
            if (!t.startsWith("{")) return "";
            JSONObject o = new JSONObject(t);
            List<String[]> cands = new ArrayList<>();
            for (String k : new String[]{"stream", "m3u8", "playUrl", "play_url", "video_url", "url"}) {
                String v = o.optString(k, "").trim();
                if (v.isEmpty()) continue;
                String abs = resolve(base, v);
                String low = abs.toLowerCase(Locale.ROOT);
                int q = low.indexOf('?');
                String p = q > 0 ? low.substring(0, q) : low;
                if (!((low.startsWith("http://") || low.startsWith("https://"))
                        && (p.endsWith(".m3u8") || p.endsWith(".mp4")))) continue;
                cands.add(new String[]{k, abs});
            }
            for (String[] c : cands) {
                if (!unwrapMatchesTarget(c[1], target)) {
                    log("JSON 解包候选身份不符（键 " + c[0] + "），不用：" + shortUrl(c[1]));
                    continue;
                }
                Fetched f = fetch(c[1], headers);
                // v12：终局检查不看状态码——已知终局别集（403/404/500 同形）即拒；
                // 取回失败 finalUrl=候选本身（终局未知）不据此拒，声明保留。
                if (!TextUtils.isEmpty(f.finalUrl)
                        && !f.finalUrl.equals(c[1]) && !unwrapMatchesTarget(f.finalUrl, target)) {
                    log("JSON 解包候选重定向终局身份不符（键 " + c[0] + "），不用：" + shortUrl(f.finalUrl));
                    continue;
                }
                return c[1];
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    /** 通用名干：多集同名，出现即无法区分集身份，一律不作对应证据。 */
    private static boolean unwrapGenericStem(String stem) {
        switch (stem) {
            case "master": case "playlist": case "stream": case "index": case "video":
            case "play": case "player": case "default": case "main": case "file":
            case "media": case "output": case "hls": case "live": case "vod":
            case "movie": case "episode": case "chunklist": case "manifest":
            case "source": case "download": case "watch": case "content": case "data":
            case "fullhd": case "hd": case "sd": case "4k": case "8k":
            case "240p": case "360p": case "480p": case "540p": case "720p":
            case "1080p": case "1440p": case "2160p": case "4320p":
                return true;
            default:
                return false;
        }
    }

    /**
     * 地址的媒体文件名干（小写，含点分段如 ep40.fullhd）。
     * fromEncodedPath=true（目标签名址）：先解码，在解码串里取最后一个
     * /或= 后的媒体文件名（编码 path 里的 {hash}.m3u8）。
     * false（候选/终局址）：只认路径最后一段文件名，query/host/目录不算。
     */
    private static String unwrapMediaStem(String url, boolean fromEncodedPath) {
        try {
            if (TextUtils.isEmpty(url)) return "";
            if (fromEncodedPath) {
                String decoded = Uri.decode(url);
                Matcher m = Pattern.compile("(?i)(?:^|[/=])([^/?&#\\s]+)\\.(?:m3u8|mp4)(?:[?&#]|$)").matcher(decoded);
                String stem = "";
                while (m.find()) stem = m.group(1);
                return stem.toLowerCase(Locale.ROOT);
            }
            String p = url;
            int cut = p.length();
            int q = p.indexOf('?');
            if (q >= 0) cut = Math.min(cut, q);
            int h = p.indexOf('#');
            if (h >= 0) cut = Math.min(cut, h);
            p = p.substring(0, cut);
            int slash = p.lastIndexOf('/');
            String seg = slash >= 0 ? p.substring(slash + 1) : p;
            seg = Uri.decode(seg);
            String low = seg.toLowerCase(Locale.ROOT);
            if (low.endsWith(".m3u8")) return low.substring(0, low.length() - 5);
            if (low.endsWith(".mp4")) return low.substring(0, low.length() - 4);
            return "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    /**
     * bika v11：候选路径文件名干与目标名干边界对应才算同一集。
     * 目标名干通用/过短/纯数字无法区分集身份，一律不对应（宁等不播错集）；
     * 候选名干须等于目标名干，或以 -_. 为界含目标名干（hash_720p、ep40.fullhd.720），
     * 子串粘连（xhash、hashx、ep400 含 ep40）不算。
     */
    private static boolean unwrapMatchesTarget(String abs, String target) {
        String stem = unwrapMediaStem(target, true);
        if (stem.length() < 4 || unwrapGenericStem(stem)) return false;
        boolean hasLetter = false;
        for (int i = 0; i < stem.length(); i++) {
            char c = stem.charAt(i);
            if (c >= 'a' && c <= 'z') { hasLetter = true; break; }
        }
        if (!hasLetter) return false;
        String cand = unwrapMediaStem(abs, false);
        if (cand.isEmpty() || unwrapGenericStem(cand)) return false;
        if (cand.equals(stem)) return true;
        return cand.startsWith(stem + "-") || cand.startsWith(stem + "_") || cand.startsWith(stem + ".")
                || cand.endsWith("-" + stem) || cand.endsWith("_" + stem) || cand.endsWith("." + stem)
                || cand.contains("-" + stem + "-") || cand.contains("-" + stem + "_") || cand.contains("-" + stem + ".")
                || cand.contains("_" + stem + "-") || cand.contains("_" + stem + "_") || cand.contains("_" + stem + ".")
                || cand.contains("." + stem + "-") || cand.contains("." + stem + "_") || cand.contains("." + stem + ".");
    }

    private static String synthesize(List<Def> defs, Map<String, String> headers) {
        final Fetched[] got = new Fetched[defs.size()];
        final String[] codes = new String[defs.size()]; // 各档取回状态（日志定位用）
        final long deadline = System.currentTimeMillis() + SYNTH_WAIT_MS;
        CountDownLatch latch = new CountDownLatch(defs.size());
        for (int i = 0; i < defs.size(); i++) {
            final int idx = i;
            final String u = defs.get(i).url;
            try {
                EXEC.execute(() -> {
                    try {
                        long left = deadline - System.currentTimeMillis();
                        Fetched f = fetch(u, headers, Math.max(300, Math.min(TIMEOUT_MS, left)));
                        codes[idx] = codeName(f);
                        // getav 类站修：偶发 5xx/429/408/网络错/超时重试一次（其余 4xx
                        // 是确定拒绝、2xx 非清单是形态问题，都不重试）；重试仍在 10s 总等待内，
                        // 死档只剔除该档，≥2 档可用照常合成，不拖垮整表。
                        if (retryable(f)) {
                            try { Thread.sleep(250); } catch (InterruptedException ignored) { }
                            left = deadline - System.currentTimeMillis();
                            if (left > 800) {
                                Fetched f2 = fetch(u, headers, Math.min(TIMEOUT_MS, left));
                                codes[idx] = codes[idx] + "→" + codeName(f2);
                                f = f2; // 首取已失败，重试结果为准（日志保留两次状态码）
                            }
                        }
                        got[idx] = f;
                    } finally {
                        latch.countDown();
                    }
                });
            } catch (Throwable e) {
                latch.countDown();
            }
        }
        try {
            latch.await(SYNTH_WAIT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
        }
        StringBuilder tierCodes = new StringBuilder();
        for (int i = 0; i < defs.size(); i++) {
            if (tierCodes.length() > 0) tierCodes.append('/');
            int h = defs.get(i).height;
            tierCodes.append(h > 0 ? h + "P" : "?").append(':')
                    .append(codes[i] == null ? "超时未回" : codes[i]);
        }
        List<Variant> vs = new ArrayList<>();
        java.util.Set<Integer> heights = new java.util.HashSet<>();
        int defHeight = 0;
        for (int i = 0; i < defs.size(); i++) {
            Def d = defs.get(i);
            Fetched f = got[i];
            if (f == null || !f.ok()) continue;
            Variant v = toVariant(d, f);
            if (v == null) {
                if (hasTagLine(f.text, "#EXT-X-MEDIA:")) {
                    log("站方子清单带独立音轨/字幕组，不合成，照原地址播放；各档 " + tierCodes);
                    return null;
                }
                continue;
            }
            if (f.truncated && (hasTagLine(f.text, "#EXT-X-STREAM-INF:")
                    || hasTagLine(f.text, "#EXT-X-MEDIA:")
                    || hasTagLine(f.text, "#EXT-X-ENDLIST"))) {
                // 审计 P1-3 + 复审 P1-2：主清单形档截断且全量回落未成——变体表
                // 可能不全，收下头部变体是静默降档；ENDLIST 已在截断头部内出现
                // 是异常形（合法媒体清单 ENDLIST 在 EOF，头部截断不应看见），
                // 界后可能藏 MEDIA/STREAM，收下即绕 abort。宁剔该档
                // （其余档 ≥2 照常合成）。
                log("站方子清单主清单形截断未取全，剔除该档；各档 " + tierCodes);
                continue;
            }
            int key = v.height > 0 ? v.height : -(i + 1);
            if (!heights.add(key)) continue;
            vs.add(v);
            if (d.def) defHeight = v.height;
        }
        if (vs.size() < 2) {
            log("站方多档可用不足 2 档（取回 " + vs.size() + " 档），照原地址播放；各档 " + tierCodes);
            return null;
        }
        final int dh = defHeight;
        Collections.sort(vs, (a, b) -> {
            boolean ad = a.def, bd = b.def;
            if (ad != bd) return ad ? -1 : 1;
            return Integer.compare(b.height, a.height);
        });
        StringBuilder sb = new StringBuilder("#EXTM3U\n");
        StringBuilder names = new StringBuilder();
        for (Variant v : vs) {
            sb.append("#EXT-X-STREAM-INF:").append(v.attrs).append('\n').append(v.uri).append('\n');
            if (names.length() > 0) names.append('/');
            names.append(v.height > 0 ? v.height + "P" : "?");
        }
        String path = PushMaster.put(sb.toString());
        String local = Server.get().getAddress(path);
        log("已合成多画质主清单 " + vs.size() + " 档（" + names + "），站方默认档 " + (dh > 0 ? dh + "P" : "未标") + " 排第一；各档 " + tierCodes);
        return local;
    }

    /** 子清单 → 主清单里的一档。子清单若本身是单档主清单（P站），取其 STREAM-INF 属性与真实子清单地址；带 EXT-X-MEDIA 的不收。 */
    private static Variant toVariant(Def d, Fetched f) {
        String text = f.text;
        String base = TextUtils.isEmpty(f.finalUrl) ? d.url : f.finalUrl;
        if (hasTagLine(text, "#EXT-X-STREAM-INF:")) {
            if (hasTagLine(text, "#EXT-X-MEDIA:")) return null;
            String bestAttrs = null;
            String bestUri = null;
            long bestBw = -1;
            String[] lines = text.split("\\r?\\n");
            for (int i = 0; i < lines.length; i++) {
                String l = lines[i].trim();
                if (!l.startsWith("#EXT-X-STREAM-INF:")) continue;
                String attrs = l.substring("#EXT-X-STREAM-INF:".length());
                String uri = null;
                for (int j = i + 1; j < lines.length; j++) {
                    String n = lines[j].trim();
                    if (n.isEmpty()) continue;
                    if (n.startsWith("#")) continue;
                    uri = n;
                    break;
                }
                if (uri == null) continue;
                long bw = longOf(ATTR_BW, attrs);
                if (bw > bestBw) {
                    bestBw = bw;
                    bestAttrs = attrs;
                    bestUri = resolve(base, uri);
                }
            }
            if (bestAttrs == null) return null;
            int h = intOf(ATTR_RES, bestAttrs, 2);
            if (h <= 0) h = d.height;
            String attrs = bestAttrs;
            if (longOf(ATTR_BW, attrs) <= 0) attrs = "BANDWIDTH=" + estimateBw(d.url, h) + "," + attrs;
            if (intOf(ATTR_RES, attrs, 2) <= 0 && h > 0) attrs = attrs + ",RESOLUTION=" + widthOf(h) + "x" + h;
            return new Variant(attrs, bestUri, h, d.def);
        }
        if (hasTagLine(text, "#EXTINF:")) {
            int h = d.height > 0 ? d.height : (int) longOf(FILE_HEIGHT, d.url);
            String attrs = "BANDWIDTH=" + estimateBw(d.url, h) + (h > 0 ? ",RESOLUTION=" + widthOf(h) + "x" + h : "");
            return new Variant(attrs, base, h, d.def);
        }
        return null;
    }

    private static long estimateBw(String url, int h) {
        long k = longOf(FILE_KBPS, url);
        if (k > 0) return k * 1000;
        if (h >= 2160) return 20000000; // 实测 2160p59.94 约 18.4Mbps，估计须不低于实测防 ABR 误选
        if (h >= 1440) return 9000000;
        if (h >= 1080) return 5000000;
        if (h >= 720) return 3000000;
        if (h >= 480) return 1500000;
        if (h >= 360) return 800000;
        if (h > 0) return 400000;
        return 1000000;
    }

    private static int widthOf(int h) {
        int w = Math.round(h * 16f / 9f);
        return w % 2 == 0 ? w : w + 1;
    }

    private static long longOf(Pattern p, String s) {
        if (s == null) return -1;
        Matcher m = p.matcher(s);
        if (!m.find()) return -1;
        try {
            return Long.parseLong(m.group(1));
        } catch (Throwable e) {
            return -1;
        }
    }

    private static int intOf(Pattern p, String s, int group) {
        if (s == null) return -1;
        Matcher m = p.matcher(s);
        if (!m.find()) return -1;
        try {
            return Integer.parseInt(m.group(group));
        } catch (Throwable e) {
            return -1;
        }
    }

    static int countVariants(String text) {
        if (text == null) return 0;
        int n = 0;
        for (String l : text.split("\\r?\\n")) if (l.trim().startsWith("#EXT-X-STREAM-INF:")) n++;
        return n;
    }

    /** 行锚定标签判定：标签须在行首（容忍行首空白）；注释/属性值里出现的
     * 标签子串（如 #EXT-X-SESSION-DATA:VALUE="#EXT-X-ENDLIST"）不算。 */
    static boolean hasTagLine(String text, String tag) {
        if (text == null) return false;
        for (String raw : text.split("\\r?\\n")) {
            String l = raw.trim();
            if (!l.startsWith(tag)) continue;
            if (tag.endsWith(":")) return true;
            int n = tag.length();
            if (l.length() == n) return true;
            char c = l.charAt(n);
            if (!Character.isLetterOrDigit(c) && c != '-') return true;
        }
        return false;
    }

    /** 首个非空行是 #EXTM3U 标签（容忍 BOM）才算清单，子串开头不算。 */
    static boolean isPlaylistText(String text) {
        if (text == null) return false;
        String t = text.trim();
        if (t.startsWith("\uFEFF")) t = t.substring(1).trim();
        int nl = t.indexOf('\n');
        String first = (nl >= 0 ? t.substring(0, nl) : t).trim();
        if (first.equals("#EXTM3U")) return true;
        if (!first.startsWith("#EXTM3U") || first.length() <= 7) return false;
        char c = first.charAt(7);
        return !Character.isLetterOrDigit(c) && c != '-';
    }

    /**
     * youzidj v11 P1-7：主清单变体与推送地址身份关联——比 host + path + query
     * 身份，不再只比 path。query 承载集身份/凭证（?ep=2 形）时变体须同值，
     * 通用短 path（/index.m3u8、/720p.m3u8 等）不单独关联（须 query 身份
     * 强匹配且同 host），跨 host 同 path 不关联（path 全等且非通用、query
     * 身份相符才放行）。urlset 等价同过 host/query 门。宁不升级不播错集。
     */
    static boolean associates(String master, String masterUrl, String stream) {
        String sp = pathOf(stream);
        if (TextUtils.isEmpty(sp)) return false;
        String sHost = hostOf(stream);
        if (urlsetAssoc(pathOf(masterUrl), sp) && assocHostQuery(masterUrl, stream)) return true;
        String[] lines = master.split("\\r?\\n");
        boolean expect = false;
        for (String raw : lines) {
            String l = raw.trim();
            if (l.isEmpty()) continue;
            if (l.startsWith("#EXT-X-STREAM-INF")) {
                expect = true;
                continue;
            }
            if (l.startsWith("#")) continue;
            if (!expect) continue;
            expect = false;
            String variant = resolve(masterUrl, l);
            String vp = pathOf(variant);
            if (TextUtils.isEmpty(vp)) continue;
            if (!assocHostQuery(variant, stream)) continue;
            boolean sameHost = sHost != null && sHost.equalsIgnoreCase(hostOf(variant));
            boolean pathEq = vp.equals(sp);
            boolean suffix = (vp.endsWith(sp) && sp.startsWith("/"))
                    || (sp.endsWith(vp) && vp.startsWith("/"));
            if (!pathEq && !suffix) {
                if (urlsetAssoc(vp, sp)) return true;
                continue;
            }
            String shorter = vp.length() <= sp.length() ? vp : sp;
            if (isGenericStreamPath(shorter)) {
                // 通用 path 只认 query 身份强匹配（assocHostQuery 已验同值，
                // 还须确有身份参数且同 host），否则任意集 decl 都能冒充。
                if (sameHost && hasQueryIdentity(stream)) return true;
                continue;
            }
            if (!sameHost && !pathEq) continue;
            return true;
        }
        return false;
    }

    private static boolean isGenericStreamPath(String path) {
        if (path == null) return true;
        String[] segs = path.toLowerCase(Locale.ROOT).split("/");
        int real = 0;
        for (String seg : segs) {
            if (seg.isEmpty()) continue;
            real++;
            String base = seg.replaceAll("\\.(m3u8|mp4)$", "");
            if (!base.matches("index|master|playlist|main|stream|video|chunklist|manifest|"
                    + "hls|live|play|vod|media|output|default|\\d{3,4}p?|\\d{3,4}x\\d{3,4}|"
                    + "(360|480|540|720|1080|1440|2160)p?(_\\d+k?)?")) return false;
        }
        return real <= 3;
    }

    private static java.util.Map<String, String> queryParams(String url) {
        java.util.Map<String, String> out = new java.util.LinkedHashMap<>();
        try {
            String q = Uri.parse(url).getEncodedQuery();
            if (q == null) return out;
            for (String part : q.split("&")) {
                int eq = part.indexOf('=');
                if (eq <= 0) continue;
                out.put(part.substring(0, eq).toLowerCase(Locale.ROOT), part.substring(eq + 1));
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static boolean isIdentityParam(String k) {
        return k.matches("ep|episode|nid|id|vid|video|vod|movie|media|content|asset|"
                + "stream|sid|source|line|part|seq|num|index|file|path|url");
    }

    private static boolean hasQueryIdentity(String url) {
        for (String k : queryParams(url).keySet()) if (isIdentityParam(k)) return true;
        return false;
    }

    /** host/query 身份门：身份参数任一在场须双边同值（缺失即不关联）；token 类挥发参数不比。 */
    private static boolean assocHostQuery(String variant, String stream) {
        java.util.Map<String, String> vq = queryParams(variant);
        java.util.Map<String, String> sq = queryParams(stream);
        java.util.Set<String> keys = new java.util.HashSet<>();
        keys.addAll(vq.keySet());
        keys.addAll(sq.keySet());
        for (String k : keys) {
            if (!isIdentityParam(k)) continue;
            String vv = vq.get(k), sv = sq.get(k);
            if (vv == null || sv == null || !vv.equals(sv)) return false;
        }
        return true;
    }

    /** 2026-11-29 B：urlset 等价判定（纯字符串，不联网）。masterPath 须是 ≥2 档的 urlset；streamPath 为 urlset 或「编号-档位.mp4」。 */
    static boolean urlsetAssoc(String masterPath, String streamPath) {
        if (TextUtils.isEmpty(masterPath) || TextUtils.isEmpty(streamPath)) return false;
        Matcher mm = URLSET_PATH.matcher(masterPath);
        if (!mm.matches()) return false;
        List<String> mg = grades(mm.group(3));
        if (mg.size() < 2) return false;
        String sPre, sId;
        List<String> sg;
        Matcher sm = URLSET_PATH.matcher(streamPath);
        if (sm.matches()) {
            sPre = sm.group(1);
            sId = sm.group(2);
            sg = grades(sm.group(3));
        } else {
            Matcher gm = GRADE_MP4_PATH.matcher(streamPath);
            if (!gm.matches()) return false;
            sPre = gm.group(1);
            sId = gm.group(2);
            sg = new ArrayList<>();
            sg.add(gm.group(3).toLowerCase(Locale.ROOT));
        }
        if (!mm.group(2).equals(sId) || sg.isEmpty()) return false;
        String mPre = mm.group(1);
        if (!(mPre.equals(sPre) || mPre.endsWith(sPre) || sPre.endsWith(mPre))) return false;
        return mg.containsAll(sg);
    }

    private static List<String> grades(String list) {
        List<String> out = new ArrayList<>();
        if (list == null) return out;
        for (String g : list.split(",")) {
            String t = g.trim().toLowerCase(Locale.ROOT);
            if (!t.isEmpty() && !out.contains(t)) out.add(t);
        }
        return out;
    }

    /** 同目录规律：子清单所在目录名是分辨率（720p / 842x480 / 720P_4000K），试上一级 playlist.m3u8、master.m3u8。 */
    static List<String> guessMasters(String url) {
        List<String> out = new ArrayList<>();
        try {
            Uri u = Uri.parse(url);
            List<String> segs = u.getPathSegments();
            if (segs == null || segs.size() < 2) return out;
            String dir = segs.get(segs.size() - 2);
            if (dir.toLowerCase(Locale.ROOT).endsWith(".urlset")) {
                // 2026-11-29 B：Akamai urlset 目录——试同目录 master.m3u8（带原 query）；推送本身就是它则不重复。
                String ep = u.getEncodedPath();
                int cut = ep == null ? -1 : ep.lastIndexOf('/');
                if (cut > 0) {
                    String q = u.getEncodedQuery();
                    String cand = u.getScheme() + "://" + u.getEncodedAuthority() + ep.substring(0, cut) + "/master.m3u8" + (TextUtils.isEmpty(q) ? "" : "?" + q);
                    if (!ep.substring(cut + 1).equalsIgnoreCase("master.m3u8")) out.add(cand);
                }
                return out;
            }
            if (!RES_DIR.matcher(dir).matches()) return out;
            StringBuilder p = new StringBuilder();
            for (int i = 0; i < segs.size() - 2; i++) p.append('/').append(segs.get(i));
            String prefix = u.getScheme() + "://" + u.getEncodedAuthority() + p;
            String q = u.getEncodedQuery();
            for (String name : new String[]{"playlist.m3u8", "master.m3u8"}) {
                out.add(prefix + "/" + name);
                if (!TextUtils.isEmpty(q)) out.add(prefix + "/" + name + "?" + q);
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    static boolean isM3u8(String url) {
        if (TextUtils.isEmpty(url)) return false;
        String l = url.toLowerCase(Locale.ROOT);
        int q = l.indexOf('?');
        String p = q > 0 ? l.substring(0, q) : l;
        return p.endsWith(".m3u8") || l.contains(".m3u8?") || l.contains(".m3u8&");
    }

    private static String pathOf(String url) {
        try {
            return Uri.parse(url).getPath();
        } catch (Throwable e) {
            return "";
        }
    }

    private static String resolve(String base, String rel) {
        try {
            return java.net.URI.create(base).resolve(rel.replace(" ", "%20")).toString();
        } catch (Throwable e) {
            return rel;
        }
    }


    /** youzidj v3 诊断：只记 cookie 名。 */
    private static String cookieNamesOf(Map<String, String> set) {
        if (set == null) return "(无)";
        for (Map.Entry<String, String> e : set.entrySet()) {
            if (e.getKey() == null || !e.getKey().equalsIgnoreCase("Cookie")
                    || TextUtils.isEmpty(e.getValue())) continue;
            StringBuilder sb = new StringBuilder();
            for (String part : e.getValue().split(";")) {
                int eq = part.indexOf('=');
                if (eq <= 0) continue;
                if (sb.length() > 0) sb.append(",");
                sb.append(part.substring(0, eq).trim());
            }
            return sb.length() == 0 ? "(无)" : sb.toString();
        }
        return "(无)";
    }

    /** youzidj v3（审计 P1-2 部分）：候选主清单跨注册域时不带 Cookie/Authorization；
     * 播放器分片 per-host 过滤不在本包文件面，README 列残留。 */
    private static Map<String, String> stripCrossHostCreds(Map<String, String> headers, String from, String to) {
        if (headers == null || headers.isEmpty()) return headers;
        String fh = hostOf(from), th = hostOf(to);
        // youzidj v11 P1-8：https → http 降级同剥 Cookie/Authorization（Secure 不明文外送）。
        boolean downgrade = from != null && from.regionMatches(true, 0, "https://", 0, 8)
                && to != null && to.regionMatches(true, 0, "http://", 0, 7);
        if (!downgrade && fh != null && fh.equalsIgnoreCase(th)) return headers;
        if (!downgrade && fh != null && th != null && strictRegistrable(fh).equals(strictRegistrable(th))
                && !fh.matches("\\d+\\.\\d+\\.\\d+\\.\\d+")) return headers;
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : headers.entrySet()) {
            String k = e.getKey();
            if (k != null && (k.equalsIgnoreCase("Cookie") || k.equalsIgnoreCase("Authorization")
                    || k.equalsIgnoreCase("Proxy-Authorization"))) continue;
            out.put(k, e.getValue());
        }
        return out;
    }

    private static String hostOf(String url) {
        try { return Uri.parse(url).getHost(); } catch (Throwable t) { return null; }
    }

    // youzidj v11 P1-9：私有后缀表补全（pages.dev/workers.dev/cloudfront.net/
    // firebaseapp.com/azurewebsites.net/b-cdn.net/web.app 等）+ s3 regional/website
    // 形 + 省域 *.ah.cn 形 + 尾点归一；表外未知多级后缀仍按两段判（残留见 README，
    // 非完整 PSL）。异租户不合并页面 cookie、不保留整套头。
    private static String strictRegistrable(String host) {
        if (host == null) return "";
        host = host.toLowerCase(java.util.Locale.US).replaceAll("\\.+$", "");
        String[] p = host.split("\\.");
        if (p.length < 2) return host;
        // s3 形：bucket.s3.amazonaws.com / bucket.s3.<region>.amazonaws.com /
        // bucket.s3-website[-.]<region>.amazonaws.com 均以 bucket 为租户段；
        // s3.<region>.amazonaws.com（path-style 桶在路径里）整 host 为注册域。
        for (int i = 1; i < p.length - 1; i++) {
            if (p[i].equals("s3") || p[i].startsWith("s3-website")) {
                StringBuilder sb = new StringBuilder(p[i - 1]);
                for (int j = i; j < p.length; j++) sb.append('.').append(p[j]);
                return sb.toString();
            }
        }
        if (p[0].equals("s3") && p.length >= 4) return host;
        String last2 = p[p.length - 2] + "." + p[p.length - 1];
        boolean multi = (",github.io,gitlab.io,appspot.com,amazonaws.com,herokuapp.com,"
                + "netlify.app,vercel.app,blogspot.com,wordpress.com,pages.dev,workers.dev,"
                + "cloudfront.net,firebaseapp.com,azurewebsites.net,b-cdn.net,web.app,r2.dev,"
                + "deno.dev,fly.dev,onrender.com,railway.app,glitch.me,repl.co,replit.dev,"
                + "hf.space,streamlit.app,bitbucket.io,gitbook.io,readthedocs.io,surge.sh,"
                + "co.uk,org.uk,ac.uk,com.cn,net.cn,org.cn,gov.cn,edu.cn,co.jp,com.au,"
                + "net.au,org.au,com.hk,com.tw,co.kr,com.sg,").contains("," + last2 + ",")
                || (p[p.length - 1].length() == 2 && p[p.length - 2].matches("co|com|org|net|ac|gov|edu|ne|or|go|sch|mil|me|ltd|plc|nhs|police|mod|gob|gen|nom|ind|emp|firm|info|k12|lg|parliament"))
                || (p[p.length - 1].equals("cn") && p[p.length - 2].matches("ah|bj|cq|fj|gd|gs|gx|gz|ha|hb|he|hi|hl|hn|jl|js|jx|ln|nm|nx|qh|sc|sd|sh|sn|sx|tj|xj|xz|yn|zj|hk|mo|tw"));
        if (multi) return p.length >= 3 ? p[p.length - 3] + "." + last2 : host;
        return last2;
    }

    /** youzidj 修：选中头按结构命名（去重后套数/次序不定，按位置猜名会记错日志）。 */
    private static String headerSetName(Map<String, String> set) {
        boolean ref = false;
        boolean cookie = false;
        if (set != null) for (String k : set.keySet()) {
            if (k == null) continue;
            if (k.equalsIgnoreCase("Referer")) ref = true;
            if (k.equalsIgnoreCase("Cookie")) cookie = true;
        }
        if (ref && cookie) return "Referer+Cookie";
        if (ref) return "Referer=当前页";
        if (cookie) return "Cookie 不带 Referer";
        return "不带 Referer/Cookie";
    }

    /** youzidj 修：401/403 且正文不是清单（凭证缺失/过期形）。网络失败 code=-1 不算。 */
    private static boolean isAuthFail(Fetched f) {
        return f != null && (f.code == 401 || f.code == 403)
                && (f.text == null || !f.text.trim().startsWith("#EXTM3U"));
    }

    private static Fetched fetch(String url, Map<String, String> headers) {
        return fetch(url, headers, TIMEOUT_MS);
    }

    /**
     * getav 类站修 + 审计 P1-2/P1-3（2026-12-21，通用不认站名）：清单取回。
     * ①补 Accept-Language（系统 Locale）/Accept 头（已有非空不覆盖，空值不算
     * 已有、只发一份）；②Range bytes=0-131071 只取前 128KB 并读满头部——
     * 媒体形也不早停，EXTINF 后跟 MEDIA/STREAM 的 hybrid 在头部内必被看见；
     * 回 403/406/416（Range 被 WAF/源站拒绝）回落普通取一次；③截断按形态
     * 分流：JSON/主清单/形态未明被截断回落全量取（上限 4MB，decl 大主清单
     * associates、JSON 解包、真变体不在头部界后丢失），媒体形截断接受头部
     * （合成只需认形态，档位地址本身交播放器），末行残行丢弃不留坏 URI。
     * Range 只加在本次探针取回上，不进交播放器的选中头。
     */
    private static Fetched fetch(String url, Map<String, String> headers, long timeoutMs) {
        long deadline = System.currentTimeMillis() + Math.max(300, timeoutMs);
        Fetched f = fetchOnce(url, headers, timeoutMs, true, false);
        // Range 被拒整类回落普通取一次：400/405/406/501（Range 不被接受/未实现）、
        // 401/403（WAF 拦 Range 形）、416（范围不可满足）。
        if (f.code == 416 || f.code == 403 || f.code == 406 || f.code == 401
                || f.code == 400 || f.code == 405 || f.code == 501) {
            long left = deadline - System.currentTimeMillis();
            Fetched plain = fetchOnce(url, headers, Math.max(300, left), false, false);
            plain.rangeFallback = true;
            plain.rangeFallbackCode = f.code;
            // 凭证类（401/403）：普通取成（2xx）或仍是凭证拒绝才以普通取为准，
            // 普通取网络/5xx 失败保留原码（凭证判定不被瞬时失败洗掉）。
            // 非凭证类：普通取有 HTTP 回应即以普通取为准（404/500 等是资源
            // 本身状态，500 还能走合成重试）；网络失败保留原码。416 同此。
            boolean auth = f.code == 401 || f.code == 403;
            if (f.code == 416 || (plain.code >= 200 && plain.code < 300)
                    || plain.code == 401 || plain.code == 403
                    || (!auth && plain.code >= 0)) {
                f = plain;
            } else {
                f.rangeFallback = true;
                f.rangeFallbackCode = f.code;
            }
        }
        // 首取已触 4MB 上限：再全量取也是同一上限白读一遍，不二次取，
        // 截断标记保留，合成/decl 侧按截断未取全处理。
        if (f.truncated && !f.capped && needsComplete(f)) {
            long left = deadline - System.currentTimeMillis();
            if (left > 300) {
                Fetched full = fetchOnce(url, headers, left, false, true);
                if (full.code >= 200 && full.code < 300) {
                    full.truncatedFallback = true;
                    full.rangeFallback = f.rangeFallback;
                    full.rangeFallbackCode = f.rangeFallbackCode;
                    f = full;
                }
            }
        }
        return f;
    }

    /** 截断后必须取全的形态：JSON 解包体、主清单形（STREAM/MEDIA 行）、
     * ENDLIST 已在截断头部内（异常形，界后可能藏 MEDIA/STREAM）、形态未明
     * （头部只有清单头）；纯媒体形（EXTINF 行、无 STREAM/MEDIA/ENDLIST）不取全。 */
    static boolean needsComplete(Fetched f) {
        if (f == null || f.code < 200 || f.code >= 300 || f.text == null) return false;
        String t = f.text.trim();
        if (t.startsWith("\uFEFF")) t = t.substring(1).trim();
        if (t.startsWith("{") || t.startsWith("[")) return true;
        if (!isPlaylistText(f.text)) return false;
        if (hasTagLine(f.text, "#EXT-X-STREAM-INF:") || hasTagLine(f.text, "#EXT-X-MEDIA:")
                || hasTagLine(f.text, "#EXT-X-ENDLIST")) return true;
        return !hasTagLine(f.text, "#EXTINF:");
    }

    private static Fetched fetchOnce(String url, Map<String, String> headers, long timeoutMs, boolean useRange, boolean complete) {
        try {
            Request.Builder rb = new Request.Builder().url(url);
            boolean hasLang = false, hasAccept = false;
            if (headers != null) for (Map.Entry<String, String> e : headers.entrySet()) {
                if (TextUtils.isEmpty(e.getKey()) || TextUtils.isEmpty(e.getValue())) continue;
                if (e.getKey().equalsIgnoreCase("Range")) continue; // 本次取回的 Range 由下面统一加
                if (e.getKey().equalsIgnoreCase("Accept-Language")) hasLang = true;
                if (e.getKey().equalsIgnoreCase("Accept")) hasAccept = true;
                rb.header(e.getKey(), e.getValue());
            }
            if (!hasLang) rb.header("Accept-Language", acceptLanguage());
            if (!hasAccept) rb.header("Accept", "application/vnd.apple.mpegurl,application/x-mpegURL,*/*;q=0.8");
            if (useRange) rb.header("Range", "bytes=0-" + (FETCH_HEAD_BYTES - 1));
            try (Response res = OkHttp.client(timeoutMs).newCall(rb.build()).execute()) {
                ResponseBody body = res.body();
                String text = "";
                boolean truncated = false;
                boolean capped = false;
                if (body != null) {
                    InputStream in = body.byteStream();
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    byte[] buf = new byte[8192];
                    int n;
                    boolean stopped = false;
                    boolean headChecked = false;
                    while ((n = in.read(buf)) > 0) {
                        bos.write(buf, 0, n);
                        if (bos.size() >= FULL_MAX_BYTES) {
                            truncated = true;
                            capped = true;
                            stopped = true;
                            break;
                        }
                        if (!complete && bos.size() >= FETCH_HEAD_BYTES && !headChecked) {
                            headChecked = true;
                            String soFar = bos.toString(StandardCharsets.UTF_8.name());
                            if (evidenceEnough(soFar, bos.size())) {
                                // 复审 P1-2：停读未至 EOF 一律截断——ENDLIST
                                // 靠前出现不证明完整（界后可藏 MEDIA/变体）。
                                stopped = true;
                                truncated = true;
                                break;
                            }
                            // 证据不足（JSON/主清单/形态未明）：同流继续读到
                            // EOF/全量上限（源站忽略 Range 时不重复取）；206
                            // 头部流 EOF 后由 fetch 按截断回落全量取。
                        }
                    }
                    if (!stopped) {
                        // 读至响应 EOF：206 须 Content-Range 证明完整才不算截断
                        // （total 未知、range-end 小于 total-1、start 非 0、
                        // 无/坏 Content-Range 都是 partial）；200 以
                        // Content-Length 大于实读为截断。
                        if (res.code() == 206) {
                            if (!contentRangeComplete(res.header("Content-Range"), bos.size())) {
                                truncated = true;
                            }
                        } else {
                            long cl = -1;
                            try {
                                String clh = res.header("Content-Length");
                                if (clh != null) cl = Long.parseLong(clh.trim());
                            } catch (Throwable ignored) {
                            }
                            if (cl > bos.size()) truncated = true;
                        }
                    }
                    text = bos.toString(StandardCharsets.UTF_8.name());
                    if (truncated && isPlaylistText(text)) text = dropPartialLastLine(text);
                }
                Fetched out = new Fetched(res.code(), text, res.request().url().toString());
                out.truncated = truncated;
                out.capped = capped;
                return out;
            }
        } catch (Throwable e) {
            return new Fetched(-1, "", url);
        }
    }

    /** 206 是否被 Content-Range 证明为完整正文：bytes 0-(total-1)/total
     * 且实读 ≥ total。total 未知（*）、range-end 小于请求终点且小于
     * total-1、start 非 0、无/坏头都证明不了完整，按截断处理。 */
    private static boolean contentRangeComplete(String cr, int size) {
        if (cr == null) return false;
        try {
            String s = cr.trim().toLowerCase(Locale.ROOT);
            if (!s.startsWith("bytes")) return false;
            s = s.substring(5).trim();
            int dash = s.indexOf('-');
            int slash = s.lastIndexOf('/');
            if (dash <= 0 || slash <= dash) return false;
            long start = Long.parseLong(s.substring(0, dash).trim());
            long end = Long.parseLong(s.substring(dash + 1, slash).trim());
            String totalStr = s.substring(slash + 1).trim();
            if (totalStr.equals("*")) return false;
            long total = Long.parseLong(totalStr);
            return start == 0 && total > 0 && end == total - 1 && size >= total;
        } catch (Throwable e) {
            return false;
        }
    }

    /** 截断清单末行残行丢弃：界上切断的 URI/属性行不留坏档。 */
    private static String dropPartialLastLine(String text) {
        if (text.endsWith("\n") || text.endsWith("\r")) return text;
        int i = text.lastIndexOf('\n');
        return i >= 0 ? text.substring(0, i + 1) : "";
    }

    /**
     * 头部证据是否足够停读（行锚定，审计 P1-2）：
     * - ENDLIST 行出现即完整（注释/SESSION-DATA 值里的子串不算）；
     * - 未读满 128KB 头部不停（媒体形 16KB 早停已废：EXTINF 后跟
     *   MEDIA/STREAM 的 hybrid 必须在头部内被看见）；
     * - 读满头部后：媒体形（EXTINF 行、无 STREAM/MEDIA 行）停，截断接受；
     *   非清单非 JSON（错误页）停；JSON/主清单形/hybrid/形态未明不停，
     *   继续读全或由 fetch 回落全量取。
     */
    static boolean evidenceEnough(String text, int bytes) {
        if (text == null) return false;
        // 复审 P1-2：先 JSON 后 ENDLIST——JSON 字符串值里带 ENDLIST 行
        // 不证明完整，JSON 必须读全/回落全量解包。
        String t = text.trim();
        if (t.startsWith("\uFEFF")) t = t.substring(1).trim();
        if (t.startsWith("{") || t.startsWith("[")) return false;
        if (hasTagLine(text, "#EXT-X-ENDLIST")) return true;
        if (bytes < FETCH_HEAD_BYTES) return false;
        if (!isPlaylistText(text)) return true;
        if (hasTagLine(text, "#EXT-X-STREAM-INF:") || hasTagLine(text, "#EXT-X-MEDIA:")) return false;
        return hasTagLine(text, "#EXTINF:");
    }

    /** 合成逐档重试口径：5xx/429/408/网络错/超时（code=-1）可重试；其余 4xx、2xx 非清单不重试。 */
    static boolean retryable(Fetched f) {
        return f != null && !f.ok() && (f.code < 0 || f.code == 429 || f.code == 408
                || (f.code >= 500 && f.code < 600));
    }

    private static String codeName(Fetched f) {
        if (f == null) return "无结果";
        String s = f.code < 0 ? "失败" : String.valueOf(f.code);
        if (f.code >= 200 && f.code < 300 && !f.ok()) s += "(非m3u8)";
        if (f.rangeFallback) s += "(" + f.rangeFallbackCode + "回落)";
        if (f.truncatedFallback) s += "(截断全量)";
        if (f.truncated) s += "(截断)";
        return s;
    }

    static String acceptLanguage() {
        return acceptLanguageOf(Locale.getDefault());
    }

    static String acceptLanguageOf(Locale locale) {
        String tag = locale == null ? "" : locale.toLanguageTag();
        if (TextUtils.isEmpty(tag) || "und".equals(tag)) return "en-US,en;q=0.9";
        return tag.toLowerCase(Locale.ROOT).startsWith("en") ? tag : tag + ",en;q=0.8";
    }

    private static String shortUrl(String url) {
        if (url == null) return "";
        return url.length() <= 120 ? url : url.substring(0, 120) + "...";
    }

    private static void log(String message) {
        DebugLogStore.add(LogCategory.PLAY, TAG, "push 多画质 " + message, false);
    }
}
