package com.muse.android.tv.player.exo;

import android.net.Uri;

import androidx.annotation.Nullable;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;

import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * youzidj v8 P2-6：播放器分片/key per-host cookie 过滤——请求 host 与清单 host 或
 * Referer host 严格同站（注册域相同、异租户/异 IP 不算）时带整套头；跨注册域分片
 * 走剥掉 Cookie/Authorization 的源，页面登录态/单集 grant 不外送跨域 CDN。
 * 只在头里有 Cookie/Authorization 时装上（ExoMediaSourceFactory 判定），无 cookie
 * 的源（KVS/123av 等）根本不经过这里、行为不变。MPV 无 per-request 钩子，不在此面。
 */
final class CookieHostDataSource implements DataSource {

    static final class Factory implements DataSource.Factory {
        private final DataSource.Factory withCookie;
        private final DataSource.Factory withoutCookie;
        private final String refererHost;
        // youzidj v11 P1-8：清单/Referer scheme——https 来源的整套头不发往 http 分片。
        private final String manifestScheme;
        private final String refererScheme;
        private final java.util.concurrent.atomic.AtomicReference<String> learnedScheme =
                new java.util.concurrent.atomic.AtomicReference<>();
        // youzidj v9 P1-4：manifestHost 为空（预加载路）时首请求 host 学习为清单域，
        // 同一 Factory 的后续分片按学习域判定；主播放路传入清单 host 不学习。
        private final java.util.concurrent.atomic.AtomicReference<String> learnedHost;

        Factory(DataSource.Factory withCookie, DataSource.Factory withoutCookie,
                String manifestHost, String refererHost, String manifestScheme, String refererScheme) {
            this.withCookie = withCookie;
            this.withoutCookie = withoutCookie;
            this.refererHost = refererHost;
            this.manifestScheme = manifestScheme;
            this.refererScheme = refererScheme;
            this.learnedHost = new java.util.concurrent.atomic.AtomicReference<>(manifestHost);
        }

        @Override
        public DataSource createDataSource() {
            return new CookieHostDataSource(withCookie.createDataSource(),
                    withoutCookie.createDataSource(), learnedHost, refererHost, manifestScheme, refererScheme, learnedScheme);
        }
    }

    private final DataSource withCookie;
    private final DataSource withoutCookie;
    private final java.util.concurrent.atomic.AtomicReference<String> manifestHostRef;
    private final String refererHost;
    private final String manifestScheme;
    private final String refererScheme;
    private final java.util.concurrent.atomic.AtomicReference<String> learnedScheme;
    @Nullable
    private DataSource current;

    private CookieHostDataSource(DataSource withCookie, DataSource withoutCookie,
                                 java.util.concurrent.atomic.AtomicReference<String> manifestHostRef,
                                 String refererHost, String manifestScheme, String refererScheme,
                                 java.util.concurrent.atomic.AtomicReference<String> learnedScheme) {
        this.withCookie = withCookie;
        this.withoutCookie = withoutCookie;
        this.manifestHostRef = manifestHostRef;
        this.refererHost = refererHost;
        this.manifestScheme = manifestScheme;
        this.refererScheme = refererScheme;
        this.learnedScheme = learnedScheme;
    }

    @Override
    public void addTransferListener(TransferListener transferListener) {
        withCookie.addTransferListener(transferListener);
        withoutCookie.addTransferListener(transferListener);
    }

    @Override
    public long open(DataSpec dataSpec) throws IOException {
        String host = dataSpec.uri == null ? null : dataSpec.uri.getHost();
        String manifestHost = manifestHostRef.get();
        if (manifestHost == null && host != null) {
            // 预加载首请求即清单：学习其 host 为允许域，本请求带整套头。
            manifestHostRef.compareAndSet(null, host);
            manifestHost = manifestHostRef.get();
        }
        boolean keep = strictCookieSite(host, manifestHost) || strictCookieSite(host, refererHost);
        // youzidj v11 P1-8：https 清单 → http 分片/key 一律剥头（Secure cookie
        // 不明文外送）；预加载首请求学习清单 scheme，同口径。https 页 → http
        // 清单的页面 cookie 合并已在上游门控，清单自身 cookie 不在此误剥。
        String scheme = dataSpec.uri == null ? null : dataSpec.uri.getScheme();
        if (learnedScheme.get() == null && scheme != null) learnedScheme.compareAndSet(null, scheme);
        String srcScheme = manifestScheme != null ? manifestScheme : learnedScheme.get();
        if ("http".equalsIgnoreCase(scheme) && "https".equalsIgnoreCase(srcScheme)) keep = false;
        current = keep ? withCookie : withoutCookie;
        return current.open(dataSpec);
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        if (current == null) throw new IOException("CookieHostDataSource not opened");
        return current.read(buffer, offset, length);
    }

    @Nullable
    @Override
    public Uri getUri() {
        return current == null ? null : current.getUri();
    }

    @Override
    public Map<String, List<String>> getResponseHeaders() {
        return current == null ? Collections.emptyMap() : current.getResponseHeaders();
    }

    @Override
    public void close() throws IOException {
        DataSource c = current;
        current = null;
        if (c != null) c.close();
    }

    static boolean strictCookieSite(String a, String b) {
        if (a == null || b == null) return false;
        a = a.toLowerCase(Locale.US);
        b = b.toLowerCase(Locale.US);
        if (a.equals(b)) return true;
        if (a.matches("\\d+\\.\\d+\\.\\d+\\.\\d+") || b.matches("\\d+\\.\\d+\\.\\d+\\.\\d+")
                || a.contains(":") || b.contains(":")) return false;
        return strictRegistrable(a).equals(strictRegistrable(b));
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
}
