package com.muse.android.tv.player.exo;

import androidx.annotation.NonNull;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.database.StandaloneDatabaseProvider;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.datasource.cache.Cache;
import androidx.media3.datasource.cache.CacheDataSource;
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor;
import androidx.media3.datasource.cache.SimpleCache;
import androidx.media3.datasource.okhttp.OkHttpDataSource;
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider;
import androidx.media3.exoplayer.libass.LibassPlaybackSession;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.preload.MediaSourceFactorySupplier;
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy;
import androidx.media3.extractor.DefaultExtractorsFactory;
import androidx.media3.extractor.ExtractorsFactory;
import androidx.media3.extractor.ts.TsExtractor;

import com.muse.android.tv.App;
import com.muse.android.tv.player.NbReferer;
import com.muse.android.tv.setting.PreloadSetting;
import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.crawler.diagnostics.LogCategory;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Path;

import java.io.File;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

public class ExoMediaSourceFactory implements MediaSource.Factory {

    private static final int CACHE_SPACE_PERCENT = 80;

    private static StandaloneDatabaseProvider databaseProvider;
    private static Cache cache;

    private final DefaultMediaSourceFactory defaultMediaSourceFactory;
    private final LibassPlaybackSession libassPlaybackSession;

    // 审计 P1-8：不再持有共享可变的 httpDataSourceFactory / nbManifestHost。旧实现在
    // createMediaSource 里改共享 Factory 的默认头、DataSource 创建时才读 nbManifestHost，
    // 同一实例连续建源（切集/retryDecode/预加载交接）时旧集残留分片请求 open() 会带上新集的头。
    // 现在每次 createMediaSource 建独立的 OkHttpDataSource.Factory 并冻结本集头与 NB 主机，
    // 与 ExoDiskPreload 经 createUpstreamDataSourceFactory(headers) 的做法一致。

    private ExoMediaSourceFactory(LibassPlaybackSession libassPlaybackSession) {
        this.libassPlaybackSession = libassPlaybackSession;
        // 仅供 getSupportedTypes() 查询类型，不带任何一集的请求头；真正建源走 createMediaSource 内的独立 Factory。
        this.defaultMediaSourceFactory = new DefaultMediaSourceFactory(createUpstreamDataSourceFactory(Collections.emptyMap()), createDefaultExtractorsFactory());
    }

    static MediaSourceFactorySupplier supplier(LibassPlaybackSession libassPlaybackSession) {
        return new MediaSourceFactorySupplier() {
            @NonNull
            @Override
            public MediaSourceFactorySupplier setCache(Cache cache) {
                return this;
            }

            @NonNull
            @Override
            public MediaSourceFactorySupplier setDataSourceFactory(DataSource.Factory dataSourceFactory) {
                return this;
            }

            @Override
            public MediaSource.Factory get() {
                return new ExoMediaSourceFactory(libassPlaybackSession);
            }
        };
    }

    static DataSource.Factory createUpstreamDataSourceFactory(Map<String, String> headers) {
        HttpDataSource.Factory factory = new OkHttpDataSource.Factory(OkHttp.player());
        factory.setDefaultRequestProperties(headers);
        DataSource.Factory upstream = factory;
        // youzidj v9 P1-4：预加载路（ExoDiskPreload 经此建源）同装 per-host 过滤——
        // 头里有 Cookie/Authorization 时跨注册域分片剥离；清单 host 未知，首请求
        // （预加载清单）host 学习为允许域，Referer host 亦允许。无 cookie 源不装。
        boolean hasCookie = false;
        String refererHost = null;
        String refererScheme = null;
        if (headers != null) for (Map.Entry<String, String> e : headers.entrySet()) {
            if (e.getKey() == null) continue;
            if (e.getKey().equalsIgnoreCase("Cookie") || e.getKey().equalsIgnoreCase("Authorization")) hasCookie = true;
            if (e.getKey().equalsIgnoreCase("Referer") && e.getValue() != null) {
                try { refererHost = android.net.Uri.parse(e.getValue()).getHost(); refererScheme = android.net.Uri.parse(e.getValue()).getScheme(); } catch (Throwable ignored) {}
            }
        }
        if (hasCookie) {
            Map<String, String> stripped = new HashMap<>(headers);
            stripped.keySet().removeIf(k -> k != null && (k.equalsIgnoreCase("Cookie")
                    || k.equalsIgnoreCase("Authorization") || k.equalsIgnoreCase("Proxy-Authorization")));
            HttpDataSource.Factory noCookieFactory = new OkHttpDataSource.Factory(OkHttp.player());
            noCookieFactory.setDefaultRequestProperties(stripped);
            upstream = new CookieHostDataSource.Factory(factory, noCookieFactory, null, refererHost, null, refererScheme);
        }
        return new DefaultDataSource.Factory(App.get(), upstream);
    }

    static synchronized Cache getCache() {
        if (cache != null) return cache;
        File dir = Path.exoCache();
        return cache = new SimpleCache(dir, new LeastRecentlyUsedCacheEvictor(getMaxCacheSize(dir)), getDatabaseProvider());
    }

    private static StandaloneDatabaseProvider getDatabaseProvider() {
        if (databaseProvider == null) databaseProvider = new StandaloneDatabaseProvider(App.get());
        return databaseProvider;
    }

