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
        // youzidj v9 P1-4：manifestHost 为空（预加载路）时首请求 host 学习为清单域，
        // 同一 Factory 的后续分片按学习域判定；主播放路传入清单 host 不学习。
        private final java.util.concurrent.atomic.AtomicReference<String> learnedHost;

        Factory(DataSource.Factory withCookie, DataSource.Factory withoutCookie,
                String manifestHost, String refererHost) {
            this.withCookie = withCookie;
            this.withoutCookie = withoutCookie;
            this.refererHost = refererHost;
            this.learnedHost = new java.util.concurrent.atomic.AtomicReference<>(manifestHost);
        }

        @Override
        public DataSource createDataSource() {
            return new CookieHostDataSource(withCookie.createDataSource(),
                    withoutCookie.createDataSource(), learnedHost, refererHost);
        }
    }

    private final DataSource withCookie;
    private final DataSource withoutCookie;
    private final java.util.concurrent.atomic.AtomicReference<String> manifestHostRef;
    private final String refererHost;
    @Nullable
    private DataSource current;

    private CookieHostDataSource(DataSource withCookie, DataSource withoutCookie,
                                 java.util.concurrent.atomic.AtomicReference<String> manifestHostRef,
                                 String refererHost) {
        this.withCookie = withCookie;
        this.withoutCookie = withoutCookie;
        this.manifestHostRef = manifestHostRef;
        this.refererHost = refererHost;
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

    private static String strictRegistrable(String host) {
        String[] p = host.split("\\.");
        if (p.length < 2) return host;
        String last2 = p[p.length - 2] + "." + p[p.length - 1];
        if (host.endsWith(".s3.amazonaws.com") && p.length >= 4)
            return p[p.length - 4] + ".s3.amazonaws.com";
        boolean multi = ("github.io,gitlab.io,appspot.com,amazonaws.com,"
                + "herokuapp.com,netlify.app,vercel.app,blogspot.com,wordpress.com,"
                + "co.uk,org.uk,ac.uk,com.cn,net.cn,org.cn,gov.cn,edu.cn,co.jp,com.au,"
                + "net.au,org.au,com.hk,com.tw,co.kr,com.sg").contains(last2)
                || host.endsWith(".s3.amazonaws.com") || host.equals("s3.amazonaws.com")
                || (p[p.length - 1].length() == 2 && p[p.length - 2].matches("co|com|org|net|ac|gov|edu|ne|or|go|sch|mil|me|ltd|plc|nhs|police|mod|gob|gen|nom|ind|emp|firm|info|k12|lg|parliament"));
        if (multi) return p.length >= 3 ? p[p.length - 3] + "." + last2 : host;
        return last2;
    }
}