    private static long getMaxCacheSize(File dir) {
        long usedBytes = Path.size(dir);
        long availableBytes = Math.max(0, Path.available(dir));
        long storageBudget = (usedBytes + availableBytes) * CACHE_SPACE_PERCENT / 100;
        return Math.min(PreloadSetting.getSizeBytes(), storageBudget);
    }

    @NonNull
    @Override
    public MediaSource.Factory setDrmSessionManagerProvider(@NonNull DrmSessionManagerProvider drmSessionManagerProvider) {
        return this;
    }

    @NonNull
    @Override
    public MediaSource.Factory setLoadErrorHandlingPolicy(@NonNull LoadErrorHandlingPolicy loadErrorHandlingPolicy) {
        return this;
    }

    @NonNull
    @Override
    public @C.ContentType int[] getSupportedTypes() {
        return defaultMediaSourceFactory.getSupportedTypes();
    }

    @NonNull
    @Override
    public MediaSource createMediaSource(@NonNull MediaItem mediaItem) {
        // 本集头冻结一份副本：之后调用方再改原 Map、或本实例再建下一集，都不影响已建源的分片请求。
        Map<String, String> headers = new HashMap<>(ExoUtil.extractHeaders(mediaItem));
        String nbHost = mediaItem.localConfiguration == null ? null : NbReferer.manifestHost(mediaItem.localConfiguration.uri.toString());
        HttpDataSource.Factory httpFactory = new OkHttpDataSource.Factory(OkHttp.player());
        httpFactory.setDefaultRequestProperties(headers);
        DataSource.Factory upstream = httpFactory;
        // youzidj v8 P2-6：头里有 Cookie/Authorization 时按分片 host 过滤（跨注册域剥离）。
        boolean hasCookie = false;
        Map<String, String> cookieStripped = null;
        String refererHost = null;
        String refererScheme = null;
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (e.getKey() == null) continue;
            if (e.getKey().equalsIgnoreCase("Cookie") || e.getKey().equalsIgnoreCase("Authorization")) hasCookie = true;
            if (e.getKey().equalsIgnoreCase("Referer") && e.getValue() != null) {
                try { refererHost = android.net.Uri.parse(e.getValue()).getHost(); refererScheme = android.net.Uri.parse(e.getValue()).getScheme(); } catch (Throwable ignored) {}
            }
        }
        if (hasCookie && mediaItem.localConfiguration != null) {
            Map<String, String> stripped = new HashMap<>(headers);
            cookieStripped = stripped;
            stripped.keySet().removeIf(k -> k != null && (k.equalsIgnoreCase("Cookie")
                    || k.equalsIgnoreCase("Authorization") || k.equalsIgnoreCase("Proxy-Authorization")));
            HttpDataSource.Factory noCookieFactory = new OkHttpDataSource.Factory(OkHttp.player());
            noCookieFactory.setDefaultRequestProperties(stripped);
            String manifestHost = mediaItem.localConfiguration.uri.getHost();
            upstream = new CookieHostDataSource.Factory(httpFactory, noCookieFactory, manifestHost, refererHost,
                    mediaItem.localConfiguration.uri.getScheme(), refererScheme);
        }
        if (nbHost != null) {
            // 2026-11-30 v72：NB 分片来源规则——同主机带 Referer、跨主机去 Referer（只限 NB getM3u8）。
            HttpDataSource.Factory noRefererFactory = new OkHttpDataSource.Factory(OkHttp.player());
            noRefererFactory.setDefaultRequestProperties(NbReferer.withoutReferer(cookieStripped != null ? cookieStripped : headers));
            upstream = new NbRefererDataSource.Factory(upstream, noRefererFactory, nbHost);
            SpiderDebug.log(LogCategory.PLAY, "NbReferer", "NB 分片来源规则启用（Exo）：清单主机 %s 保留 Referer，跨主机分片去掉 Referer", nbHost);
        }
        DataSource.Factory dataSourceFactory = createCachedDataSourceFactory(upstream);
        if (!libassPlaybackSession.isAvailable()) return new DefaultMediaSourceFactory(dataSourceFactory, createDefaultExtractorsFactory()).createMediaSource(mediaItem);
        LibassPlaybackSession.MediaComponents components = libassPlaybackSession.createMediaComponents(mediaItem, createDefaultExtractorsFactory());
        return new DefaultMediaSourceFactory(dataSourceFactory, components.extractorsFactory).setSubtitleParserFactory(components.subtitleParserFactory).createMediaSource(mediaItem);
    }

    /** 每集独立的缓存数据源工厂：上游已冻结本集头/NB 主机，缓存仍是全局共享的 SimpleCache。 */
    private DataSource.Factory createCachedDataSourceFactory(DataSource.Factory upstream) {
        return () -> getCacheDataSource(new DefaultDataSource.Factory(App.get(), upstream)).createDataSource();
    }

    private static ExtractorsFactory createDefaultExtractorsFactory() {
        return new DefaultExtractorsFactory().setTsExtractorTimestampSearchBytes(TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES * 10);
    }

    private CacheDataSource.Factory getCacheDataSource(DataSource.Factory upstreamFactory) {
        return new CacheDataSource.Factory().setCache(getCache()).setUpstreamDataSourceFactory(upstreamFactory).setCacheWriteDataSinkFactory(null).setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR);
    }

}
