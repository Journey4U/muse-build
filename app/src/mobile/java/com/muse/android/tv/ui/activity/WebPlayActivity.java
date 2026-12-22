package com.muse.android.tv.ui.activity;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.graphics.Bitmap;
import android.net.Uri;
import android.net.http.SslError;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.webkit.ConsoleMessage;
import android.webkit.CookieManager;
import android.webkit.SslErrorHandler;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.appcompat.app.AlertDialog;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.viewbinding.ViewBinding;

import com.muse.android.tv.R;
import com.muse.android.tv.api.config.RuleConfig;
import com.muse.android.tv.api.loader.PushMultiRes;
import com.muse.android.tv.api.loader.BrowserMeta;
import com.muse.android.tv.api.loader.HttpEpisodeResolver;
import com.muse.android.tv.bean.Episode;
import com.muse.android.tv.bean.Vod;
import com.muse.android.tv.databinding.ActivityWebPlayBinding;
import com.muse.android.tv.setting.Setting;
import com.muse.android.tv.ui.adapter.EpisodeAdapter;
import com.muse.android.tv.ui.base.BaseActivity;
import com.muse.android.tv.ui.dialog.EpisodeGridDialog;
import com.muse.android.tv.utils.Notify;
import com.muse.android.tv.utils.Sniffer;
import com.muse.android.tv.utils.UrlUtil;
import com.github.catvod.crawler.DebugLogStore;
import com.github.catvod.crawler.diagnostics.LogCategory;
import com.github.catvod.utils.Util;
import com.google.common.net.HttpHeaders;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.ByteArrayInputStream;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 网页播放页（手机版）：整页 WebView 打开剧集网页，页面自己的播放器负责播放，
 * 壳子只管四件事 —— 按配置的广告域名单拦截请求、堵弹窗与外部唤起、页面加载后
 * 跑规则脚本（含 click 自动点击）、清理页面内的广告元素与弹窗
 * （见 {@link #CLEAN_JS}）。页面本身按正常浏览器显示：点片、点集都在页面里走，
 * 壳子不插手页面内的跳转。用途：
 * 对付播放带鉴权/加密、规则抠不出直链的站，
 * 以及普通源解析/嗅探失败时的兜底（播放页「网页播放」按钮）。
 *
 * <p>壳子自己的上下栏是悬浮遮罩，压在页面播放器上太抢眼：停手 3 秒自动隐藏，
 * 点一下页面唤回；返回键在栏隐藏时先唤回栏，不误退页面。顶栏唤回时不盖视频：
 * 页面整体往下让出顶栏的高度，视频完整排在顶栏下方，栏收起页面再回到全屏。
 * 页面播放器进 HTML5 全屏时强制传感器横屏（不依赖系统自动旋转开关），
 * 退出全屏恢复。</p>
 *
 * <p>入口有二（VideoActivity）：源在配置里声明 {@code "webPlay": 1} 时自动走这里；
 * 否则本集走过解析时，用户可在播放控制条手动切过来。集列表（名/标识）随行传入，
 * 页内切集时直接跳到该集的播放页（按当前页地址换集号）；多线路时
 * 顶栏可切线路（按同集位换该线路的集列表），选集用网格弹窗（竖屏 3 列、横屏 4 列）。</p>
 *
 * <p>已知取舍：没有原生播放器的进度记录、倍速、投屏 —— 页面播放器自带什么用什么。</p>
 */
public class WebPlayActivity extends BaseActivity implements EpisodeAdapter.OnClickListener {

    /**
     * 页面内广告清理脚本：广告域名单只能挡已知域名，这类站的横幅用一次性域名/IP
     * 轮换，挡不完 —— 改按结构下手（判定只认「是否外站」，不认域名名单）：
     * ① 外站链接包图片且几乎无文字 = 横幅/图标广告，摘掉并折叠其空壳容器；
     * ② 不在链接里的外站散图。站内链接（相对地址/同域）永不命中：导航、推荐位、
     * 选集都安全；播放器 iframe 与 video 一律不碰；遮罩与倒计时这类页面自身的
     * 解锁机制也不摘（摘了反而播不了）。大屏固定弹窗（带外站链接/图、不含播放器）
     * 也藏掉；图片地址是 blob: 或 data:（内嵌 base64）的 opaque 图同样按弹窗处理。页面常延迟注入广告，故装 MutationObserver 在 60 秒内持续清扫，
     * onPageCommitVisible 起跑以减少广告闪现。观察器另监听 style 属性（先藏后显的弹窗），防抖 100ms；同一播放器内多余 video 与文档底部 in-flow 横幅另有专 rule；近乎全屏的定死图片覆盖层（同站图亦然）另有专 rule。
     */
    // v119 (P0, 同步主线 v58)：isChallenge 扩为整页挑战检测——标题含「请稍候/Just a moment」或 HTML 含 challenges.cloudflare.com/cf-challenge 时整页跳过 CLEAN_JS；
    // div 循环加 isChallenge 守卫；isModal/isOpaqueModal/isBigOverlay 内部加 isChallenge 守卫。
    private static final String[] CLEAN_JS_PARTS = {
        "(function(){if(window.__museWebClean)return;try{var __museCT=(document.title||'').toLowerCase();if(__museCT.in",
        "dexOf('请稍候')>=0||__museCT.indexOf('just a moment')>=0)return;var __museCH=document.documentElement.outerHTML.s",
        "lice(0,200000).toLowerCase();if(__museCH.indexOf('challenges.cloudflare.com')>=0||__museCH.indexOf('cf-challen",
        "ge')>=0)return;}catch(e){}window.__museWebClean=1;try{var __museHost=(location.hostname||'').toLowerCase();if(",
        "__museHost.indexOf('qiyou')>=0){if(window.WebSocket){var __museWS=window.WebSocket;window.WebSocket=function(u",
        ",p){var s=String(u==null?'':u);var xh='';try{xh=new URL(s,location.href).hostname;}catch(e){}if(xh&&xh.toLower",
        "Case()!==__museHost){var d=null;try{d=p===undefined?new __museWS('w",
        "ss://127.0.0.1:9/'):new __museWS('wss://127.0.0.1:9/',p);}catch(e){d=null;}if(d){try{d.close();}catch(e){}}if(",
        "!d){d={readyState:3,close:function(){},send:function(){throw new Error('muse: ws blocked');},addEventListener:",
        "function(){},removeEventListener:function(){},dispatchEvent:function(){return false;}};}return d;}return p===u",
        "ndefined?new __museWS(s):new __museWS(s,p);};window.WebSocket.prototype=__museWS.prototype;window.WebSocket.CO",
        "NNECTING=__museWS.CONNECTING;window.WebSocket.OPEN=__museWS.OPEN;window.WebSocket.CLOSING=__museWS.CLOSING;win",
        "dow.WebSocket.CLOSED=__museWS.CLOSED;}if(window.history&&window.history.pushState){var __musePS=window.history",
        ".pushState.bind(window.history);window.history.pushState=function(s,t,u){if(arguments.length>=3){var uu=u===un",
        "defined?'':String(u);if(uu===''||uu==='#'){return;}}if(argument",
        "s.length>=3)return __musePS(s,t,u);return __musePS(s,t);};}}}catch(e){}try{var __museSt=document.createElement",
        "('style');__museSt.textContent='.ad-item,.ec-ad,.ads_w,.ads_close_btn,.adspop,.gkktXd,.ec-ad-fixed,.ads_w.slid",
        "e-wap,.ec-ad.ads_w.slide-wap,#AdBottomLeader,#AdBottomRight,#AdPopUp,#AdRectangleBanner,#AdSlot_megabanner,#Ad",
        "banner,#AdsBannerTop,#AdsBottomContainer,#Ads_google_bottom_wide,#AdsenseBottom,#Banner728x90,#ad--article-bot",
        "tom-wrapper,#ad-Superbanner,#ad-banner-1,#ad-banner-atf,#ad-banner-bottom,#ad-banner-btf,#ad-banner-desktop,#a",
        "d-banner-image,#ad-banner-placement,#ad-banner-top,#ad-banner-wrap,#ad-banner_atf-label,#ad-billboard-bottom,#",
        "ad-block-bottom,#ad-bottom,#ad-bottom-banner,#ad-bottom-fixed,#ad-bottom-right-container,#ad-bottom-wrapper,#a",
        "d-box-bottom,#ad-container-banner,#ad-container-overlay,#ad-desktop-bottom,#ad-fixed-bottom,#ad-fullbanner-btf",
        ",#ad-fullbanner-outer,#ad-large-banner-top,#ad-leaderboard-bottom,#ad-leaderboard_bottom,#ad-main-bottom,#ad-o",
        "verlay,#ad-performanceFullbanner1,#ad-popup,#ad-popup-home,#ad-popup-int,#ad-small-banner,#ad-spot-bottom,#ad-",
        "sticky-footer-container,#ad-top-banner,#ad-unit-right-bottom-160-600,#ad-unit-top-banner,#adBanner1,#adBanner3",
        "36x280,#adBannerBottom,#adBannerHeader,#adBannerSpacer,#adBannerTable,#adBannerTop,#adBlockBanner,#adBlockOver",
        "lay,#adBottom,#adModal,#adMpuBottom,#adPopup,#adSlot-leaderBottom,#adSpaceBottom,#adSuperbanner,#ad_Banner,#ad",
        "_Bottom,#ad_banner,#ad_banner_1,#ad_banner_468x60,#ad_banner_728x90,#ad_banner_bot,#ad_banner_top,#ad_banners,",
        "#ad_bottom,#ad_cont_superbanner,#ad_div_bottom,#ad_from_bottom,#ad_fullbanner,#ad_middle_bottom,#ad_overlay,#a",
        "d_overlayer,#ad_popup_background,#ad_popup_wrapper,#ad_rect_bottom,#ad_slot_bottom,#ad_sticky_wrap,#ad_superba",
        "nner,#ad_topBanner,#ad_top_banner,#ad_topbanner,#adb_bottom,#adbanner-container,#adbanner1,#adbannerbox,#adban",
        "nerdiv,#adbannerleft,#adbannerright,#adbannerwidget,#adblockbottom,#adbottom,#adbottomleft,#adbottomright,#adb",
        "ox--page_bottom_ad,#adbox-topbanner,#adfloat,#admpubottom,#admpubottom2,#adpositionbottom,#adrightbottom,#ads-",
        "banner,#ads-banner-top,#ads-bottom,#ads-right-bottom,#ads-superBanner,#ads728bottom,#adsBottom,#adsMobileFixed",
        ",#adsTopMobileFixed,#ads_banner,#ads_banner1,#ads_banner_header,#ads_bottom,#ads_box_bottom,#ads_center_banner",
        ",#ads_in_modal,#ads_layout_bottom,#ads_leaderbottom,#ads_overlay,#ads_popup,#ads_superbanner1,#ads_superbanner",
        "2,#ads_top_banner,#ads_topbanner,#adsbottom,#adsense-bottom,#adsense-container-bottom,#adsense_banner_top,#ads",
        "ense_bottom_ad,#adsense_overlay,#adsense_r_side_sticky_container,#adslot-sticky-headerbar,#adspace-bottom,#ads",
        "pot-bottom,#adunit-article-bottom,#adv-Bottom,#adv-banner,#adv-banner-r,#adv-sticky-1,#adv-sticky-2,#advBoxBot",
        "tom,#adv_BoxBottom,#adv_overlay,#adv_overlay_content,#advert-banner,#advert-banner-container,#advert-banner-wr",
        "ap,#advert-banner2,#advert-top-banner,#advertBanner,#advertOverlay,#advert_banner,#advertiseBanner,#advertisem",
        "ent-bottom,#advertisement_banner,#advertisements_bottom,#advertising-banner,#advertising__banner__content,#adv",
        "t_bottom,#adzbanner,#adzonebanner,#after_bottom_ad,#article-bottom-ad,#articleBottom-ads,#article_ad_bottom,#a",
        "rticle_banner_ad,#banner-300x250,#banner-468x60,#banner-728,#banner-728x90,#banner-ad,#banner-ad-container,#ba",
        "nner-ad-large,#banner-ads,#banner-advert,#banner-lg-ad,#banner-native-ad,#banner-skyscraper,#banner300x250,#ba",
        "nner468,#banner468x60,#banner728,#banner728x90,#banner_ad_bottom,#banner_ad_footer,#banner_ad_module,#banner_a",
        "d_placeholder,#banner_ad_top,#banner_ads,#banner_adsense,#banner_adv,#banner_advertisement,#banner_adverts,#ba",
        "nner_content_ad,#banner_sedo,#banner_slot,#banner_spacer,#banner_topad,#banner_videoad,#banner_wrapper_top,#bl",
        "ock-adsense-banner-article-bottom,#block-adsense-banner-channel-bottom,#bottom-ad,#bottom-ad-1,#bottom-ad-area",
        ",#bottom-ad-banner,#bottom-ad-container,#bottom-ad-leaderboard,#bottom-ad-slot,#bottom-ad-tray,#bottom-ad-wrap",
        "per,#bottom-ads,#bottom-ads-bar,#bottom-ads-container,#bottom-not-ads,#bottom-side-ad,#bottom-sponsor-add,#bot",
        "tom_ad,#bottom_ad_728,#bottom_ad_area,#bottom_ad_box,#bottom_ad_region,#bottom_ad_unit,#bottom_ad_wrapper,#bot",
        "tom_ads,#bottom_banner_ad,#bottom_fixed_ad_overlay,#bottom_leader_ad,#bottom_sponsor_ads,#bottom_sponsored_lin",
        "ks,#bottom_text_ad,#content_bottom_ad,#content_bottom_ads,#desktop_middle_ad_fixed,#desktop_top_ad_fixed,#dfp-",
        "ad-bottom-wrapper,#dfp-ad-floating,#dfp-banner,#dfp-banner-popup,#dfp-top-banner,#div-ad-bottom,#div-ad-top_ba",
        "nner,#div_ad_float,#dnn_ad_banner,#dsk-banner-ad-a,#dsk-banner-ad-b,#dsk-banner-ad-c,#dsk-banner-ad-d,#em_ad_s",
        "uperbanner,#fixed-ad,#floating-ad-wrapper,#floating-ads,#floating-advert,#floating_ad,#floating_ad_container,#",
        "floating_ads_bottom_textcss_container,#footer-banner-ad,#full_banner_ad,#global-banner-ad,#google-ads-bottom,#",
        "google-ads-bottom-container,#gpt-ad-banner,#gpt-ad-side-bottom,#header-ad-bottom,#header-banner-728-90,#header",
        "-banner-ad,#header-banner-ad-wrapper,#header_ad_banner,#header_bottom_ad,#home-banner-ad,#home_bottom_ad,#hori",
        "zontal-banner-ad,#index-bottom-advert,#large-bottom-leaderboard-ad,#leaderboard-bottom-ad,#leaderboard_bottom_",
        "ad,#left-bottom-ad,#leftBanner-ad,#left_float_ad,#lg-banner-ad,#long-bottom-ad-wrapper,#lower-ad-banner,#m-ban",
        "ner-bannerAd,#medrec_bottom_ad,#medrectangle_banner,#modal-ad,#mpu_banner,#overlay-ad-bg,#overlay_ad,#popup_ad",
        "_wrapper,#post-bottom-ads,#rail-bottom-ad,#redirect-ad-modal,#right_bottom_ad,#section-ad-bottom,#show-sticky-",
        "ad,#side-banner-ad,#site_bottom_ad_div,#sm-banner-ad,#sp-adv-banner-top,#sponsor_bottom,#sponsored_link_bottom",
        ",#sticky-ad,#sticky-ad-bottom,#sticky-ad-container,#sticky-ad-header,#sticky-ads,#sticky-ads-top,#sticky-custo",
        "m-ads,#sticky-footer-ad,#sticky-footer-ads,#sticky-left-ad,#sticky-rail-ad,#sticky_sidebar_ads,#story-bottom-a",
        "d,#top-ad-banner,#top-banner-ad,#top-banner-ad-browser,#topBanner-ad,#top_ad_banner,#top_banner_ads,#topbanner",
        "_ad,#topbanner_sponsor,#video_overlay_ad,#zeus_top-banner,.AdBottomPage,.Ads-sticky,.AdsBottom,.AdsBoxBottom,.",
        "AdzerkBanner,.Banner300x250,.Banner468X60,._bottom_ad_wrapper,.ac-banner-ad,.ad--banner,.ad--banner2,.ad--bott",
        "om,.ad--bottom-label,.ad--bottommpu,.ad--inArticleBanner,.ad--overlayer,.ad--sticky,.ad-728-banner,.ad-SuperBa",
        "nner,.ad-adlink-bottom,.ad-banner-2,.ad-banner-250x600,.ad-banner-300,.ad-banner-300x250,.ad-banner-5,.ad-bann",
        "er-6,.ad-banner-728x90,.ad-banner-bottom-container,.ad-banner-box,.ad-banner-btf,.ad-banner-container,.ad-bann",
        "er-content,.ad-banner-full-wrapper,.ad-banner-header,.ad-banner-image,.ad-banner-inlisting,.ad-banner-leaderbo",
        "ard,.ad-banner-placeholder,.ad-banner-single,.ad-banner-smaller,.ad-banner-static,.ad-banner-top,.ad-banner-to",
        "p-wrapper,.ad-banner-wrapper,.ad-banners,.ad-bigbanner,.ad-bigbox-fixed,.ad-block-banner-container,.ad-block-b",
        "ottom,.ad-block-sticky-ad,.ad-bottom,.ad-bottom-container,.ad-bottom-right-container,.ad-bottom728x90,.ad-bott",
        "omLeft,.ad-bottomleader,.ad-bottomline,.ad-boxbottom,.ad-boxsticky,.ad-component-fullbanner2,.ad-container-ban",
        "ner-top,.ad-container-bottom,.ad-container__sticky-wrapper,.ad-fixed,.ad-float,.ad-floating,.ad-fullbanner,.ad",
        "-fullbanner-btf-container,.ad-fullbannernohieght,.ad-home-bottom,.ad-leader-bottom,.ad-m-banner,.ad-mobile--st",
        "icky,.ad-mobile-banner,.ad-mpu-bottom,.ad-mpufixed,.ad-overlay,.ad-popup,.ad-popup-content,.ad-rectangle-banne",
        "r,.ad-relatedbottom,.ad-single-bottom,.ad-slot--mpu-banner-ad,.ad-slot--top-banner-ad,.ad-slot-banner,.ad-spac",
        "e-topbanner,.ad-sticky,.ad-sticky-banner,.ad-sticky-bottom,.ad-sticky-container,.ad-sticky-slot,.ad-sticky-wra",
        "pper,.ad-stickyhero,.ad-stickyhero--standard,.ad-stickyhero-enable-mobile,.ad-superbanner,.ad-superbanner-node",
        ",.ad-top-banner,.ad-topbanner,.ad-wide-bottom,.ad-wrapper-sticky,.ad1-float,.ad1_bottom,.ad2-float,.ad300banne",
        "r,.adArticleBanner,.adBanner300x250,.adBanner728x90,.adBlockBottom,.adFullbanner,.adHeaderAdbanner,.adInnerLef",
        "tBottom,.adMrginBottom,.adOverlay,.adRectangleBanner,.adTopFloat,.ad__sticky,.ad_banner,.ad_banner2,.ad_banner",
        "_2,.ad_banner_250x250,.ad_banner_468,.ad_banner_728,.ad_banner_728x90_inner,.ad_banner_border,.ad_banner_div,.",
        "ad_big_banner,.ad_botbanner,.ad_bottom,.ad_bottom_728,.ad_bottom_leaderboard,.ad_bottom_left,.ad_bottom_mpu,.a",
        "d_bottom_space,.ad_center_bottom,.ad_container_bottom,.ad_content_bottom,.ad_custombanner,.ad_div_banner,.ad_f",
        "loat,.ad_floating_box,.ad_footer_super_banner,.ad_leader_bottom,.ad_megabanner,.ad_middle_banner,.ad_overlays,",
        ".ad_placeholder_d_sticky,.ad_side_rectangle_banner,.ad_top_banner,.ad_wrapper_fixed,.adace-adi-popup-wrapper,.",
        "adalert-overlayer,.adbanner-300-250,.adbanner-bottom,.adbanner1,.adbannerbox,.adbannerright,.adbannertop,.adbl",
        "ock-bottom,.adblock-popup,.adblock__banner,.adborderbottom,.adbottom,.adbottomright,.adbox-topbanner,.adboxTop",
        "Banner,.adbox_bottom,.adbutler-top-banner,.adbutler_top_banner,.adform__topbanner,.adfoxly-overlay,.adframe_ba",
        "nner,.adguru-modal-popup,.adpopup,.adriverBanner,.adrotate_top_banner,.ads--bottom-spacing,.ads-articlebottom,",
        ".ads-banner,.ads-banner-bottom,.ads-banner-js,.ads-banner-middle,.ads-banner-spacing,.ads-banner-top,.ads-bann",
        "er-top-right,.ads-bing-bottom,.ads-block-bottom-wrap,.ads-bottom,.ads-bottom-block,.ads-bottom-center,.ads-bot",
        "tom-content,.ads-bottom-left,.ads-bottom-right,.ads-google-bottom,.ads-horizontal-banner,.ads-relatedbottom,.a",
        "ds-sticky,.ads-superbanner,.ads-top-fixed,.adsBanner,.adsBannerLink,.adsBottom,.adsFixed,.adsSticky,.adsTopBan",
        "ner,.ads_banner,.ads_header_bottom,.ads_top_banner,.ads_topbanner,.adsbanner1,.adsbanner2,.adsbottom,.adsbotto",
        "mbox,.adsense-float,.adsense-overlay,.adsense-sticky-slide,.adsenseBannerArea,.adsense_bottom,.adsensefloat,.a",
        "dsfloat,.adsfloatpanel,.adslot-banner,.adslot_popup,.adspace_bottom,.adtech-banner,.adv-banner,.adv-bottom,.ad",
        "v-leaderboard-banner,.adv-top-banner,.advBottom,.advBottomHome,.adv_banner,.adv_banner_hor,.advads-sticky,.adv",
        "ert--banner-wrap,.advert--sticky,.advert-article-bottom,.advert-banner,.advert-banner-container,.advert-banner",
        "-holder,.advert-bannerad,.advert-bottom,.advert-overlay,.advert-sticky-wrapper,.advert-wingbanner-left,.advert",
        "-wingbanner-right,.advert1Banner,.advertBanner,.advertBottom,.advertFullBanner,.advertSuperBanner,.advert__ful",
        "lbanner,.advert_banner,.advert_banners,.advert_main_bottom,.advertisement-banner,.advertisement-bottom,.advert",
        "isementBanner,.advertising-banner,.advertising-fixed,.advertising-top-banner,.advertisingBanner,.advertising_b",
        "anner,.advertising_bottom_box,.advertisment-banner,.advertizing-banner,.adverts--banner,.adviewDFPBanner,.advt",
        "-banner-3,.adzbanner,.after_content_banner_advert,.anzeige_banner,.article-ad-bottom,.articleBottom-ads,.artic",
        "le_ads_banner,.article_bottom-ads,.article_bottom_ad,.banner--ad,.banner-125,.banner-300,.banner-300-100,.bann",
        "er-300-250,.banner-300x250,.banner-300x600,.banner-320-100,.banner-468,.banner-468-60,.banner-468x60,.banner-7",
        "28,.banner-728x90,.banner-ad-below,.banner-ad-block,.banner-ad-bottom-fixed,.banner-ad-container,.banner-ad-co",
        "ntianer,.banner-ad-footer,.banner-ad-image,.banner-ad-inner,.banner-ad-label,.banner-ad-large,.banner-ad-pos,.",
        "banner-ad-row,.banner-ad-skeleton-box,.banner-ad-space,.banner-ad-wrap,.banner-ad-wrapper,.banner-ad2,.banner-",
        "ads-right,.banner-ads-sidebar,.banner-adsense,.banner-adv,.banner-advert,.banner-advert-wrapper,.banner-advert",
        "isement,.banner-advertising,.banner-adverts,.banner-asd__title,.banner-buysellads,.banner-img > .pbl,.banner-s",
        "ponsorship,.banner-top-ads,.banner120x600,.banner160,.banner160x600,.banner200x200,.banner300,.banner300x250,.",
        "banner336,.banner336x280,.banner350,.banner468,.banner728,.banner728-ad,.banner728-container,.banner728x90,.ba",
        "nner_160x600,.banner_240x400,.banner_250x250,.banner_300_250,.banner_300x250,.banner_300x600,.banner_468_60,.b",
        "anner_468x60,.banner_728_90,.banner_ad-728x90,.banner_ad_300x250,.banner_ad_728x90,.banner_ad_container,.banne",
        "r_ad_footer,.banner_ad_full,.banner_ad_leaderboard,.banner_ad_link,.banner_ad_wrapper,.banner_ads1,.banner_rek",
        "lam,.banner_reklam2,.banner_slot,.bannergroup-ads,.banners_ad,.block-ads-bottom,.block-advertisement-banner-bl",
        "ock,.bottom-ad,.bottom-ad--bigbox,.bottom-ad-banner,.bottom-ad-box,.bottom-ad-container,.bottom-ad-desktop,.bo",
        "ttom-ad-large,.bottom-ad-placeholder,.bottom-ad-wrapper,.bottom-ad-zone,.bottom-ad2,.bottom-ads,.bottom-ads-co",
        "ntainer,.bottom-ads-sticky,.bottom-ads-wrapper,.bottom-banner-ad,.bottom-fixed-ad,.bottom-left-ad,.bottom-mobi",
        "le-ad,.bottom-mpu-ad,.bottom-post-ad-space,.bottom-post-ads,.bottom-right-advert,.bottom-side-advertisement,.b",
        "ottom_ad,.bottom_ad_block,.bottom_ad_placeholder,.bottom_ad_responsive,.bottom_ads,.bottom_banner_ad,.bottom_b",
        "anner_advert_text,.bottom_bar_ads,.bottom_left_advert,.bottom_right_ad,.bottom_side_ad,.bottom_sponsor,.bottom",
        "_sticky_ad,.box-fixed-ads,.brn-ads-sticky-wrapper,.c-ad--adStickyContainer,.c-advert-superbanner,.c-advertisin",
        "g__banner-area,.cb-ad-banner,.chapter-bottom-ads,.container-banner-ads,.container-bottom-ad,.content-ads-botto",
        "m,.content-bottom-ad,.ct-bottom-ads,.custom-advert-banner,.custom-sticky-ad-container,.custom_banner_ad,.dac__",
        "banner__wrapper,.desktop-ad-banner,.dfp-banner,.dfp-banner-slot,.dfp_ad_content_bottom,.entry-bottom-ad,.entry",
        "-bottom-ads,.first-banner-ad,.fixed-ad-aside,.fixed-ad-bottom,.fixed-ads,.fixed-bottom-ad,.fixed-sidebar-ad,.f",
        "ixed_ad,.fixed_advert_banner,.floated-ad,.floated_right_ad,.floating-ads,.floating-advert,.follower-ad-bottom,",
        ".footer-banner-ad,.footer-banner-ads,.footer-floating-ad,.footer_bottom_ad,.fullbanner_ad,.gallery-ad-overlay,",
        ".gnm-banner-ad,.google-ads-bottom,.google-bottom-ads,.gpt-leaderboard-banner,.gpt-mpu-banner,.guide__row--fixe",
        "d-ad,.has-fixed-bottom-ad,.head-banner468,.header-ad-banner,.header-banner-ad,.header-banner-ads,.header-banne",
        "r-advertising,.home-sticky-ad,.home_ad_bottom,.homepage-banner-ad,.inline-banner-ad,.is-sticky-ad,.js-ad-banne",
        "r-container,.js-ad-loader-bottom,.js-ad-unit-bottom,.js-dfp-ad-bottom,.js-no-sticky-ad,.js-overlay_ad,.js-stic",
        "ky-ad,.l-bottom-ads,.leaderboard-ad-fixed,.leaderboard_banner_ad,.m_banner_ads,.mc_floating_ad,.mid-article-ba",
        "nner-ad,.mid_banner_ad,.mj-floating-ad-wrapper,.moads-top-banner,.mob-hero-banner-ad-wrap,.mobile-fixed-ad,.mo",
        "bile_ad_banner,.modal-ad,.mpu-top-left-banner,.news_vibrant_ads_banner,.ng-ad-banner,.o-ad-banner-top,.oio-ban",
        "ner-zone,.overlay-ad,.overlay-ad-container,.overlay-ads,.overlay-box-ad,.overlay_ad,.p-ad-dfp-banner,.page-bot",
        "tom-fixed-ads,.player-ad-overlay,.pm-ads-banner,.pm-banner-ad,.profile_ad_bottom,.region-ad-bottom-leaderboard",
        ",.region-banner-ad,.show-sticky-ad,.sidebar-banner-ad,.sidebar-bottom-ad,.sidebar-sticky--ad,.single-bottom-ad",
        "s,.single-post-bottom-ads,.single_bottom_ad,.site-bottom-ad-slot,.sponsor-bottom,.sponsor-popup,.sponsor_popup",
        ",.sponsored-container-bottom,.sticky-ad,.sticky-ad-bottom,.sticky-ad-container,.sticky-ad-footer,.sticky-ad-he",
        "ader,.sticky-ad-wrapper,.sticky-ads,.sticky-ads-container,.sticky-ads-content,.sticky-advert-widget,.sticky-bo",
        "ttom-ad,.sticky-footer-ad,.sticky-footer-ad-container,.sticky-navbar-ad-container,.sticky-rail-ad-container,.s",
        "ticky-side-ad,.sticky-sidebar-ad,.sticky-top-ad-wrap,.sticky_ad_sidebar,.sticky_ad_wrapper,.sticky_ads,.top-ad",
        "-sticky,.top-ads-bottom-bar,.top-adsense-banner,.top-banner-468,.top-banner-ad,.top-banner-ad-container,.top-b",
        "anner-ad-wrapper,.top-banner-add,.top-banner-ads,.top-banner-advert,.top-fixed-ad,.top_ad_banner,.tpd-banner-a",
        "d-container,.tpd-banner-desktop,.vi-sticky-ad,.video-ad-bottom,.vjs-ad-overlay,.vodl-ad__bigsizebanner,.wp_ban",
        "nerize_banner_box,.wpx_bannerize_banner_box,.ww_ads_banner_wrapper,.boxOverContent__banner,.RC-AD-BOX-BOTTOM,.",
        "RC-AD-TOP-BANNER,.popup-box-ads,.amp-sticky-ad-custom,.amp-sticky-ads,#mobile-swipe-banner,#banner_pos1_ddb_0,",
        "#banner_pos2_ddb_0,#banner_pos3_ddb_0,#banner_pos4_ddb_0,.taboola-banner,#adFloat,.recommend-layer,.post-card-ads{display:none!important}';(document.he",
        "ad||document.documentElement).appendChild(__museSt);}catch(e){}var host=location.hostname;var __museAdSet=new ",
        "Set(\"005ad66f1d.com,track.10bet.com,152media.com,1adda2699c.com,1betandgonow.com,1gbjadpsq.de,1pop.online,1pus",
        "h.io,206ads.com,20tracks.com,21f5f01ad3.com,21sexturycash.com,22523e8ad1.com,ad.22betpartners.com,22bettrackin",
        "g.online,22media.world,24affiliates.com,24click.top,24x7adservice.com,27bad22e4a.com,2mdn.net,2smarttracker.co",
        "m,2track.info,300daytravel.com,360ads.com,link.365av.net,3c1d2ad9d8.com,3mads.com,3myad.com,4ad4ba0610.com,4af",
        "filiate.net,4rabettraff.com,4wnetwork.com,567bets10.com,56ad42c3a8.com,570dad652f.com,5advertise.com,62ad.com,",
        "70ad2eae1e.com,888media.net,888promos.com,8c56c86ead.com,8d1uavww.xyz,8f7cd5dfad.com,8sfdladng.xyz,900bets10.c",
        "om,99ad29e111.com,99ddb6ad48.com,a-ads.com,aa783adfeb.com,aaddcount.com,aanetwork.vn,aavvsaqmktwmu.website,aax",
        "ads.com,abadit5rckb.com,abadit5rckd.com,abethow.com,abnad.net,aboveaverageheavenly.com,abovemyselfsadness.com,",
        "abroadsuicidaleliminated.com,absolutionthornleader.com,academywristadroit.com,acam-2.com,acceptableredheadcavi",
        "ar.com,acceptancecrowdadvertising.com,accomplishedpersuadedprinter.com,accoybrava.com,ace-adserver.com,acebet.",
        "com,aceporntube.com,achievablecpmrevenue.com,acmexxx.com,acrossexterminatorfoggy.com,activejavgg124.fun,ad-ada",
        "pex.io,ad-arrow.com,ad-back.net,ad-balancer.net,ad-block-offer.com,ad-cheers.com,ad-delivery.net,ad-flow.com,a",
        "d-free.info,ad-m.asia,ad-mapps.com,ad-maven.com,ad-mixr.com,ad-nex.com,ad-opt.site,ad-recommend.com,ad-score.c",
        "om,ad-server.co.za,ad-srv.net,ad-stir.com,ad-tech.ru,ad-vortex.com,ad.gt,ad.guru,cdn.ad.page,ad.plus,ad.style,",
        "ad1n.net,ad20.net,ad2391c451.com,ad2adnetwork.biz,ad2bitcoin.com,ad2f8c6f8e.com,ad2the.net,ad4.com.cn,ad4989.c",
        "o.kr,ad4game.com,ad62c988a3.com,ad6media.fr,ad999.biz,adacado.com,adactioner.com,adacts.com,adadvisor.net,adag",
        "ora.com,adahumanhear.com,adalh-zcq.com,adalliance.io,adalso.com,adamantundergone.com,adamatic.co,adandhub.com,",
        "adangle.online,adaos-ads.net,adapex.io,adappi.co,adaptationprodigalevil.com,adaptdivinity.com,adaptedestimated",
        "caress.com,adaptedmercifulinterruption.com,adapthopperpriest.com,adaptunemployed.com,adaround.net,adarutoad.co",
        "m,adasgsts.cc,adatrix.com,adbakbhknpczi.site,adbard.net,adbasket.net,adbeacon.com,adbestnet.com,adbetclickin.p",
        "ink,adbetnetwork.com,adbfkaoxvm.in,adbit.biz,adbits.online,adblade.com,adblck.com,adblock-360.com,adblock-guru",
        ".com,adblock-tester.com,adblock-zen.com,adblockanalytics.com,adblocker-sentinel.net,adblockermax.com,adblocker",
        "omega.com,adblockerprofessional.com,adblockersentinel.com,adblockstream.com,adblockstrtape.link,adblockstrtech",
        ".link,adbmi.com,adboost.it,adbooth.com,adbox.lv,adbpage.com,adbrite.com,adbro.me,adbuddiz.com,adbuff.com,adbul",
        "l.com,adbutler-fermion.com,adbutler.com,adbwublzlyxvg.online,adbyss.com,adca.st,adcalm.com,adcannyxml.com,adca",
        "sh.com,adcdnx.com,adcell.com,adcell.de,adcharriot.com,adcleanerpage.com,adclerks.com,adclick.pk,adclicka.com,a",
        "dclickad.com,adclickafrica.com,adclickbyte.com,adclickmedia.com,adclickppc.com,adclicks.io,adcloud.net,adcolo.",
        "com,adcolony.com,adconscious.com,adcontext.pl,adcovery.com,adcrax.com,addefenderplus.info,addictedpledgeabridg",
        "e.com,addictrelive.com,addin1.name,addinginstancesroadmap.com,addiply.com,additionalcasualcabinet.com,addition",
        "alheritagenose.com,additionalmedia.com,additionmillionaireimpending.com,addizhi.top,addkt.com,addoer.com,addon",
        "smash.com,addoor.net,addotnet.com,addressimpertinenceclockwise.com,addroid.com,addroplet.com,addthief.com,addy",
        "namo.net,adecn.com,adehhurslxxmh.space,adelement.com,adelphic.net,ademails.com,adenc.co.kr,adengage.com,adenti",
        "fi.com,adenza.dev,adeoplonrprkm.site,adespresso.com,adevppl.com,adewpxnzsnvib.site,adex.media,adexchangeclear.",
        "com,adexchangecloud.com,adexchangedirect.com,adexchangegate.com,adexchangeguru.com,adexchangemachine.com,adexc",
        "hangeprediction.com,adexchangerapid.com,adexchangetracker.com,adexcite.com,adexmedias.com,adextrem.com,adf01.n",
        "et,adfgetlink.net,adfinity.pro,adfinix.com,adflyer.media,adfoc.us,adfootprints.com,adforcast.com,adforgames.co",
        "m,adforge.io,adform.net,adfox.cam,adfpoint.com,adfrontiers.com,adfusion.com,adfyre.co,adgage.es,adgatemedia.co",
        "m,adgear.com,adgebra.co.in,adgebra.in,adgitize.com,adglare.net,adglidepro.com,adgoi.com,adgorithms.com,adgrid.",
        "io,adgroups.com,adgrx.com,adhash.com,adhaven.com,adhealers.com,adherebarrowdomesticated.com,adherepreserveshri",
        "mp.com,adhese.be,adhese.com,adhese.net,adhigh.net,adhitzads.com,adhoc2.net,adhouse.pro,adhub.digital,adhub.med",
        "ia,adhunt.net,adikteev.com,adimpact.com,adinc.co.kr,adinc.kr,adinch.com,adingo.jp,adinplay.com,adintend.com,ad",
        "interax.com,adinvigorate.com,adipolo.com,adipolosolutions.com,adiquity.com,adireland.com,adireto.com,adisfy.co",
        "m,adisn.com,adit-media.com,adition.com,aditize.com,aditms.me,aditsafeweb.com,aditude.io,adjacenthairshag.com,a",
        "djal.com,adjector.com,adjkulzooirq.com,adjs.media,adjug.com,adjuggler.com,adjuggler.net,adjungle.com,adjust.co",
        "m,adjustmentthesilver.com,adjux.com,adk2x.com,adkaora.space,adkernel.com,adklimages.com,adklip.com,adkmbc.com,",
        "adknowledge.com,adkonekt.com,adkora.com,adkova.com,adlane.info,adlatch.com,adlayer.net,adlegend.com,adligature",
        ".com,adlightning.com,adlink.net,adlive.io,adlogists.com,adlook.me,adloop.co,adlooxtracking.com,adlpartner.com,",
        "adlserq.com,adltserv.com,adlux.com,adlzmqouddtim.space,admaaodfwkcuj.store,admachina.com,adman.gr,admana.net,a",
        "dmanmedia.com,admaru.com,admasters.media,admatic.com.tr,admatic.de,admax.network,admaxim.com,admcmscyyhzem.onl",
        "ine,admd.ink,adme-net.com,adme2.click,admedia.com,admediaportal.com,admediatex.net,admedit.net,admedo.com,adme",
        "erkat.com,admeking.com,admeridianads.com,admetricspro.com,admicro.vn,admidainsight.com,administerembodiment.co",
        "m,admirableinstance.com,admirecallpalpate.com,admiredjumper.com,admiregarrisonnetwork.com,admissibleblinkbesie",
        "ge.com,admissibleconference.com,admission.net,admissiondemeanourusage.com,admitad-connect.com,admitad.com,admi",
        "ttanceskirtanthony.com,admittedhi.com,admixer.md,admixer.net,admjmp.com,admmjpbxebrfu.space,admoai.com,admob-c",
        "n.com,admob.com,admobe.com,admolo.com,admonishconcentrate.com,admonishfistgipsy.com,admonishmentfastest.com,ad",
        "monishmenttub.com,admost.com,admothreewallent.com,admpire.com,admulti.com,admunvlvrcsaf.online,adnade.net,adna",
        "mi.io,adnami2.io,adnanny.com,adncdn.net,adnet.biz,adnet.com,adnet.de,adnet.lt,adnet.ru,adnetworkperformance.co",
        "m,adnetwrk.com,adnext.fr,adnext.pl,adngin.com,adnico.jp,adnigma.com,adnimation.com,adnimo.com,adnitro.pro,adni",
        "um.com,adnmore.co.kr,adnotebook.com,adnow.com,adnuntius.com,adnxs-simple.com,adnxs.com,adnxs.net,adobe.com,ado",
        "cean.pl,adodishonourcrutch.com,adokutrtb.com,adolcgailvycg.site,adomic.com,adomik.com,adonnews.com,adonweb.ru,",
        "adop.co,adoperator.com,adoperatorx.com,adopexchange.com,adopsboost.com,adopstar.uk,adoptim.com,adoptum.net,ado",
        "rableoil.pro,adorableold.com,adorableorchid.com,adorablequestion.pro,adorarama.com,adorika.com,adornmadeup.com",
        ",adornmenttaunt.com,adosia.com,adotic.com,adotmob.com,adoto.net,adotone.com,adotube.com,adpacks.com,adparlor.c",
        "om,adpass.co.uk,adpatrof.com,adpay.com,adpays.net,adpeepshosted.com,adperfect.com,adperium.com,adpicmedia.net,",
        "adpinion.com,adpionier.de,adplsr.com,adplugg.com,adplxmd.com,adpmbexo.com,adpmbexoxvid.com,adpmbglobal.com,adp",
        "mbtf.com,adpmbtj.com,adpmbts.com,adpnut.com,adpod.in,adpone.com,adpool.bet,adpopblzuma.in,adport.io,adport.net",
        ",adpredictive.com,adpresenter.de,adprime.com,adprnvjzubygw.online,adpushup.com,adqsqmeyixjaf.online,adquake.co",
        "m,adquery.io,adquire.com,adqva.com,adqxchmsttoyz.online,adreactor.com,adreadytractions.com,adrealclick.com,adr",
        "ecord.com,adrecover.com,adrecreate.com,adrenalinemanipulativeact.com,adrenovate.com,adrent.net,adresellers.com",
        ",adrevenuerescue.com,adrevolver.com,adrianpeachdesign.com,adrifttenderly.com,adright.co,adrino.io,adrise.de,ad",
        "ro.co,adrocket.com,adroitham.com,adroitirresponsibleshoes.com,adroitswarmcultural.com,adrokt.com,adroll.com,ad",
        "rta.com,adrunnr.com,ads-abc.com,ads-adv.top,ads-bitcoin.com,ads-blocker.app,ads-blocker.pro,ads-pixiv.net,ads-",
        "tracking.com,static.ads-twitter.com,ads.cc,ads1-adnow.com,ads2550.bid,ads2ads.net,ads3-adnow.com,ads4g.pl,ads4",
        "media.online,ads4trk.com,ads5-adnow.com,ads6-adnow.com,ads7-adnow.com,adsafeprotected.com,adsafety.net,adsame.",
        "com,cr.adsappier.com,adsarcade.com,adsb4trk.com,adsbar.online,adsbetnet.com,adsblockersentinel.info,adsbookie.",
        "com,adsboosters.xyz,adsbreak.com,adsbtrk.com,adsbuddy.net,adscale.de,adscampaign.net,adschill.com,adscienceltd",
        ".com,adsco.re,adscoreip.com,adscout.io,adscreendirect.com,adsdk.com,adsdot.ph,adsenix.com,adsensecamp.com,adse",
        "nsecustomsearchads.com,adserv.mobi,adserve.com,adserve.ph,adserverplus.com,adserverpub.com,adservicemedia.dk,a",
        "dservingfactory.com,adservon.com,adservrs.com,adsession.com,adsessionserv.com,adsexse.com,adsfac.net,adsfast.c",
        "om,adsforallmedia.com,adsgateway.net,adshack.com,adshnk.com,adshopping.com,adshostnet.com,adshot.de,adsiduous.",
        "com,adsight.nl,adsinstant.com,adsinteractive.com,adsjqaobchetb.space,adskape.ru,adskeeper.co.uk,adskeeper.com,",
        "adskpak.com,adslidango.com,adslivecorp.com,adsloom.com,adslop.link,adslot.com,adslots.com,adslowezlzadr.space,",
        "adsmarch.online,adsmarket.com,adsmart.hk,adsmediabox.com,adsnative.com,adsninja.ca,adsniper.ru,adsoftware.top,",
        "adsolutely.com,adsonar.com,adsparc.net,adspdbl.com,adspector.io,adspeed.com,adspeed.net,adspirit.de,adsplay.in",
        ",adsplex.com,adspop.me,adspredictiv.com,adspruce.com,adspygl.xyz,adspyglass.com,adsquash.info,adsquasher.com,a",
        "dsquasher.pro,adsquirrel.ai,adsratcarp.com,adsreference.com,adsring.com,adsrv.net,adsrv.wtf,adsrv4k.com,adsrvm",
        "edia.com,adsrvr.org,adstargeting.com,adstargets.com,adstean.com,adsterra.com,adsterraserver.com,adstik.click,a",
        "dstock.pro,adstoo.com,adstook.com,adstub.net,adstudio.cloud,adstuna.com,adsturn.com,adsupply.com,adsupplyads.c",
        "om,adsupplyads.net,adsupplyssl.com,adsurve.com,adsvert.com,adsvolum.com,adsvolume.com,adswam.com,adswizz.com,a",
        "dsxtits.com,adsxtits.pro,adsxyz.com,adt328.com,adt545.net,adt567.net,adt574.com,adt598.com,adtags.mobi,adtaily",
        ".com,adtaily.pl,adtarget.biz,adtarget.com.tr,adtarget.market,adtdp.com,adtear.com,adtech.de,adtechium.com,adte",
        "chjp.com,adtechus.com,adtegrity.net,adtelligent.com,adteractive.com,adtheyhaveset.org,adthrive.com,adtival.net",
        "work,adtlgc.com,adtng.com,adtoma.com,adtonement.com,adtonos.com,adtoox.com,adtotal.pl,adtpix.com,adtrace.org,a",
        "dtraction.com,adtrafficquality.google,adtrcdn.io,adtrhogpvnwkt.space,adtrieval.com,adtrix.com,adtrue.com,adtru",
        "e24.com,adtumxjckljej.space,adult3dcomics.com,adultadvertising.net,adultadworld.com,adultcamchatfree.com,adult",
        "camfree.com,adultcamliveweb.com,adultforce.com,adultgameexchange.com,adultimate.net,adultlinkexchange.com,adul",
        "tsense.com,adultsense.net,adultsense.org,adultsjuniorfling.com,adultswim.com,adunblocker.com,adup-tech.com,adv",
        "-adserver.com,advally.com,advancedadblocker.pro,link.advancedsystemrepairpro.com,advancingtheirs.com,advansead",
        "s.com,advantageroughplay.com,advard.com,advcash.com,adventori.com,adventurefeeds.com,adventurehannahmechanic.c",
        "om,adventurerforewordpatio.com,adventurouscomprehendhold.com,adverge.ai,adversal.com,adversaldisplay.com,adver",
        "salservers.com,adverserve.net,advertica.com,adverticum.net,advertipros.com,advertise.com,advertiserubyproximit",
        "y.com,advertiserurl.com,advertiseserve.com,advertisespace.com,advertising-cdn.com,advertising365.com,advertisi",
        "ngiq.com,advertisoo.com,advertjunction.com,advertlets.com,advertnative.com,advertone.ru,advertserve.com,advert",
        "source.co.uk,advertur.ru,advfeeds.com,adviad.com,adviceglossaryeminence.com,advisesaltsarmless.com,advisorthro",
        "wbible.com,adviva.net,advmaker.ru,advmd.com,advmedialtd.com,advombat.ru,advon.net,advotionhot.com,advozcevf.co",
        "m,advp1.com,advp2.com,advp3.com,advpx.com,advpy.com,advpz.com,advservert.com,advsnx.net,advtise.net,adw9.com,a",
        "dwalte.info,adway.org,adwebster.com,adworldmedia.com,adworldmedia.net,adwx6vcj.com,adx-t.com,adx.io,adx.ws,adx",
        "1.com,adxadserv.com,adxapi.online,adxawkejwjdfh.site,adxbid.info,adxfire.in,adxfire.net,adxhand1.name,adxion.c",
        "om,adxnexus.com,adxpansion.com,adxpartner.com,adxplay.com,adxpose.com,adxpremium.com,adxpremium.services,adxpu",
        "b.com,adxscope.com,adxsource.com,adxsrver.com,adxvsipicgwop.site,adxxx.biz,adxxxxxmost.co,adyoulike.com,adysis",
        ".com,adywrlubfplrh.site,adz2you.xyz,adzbazar.com,adzblockersentinel.net,adzcivwjgktmz.site,adzen.ai,adzerk.net",
        ",adziff.com,adzilla.meme,adzilla1.name,adzivijnyizgp.space,adzmedia.com,adzmob.com,adzouk.com,adzpier.com,adzs",
        ".com,adzs.nl,aehjiuheifpop.online,aemediatraffic.com,afdads.com,aff-track.net,aff1xstavka.com,affbuzzads.com,a",
        "ffidavitheadfirstonward.com,affiliate-b.com,affiliate-robot.com,affiliate-wg.com,affiliateboutiquenetwork.com,",
        "affiliateedge.com,affiliateer.com,affiliatefuel.com,affiliatefuture.com,affiliategroove.com,affiliatelounge.co",
        "m,affiliatemembership.com,affiliates.systems,affiliatesensor.com,go.affiliatesleague.com,affiliatestonybet.com",
        ",affiliatewindow.com,affstrack.com,afftrack.com,afftrackr.com,afiadwcsvntpn.space,afishamedia.net,afrikad.com,",
        "track.afrsportsbetting.com,afterdownload.com,afterdownloads.com,afyads.com,agavstdlunmyb.website,agendadejecti",
        "on.com,aggravatingchicken.pro,aggravatingoil.com,agravicsensual.cyou,agvmufccuavus.online,ahadsply.com,aheadpa",
        "ins.com,ahejadicyivel.site,aim4media.com,aipmedia.com,airlessstereoadvised.com,ak-tracker.com,akavita.com,akna",
        "dnauhsmgu.space,al-adtech.com,alarmsportsnetwork.com,alexatracker.com,alienateparadise.com,alipromo.com,alleli",
        "teads.com,alleviatepracticableaddicted.com,allmediadesk.com,allosponsor.com,allpornovids.com,alludesexptl.cyou",
        ",almightypush.com,alpha-affiliates.com,alterassumeaggravate.com,alternads.info,alternatewavyrid.com,alternativ",
        "ecpmgate.com,alturaadvertising.com,alumniheadfirstshamrock.com,amateurcouplewebcam.com,amazing-dating.com,amaz",
        "on-adsystem.com,americanacademyofthermology.org,amesgraduatel.xyz,amididsavola.com,sync.amperwave.net,amsacpcu",
        "gjc.in,amuletsourcemadden.com,amusedradish.com,anastasiasaffiliate.com,ancestorheadquarters.com,aneadtwrlpqob.",
        "online,anguishaddition.com,angularpoppyrobbing.com,anjavjkadvun.in,anonymousads.com,antiadblock.info,antiadblo",
        "cksystems.com,antique-average.com,antonythwartlead.com,anyadx.live,anyclip-media.com,anymedia.lv,aorzbyyrhlavn",
        ".site,apbrumavwr.in,apex-ad.com,apophishoggism.cfd,appendad.com,appetitecamisolereawake.com,apromoweb.com,aqua",
        "-adserver.com,platform.arabyads.com,arbattadr.in,arcadebannerexchange.org,arcadechain.com,arcadiablankdenying.",
        "com,archipelagokennelleadership.com,arid-leadership.pro,arkadiumhosted.com,aromadenotes.cyou,arsesexuded.cfd,a",
        "rxoplagziavr.site,asaunmavgitw.com,ascendeummedia.com,ascentlitigateunsaved.com,asdasdad.net,asgadmp.cc,asgads",
        "ts.cc,asgclick.com,asiangfsex.com,askdomainad.com,asthmanotchcave.com,auavaxrfgyyrv.online,audiblyacademyadapt",
        "ation.com,audience2media.com,august15download.com,aurescadrachen.com,auroraveil.bid,authorizedimmediate.com,au",
        "to-ads6.site,autoads.asia,automatad.com,autotrader.ca,autotrader.co.za,auyydavghsuox.site,avads.co.uk,avads.li",
        "ve,avalancheofnews.com,avalanchetremorunfilled.com,avariciousnobody.pro,avatrade.io,avazu.net,avazutracking.ne",
        "t,avcafzoz.in,avdludlmpseoe.space,avebeentriflin.com,aveherald.com,avelpwnzhdoyx.site,avenidageranic.cyou,aven",
        "uenineteenthendorsement.com,average-movie.com,average-statement.com,averinierne.cyou,avestastupendfreit.cyou,a",
        "vfay.com,avfbqhwuowien.online,avfdikaldj.in,sub2.avgle.com,avgony.xyz,avhlvyyhjhvli.site,avhtaapxml.com,avhxlg",
        "ougslod.space,aviatedmidair.com,avifwlqraveqt.online,avigatejungle.click,avilionrewrote.shop,avimdxzekvlhe.spa",
        "ce,avjecheybdtqj.space,avjlllfpqvloi.website,avkauywgzdxlx.online,avkmgwykmovxx.site,avkszbsmzamaj.site,avlmy.",
        "com,avmakravzqfvj.space,avmmsekplixsk.space,avmviiih.com,avnhqqqoljvgf.space,avnqsnekvmpzu.site,avnwqayeafuve.",
        "website,avocams.com,avouchlawsrethink.com,avouchuramil.com,avoutergubbins.qpon,avowdanielungrave.cyou,avowingo",
        "xaliteglancer.qpon,avpjihtkjsnfe.space,player.avplayer.com,avqjufpki.in,avqovczcoanp.com,avsfppmelmkzr.online,",
        "avswajharwhe.in,avszjedalkciq.space,avthelkp.net,avtrrdtzmnmsv.website,avxsduffdiewn.space,avxskbxkmtawx.space",
        ",avylshidkaggoj.com,avypcwqqhuz.com,avytybblrvweh.space,avzmhurdchosj.space,avzwgvitrfmsbg.com,avzxcwkpckxyz.s",
        "pace,awakengoaveserasion.cyou,awmradivlamtw.online,awrsfadi.in,axabpelvjfqav.site,axiaffiliates.com,axoxktmvnh",
        "tav.site,axupfpniadauk.site,ayads.co,ayadsdyieahbn.space,ayxbetuxafa.com,azadify.com,azoogleads.com,aztadtvrog",
        ".in,b677b1ad62.com,t.babelmedia.global,babyboomboomads.com,backbeatmedia.com,badgegirdle.com,badgertulip.com,b",
        "adjocks.com,badlandlispyippee.com,badsllcvgillm.space,badwtokg.com,bagdigravy.com,balzadicyema.com,bancadeltem",
        "poidea.org,banner-iframe.com,banneradsday.com,bannerbank.ru,bannerboo.com,bannerbridge.net,bannerconnect.com,b",
        "annerconnect.net,bannerdealer.com,bannerflow.com,c.bannerflow.net,bannerignition.co.za,banners5html2.com,banne",
        "rsmall.com,bannersnack.com,bannersnack.net,bannerweb.com,baseporno.com,bavaroylocker.cyou,bavbfmokxwqtn.space,",
        "bavggygpconuq.site,bc48fa9adc.com,bcaadnibyntzm.space,bckbhadz.com,bcwhnizcbethy.website,bdavjbhjpzjmt.space,b",
        "eaconadnetwork.com,beavertron.com,bebraveknob.com,becausepop.com,beead.net,beginsrainbowcamomile.com,behave.co",
        "m,behavepassword.com,belavoplay.com,beleavenbg.com,bellamylavatory.com,benefit-ads.com,bentadaptation.com,beri",
        "ngmedia.com,bestadload.com,bestadsforyou.com,bestcontenttrade.top,bestcpmnetwork.com,bestfunnyads.com,bestonli",
        "necasino.club,bestrevenuenetwork.com,bet3000partners.com,bet365.com,bet365affiliates.com,betads.xyz,betafot.co",
        "m,betahit.click,betclever.com,beterrakionan.com,ads.betfair.com,betforakiea.com,out.betforce.io,betgorebysson.",
        "club,betmenaff.com,betoga.com,betotodilea.com,betpartners.it,go.aff.betplays.com,betr-for-tod.com,betrad.com,b",
        "etrapcb.cfd,betrayalbadger.com,betrayedjoltmethod.com,betshucklean.com,casino.betsson.com,betteradsystem.com,b",
        "etterbonnet.pro,bettercollective.rocks,betterdatabase.pro,betterdomino.com,bettingcurly.com,bettingoffer.xyz,b",
        "ettingpartners.com,bettingpremier.com,bettraff.com,betweenbrr.com,betweendigital.com,betweenprimarily.com,betw",
        "inner1.com,betzillopartners.com,betzone2000.com,beutavpysjojf.site,bexkpopzujdus.space,bf-ad.net,bgwsktadxvgjv",
        ".website,bhavkiyrxbifv.space,bhwgdvpavsfzw.site,bicyclebusgrave.work,bidclickmedia.com,bidderads.com,biemedia.",
        "com,bigboxads.com,biodegradablegrand.com,biqadnwzega.in,bistredchavercaption.qpon,bit-ad.com,bitadexchange.com",
        ",bitcoadz.io,ad.bitmedia.io,bitonclick.com,bitspush.io,bizonads-ssp.com,bizzclick.com,bjuojadykz.com,bkgwadxzo",
        "vl.com,bkjblyuukoavf.site,bladdersdisarmaware.com,bladeamendable.com,bladedescendant.com,bladespillowcase.com,",
        "bladswetis.com,blamads.com,blarcamxooysi.store,blaze-media.com,blinkedlanentablelanentableunavailable.com,blin",
        "ksbobblepadding.com,blismedia.com,block-ad.com,blockadsnot.com,blockchain-ads.com,blogads.com,blogherads.com,b",
        "lue-ribbonmacadamizeprovide.com,bluekai.com,bluepromocode.com,bluetoad.com,blwadijbvbttx.space,bmfads.com,bmma",
        "ds.com,bngmadjd.de,bngpop.com,boffoadsfeeds.com,bonad.io,bongacams.com,bongacams10.com,bongacams11.com,bongaca",
        "ms7.com,bookadil.com,bookbannershop.com,bookofsex.com,boomads.com,boostads.net,boreaddingobserve.com,boskodati",
        "ng.com,bounceads.net,bovinetimingunsaddle.com,bovmkbuiaddbb.website,boxlikepavers.com,bqszugpxadzlg.store,brai",
        "nlyads.com,search.brave.com,bravefork.com,braverybreezebinding.com,braveryriftraining.com,bravotrk.com,breadml",
        "jlfdwx.site,bridgetrack.com,brigadedelegatesandbox.com,brightadnetwork.com,britainbetrayalbands.com,broadensil",
        "kslush.com,broadlyjukeboxunrevised.com,broadsheetspikesnick.com,broadsidedaisysanta.com,broadstreetads.com,bro",
        "downloads.site,broggleceburbetire.qpon,brothypopuli.com,bruceleadx1.com,brxqlwrzcpcvx.website,bskuxhcaduumi.on",
        "line,btagmedia.com,btccasinoexpert.com,bthtcgwaniavh.website,btpnav.com,btpopoogrnqvj.site,btprmnav.com,bttrac",
        "k.com,btxxxnav.com,bucketsofbanners.com,budadymskizcs.online,buffetaccommodating.com,bukvwavcmonjv.space,burst",
        "yflavia.com,businessclick.com,butwehaveino.com,buyadvupfor24.com,buysellads.com,buysellads.net,buzzadexchange.",
        "com,buzzadnetwork.com,buzzonclick.com,buzzparadise.com,bwqfyjaynjpad.site,bwwuveplotadr.site,byumhwhapayad.spa",
        "ce,bzltavhalapzv.online,bztzpzqpltlad.site,c21media.net,c4tracking01.com,ca.ijknabd.top,cachuadirked.top,cactu",
        "sheadroomscaling.com,cadencebenefit.com,cadsecs.com,cadsimz.com,cadskiz.com,cadwgsofoyxky.site,calombotubelet.",
        "com,cam-lolita.net,cam4flat.com,camailwhickerruddles.cyou,camaligraia.cyou,cambaddies.com,cambioturkish.com,ca",
        "mcrush.com,camdough.com,camduty.com,camelusnakulabiotite.cyou,cameoedexcuse.com,camghosts.com,camiocw.com,caml",
        "iveshow.xyz,cammpaign.com,camomilegentlemennotable.com,camonster.com,camouflagemm.com,campaignlook.com,campana",
        "outgrin.cyou,campartner.com,campenosine.qpon,campfirecroutondecorator.com,camph.org,camplacecash.com,camptwine",
        "d.com,cams.com,cams.gratis,camschat.net,camsense.com,camshq.info,camsitecash.com,camsoda1.com,go.camterest.com",
        ",camzap.com,cantorspaver.com,caravanexhale.com,carbonads.com,carbonads.net,carpalsgeneuradiiamb.qpon,cdn5.cart",
        "oonporn.to,casalemedia.com,cash-ads.com,casinobonusdeals.io,casinohacksforyou.com,casinousagevacant.com,casiyo",
        "uaffiliates.com,casumoaffiliates.com,catchtheclick.com,caveletganoine.qpon,cavergalere.com,cavernsinaite.com,c",
        "avewrap.care,cavuscecilydvornik.cfd,cavvfjxabrffj.website,cbhadfiwcdgsl.space,ccjzuavqrh.com,cdn-adtech.com,cd",
        "n-adtrue.com,cdn4ads.com,cdnads.com,cdymqigrkwzav.site,ceasedaggravation.com,celeb-ads.com,celebjihad.com,cell",
        "aradorn.com,cerxxxwjtxebr.site,cfivfadtlr.com,cgpjpvvcadzrp.store,chabadokor.com,chainads.io,chalazataverns.co",
        "m,chandrabinduad.com,changedadroitharassment.com,ad.charltonmedia.com,chiatlaadovus.website,chihuahuadoorstopp",
        "ond.com,chipleader.com,chpadblock.com,chymiadolors.com,chzhqwirsxmad.online,cibleclick.com,cieapkjfmavqd.site,",
        "cinemadeck.com,circaeavamper.com,circlejavgg124.fun,citadelexampleruckus.com,citadelpathstatue.com,citizenshad",
        "owrequires.com,citrusad.com,city-ads.de,cityadspix.com,cjgimadfnuztn.online,cjlmffavyoprm.site,ckiqxrqwnavqt.w",
        "ebsite,ckwouavsimupd.space,cladupius.com,clash-media.com,clavetriple.cyou,clavuvirameses.com,clbanners16.com,c",
        "leanmediaads.com,clearadnetwork.com,clearonclick.com,cleavebullydevaluation.com,cleverads.vn,clicadu.com,click",
        "-cdn.com,click-for-preview.com,clickable.com,clickad.pl,clickadilla.com,clickadsource.com,clickadu.com,clickad",
        "u.io,clickadu.net,clickagy.com,clickaine.com,clickallow.net,clickbank.net,clickbet88.com,clickblitzo.com,click",
        "booth.com,clickboothlnk.com,clickcash.com,clickcertain.com,clickco.net,clickdaly.com,clickdescentchristmas.com",
        ",clickexperts.net,clickfilter.co,clickfunnels.com,clickfuse.com,clickinc.com,clickintext.com,clickintext.net,c",
        "lickiocdn.com,clickmagick.com,clickmediahub.com,clickmetertracking.com,clickmi.net,clickmobad.net,clickmon.co.",
        "kr,clicknano.com,clicknerd.com,clicknplay.to,clickopop1000.com,clickoutcare.io,clickoutnetwork.care,clickpapa.",
        "com,clickpoint.com,clickppcbuzz.com,clickprotects.com,clickpupbit.com,clicks4tc.com,clicksgear.com,clicksor.co",
        "m,clicksor.net,clickterra.net,clickthruhost.com,clickthruserver.com,clicktimes.bid,clicktoupdservice.online,cl",
        "icktraceclick.com,clicktripz.com,clicktrixredirects.com,clickupto.com,clickwinks.com,clickwork7secure.com,clic",
        "kxchange.com,clinicadentalmariangeleslazcano.com,clivetadds.com,clladss.com,clobberprocurertightwad.com,clockw",
        "iseleaderfilament.com,cloudbet.com,cloudcinemaheavily.com,cloudtrack-camp.com,clrqbqtonradt.online,clusiavacuo",
        ".qpon,cmadserver.de,cmfads.com,cnptuyxjmdave.site,cocambgwyeeym.website,cockpitadministration.com,codeonclick.",
        "com,coffeavirify.com,coinad.in,coinad.media,coinads.online,coinadster.com,coinmedia.co,collectbladders.com,com",
        "ediandesired.com,comfortclick.co.uk,comicad.net,commiseratebeamingbarricade.com,commonwealthgroovemadam.com,co",
        "mpassionatespreadinquire.com,complexnetwork.pro,comradegoodsfloor.com,concealtraveller.com,conciergeradialsupe",
        "rnova.com,condescendingaveragerain.com,conditioneavesdroppingbarter.com,conduit-banners.com,connectad.io,conne",
        "ctingadjusthospitality.com,conscientiouscabbageadrift.com,constantlyauthoritativegradually.com,containingstrip",
        "esadmonish.com,contemplatewaryheadquarter.com,content-loader.com,contentcave.co.kr,contentclick.co.uk,contexta",
        "ds.live,contextuads.com,continue-download.com,contributorshaveangry.com,controlslaverystuffing.com,larasub.con",
        "xxx.pro,cookpad-ads.com,cooladblocker.info,coolerads.com,coolestinstead.com,cooperativepop.com,coordinatedwave",
        ".pro,coreadness.com,cosponsorgarnetmorphing.com,counciladvertising.net,coursejavgg124.fun,courthousecadencecon",
        "siderable.com,couveaverral.cyou,covivado.club,coxmavefzvnqwl.com,cpaclickz.com,cpalabtracking.com,cpalead.com,",
        "cpcmart.com,ad.cpcstar.com,cpm.biz,cpm20.com,cpmadvisors.com,cpmbugaboo.com,cpmleader.com,cpmmedia.net,cpmprof",
        "itablenetwork.com,cpmrevenuegate.com,cpmroi.com,cpmspace.com,cpmstar.com,cpmterra.com,cpmtree.com,cpuzspopetls",
        "g.space,cpvadvertise.com,cq.jqygnbfq.top,cqrksadeerzsp.space,cqvxrmwcwyvad.site,craaledcamistutu.qpon,cradaygo",
        ".com,crakbanner.com,crakmedia.com,crampleadspace.com,craniavestas.com,crannyadministervolunteer.com,cravesgage",
        ".cyou,creativeformatsnetwork.com,crihbeppscadw.site,crispads.com,criteo.com,criteo.net,crockadilla.com,crowder",
        "leavens.cyou,crowdsubsequentadmire.com,crtracklink.com,cruhtravbsuio.space,crwdcntrl.net,crypto-ads.net,crypto",
        "beneluxbanner.care,cryptocoinsad.com,css-load.com,cstwpush.com,csxbezadpeazu.site,ctebiooadmfty.space,ctm-medi",
        "a.com,cuisineenvoyadvertise.com,cuoieadrraxle.space,cupis-lady-dreampartner.com,cursecrookadvantage.com,custom",
        "ads.co,cvyadqizofrsw.space,cylindrical-wave.com,czhavjzsxkcwa.space,czhjjavbyhuun.online,czuadkhcudkl.com,czuo",
        "szwava.in,d58ad0184a.com,da-ads.com,daadpefptsdqv.online,dacqfadozkvie.site,dadaejghzcnaq.site,dadmivxze.in,da",
        "dqcuxqdnecx.space,dadsats.com,dadsimz.com,dadsoks.com,dakafxgnqcpmm.website,dallavel.com,dantaradiohd.net,darg",
        "opastinadogsled.cyou,dark-reader.com,date4sex.pro,datedeskads.com,datetrackservice.com,dating-amour-club.com,d",
        "ating-honey-girls.com,dating-honeygirles.com,dating-masters-haven.com,dating-service.net,dating2cloud.org,dati",
        "ngadvicefree.com,datingamateurs.com,datingero.com,datinggold.com,datinghoneygirls.com,datingmeetnet.com,dating",
        "prudethimble.com,datingshall.life,datingsspads.com,datingstyle.top,datingtopgirls.com,datingtorrid.top,datingw",
        "ithmee.net,datoporn.com,get.davincisgold.com,davipkybnzfji.site,davtwymjlx.com,davynetriumf.com,dbdhnavwbvhep.",
        "website,dboccfzxlavyp.online,dcssptrack.com,ddownload.com,de2bdad928.com,dead-put.com,deadelegantannotation.co",
        "m,deadlinescreechvisit.com,deadlyfeasible.com,decknetwork.net,decorateadverb.com,dedicatedmedia.com,dedicatedn",
        "etworks.com,deductgreedyheadroom.com,deeavouter.com,deltabravo.net,demandingoverdriveunthread.com,demdex.net,d",
        "eofleadyetca.org,dependantcarefullyheavenly.com,dependentadequatemyth.com,depleteheadphoneshoe.com,deployads.c",
        "om,depriverippledecadence.com,depwwdntgavyc.website,despoteavesdropblazing.com,detectbravecomfy.com,developerm",
        "edia.com,dextralravi.cyou,dgafgadsgkjg.top,dggazqmcpmtwc.website,dgzykxavrvekj.site,digipathmedia.com,digitala",
        "dvertisingalliance.org,digitalmediapp.com,digitalmediaworld.tv,digitalpush.org,diningfreshmansavage.com,dinsbe",
        "trlsiqc.space,dinzfafad.in,directaclick.com,directadvert.ru,directcpmfwr.com,directnavbt.com,disableadblock.co",
        "m,discoveredcowardlymadden.com,disgustingmad.com,disneyadvertising.com,disparagewardenbetrayal.com,displaycont",
        "entnetwork.com,displaynetworkcontent.com,displaynetworkprofit.com,disqusads.com,distractiontradingamass.com,dm",
        "zadtwonmlfn.online,dnavexch.com,dobbyporn.com,dollyspreadingbeer.com,domainadvertising.com,domesticatednavigat",
        "iongrip.com,domipush.com,doodlesunshinecamp.com,dopaleads.com,doubleadserve.com,doubleclick-cn.net,doubleclick",
        ".com,doubleclick.net,down-paradise.com,download-file.org,downloadboutique.com,downloaddecidedly.com,downloadop",
        "eragx.com,downloadyt.com,downstairspoppy.com,dpfwqzjkavjmb.site,dqhepocpcwspj.space,dradvice.in,dragstergiblet",
        "shaded.com,draviteinosine.com,dreadedrevisablevest.com,dreadfullyemulateconservation.com,dreadfullynormallyins",
        "ist.com,dreadfulrulingextension.com,dreamteamaffiliates.com,droghvadutsov.space,dropdeadgems.org,dropkickmedia",
        ".com,droughtpavidsoths.cyou,drsmediaexchange.com,dsadghrthysdfadwr3sdffsdaghedsa2gf.xyz,dtadnetwork.com,dtyami",
        "adjnapm.space,dtzvavrnbzemd.space,duchesspleasurelollipop.com,dulvxkusxdcpc.online,dunderaffiliates.com,dunhil",
        "ltraveldeals.com,dupsavour.com,duregqgfvravp.space,duxlpoavm.in,dvwrcpmeeozgq.site,dvzycytrxbxav.space,dwlladi",
        "upirrc.site,dymqtojvadily.site,dynad.net,dz4ad.com,dziorhnav.in,dzubavstal.com,eadeuifduvres.site,eadsrv.com,e",
        "adziukwqzeeb.space,earatikvavrsa.site,earbossysavvy.com,earringmavin.cyou,easy-ads.com,easy-dating.org,easyad.",
        "com,easyadsapp.com,eavesdropbogusye.com,eazyleads.com,ebannertraffic.com,ebayadservices.com,ebetoni.com,ebfclh",
        "dkkmeav.store,eboglvqdtadmz.space,ecknbonfiftad.website,eclick.vn,ecxufxavldnpd.site,ed49f13aad.com,edcuaqnhio",
        "avg.com,editorovertimeradiation.com,edzusegqavqik.store,eekjdpreeghad.com,effectivecpmcontent.com,effectivecpm",
        "gate.com,effectivecpmnetwork.com,effectivecpmrate.com,effectivegatecpm.com,effectiveratecpm.com,efrwdjavjkiqw.",
        "online,egadvertising.com,egotisticexcavateplywood.com,ehaveagoldenbed.org,ehszycpcxrskg.website,ejadhobthckao.",
        "site,ekvhgfruqyadw.site,eladove.com,elasticad.net,elatedcamera.com,eleavers.com,elephant-ads.com,elliottwave.c",
        "om,ellipticaltrack.com,elntlrutxdavp.online,elogiado.info,elsespeakingbetraying.com,elutessheavednude.cyou,emb",
        "raveanderun.com,emediate.dk,emergencyadditions.com,eminentcleaveproduces.com,emjmeadlsjrho.online,enbpnlaiatva",
        "v.space,encoresweaved.com,engineladleworn.com,entertainenslave.com,eociugytvzhad.website,eoievavdtucqs.online,",
        "eonsmedia.com,epbrwsksexzem.site,ephesiansavvyinto.com,epicclicks.net,epicgameads.com,epidermispushupvariable.",
        "com,epxniaadddb.com,eqads.com,eradisciplinemomentary.com,ergonomicparadeupstroke.com,erhlyvjhetcad.online,ero-",
        "advertising.com,eroadvertising.com,erotikdating.com,errandchavish.cfd,eruptstarapinbetrail.cfd,erwknxujxxxbh.s",
        "pace,esawbynaavjmi.online,escalatenetwork.com,eskarsunleavesmokier.cyou,essayads.com,go.aff.estrelabetpartners",
        ".com,ethereumads.com,ethicalads.io,etjrkgaqrkfad.space,euro4ads.de,euros4click.de,evadereprimand.com,evadesick",
        "ness.com,evasiuywadnox.space,everesttech.net,evmdamxavzsgk.website,evolvemediallc.com,ewesmedia.com,exactshave",
        "r.shop,excavatedefeatedshudder.com,excavatenearbywand.com,exchange4media.com,excitead.com,exjzuoukavbnv.space,",
        "exnesstrack.com,exoclick.com,exoticads.com,explorads.com,extensions-media.com,extensivetravelled.com,externalf",
        "avlink.com,extinguishbethpasta.com,extqoqykkcpmo.space,eyeofporn.com,eyeshadowkeynote.com,eyeviewads.com,ezadb",
        "locker.com,ezdownloadpro.info,ezvthdrknbfad.space,f30fpad7.xyz,f85fd721ad.com,fa85cadfb0.com,faceporn.com,fade",
        "xplosion.com,fadppvjumphyh.online,fadsipz.com,fadskis.com,fadslimz.com,faithfullyreadiness.com,fallinmatches-p",
        "aradises.com,fam-ad.com,fancytravelingrid.com,affiliates.fantasticbet.com,fastclick.net,fastnativead.com,fastw",
        "avehilltop.com,fattenspopulum.com,favigirningnonly.cfd,favmaqyqgcirx.space,favorite-mine.com,favoriteinside.pr",
        "o,favosevergery.cfd,favousshakha.cfd,favusraband.com,fbetlixgee.eu,fbmedia-ckl.com,fcqrzagadhlvn.online,fdadmv",
        "bteroqf.space,feadrope.net,feckfulmisaver.com,feed-ads.com,feedbackadmiralfortnight.com,feedyourheadmag.com,fe",
        "llowearnwave.com,fenacheaverage.com,ferntravelleddeduct.com,festaporno.com,festtube.com,feudalbetrayalcast.com",
        ",ffnetbeteeguu.site,fiddlestructureparadise.com,file-upload.net,filestube.com,filingcarnivorousexclaim.com,fin",
        "anceads.net,financialfadinglobster.com,financialgobetweendancer.com,findbetterresults.com,findcouponspromos.co",
        "m,finddatinglocally.com,fiorewonyhade.online,fireworkadservices.com,fireworkadservices1.com,fireworkswad.com,f",
        "irstclass-download.com,firstload.de,fishermanwithavenge.com,fixavcha.in,fixionmedia.com,fkdeavpxkjuoa.space,fl",
        "agads.net,flairadscpc.com,flashadtools.com,flat-ads.com,flaviar.com,flavidwarwolf.cfd,flavoryjehus.com,flirtcl",
        "ick-matches.com,flower-ads.com,fluavildemist.com,fluemenavid.qpon,fluxads.com,flyingadvert.com,flymyads.com,fm",
        "sads.com,footballtradedirectory.com,forbesresistread.com,foremedia.net,forestysavory.qpon,forfrogadiertor.com,",
        "forgavedisciplinetolerance.com,forgivenbeavervague.com,forkconnectinghead.com,foxpush.io,fpadserver.com,fqadcw",
        "yr.com,fractionsadly.com,fracturebroadcastsaw.com,freakads.com,free-datings.com,freeadblockerbrowser.com,freea",
        "dultcomix.com,freecamsexposed.com,freedomadnetwork.com,freefromads.com,freefromads.pro,freelygreatestscammer.c",
        "om,freepopnews.skin,freewebcams.com,freshforestroad.com,freshpops.net,frivol-ads.com,frnaqbeavtdvm.website,fry",
        "hzcadnypnn.online,fs-loader.com,fuck-dating.com,fuckbookdating.com,fufrbtjgadkncr.com,funnedravage.com,furious",
        "expansion.com,fusetracking.com,fusionads.net,fusterquaver.com,futureads.io,fxavdiifzfjbw.website,fxgzkkroeavcj",
        ".space,fxrokhvydhadu.website,fxxavsxmuovyd.website,fyauuswqwavou.website,gacurad9559.net,gadgetfortunatelysunn",
        "y.com,gadgets360.com,gadlt.nl,gadmagckfy.com,gadnsohyud.com,gadsabs.com,gadsatz.com,gadslimz.com,gadspms.com,g",
        "adspmz.com,gadssystems.com,galaxypush.com,gambadudman.com,game-clicks.com,gameads.io,gamer-network.net,gamersa",
        "d.com,gaming-adult.com,gamingadlt.com,gandrad.org,gapwadfcmeilz.space,gasolineimproveabroad.com,gatetotrustedn",
        "etwork.com,gaveastound.com,gavnuifk.xyz,gavotsalleleu.com,gayadnetwork.com,gayadpros.com,gazeflavour.com,gbads",
        ".net,gbcamahjbcsff.site,gcpcvtdsdztbz.website,gcpczbniuuuoo.site,gdsavcfiitlxs.online,gearcambridge.com,geckad",
        ".com,genesismedia.com,geniad.net,geniusonclick.com,geoaddicted.net,germaniavid.com,getflowads.net,getjad.io,ge",
        "tmyads.com,getpopunder.com,gfadvpljfwagd.online,gfesbjnadvxrb.online,ggbet-online.net,ggbetapk.com,ggbetpromo.",
        "com,ghepxcvmadltj.space,giantaffiliates.com,gibedencave.cfd,girls-romancehaven.com,gitads.dev,gjkrwpafad.com,g",
        "kvfndkdzavrv.online,glade-static.online,gladlydotselfevident.com,gladlythattoady.com,glaoxxxppcvwz.site,glkadc",
        "vafpqhe.online,global-adblocker.com,globaladblocker.com,globaladblocker.net,globaladmedia.com,globaladmedia.ne",
        "t,globaladsales.com,globaladv.net,gloporn.com,gmads.net,gmmads.com,gmpavcpqcdhxu.space,gnawpush.com,gnxnfkdgad",
        "bkf.online,go-g3t-push.net,go2bdmbet.com,go2media.org,goads.pro,goadserver.com,goclicknext.com,mcc.godaddy.com",
        ",parking.godaddy.com,godlesscourieradmirable.com,gofdtdxdtzkav.site,good-ads-online.com,goodadvert.ru,googlead",
        "s-cn.com,googleadservices-cn.com,partner.googleadservices.com,googleadsserving.cn,googlesyndication.com,google",
        "vads-cn.com,gotibetho.pro,gotrackier.com,gotrackier.io,gourmetads.com,gpsecureads.com,gqavlsyfgmkeb.online,gra",
        "ciamediaweb.com,gradualtelevision.com,graduateamazingly.com,graduateangeles.com,graduatedfreezing.com,graduate",
        "doutside.com,graduationpaltryherbal.com,gradwcntoprvn.online,granddadfindsponderous.com,grasshoppergainfulexca",
        "vator.com,gravegrandmother.com,gravelsemesterflourish.com,gravelspeorianstime.cyou,gravelyjovialelemental.com,",
        "gravenesswomanlesszestfully.com,gravenpicked.com,graveuniversalapologies.com,gravicjibbs.com,gravitationtaxpay",
        "er.com,greenadblocker.com,greenads.org,gregalemedials.qpon,grievecamouflage.com,grimytradition.pro,gripdownloa",
        "d.co,gripping-bread.com,groovinads.com,gross-ladder.pro,grvmedia.com,guacosravaka.com,gunzblazingpromo.com,b.g",
        "upload.xyz,guvrwavupliw.in,gvcaffiliates.com,gwalaissexruj.site,gwdkavydmyuf.com,gwhbladbytxd.com,gyoqtcogunav",
        "k.site,h12-media.com,hadronid.net,hadsanz.com,hadsecz.com,hadsokz.com,haffnetworkmm.com,hairdressergraduate.co",
        "m,halogennetwork.com,harborjavgg124.fun,harrenmedianetwork.com,hasaeblmtcadr.website,hattedraved.com,hauledqua",
        "verguardian.com,haveameet.com,havefiliate.com,havelberme.qpon,havenclick.com,havenyl.xyz,haverdentata.cfd,have",
        "tohave.com,havingunderwear.com,havpcbrpaftjv.online,havstpqgejqbw.site,hazelstrictlyheadless.com,hcjzvzvavb.co",
        "m,hddrfyoifiuad.website,hdkbxadnbxvua.online,hdopxenavimwu.online,hduolaveybzmo.site,headacheaim.com,headbidde",
        "r.net,headerbidding.ai,headerlift.com,cdn.headlinesplus.com,headphonedilution.com,headquartersfallclassify.com",
        ",healthtrader.com,heardspadedime.com,heathertravelledpast.com,heathsleavenlinaloe.cfd,heavenfull.com,heavengab",
        "bykatcina.cyou,heavenly-holiday.com,inbound-step.heavenmedia.com,heavenomitzoom.com,heavenspecificallygait.com",
        ",heavenstyler.cyou,heavilyaflareknifes.qpon,heimalesssinpad.com,heldsadness.com,heliumads.com,helpfulavenue.co",
        "m,hetadinh.com,hetlmedia.com,hhbetevelthyg.site,hicpm10.com,highcpmcreativeformat.com,highcpmgate.com,highcpmr",
        "evenuegate.com,highcpmrevenuenetwork.com,highperformancecpm.com,highperformancecpmgate.com,highperformancecpmn",
        "etwork.com,highprofitnetwork.com,highratecpm.com,highrevenuecpm.com,highrevenuecpmnetwork.com,highrevenuenetwo",
        "rk.com,highwaycpmrevenue.com,hilltopads.com,hilltopads.net,hiltonbett.com,himediads.com,hiprofitnetworks.com,h",
        "itcpm.com,hityyzyxbadim.online,hmadkixrebk.in,hmdypadvcolcw.space,hnbanvxtkavun.site,hnzjwtcajadzi.space,hocke",
        "yhavoc.com,hodlwvavzwt.com,hodnjqyavomuj.site,hollow-population.pro,holyfamilyradio.org,honestbroadcasting.com",
        ",hooliganmedia.com,hopcleftirradiate.com,horse-racing-affiliate-program.co.uk,hostadsmarkets.com,hostave.net,h",
        "ostave2.net,hostave4.net,housejomadkc.com,houtoucavus.cfd,hpadjptcyyafh.space,hpdipavuplwoe.website,hraayzvvjl",
        "ead.site,hrlvadtkfqils.space,hrrlwaavrttks.online,hryaavcnugcpp.site,hsefhnuodtav.com,html-load.cc,html-load.c",
        "om,huavdntfzhprm.online,hueads.com,hueadsxml.com,huluads.info,hunterlead.com,hurlmedia.design,hustlereadcoffee",
        "house.com,hvwoeavjjemhq.site,hwepopmhhsz.com,hwpnocpctu.com,hyenadata.com,hyhavaflmeguk.site,hyperbanner.net,h",
        "yperpromote.com,iadbsntna.com,iaeaadfleusbk.site,iajlxlnkkocav.space,ianoubcdoavip.website,iasbetaffiliates.co",
        "m,iavlxljzdclmz.space,iavszerhxigkh.space,ibannerexchange.com,icyporno.com,idealmedia.io,idevaffiliate.com,idh",
        "oyoadekuzf.website,idreammedia.com,ieecfjcwadvrz.online,ieladhfhoiclv.online,ifadnfhgaozlo.store,igoraodadkwlk",
        ".space,iiasyavgjqwat.site,iionads.com,ijiyhavkjzvi.com,ijpopvca.com,ileuadlrdnpow.space,ilxilmadwxfah.space,im",
        "ageadvantage.net,imbuemadeup.com,imediaaudiences.com,img-load.com,imgadult.com,imgkdetaddxre.space,imiclick.or",
        "g,immediateequivalentstunning.com,immediatelydoghead.com,impact-ad.jp,impactradius-go.com,impactradius.com,imp",
        "erfect-dead.pro,imprasavariac.com,impressexaltsculptor.com,imyanmarads.com,in-appadvertising.com,in-page-push.",
        "com,in-page-push.net,inadequatebuoythin.com,inadmissibleeyewitness.com,indiadesire.com,indianbannerexchange.co",
        "m,indieclick.com,indigestiontreatmentgraduated.com,indlyment-stuador.com,indofad.com,indoleads.com,indyadverti",
        "sing.com,inexpedientlads.com,infectiousmedia.com,infinite-ads.com,infinityads.com,influads.com,infobetting.com",
        ",informedcleave.com,inheritedgeneralrailroad.com,inhousead.net,initiallybrigadebookstore.com,inkingabave.cfd,i",
        "nktad.com,inliersilicamvalyl.cyou,inpage-push.net,inpagepush.com,inscribenaiveavoid.com,insightadz.com,insight",
        "spendadvancement.com,insitepromotion.com,inskinad.com,inskinmedia.com,instantbannercreator.com,instantpaydayne",
        "twork.com,insteadempty.com,insteadjell.com,insteadmodification.com,insurads.com,intellibanners.com,intelligenc",
        "eadx.com,intellipopup.com,interactiveads.ai,interadv.net,interclick.com,intermediaryquay.com,intermediategills",
        "event.com,interworksmedia.co.kr,intimidatingsideway.com,intopicmedia.com,intrapromotion.com,intravert.co,invad",
        "edisheartentrail.com,invadermonks.com,inviziads.com,ioadserve.com,iohgttbethmaj.online,iomaduexiqtho.space,ion",
        "onetravoy.com,ip-adress.com,ipromote.com,ipvhqdchweavs.site,irbnydavspxxt.space,irfgithdpoadi.site,ironendeavo",
        "ur.com,irradiatestartle.com,iseawave.com,itsmillionlead.com,iuzvusqotkhad.online,ivstracker.net,iyqtpifqeoavq.",
        "site,iyrrtosjcravm.online,izavjtqqznucm.site,jaavnacsdw.com,jacaminfley.com,jacamitympana.qpon,jackpotave.com,",
        "jackpotcitycasino.com,jadcenter.com,jaded-actor.com,jaded-wing.com,jadedsingle.com,jadedtwist.com,jadehlbswdlq",
        "w.online,jadeinvitelawsuit.com,jadjkuofzwad.com,jadkuwwtyp.in,jads.cc,jads.co,jadwidal.com,jagisjbavpwdj.space",
        ",jamanetwork.com,jangonetwork.com,jarvispopsu.com,java8.xyz,javascriptcdnlive.com,javbucks.com,javgg.eu,javhd-",
        "trk.com,javkagiitfkuw.site,javmg.com,javpwyyvcoorg.website,javyvkzwwsf.com,jdfhwxboadwvg.online,jeetyetmedia.c",
        "om,jegiopad.top,jegjuitgvavuz.space,jespwdvojaavj.online,jetavbemsmnur.space,jewellerybroadlyisabella.com,jewi",
        "shadgroup.com,jewishcontentnetwork.com,jfoazkavnozuo.online,jghadikzlvvnr.space,jiawavgaksdbq.store,jicamasmis",
        "crop.qpon,jilioadvrvpwm.site,jitterendeavour.com,jjqlzrxadgi.com,jmadyknjxonua.website,jmkladoihjrsa.space,jnq",
        "bkpsymoads.site,jolrfeqxyavvj.site,jovialcadence.com,joxaviri.com,jpadxrydoiorz.online,jpavgtzkbjpwi.site,jpbp",
        "hraoemadf.online,jpkwoyveladnt.online,jradumbwgmggr.space,jsadapi.com,jsfeedadsget.com,jtiavpaxso.in,jtxlzsuxa",
        "daxe.site,jubileebread.com,jubnaadserve.com,juddersexcusedligure.qpon,juiceadv.com,juicyads.com,juicyads.me,ju",
        "mboaffiliates.com,junbi-tracker.com,junmediadclikrmdi.com,jwrtoravx.com,jxavjloeqgrbz.space,jxcuocswkavpi.site",
        ",jxvhcvhdeaadf.site,jyjioxtadobac.website,jyusupfxadswy.site,jzhbethwfhnlq.space,kaadqpoorrhsy.site,kadam.ru,k",
        "adime.cc,kadmkyie.com,kappavowal.com,kavanga.ru,kavblcvs.com,kavcapfpjbhpn.space,kavekduhupvky.space,kbcjugyne",
        "admk.online,kbwfirbugcpmk.site,kdlgpcradvcmi.space,kebbyizzyavicula.cyou,kfgxuiyutbwav.space,khiclickrkafw.onl",
        "ine,kidsinstancesfavor.com,kinkadservercdn.com,kiomthavsruuk.online,kjetdxtcammhc.com,kjkavoimtxart.online,kjm",
        "rldarxadmw.online,kkczadzgl.com,klvadvvrbusee.website,kneestolerableadulthood.com,kniravkrmejus.online,knwjmju",
        "jhadoo.site,koalaglade.com,kohadfzjolyfy.website,konraddiscrimination.com,konradissuesimperial.com,konradterri",
        "blesect.com,kotqbebetyoeed.com,kpopsingers.com,krudavmbgnwrc.website,krzkasckoqvad.site,ktiebyesqavuz.online,k",
        "udtapgad.in,kunvertads.com,kvcmgvhnbadzq.online,kvjthavimymgk.online,kvsadman.com,kvylquisaduxr.store,kwgavffl",
        "gjpop.site,kwintravetoer.cyou,kxgadtlettueg.website,labadena.com,labisexecute.com,ladbrokesaffiliates.com.au,l",
        "adeykyxsaosi.site,ladgritperformed.com,ladhlbetxnjlm.space,ladiesmatchesfinder.com,ladsabs.com,ladsans.com,lad",
        "secz.com,ladsips.com,ladsipz.com,ladskiz.com,ladysabryna-xxiqlkt.work,lalapush.com,lampshadescreen.com,landsca",
        "peredressave.com,lanxtkacpucpc.site,laptopprivacyado.com,lavatorydownybasket.com,lavatoryhitschoolmaster.com,l",
        "avender64369.com,lavenderzenith.com,lavishboot.com,lavnkios.in,layer-ad.org,layingframingcomrade.com,lblscpmfx",
        "uzqq.space,lbyarvladuyzy.space,lcpavtrwvavnq.website,ldqkyedvfepop.online,leadadvert.info,leadfamly.com,leadga",
        "inz.com,leadimmensely.com,leading-back.com,leadmediapartners.com,leadnote.me,leadsecnow.com,leadsleap.net,lead",
        "zu.com,leaveundo.com,leavingaileen.com,leavingneedyengaged.com,leithstaving.cfd,lemonadds.com,leonbetvouum.com",
        ",leopardfavorite.com,leplvcbadrmgb.space,lfavcwgydohba.store,lfstmedia.com,lgsmartad.com,lhkmedia.in,lhvavsdsn",
        "hxgz.website,liadm.com,libertystmedia.com,lifeporn.net,lifepromo.biz,lightmeadowwalk.com,likeads.com,likelihoo",
        "dcheerleaderdefender.com,limetreeloadherself.com,linkadvdirect.com,linkonclick.com,linuxtracker.org,litavvcc.i",
        "n,literallycircumscribetome.com,litterarenadisembroildisembroil.com,liveadexchanger.com,liveadoptimizer.com,li",
        "vecam.com,livepromotools.com,livesexbar.com,content.livesportmedia.eu,liveuniversenetwork.com,livexxx.me,livyn",
        "cxvleiad.website,lkadhbifkzvtt.online,lkqagavhhaqrp.space,llqmbetbgjhyt.website,lmavfuplmvhbq.space,lmueckvzoz",
        "qav.website,load-res-static.lol,load-static-res.xyz,loadedbummer.com,loadercdn.com,loadingscripts.com,loadtime",
        ".org,lobefintinklecleaved.cyou,loboclick.com,localedgemedia.com,locksadvancedrelease.com,lodgeastronautadore.c",
        "om,logsaddiction.com,lokiporn.com,loppetickierbavoso.cyou,lotongmamonadowses.qpon,lotritereavows.cfd,lotteryaf",
        "filiates.com,loupesstavedtriene.cyou,love-banner.com,lovecam.com.br,loveflirt-haven.com,lpmediastorage.com,lrv",
        "pquoavttir.site,lscsexsnjacwr.site,ltnavwfpsffpi.space,lucidmedia.com,luckyads.pro,luckyforbet.com,luggedzabet",
        "a.com,lumbersavians.cyou,lunacyumpireunleave.cfd,lunatictoxicambiguity.com,lunlyqvavjkfc.website,luxadv.com,lu",
        "xupadva.com,lwadm.com,lwgadm.com,lwuntajpwadku.online,lxadqdidnsnzd.online,lyconery-readset.com,lzudmwytadqrg.",
        "site,m2track.co,mad-consist.com,madadsmedia.com,madamconducted.com,madcheddar.net,madcpms.com,maddenwiped.com,",
        "madeupice.com,madeupregular.pro,madeupteamspupil.com,madeupvigourpoll.com,madmanbiological.com,madqwcbhobeca.s",
        "pace,madratesforall.com,madrogueindulge.com,madserving.com,madslimz.com,madsone.com,madspmz.com,madurird.com,m",
        "afroad.com,magicads.nl,magnetisemedia.com,maideneyeshadow.com,mainadcenter.com,mainadv.com,majorads.site,malef",
        "icscamper.qpon,malisonrepope.com,mangadex.org,mangadistrict.com,mangarawad.biz,mangoads.net,manipulativeslaves",
        ".com,manorflounderheady.com,mantisadnetwork.com,manureads.com,mappilaaverrer.com,marimedia.com,marinadelifesty",
        "le.com,marinadeworriesdurable.com,marketjavgg124.fun,markswebcams.com,marmaladestrikingcolourless.com,marrergr",
        "aves.com,marsads.com,martpleadescended.com,masqueradeegoismcurtain.com,masqueradejournalism.com,masqueradepath",
        "eticburden.com,mathads.com,mavq.net,mavrtracktor.com,myavlive.com,javhd.com,taboola.net,maxiadv.com,maxonclick",
        ".com,maxvaluead.com,mbidadm.com,mbs",
        "spads.com,mcbadljmbhdni.online,mcepadnkovcy.in,mdroadmmbxrlj.space,me4track.com,meadow-assets.click,meadow-sta",
        "tic.xyz,media-412.com,media-amazon.com,media-click.ru,media-general.com,media-sapiens.com,media.net,media6degr",
        "ees.com,travel.mediaalpha.com,mediacpm.pl,mediad2.jp,mediaf.media,mediaffiliation.com,mediaforce.com,mediaforg",
        "e.com,mediafuse.com,mediahell.world,ad.mediamixer.co.kr,mediapalmtree.com,mediaplex.com,mediasama.com,mediatar",
        "get.com,affiliate.mediatemple.net,mediative.ca,mediative.com,mediatradecraft.com,mediatrias.com,mediaupdate.co",
        ".za,mediavine.com,mediaxchange.co,medleyads.com,medyanetads.com,meetradar.com,meetsexygirls.org,megaad.nz,mega",
        "deliveryn.com,megaffiliates.com,mepuisgsxadha.site,mercenaryslaveryplays.com,mergedlava.com,messyadvance.com,m",
        "etavertising.com,mfadsrvr.com,mfeibqadbbzaz.site,mfyavsmiha.com,mgladthereisso.com,mharavczumra.in,microad.jp,",
        "microad.net,microadinc.com,midas-network.com,midnighttraditionally.com,midpopedge.com,migrationoctavian.com,mi",
        "hmadovjkpi.in,mileporn.com,millennialmedia.com,mimosaavior.top,minklemonade.com,minutemedia-prebid.com,minutem",
        "ediaservices.com,miraclethisaddicted.com,mixadvert.com,mk-ads.com,mkadujfywhxis.website,mkatakavcaxm.in,mktbqk",
        "zdzadrg.site,mladedda.net,mlnadvertising.com,mmadsgadget.com,mmdcokadaklfg.website,mnetads.com,mng-ads.com,moa",
        "tads.com,mobileoffers-dld-download.com,mobiletracking.ru,mobipromote.com,mochicadermis.cyou,modelsgonebad.com,",
        "modulepush.com,mojoaffiliates.com,delivery.momentummedia.com.au,monadplug.com,monetixads.com,monthsexpressive.",
        "com,moonads.net,moonrocketaffiliates.com,mootermedia.com,mortypush.com,motaflavine.com,motherlyglad.com,mousta",
        "cheoverloadwar.com,movad.de,movad.net,movcpm.com,moviead55.ru,moviemediahub.com,mpanythathaveresultet.info,mpo",
        "cadpbnevwa.site,mpsuadv.ru,mqdownload.com,mqqhfyfavftyk.com,mrgrekeroad.com,mrporngeek.com,msads.net,msgpbwbfr",
        "adny.website,mtdutavlkpzzz.site,mtwataveihajz.space,muggurscamden.click,multiwall-ads.shop,muniadazzled.qpon,m",
        "vmrcygtoadgz.online,mxpopad.com,my-promo7.com,myadcash.com,myadultimpressions.com,myaffiliates.com,myaudioads.",
        "com,mybestcpm.com,mybetterdatings.com,mybrowseraddon.com,mycasinoaccounts.com,mydatingstheladys-club.com,mydat",
        "ingswomanonlines.com,mydatinguniverse.com,myeasetrack.com,myemailtracking.com,mypopads.com,myprecisionads.com,",
        "mysticaladoptionocean.com,mythad.com,mywebclick.net,mywovcjadrtcb.online,mzafanowhdcpc.space,nababroadbirch.co",
        "m,nads.io,nadwkwzfjnxzw.site,naiadexports.com,nailadversary.com,naivewidespreadbody.com,nameads.com,nanoadexch",
        "ange.com,narrowveneeringsavoury.com,nasbhavuovwzi.space,nasssmedia.com,nativclick.com,native-adserver.com,nati",
        "veadmatch.com,nativeads.com,nativeadsfeed.com,navaidaosmic.top,navajospoule.com,navalrememberedcarve.com,navie",
        "mytotgbg.online,navigatingnautical.xyz,navwmaakbo.com,navxhefspincz.space,navyhalfclinical.com,navyrecentuproo",
        "t.com,navyrecognition.com,navzkokpufm.in,nawpush.com,naxadrug.com,nbadgnaqqqrxx.website,nbdysfxadsfji.website,",
        "ndfhqtezbkavl.online,ndhadbeensoa.org,ndqpopziznuuq.space,neads.delivery,neatmadeiraairborne.com,necessarilymo",
        "squitoheadphones.com,neglectsquad.com,neladyhe.com,neptuntrack.com,netcpms.com,ad.netmedia.hu,netsolads.com,ne",
        "tworkad.net,networkhubcontrol.com,networkmanag.com,neudesicmediagroup.com,newjulads.com,newmayads.com,newoctad",
        "s.com,newormedia.com,newosnotadprx.space,news-headlines.co,newsadsppush.com,newsatads.com,newscadence.com,news",
        "maxfeednetwork.com,newsunads.com,newtab-media.com,newthuads.com,newtueads.com,nextclick.pl,nextmillmedia.com,n",
        "exxxt.biz,ngadverts.com,nglmedia.com,ngunmeumeklav.online,ngvyktsuuyadu.online,nhatsadwafljs.site,nhbavbqogc.c",
        "om,nhiaoadcolahl.website,nhzylwcpmcchb.space,nikkiexxxads.com,nkyavipvkfxgo.online,noaaduliugvul.online,nobble",
        "spush.cyou,nomadsbrand.com,nomadsfit.com,noncommittalsupposedlybroadcast.com,nonsenseaggravation.com,noosebang",
        "had.com,ad.norfolkbroads.com,northdownload.com,notifpushnext.net,novadune.com,novemberadventures.name,novibet.",
        "partners,nowfavourable.com,npcad.com,nrowumdcamr.in,nsfwadds.com,nsmartad.com,ntepadkozezji.online,ntkgkyalavl",
        "cs.space,ntvpwpush.com,nutentertainintermediate.com,nutterguava.cyou,nvfigpopnczvp.online,nwnxyivttoaad.site,n",
        "xxxpmyejmudz.space,nythingamglad.com,nzme-ads.co.nz,nznoxxx.com,nzwecadkryhup.site,oagbadcuwzruq.site,oavgofyx",
        "wyryj.online,oavqowdsenguy.online,oavsgdmtbealk.website,oavyctdvbrlpz.space,obliquescallionexcavator.com,oboxa",
        "ds.com,obsoletepaddlevehicular.com,obstinacysexist.com,ocoopdcpmqxpy.site,octopuspop.com,odnwadzre.in,oeubadry",
        "zvwyk.space,ofbdaktxxxldn.space,offergate-games-download1.com,offerstrack.net,ogavjmydvhvqe.com,oglalavoodoo.w",
        "orld,ohlladamnak.in,oilcampshift.qpon,oirdwcadrzrqj.online,oivpkegadjuqc.site,oizfzrjavugyq.space,ojtuqqiohqad",
        "x.online,ojxtxmaivsavq.site,okadgpkptxakv.website,okrqmavp.com,oktavvavg.in,olayomad.com,oldgamesdownload.com,",
        "omegaadblock.net,omegadblocker.com,omni-ads.com,omtrdc.net,onad.eu,onclckpop.com,onclickads.net,onclickalgo.co",
        "m,onclickclear.com,onclickgenius.com,onclickmax.com,onclickmega.com,onclickperformance.com,onclickprediction.c",
        "om,onclickpredictiv.com,onclickpulse.com,onclicksuper.com,onclicktop.com,onhercam.com,online-adnetwork.com,onl",
        "ineporno.fun,onlinepromogift.com,onlinepromousa.com,onlyalad.net,onnetwork.tv,onsetblouselampshade.com,onxgala",
        "drj.in,ooadrhsqiofhv.space,ooozxxadrsnpo.space,oouutjpavsxfv.site,openadserving.com,openrtb-banner.com,openx.n",
        "et,oplmbxdyndadi.website,opptmzpops.com,opsqbrqhqcamb.online,optad360.io,optad360.net,optiads.org,optidownload",
        "er.com,oqmiadfkmlcwz.website,orangeads.fr,orangeclickmedia.com,orfrsexlxozvc.site,origintube.com,orqlzuoqgad.c",
        "om,osahsadctgzfa.site,osamadada.com,oscineabettal.cfd,oshacampelis.com,osiaffiliate.com,ospreymedialp.com,otaa",
        "vlxnmqwyi.online,otoadom.com,ottadvisors.com,ottavvrdokror.website,ouiiadyzaieqx.space,ourtecads.com,outbrain.",
        "com,outrageoussquad.com,outrightphiladelphia.com,outstandingfrailabroad.com,overloadenjoy.com,overnightabroadc",
        "raftsman.com,ovgadhtcyvak.in,ovpniyavjvob.com,oxado.com,oxtracking.com,oxzmasxuadysh.space,ozadzoddxxxqs.onlin",
        "e,ozonemedia.com,p-advg.com,packlenseavesdrop.com,paddleweekendnudge.com,padgntohmxigt.site,padgzdbyelrca.onli",
        "ne,padinventoryvile.com,padsabs.com,padsans.com,padsatz.com,padsims.com,padsimz.com,padskis.com,padslims.com,p",
        "adspms.com,pakbanners.com,pantrycornyunload.com,papayads.net,paraderascaldefinitely.com,get.paradise8.com,para",
        "dizeconstruction.com,paradocs.ru,parlouroutlayfavor.com,partner-ads.com,partycasino.com,pas-rahav.com,patesiho",
        "bbet.com,patwyavweuxzx.space,paulgravitynumeral.com,pavagedisawa.cfd,paviliongiddy.com,paviortummels.com,pavlj",
        "bnheqajx.space,pavramzdvprsi.online,paxmedia.net,pay-click.ru,syndicate.payloadz.com,pboadsgyalldd.site,pc-ads",
        ".com,pcpcg47ycvwxzyuq8fkwu.cfd,pcyqadvwrqsmc.online,peacefulmeadowwalk.com,peadeplete.com,peafzfaghradr.com,pe",
        "akclick.com,peavyegeria.cyou,pebadipetto.cfd,pebblemedia.be,pedxbqnadnebr.space,peltishpushful.com,pennynetwor",
        "k.com,pepperjamnetwork.com,perfecttoolmedia.com,performanceadexchange.com,performanceonclick.com,performancetr",
        "ustednetwork.com,perimeteravertendless.com,perimeterravenousdelusional.com,perkcanada.com,perkyabroad.pro,peuk",
        "asrsihavele.org,pgammedia.com,pgmediaserve.com,pgzmbkdavgilh.online,phmtcfsfjtcpm.space,phrfushpadbco.website,",
        "phuakravmo.in,pilotstracking.com,pip-pip-pop.com,pipaffiliates.com,pitdjtfxcamyx.site,pityneedsdads.com,pixell",
        "itomedia.com,pjyibsavpisod.space,plajwaduivmqg.space,ads.planetwin365affiliate.com,playrainbet.com,pleasedmad.",
        "com,pleasetrack.com,plenomedia.com,pllsadrp.net,plowmenepoptic.com,ployimmediately.com,plucheavennel.com,plung",
        "eflavour.com,pnspihrxaduyk.site,poavoabe.net,poetizesuaver.cfd,pointclicktrack.com,polishleadennineteen.com,po",
        "lisnetwork.io,polluxnetwork.com,polyad.net,poorlyadjustvisual.com,pop5sjhspear.com,popads.media,popads.net,pop",
        "ander.com,popblockergold.com,popblockergold.info,popbounty.com,popbutler.com,popcash.net,popcornvod.com,popcpm",
        ".com,popdemission.com,popedomwresterfingian.qpon,poperblocker.com,popexhale.com,popgoldblocker.info,pophandler",
        ".net,popiemarsala.cfd,popinacelektrameered.cyou,popjanuary.shop,poplardealtcarrying.com,poplartenth.com,popman",
        "sion.com,popmog.com,popmonetizer.com,popmonetizer.net,popmyads.com,poppastabour.com,popped.biz,poppyrimpace.co",
        "m,poppysol.com,poprtb.com,popsads.net,popular-tea.com,popularslant.com,populationeverydaygale.com,populumframm",
        "it.com,popunder.bid,popunderjs.com,popunderstar.com,popunderz.com,popupblockergold.com,popupblockermax.app,pop",
        "upclick.ru,popupdomination.com,popupgoldblocker.net,popupsblocker.org,popviking.com,popxperts.com,popxyz.com,p",
        "orchadvertise.com,public.porn.fr,porn99.net,pornattitude.com,pornconversions.com,porndroids.com,pornearn.com,p",
        "ornglee.com,porngray.com,pornhb.me,pornkings.com,pornleep.com,pornoegg.com,pornoheat.com,porntez.com,porntrack",
        ".com,porntry.com,postaffiliatepro.com,powerad.ai,poweradblocker.com,powferads.com,ppuqlcyadikqe.website,precio",
        "usadequate.com,precisionclick.com,preconyklavernbombax.cfd,predestinationicebergpredicament.com,predictivadnet",
        "work.com,predictivadvertising.com,predominantleadingsprout.com,prefixbesidesbetray.com,premiumads.net,presscll",
        "ad.com,presselhavedartoic.cfd,serve.prestigecasino.com,pretrackings.com,prettyroad.biz,preventtributebroad.com",
        ",prickly-tradition.com,pridehickintimidating.com,primaryads.com,prmtracking.com,pro-adblocker.com,pro-advert.d",
        "e,proadscdn.com,processedlizardadjoining.com,producedpigsforehead.com,profitablecpmgate.com,profitablecpmrate.",
        "com,profitablecpmratenetwork.com,profitabledisplaynetwork.com,profitablegatecpm.com,profitableratecpmnetwork.c",
        "om,profitabletrustednetwork.com,programmesheadstoneconsult.com,promo-bc.com,promo-reklama.ru,promo4partners.co",
        "m,promobenef.com,promocionesweb.com,promokrot.com,promoteconditionerkeyboard.com,promotools.biz,promowebstar.c",
        "om,propadsviews.com,propeller-tracking.com,propellerads.com,propellerads.tech,propellerclick.com,propellerpops",
        ".com,propositionvowelladen.com,proprietordauntaddition.com,prospershave.com,protectioncleave.com,proudradish.c",
        "om,prplad.com,prplads.com,prpops.com,prtrackings.com,prwave.info,delivery.pryzmads.com,pseavibrsijgx.site,psja",
        "dixqzliqg.online,psxzadkhsaevp.space,ptwebcams.com,pubadx.one,pubfuture-ad.com,pubjzoxav.com,publicidad.net,pu",
        "blpush.com,pubmatic.com,puffnetwork.com,puinnjsexnlbo.space,pulpyads.com,pulseadnetwork.com,pulseonclick.com,p",
        "umavobis.cyou,pumpbead.com,punctuationbandycontradict.com,pureadexchange.com,purpleads.io,push-notifications.t",
        "op,push-sdk.com,push-sdk.net,push-sense.com,push.house,push1000.com,push1000.top,push1001.com,push1005.com,pus",
        "habl.com,pushadvert.bid,pushaffiliate.net,pushatomic.com,pushbizapi.com,pushcampaign.club,pushcentric.com,push",
        "clk.com,pushdom.co,pushdomains.biz,pushelp.pro,pushflow.net,pushflow.org,pushimg.com,pushingtiling.com,pushinp",
        "age.com,pushking.net,pushlapush.com,pushmaster-in.xyz,pushmenews.com,pushmine.com,pushmobilenews.com,pushnami.",
        "com,pushno.com,pushnotice.xyz,pushpong.net,pushprofit.net,pushrase.com,pushserve.xyz,pushtorm.net,pushub.net,p",
        "ushwelcome.com,pushy.ai,pushyimmaculateinestimable.com,pvdnugjwyrkad.website,pvuznrtadztxu.space,pxlcrykadtsby",
        ".site,pydsexwwnwiuj.space,pzmbetafgealw.online,q1media.com,qaeadnlcctjvh.online,qbiavgzkhyqji.space,qbkofavetn",
        "rgr.site,qdemrnocqeadj.site,qetsjadxfjtzq.online,qgxbluhsgad.com,qhbetzsrzzslg.site,qhngmav.com,qjwmihzmadpsm.",
        "space,qkosavpevkjzc.site,qoclick.com,qoqqgkzavy.com,qpadmalav.in,qpnicavmjtytk.site,qpnippagdkadi.online,qsgjc",
        "qiqhaiad.online,qtnobmxbgavob.space,quackgraduation.com,quadrinhoseroticos.net,qualiclicks.com,qualitydating.t",
        "op,quantumadblocker.com,quantumads.com,quickads.net,quickloadbinpack.click,qunskbadgzcdx.site,quwtzyadstt.com,",
        "qwxolavxykodb.site,qxdownload.com,qxgloyadavqvf.space,qxpxrbettkskb.space,qyeavpkdevzzc.site,qyexjolwpv6wvgbet",
        "5wp.cfd,rabbetget.cfd,racebets.com,radarconsultation.com,radcffbpaqwyr.space,radiancelongitude.com,radiancerel",
        "aysacred.com,radiancethedevice.com,radiantack.com,radiantmedia.net,radiantspacecraftbell.com,radiantvalereliev",
        "e.com,radiodarn.com,players.radioonlinehd.net,radioreference.com,radiusfellowship.com,radiusmarketing.com,ragf",
        "ishcleptavgases.cfd,raggedtwinheadmaster.com,rakutenadvertising.io,ramppopulateresponse.com,rapidadexchange.co",
        "m,ratedeaddisk.com,rationalizeinadequatecomedian.com,rationalizeoverwhelmendeavour.com,raveigryeggfj.website,r",
        "avenfarm.tech,ravenousamuse.com,ravktufmpgula.site,ravm.tv,rbpksavddouil.store,rcamagqknhmx.com,rcygxjvmjadds.",
        "site,rdrbunaadhpyn.site,trendads.reactivebetting.com,readiong.net,readme.ru,readpeak.com,readserv.com,readycel",
        "ebrationleaf.com,realcfadsblog.com,realclick.co.kr,realxavounow.com,reasonable-bet.com,recamnjggepku.site,rece",
        "iptcadenceresurrection.com,recipeaddingavenue.com,recipientpopulationregret.com,reclaimvanillademure.com,recor",
        "dedheavinessexperience.com,rectadesc.cfd,recyclehorridleading.com,redads.com,rediads.com,redirect-ads.com,redp",
        "ineapplemedia.com,reedsoutpop.com,refbanners.com,refbanners.website,referenceswarmerbread.com,regionads.ru,reg",
        "ionalavouchcreeping.com,regularseatradio.com,reliablebanners.com,rememberineffectiveadvisedly.com,remetalthecl",
        "adayment.cfd,rencontreadultere.club,rentfavourablecashmere.com,resacaduende.com,resentlocallycamomile.com,rese",
        "ntmentsadflew.com,resteddiabetepocket.com,restorepushed.com,retaingravely.com,revealingplacingpopped.com,reven",
        "uecpmgate.com,revenuecpmnetwork.com,revenuenetwork.com,revenuenetworkcpm.com,revillusiveheavily.com,revimedia.",
        "com,revive-adserver.net,revopush.com,revupads.com,rewardsaffiliates.com,rexadvert.xyz,rexpush.club,rhinoaffili",
        "ates.com,rhombusads.com,rhubarbambassadorweep.com,richads.com,richwebmedia.com,rideradjective.com,ridgepilotav",
        "alanche.com,risingshadewhite.com,rivinadinomic.qpon,rmqgscbitoadp.site,rmyhibtadohj.com,roadwaspfang.com,robeh",
        "eadlong.com,rocketmedia24.com,rockmostbet.com,rocoads.com,rodesquad.com,utility.rogersmedia.com,rokymedia.com,",
        "rollbackavenge.com,go.roobet.com,roobetaffiliates.com,rootzaffiliates.com,rotatingadult.com,roxyaffiliates.com",
        ",rpyztjadsbonh.store,rqerokcafoadv.space,rtb-media.me,rtbreachads.com,rteomxavwvnol.site,rubanners.com,rubicon",
        "project.com,rummyaffiliates.com,ryscxxxelrsdw.space,rytadlqujhwsz.site,rzedmincpjcam.website,s-adzone.com,saba",
        "vision.com,saczvfpaeadxv.space,sadbaguette.com,sadbasindinner.com,saduvqpcfykcj.online,sadvvowejqfet.site,safe",
        "linktracker.com,sagaciousexceptingrate.com,sagsajijqpavd.space,saladattic.com,salbraddrepilly.com,salvador24.c",
        "om,samsungads.com,sandracismaboveaverage.com,sandwichconscientiousroadside.com,saravanacyetic.qpon,satisfactor",
        "ybroadformidable.com,savageavowmidland.com,savamea.org,save-editor.com,saveit.us,saveterracehangnail.com,saveu",
        "nstable.com,savinesyohimbe.cfd,savinist.com,saviourcrimpycrimpyhem.com,savttuegxztst.site,ads.saymedia.com,sba",
        "ffiliates.com,sbsbetlinfevn.site,scamblefeedman.com,scamforgottenbyte.com,scammerfail.com,scammerrecorder.com,",
        "scarlet-clicks.info,scholarshipexplosivepopular.com,sciouspavlovpundum.qpon,scorchads.com,scowpoppanasals.com,",
        "scqcigoladk.com,sdk4push.com,sdomxqcaeuadm.site,sdtzadpayrgsc.space,seafoodclickwaited.com,seaofads.com,widget",
        ".searchschoolsnetwork.com,searingcavelet.rest,seatrackingdomain.com,secondhandbrave.pro,secretbehindporn.com,s",
        "ecthatlead.com,secureaddisplay.com,secureleadsforever.com,secureleadsrn.com,sedatingnews.com,selectad.com,semp",
        "erinshave.rest,sendwebpush.com,sensible-ads.com,sensitiveclick.com,seriolavangloe.com,servedby-buysellads.com,",
        "servedbyadbutler.com,servemeads.com,server4ads.com,setravieso.com,cloud.setupad.com,setupad.net,sewboldlyavow.",
        "com,sex-and-flirt.com,sex-chat.me,sexad.net,sexclic.com,sexcooldating.com,sexdatecash.com,sexemulator.com,sexf",
        "amilysim.net,sexfg.com,sexflirtbook.com,sexiba.com,ads.sexier.com,sexintheuk.com,sexlist.com,sexmoney.com,sexm",
        "otors.com,sexplaycam.com,sexsearch.com,sextadate.net,sextf.com,sextracker.com,sextubeweb.com,sexuhot.com,sexve",
        "rtise.com,sexy-ch.com,sf-ads.io,shadowybalance.com,shadysetting.pro,sharemedia.rs,shauladubhe.com,shaversoutju",
        "mphobnobs.cyou,shavesfoilermissus.cfd,shavingwitchcraft.com,shipmentdoorwaydecade.com,shoogloonetwork.com,shop",
        "monthtravel.com,short-wave.info,showcasead.com,showmeyouradsnow.com,shubadubadlskjfkf.com,siavtcwmgehxp.online",
        ",sibrdiarmuvav.site,sierrakonradreorganize.com,siftoctaveuntimed.qpon,signaturewoundedgraduation.com,silesiade",
        "uces.com,sillorangesladen.com,silverleafroad.com,simple-affiliate.com,sinadolcoralla.cfd,sincerelydiscreetcome",
        "dian.com,sindonpavis.cyou,singlesexdates.com,sizednavahoduncify.cyou,sjadkbbvcmdfd.website,sjobmfxcchbad.onlin",
        "e,sjzieadynfqtl.online,skeetads.com,skidwaverorigin.com,skipvideoads.com,skirlsravager.com,skyadsmart.com,skym",
        "edia.co.uk,slaveguna.cfd,slavesthy.com,slavingaint.com,slippersexamination.com,slthavjtoxjoi.site,smac-ad.com,",
        "smadex.com,smart1adserver.com,smartadserver.com,smartadtags.com,smartclick.net,smartyads.com,smashpops.com,smw",
        "adnuydogrh.space,snack-media.com,snaeyjnavvojo.online,snathsextends.com,snbets.com,sneakyadministration.com,sn",
        "ipersex.com,snlaavecjmpja.online,socalledpushedcollege.com,socialsex.biz,socialsex.com,socialsexnetwork.net,so",
        "finpushpile.com,softforestmeadow.com,softonicads.com,softpopads.com,soldierreproduceadmiration.com,solicitorva",
        "lvemade.com,solocpm.com,solutionsadultes.com,somehowluxuriousreader.com,sophiaaccoladewest.com,sorbetbungler.c",
        "om,sordidsicknessfaded.com,sousefulhead.com,soxnhocmadklc.site,spadeharassrefusal.com,spaderonium.com,spadsync",
        ".com,spanpromo-link.com,sparrowaboveaveragedefence.com,sparta-tracking.xyz,special-promotions.online,specificm",
        "edia.com,speechcleopatraadmiral.com,speedingdeadlyplays.com,speedycomediandecember.com,spokeoaffiliates.com,sp",
        "onsorinserttimeout.com,sponsorpay.com,sponsorshipprickly.com,ads.sportradar.com,sportradarserving.com,spotidow",
        "nloader.com,sppopups.com,spreadingsinew.com,spreadpreferencetelevision.com,sprintrade.com,spry-glad.pro,srvupa",
        "ds.com,srzwbetxwdkpt.online,sseadlhhrusrj.website,ssqcqaavrncxt.online,stackadapt.com,stagepopkek.com,staggere",
        "dravehospitality.com,star-advertising.com,star-clicks.com,star-theladyfinds.com,stargamesaffiliate.com,starmob",
        "media.com,startwebpromo.com,statcamp.net,statsforads.com,stavizokhbhe.in,steadyglobe.com,steadyhelmet.com,ster",
        "ilecontradiction.com,stickyadstv.com,stiffenshave.com,stinkyloadeddoctor.com,stop-adblocker.info,stopads-now.c",
        "om,stopadzblock.net,stopblockads.com,storader.com,storage-ad.com,store4porn.com,straightenedphiladelphiarequir",
        "e.com,stringroadway.com,stripsaver.com,studads.com,static.sunmedia.tv,sunshineadditions.com,superadexchange.co",
        "m,superonclick.com,superxxxfree.com,supposedlymadeup.com,supremeadblocker.com,surpavdggpjar.site,surplusaltarm",
        "adness.com,swak-adguard.pro,swarmpush.com,swatowbetokenganam.cfd,sweetmedia.org,swesomepop.com,swimmingnarcoti",
        "ctravel.com,swmlidloaetad.site,swwpush.com,sygvwadaxjesn.space,synsads.com,syrupimmediate.com,systemads.net,sy",
        "stemleadb.com,taadd.com,taboola.com,tacxemkinqtav.space,taddpxmmooi.com,tadodpfikom.in,tafdiywfnavss.site,tahr",
        "qfbavxmxf.site,takeads.com,tanagerpoppel.rest,tantoporno.com,tapingferocitymadeira.com,tapjoyads.com,taroads.c",
        "om,taversroomthy.com,taversserang.cyou,tavgvouyakozy.website,tavlomikyionr.website,tavryuhcshdsr.website,tcpch",
        "arms.com,widgets.teads-xo.com,teads.tv,teadumiccdoct.website,technoratimedia.com,technoshadows.com,techporn.ph",
        ",tectrixsnavvle.com,teensexgfs.com,tehseelaves.com,tejxthyxavhfb.site,teneralavarice.cfd,termagewaving.com,ter",
        "rapush.com,text-link-ads.com,tgtmedia.com,the-adult-company.com,the-binary-trader.biz,theadgateway.com,theadsp",
        "arks.com,thebetterdealz.com,thecoreadv.com,thelotter-affiliates.com,themselvespresentationfavourable.com,thepl",
        "ayadvisor.com,thesisadornpathetic.com,thesocialsexnetwork.com,thingsmadenavy.com,third-tracking.com,thorpeslav",
        ".com,thoughtleadr.com,thrad.ai,thrads.ai,threadpassivetrespass.com,cards.thriftytraveler.com,thtrsihwdznav.sit",
        "e,thunderhead.com,tiatmuadwuhwy.online,tidycamel.com,tihmjppaavrmz.site,tiladlolbtu.in,tiltgardenheadlight.com",
        ",tinyadz.com,titanads1.com,titanads2.com,titanads3.com,titanads4.com,tjcfeyegncavs.online,tjesbxadovyot.site,t",
        "jiyavxmtihln.space,tkpopd.cfd,tkpopp.com,tlrzavbrosrsv.space,tlucfqhtavxyx.space,tlvmedia.com,tnnfecqadqzck.on",
        "line,toboads.com,toibjavyncxnc.site,tokelaunavet.cyou,tokenads.com,tomladvert.com,tomorrowlemonade.com,tonemed",
        "ia.com,tonicheaviness.com,topadsservices.com,topadvert.ru,topbetfast.com,topclickguru.com,topcpmcreativeformat",
        ".com,topdealad.com,topdisplaynetwork.com,topprofitablecpm.com,toprevenuecpmnetwork.com,topsexcams.club,topsexm",
        "ovs.com,toptopleads.com,toroadvertising.com,tossoffads.com,totaladblock.com,totaladperformance.com,track.total",
        "av.com,totymanglave.com,tpdads.com,tpmedia-reactads.com,tpopfgvlqytlm.online,tprfavksbqzmr.online,tqqavzfshkds",
        "h.website,track-campaing.club,track-victoriadates.com,track4ref.com,trackad.cz,trackcherry.com,trackcitg.com,t",
        "rackclicks00.com,tracker-2.com,trackerflw.com,trackerrr.com,tracki.click,tracking-aws-5.com,tracking-zy.com,tr",
        "ackingmembers.com,trackingtraffo.com,trackmundo.com,tracks20.com,tracksfaster.com,trackspeeder.com,trackstrack",
        "er.com,tracktds.com,tracktilldeath.club,trackuity.com,trackvoluum.com,trackwilltrk.com,trackzd.com,tradbypass.",
        "com,tradeadexchange.com,tradedoubler.com,tradeexpert.net,tradehouse.media,cts.tradepub.com,ad.tradertimerz.med",
        "ia,rotator.tradetracker.net,static.tradetracker.net,ti.tradetracker.net,traditionalboycottflung.com,traditiona",
        "lmusic.co.uk,traditionblindness.com,tradplusad.com,traffic-media.co.uk,trafficad-biz.com,trafficadbar.com,traf",
        "ficmediaserver.com,trailerheavendirectness.com,travelandtourworld.com,ads.travelaudience.com,travellingcrushsl",
        "it.com,travellingpresidentding.com,travelscream.com,travelsplayboy.com,traveltop.org,traverseseven.com,travidi",
        "a.com,objects.tremormedia.com,trimreaddrunken.com,tripcarriagewaving.com,tripsthorpelemonade.com,triumphantthi",
        "ngsreading.com,tronads.io,trustedcpmrevenue.com,trustphiladelphiacompelling.com,ts-tracker.com,tsadcebakufrd.s",
        "ite,tspops.com,tsuccwavchpvh.website,tsztqlwravxkl.site,ttfwotjetavmk.website,ttzmedia.com,sexemulator.tube-se",
        "xs.com,tubeadnetwork.com,tubeadv.com,tubeadvertising.eu,tubecorp.com,tubecorporate.com,tubecup.net,tubeelite.c",
        "om,tubemov.com,tubeoffline.com,tubeultra.com,tubexazimebeze.com,turboadv.com,turnstileunavailablesite.com,tvew",
        "iifmavniu.website,twads.gg,tweakpersuadelowest.com,twinpinenetwork.com,twiselaveria.com,twistads.com,twittad.c",
        "om,txgtadnmmwwte.space,typhulaverging.cfd,uadllyad.com,uads.cc,uaeapcmjbmzad.space,uaqiwadxmsniz.online,uavnfd",
        "ezxzote.site,ubercpm.com,ubgvqakukavmm.space,ublockpop.com,ucaavjcweklhn.space,ucnwhhtaadaqp.site,udsqbadxjvza",
        "nh.com,ufauolqhhcpmd.space,ufidxaduyqqkq.site,ufirmirylfavb.online,ugadceetawiae.site,ugazuogyeeadt.online,uhu",
        "vadkubxjkv.website,uitopadxdy.com,uiuhawavotxsv.space,ukaadmlcfluko.site,ukcampsite.co.uk,ultimedia.com,umljfl",
        "gaddcdk.space,unavoidablestates.com,uncadyaewiajd.online,uncededtravoy.com,uncertainadministration.com,undercl",
        "ick.ru,undergroundportugueseheadache.com,unibet.co.uk,adserving.unibet.com,unidentifiedscammertravel.com,unive",
        "rsalads.com,universityroadsidecircumstantial.com,unripe-head.pro,unrulymedia.com,unsettledradiator.com,unshave",
        "paraphs.com,untimely-promotion.com,unwavedmalarky.cyou,unweavederiv.com,uoutube.com,upbeatmeadow.com,uploadclo",
        "ud.pro,uploaded.net,uprivaladserver.net,uptopopunder.com,upush.co,upymgrtnacpco.site,urdatingassistant.com,urz",
        "dxiiugisad.site,usavmhnwphcmm.online,userimmediate.com,usesponsorarrange.com,ussmtrack.com,ust-ad.com,usuxodfe",
        "favbm.space,utavbvaervidi.site,utm-campaign.com,utrocaadrboym.space,utteredadisappo.com,utubepwhml.com,uubvkad",
        "mkvnys.space,uuwjrmvavkgrs.site,uvvsyeadlyrgb.space,uwzwqadqkcjgw.site,uyriroadwtdwu.space,uywfpprhavyog.site,",
        "uzpuaveerqjei.site,v8eaezd.cc,vaguemad.com,valemedia.net,validclick.com,valuad.cloud,valuead.com,valueclick.cc",
        ",valueclick.com,valueclick.net,valueclickmedia.com,variabilityaviationmutiny.com,vatanclick.ir,vavuwetus.com,v",
        "azijiavfyebf.site,vcmedia.com,vdeztemladdeb.online,vdhvldghccavh.site,vdxsvladcihnm.online,venturead.com,verbs",
        "ponsor.com,verdecasino-offers.com,verdepromo.info,vertismedia.co.uk,vespymedia.com,vexilladuper.cyou,vhojdkvca",
        "davb.space,viadata.store,viads.com,viads.net,vid-adblocker.com,vidcpm.com,video-adblocker.com,videoadstech.org",
        ",videocampaign.co,videosprofitnetwork.com,viewablemedia.net,viiadaof.com,viibslav.com,vikablavflhe.com,villain",
        "ous-track.pro,vipads.live,vipavkacrfujf.online,viradisazo.qpon,viralmediatech.com,virtuedeadlock.com,visariome",
        "dia.com,viscidvareusebetitle.cfd,visiads.com,vjzlvloavqarr.space,vkgtrack.com,vkipfmadahrwh.site,vkoxgtewzadqi",
        ".site,vlogerads.com,vlwqyhgnslfad.space,vmpdmfacpctto.space,vnakjojlazcpm.online,voeqzuuvnwpad.website,voirpfh",
        "avircs.online,votepercussivepoplar.com,vowsavageskim.com,vpvlxuooad.com,vqkusfxadcdll.website,vradfvwfmwvaw.sp",
        "ace,vrgbaevvadiwn.site,vrizead.com,vrstnadgljwiy.space,vrtzads.com,vsavbpsnxdrgt.online,vsexshop.ru,vtdoadqxkv",
        ".com,vtube.to,vucxfzsavoxdd.online,vuevgiavjbplr.space,vuiebktuavkcc.online,vulkanbet.me,vulnerableimmigrateab",
        "oveaverage.com,vvautxavycmwh.space,vvladxqdlpihl.online,vwzusobugmrad.space,vxxgxicadjtia.space,vxyqwespdaadz.",
        "site,w00tmedia.net,wadecarbohydrate.com,waexhoxdqigad.space,wafmedia6.com,wagsad.com,wailedshave.com,walkerala",
        "crityfavorite.com,wangheebehav.com,wanlyavower.com,warilyclickframes.com,warmmeadowroad.com,washedadvance.com,",
        "washoffwaviercyanite.cfd,watchadsfree.com,watchcpm.com,bl.wavecdn.de,wavedsuspect.click,waveletiricize.cfd,wav",
        "ermiddayboundary.com,waviesdaywork.cyou,wavtcdqwbuhiw.space,waxapushlite.com,wayanatomyunavailable.com,wayfter",
        "theyhadgo.org,wbamedia.com,wcgbetyplakno.website,wclpvybetahei.site,wdahqumfpnmav.space,wdczlavbweeby.online,w",
        "dxuugjqeavzv.space,wearadmiration.com,weaveradrenaline.com,weaversprinkle.com,weaveworkingheaviness.com,web-ad",
        "blocker.com,web3ads.net,webads.co.nz,webads.nl,webadserver.net,webbed-leadership.com,webcampromo.com,webcampro",
        "motions.com,webcamtests.com,webclickengine.com,webclickmanager.com,webpushcloud.info,websitepromoserver.com,we",
        "btradehub.com,weekheadlong.com,weforads.com,wellmadesurvey.pro,wellworn-lead.com,wetrackgames.com,wfbcfadgivxq",
        "d.space,wfiutburadoho.online,wfnetwork.com,wgfqayocqadzp.space,whaleads.com,wheebsadree.com,wheelchairavoid.co",
        "m,wheelchairbewilderedwaver.com,whirlclick.com,whoadhoxtojg.com,whopping-click.com,whorledebbets.cyou,whwdxzad",
        "airoq.website,widespreadcomponent.com,wigetmedia.com,serve.williamhillcasino.com,windfallleavebrawl.com,winner",
        "adequateablebodied.com,winneradsmedia.com,wisjevyyjdjad.site,withdrawtrade.com,wktmzgeadgmje.com,wlkokwriavlw.",
        "com,wmmediacorp.com,wnt-s0me-push.net,wnvqeizwbpads.online,woffxxx.com,womxwsnxadxtl.space,wonderadblock.com,w",
        "ootmedia.net,workdeadlinededicate.com,worldsbestcams.com,worried-advantage.com,worthylighteravert.com,wowgwmez",
        "vkuav.site,wpadmngr.com,wpiadbxpy.in,wpnetwork.eu,wpush.org,wpushorg.com,wpushsdk.com,wravogram.cfd,wretchedad",
        "vantage.com,wsknwakvkeiad.site,wtg-ads.com,wtpiylrmavdfp.space,wtzqznypmadeo.store,wujtefbetb.com,wunsofiubpha",
        "d.space,wwads.cn,wwwadcntr.com,wwwpromoter.com,wzkqcamv.com,xad.com,xadcentral.com,xadpagwro.com,xadsmart.com,",
        "xapads.com,xavhiszxjspce.website,xavions.shop,cdn.xbcpcn.com,xbhcyadhm.com,xbhoylaadarbq.website,xcelsiusadser",
        "ver.com,xcpmfvlfcdltd.online,xcrrdxmdadebs.site,xglvldsblpkad.online,xgwhfyaavzpyp.space,xhamstercams.com,xjoa",
        "vfrckohwo.online,xjsgturadzcgo.online,xkavrcwjklaitf.com,xlovecam.com,xmayktavadugm.site,xmladserver.com,xmtra",
        "ding.com,xoaveubcbdpld.com,xogogowebcams.com,xrff-adguard.pro,xrqcamarbnhxg.website,xslbuoadsfsrf.space,xsqltd",
        "wuccamf.space,xtendmedia.com,xuytfncamofxt.site,xwkvojadxcnyd.space,xxbifrkzadx.com,sub.xxx-porn-tube.com,xxxb",
        "annerswap.com,xxxblackbook.com,xxxex.com,xxxiijmp.com,xxxijmp.com,xxxivjmp.com,xxxmatch.com,xxxoh.com,pihu.xxx",
        "pornhd.pro,xxxviiijmp.com,xxxviijmp.com,xxxvijmp.com,xxxvjmp.com,xxxwap.pro,xxxwebtraffic.com,xxxzbkhpjxzry.st",
        "ore,yadmarmizuogr.website,yads.tech,yadsunkzjtzlb.space,yavecqiztteba.site,yavli.com,yavsmataemray.online,yavu",
        "rxepklnzm.space,yazatadoolysups.cfd,ybcnevrcnyadv.site,ydjadyzuepuvf.site,ydwekhadydlnz.space,yekavcxlkbejc.on",
        "line,yetterslave.com,yeyswxtehnave.site,yieldads.com,yieldlove-ad-serving.net,yjjvzmruicyav.online,ykdqqskuzia",
        "dx.site,ykveifvdzadrl.online,yoads.net,yoc-adserver.com,yogadeprive.com,yopuademtfkwb.space,youhavequited.com,",
        "youlamedia.com,youradexchange.com,yourquickads.com,yowiespopian.com,yoxfjudadp.com,ypcjgbavpkray.site,ypztdrxa",
        "vedah.space,yqepkjcpcxnay.space,yqopmxeyoaveu.online,yrrnadvdbvdow.space,yuintbradshed.com,yukclick.me,yumenet",
        "works.com,yummyadvertiseexploded.com,yuppads.com,yuppyads.com,yuwseujcjavak.space,yvmads.com,ywiicadcuvilo.onl",
        "ine,yx-ads6.com,yxrlvfirqiave.website,yyecdiehcvadf.site,yyxnoegkqkavu.space,zadlclqnequke.site,zaimads.com,za",
        "nox-affiliate.de,zarpop.com,zavcmzahutmqo.site,zavirand.com,zavnnfijuylnu.site,zavunmknjlpwl.space,zavylwpyuij",
        "zb.website,zbkrmwrzftiav.site,zcbetcczfvylq.site,zcfpfbavrffxm.site,zeads.com,zealshaving.com,zebracave.com,au",
        "dioad.zenomedia.com,zerads.com,zesty-lead.pro,zetadeo.com,zeusadx.com,zextzccadpr.com,zfctrack.net,zgaxadxsycp",
        "pa.website,zgijtonvzgadk.online,zhyhadnrqzpcd.site,ziffdavis.com,zimoccaengrave.shop,zimvlqwrtadmi.space,zipcr",
        "ypticbroadsheet.com,zixxsovtavprk.online,zkvsavwzcbfaj.online,zkxweadue.com,zlavxbjuyekwo.site,zlzwhrhkavos.xy",
        "z,zotqhsyqbetkg.online,zplxavnqigfrp.site,zpuavdcswqnml.online,zpxsadurflhs.com,zrbezdaddiahk.space,zrdubeteja",
        "jen.website,zsfbadlhjmpow.site,zteeavqibjsgj.space,ztrack.online,zumidxxxwcjob.site,zunoptjciavj.in,zuzaghbkaj",
        "av.in,zvwjrwav.com,zvzpopazdasxh.website,zwkfzyjtadeuz.space,zxavziahazmyb.online,zyadpzcdswdre.com,zypenetwor",
        "k.com,eab.elbphzgw.cc,demjpgtf.zvpxyyql.cc,api2.jpfviwgkz.cc,xxycw341.com,vnhgr465.com,caow.us,583.cc,9521.com",
        ",2726.com,8319.com,9212.app,322.cc,384.tv,4477.tv,177.gg,5651.com,275.cc,391.cc,837.tv,1x4g6f2.com,aizhantj.co",
        "m,0cy5aps.com,ax8rylb.com,7xkpxuw.com,4gl3g.z.com,mehqk5u.com,smun7ro.com,67x8epk.com,kvkluj8.com,lw1su4n.com,",
        "hcxftcl.com,nf65hwr.com,3dzmgtc.com,dkepyys.com,hv7hpkk.com,tq.qwehkg.top,ta.dqgjla.top,tz.erghsasq.top,magsrv",
        ".com,forkedspare.com,trafficjunky.net,trafficjunky.com,toplineads.com,dzhjmp.com,mayzaent.com,greentrafsa.com,",
        "gasipedibexide.com,doppiocdn.com,strpst.com,xxxjmp.com,fozekikikiminu.com,snaptrckr.fun,es344.com,rallytrck.we",
        "bsite,storagexhd.com,erosaiapp.to,attacheatableoverlabor.com,ethnicexpressions.org,pemsrv.com,tsyndicate.com,t",
        "winrdengine.com,mnaspm.com,orbsrv.com,realsrv.com,whitetrafsa.com,marzaent.com,gggpppht.com,metricswpsh.com,cd",
        "n-fc.com,fh-wgt.com,bluetrafficstream.com,volumntime.com,sancdn.net,riverhit.com,nxt-psh.com,traffichunt.com,t",
        "rustberrie.com,lzrtrz.com,justservingfiles.net,rtbsuperhub.com,juneworewyjyna.com,alaphoid.com,biomanos.org,je",
        "nnydanny.com,bestcontentfood.top,medfoodsafety.com,show-sb.com,tapioni.com,starswalker.site,forscprts.com,nres",
        "ystems.com,zline0.com,zlink7.com,mulewosizeseha.com\".split(','));function __museAdHit(h){if(!h)return '';h=h.toLowerCase();if(__m",
        "useAdSet.has(h))return h;var i=h.indexOf('.');while(i>=0){h=h.slice(i+1);if(__museAdSet.has(h))return h;i=h.in",
        "dexOf('.');}return '';}var __musePageHit=__museAdHit(location.hostname);function isAdDomain(h){var m=__museAdH",
        "it(h);if(!m)return false;if(__musePageHit&&(m===__musePageHit||__musePageHit.slice(-(m.length+1))==='.'+m))ret",
        "urn false;return true;}function isAdUrl(u",
        "){try{var x=new URL(u,location.href);return !!x.hostname&&isAdDomain(x.hostname);}catch(e){return false;}}func",
        "tion isContent(el){if(!el||!el.querySelector)return false;if(el.querySelector('a[href*=\"/voddetail/\"],a[href*=",
        "\"/vodplay/\"],a[href*=\"/video/\"],a[href*=\"/player/\"],a[href*=\"/v5/\"]'))return true;if(el.querySelector('#go_btn",
        ",#time_badge,#read_zone'))return true;return false;}function foreign(u){try{var x=new URL(u,location.href);ret",
        "urn !!x.hostname&&x.hostname!==host;}catch(e){return false;}}function isRealSite(){var as=document.querySelectorAll(\'a[href]\');var n=0;for(var i=0;i<as.length;i++){var h=as[i].getAttribute(\'href\')||\'\';if(foreign(h))continue;var p=\'\';try{p=new URL(h,location.href).pathname;}catch(e){continue;}if(p.indexOf(\'/vodtype/\')===0||p.indexOf(\'/voddetail/\')===0||p.indexOf(\'/vodplay/\')===0){if(++n>=2)return true;}}return false;}function isPlaceholderHref(h){if(!h)return true;h",
        "=String(h).trim().toLowerCase();return h===''||h.charAt(0)==='#'||h.indexOf('javascript:')===0;}function inSam",
        "eHostLink(el){var a=el&&el.closest?el.closest('a'):null;return !!(a&&a.href&&!foreign(a.href));}function isOpa",
        "queImg(s){return s&&(s.indexOf('blob:')===0||s.indexOf('data:')===0);}function txt(el){return (el.innerText||'",
        "').replace(/\\s+/g,'');}function ageIdc(el){return ((el.id||'')+' '+((el.className&&el.className.baseVal!==unde",
        "fined)?el.className.baseVal:(el.className||''))).toLowerCase();}function isAgeGate(el){if(!el)return false;if(",
        "/agedisclaimer|age[-_]?verif|age[-_]?verification|age[-_]?gate|age[-_]?check|over18|under18|age[-_]?confirm/.t",
        "est(ageIdc(el)))return true;var t=(el.innerText||'');if(/这是个成人网站|我年满\\s*18\\s*岁|i\\s*am\\s*18|i'm\\s*18|verify your",
        " age|age verification/i.test(t))return true;if(t.length<=120&&t.indexOf('18')>=0&&/(成人|年满|\\bage\\b|adult|over 1",
        "8|under 18)/i.test(t))return true;return false;}\nfunction isChallenge(el){if(!el)return false;try{var __ct=(do",
        "cument.title||'').toLowerCase();if(__ct.indexOf('请稍候')>=0||__ct.indexOf('just a moment')>=0)return true;}catch",
        "(e){}if(el.tagName==='IFRAME'){var s0=el.src||(el.getAttribute?el.getAttribute('src'):'')||'';if(s0&&(s0.index",
        "Of('cloudflare')>=0||s0.indexOf('hcaptcha')>=0||s0.indexOf('recaptcha')>=0))return true;return false;}if(!el.q",
        "uerySelectorAll)return false;var frs=el.querySelectorAll('iframe');for(var i=0;i<frs.length;i++){var f=frs[i].",
        "src||(frs[i].getAttribute?frs[i].getAttribute('src'):'')||'';if(f&&(f.indexOf('cloudflare')>=0||f.indexOf('hca",
        "ptcha')>=0||f.indexOf('recaptcha')>=0))return true;}try{var __vs='cap-widget,[class*=captcha],[id*=captcha],[class*=turnstile],[class*=geetest],[data-cap-api-endpoint]';if(el.matches&&el.matches(__vs)){try{var __er=el.getBoundingClientRect();var __ec=getComputedStyle(el);if(__er.width>40&&__er.height>20&&__ec.display!=='none'&&__ec.visibility!=='hidden'&&parseFloat(__ec.opacity||'1')>0)return true;}catch(e){}}if(el.querySelector){var __vw=el.querySelectorAll(__vs);for(var __vi=0;__vi<__vw.length&&__vi<10;__vi++){try{var __vr=__vw[__vi].getBoundingClientRect();var __vc=getComputedStyle(__vw[__vi]);if(__vr.width>40&&__vr.height>20&&__vr.bottom>0&&__vr.right>0&&__vr.top<innerHeight&&__vr.left<innerWidth&&__vc.display!=='none'&&__vc.visibility!=='hidden'&&parseFloat(__vc.opacity||'1')>0)return true;}catch(e){}}var __vd=el.querySelectorAll('[role=dialog],[aria-modal=true]');for(var __vj=0;__vj<__vd.length&&__vj<10;__vj++){try{var __dc=getComputedStyle(__vd[__vj]);var __dr=__vd[__vj].getBoundingClientRect();if(__dc.display==='none'||__dc.visibility==='hidden'||parseFloat(__dc.opacity||'1')===0||__dr.width<=40||__dr.height<=40)continue;}catch(e){}if(/人机验证|完成验证|播放验证|滑动验证|安全验证|verify you are human|human verification/i.test((__vd[__vj].textContent||'').slice(0,600)))return true;}}if(el.getAttribute&&(el.getAttribute('role')==='dialog'||el.getAttribute('aria-modal')==='true')&&/人机验证|完成验证|播放验证|滑动验证|安全验证|verify you are human|human verification/i.test((el.textContent||'').slice(0,600)))return true;}catch(e){}return false;}function inAgeGate(el){if(!el)return false;var __an=Date.now();if(el.__museAGt&&__an-el.__museAGt<1500)return el.__museAGv;var __av=__museInAgeGate0(el);try{el.__museAGt=__an;el.__museAGv=__av;}catch(e){}return __av;}function __museInAgeGate0(el){if(!el)return false;i",
        "f(isAgeGate(el))return true;var n=el.parentElement,p=0;while(n&&p<6){if(/agedisclaimer|age[-_]?verif|age[-_]?v",
        "erification|age[-_]?gate|age[-_]?check|over18|under18|age[-_]?confirm/.test(ageIdc(n)))return true;n=n.parentE",
        // main v2026-12-03b（垫条修复）：kill() 遇到页顶在流占位容器（P 站 .bottomNav，padding-top:60px 给绝对定位头部让位）只清空子元素、保留容器——1.10.23 只拦了 collapseCard，实际删它的是 killPaidLinks（付费 tab 外链 → paidBox 上溯到 .bottomNav）。删了它内容上移 60px，置顶标签条 sticky top:58px 就压住播放器上部。
        "lement;p++;}return false;}function __museSpacer(el){try{if(!el||el.nodeType!==1||el===document.body||el===document.documentElement)return false;var cs=getComputedStyle(el);if(cs.position!=='static'&&cs.position!=='relative')return false;if((parseFloat(cs.paddingTop)||0)<24)return false;if(el.querySelector('video,iframe'))return false;var r=el.getBoundingClientRect();return r.top+(window.scrollY||0)<8&&r.width>=window.innerWidth*0.9;}catch(e){return false;}}function __museEmptySpacer(el){try{while(el.firstChild)el.removeChild(el.firstChild);el.setAttribute('data-muse-spacer','1');}catch(e){}}function kill(el){if(el&&el.parentNode){if(__museSpacer(el)){__museEmptySpacer(el);return;}var __museKp=el.parentNode;el.parentNode.rem",
        "oveChild(el);__museShellReg(__museKp);}}function __museShellReg(n){try{if(!n||n.nodeType!==1||!n.isConnected)r",
        "eturn;var f=fixedAnc(n);if(!f)return;var L=window.__museShellCand||(window.__museShellCand=[]);if(L.indexOf(f)",
        "<0&&L.length<300)L.push(f);}catch(e){}}function __museCloseTxt(t){return t==='×'||t==='✕'||t==='✖'||t==='X'||t",
        "==='x'||t==='关闭'||t==='close'||t==='Close';}function __museShellHasContent(b){var els=b.querySelectorAll('*');",
        "if(els.length>600)return true;var all=[b];for(var i=0;i<els.length;i++)all.push(els[i]);for(var k=0;k<all.leng",
        "th;k++){var e=all[k];if(!e.getClientRects||e.getClientRects().length===0)continue;var cs;try{cs=getComputedSty",
        "le(e);}catch(x){continue;}if(cs.visibility==='hidden'||cs.display==='none')continue;var op=1;var q=e;while(q&&",
        "q!==b.parentElement){try{op*=parseFloat(getComputedStyle(q).opacity);}catch(x){}q=q.parentElement;}if(op<0.05)",
        "continue;var r=e.getBoundingClientRect();var tg=e.tagName;if(tg==='IMG'){var s=e.currentSrc||e.src||'';if(s&&s",
        ".indexOf('data:')!==0&&isAdUrl(s))continue;if(!e.complete)return true;if(e.naturalWidth>0&&r.width>=8&&r.heigh",
        "t>=8)return true;continue;}if(tg==='VIDEO'||tg==='CANVAS'||tg==='OBJECT'||tg==='EMBED'){if(r.width>=8&&r.heigh",
        "t>=8)return true;continue;}if(tg==='IFRAME'){var fs=e.getAttribute('src')||'';if(fs&&isAdUrl(fs))continue;if(r",
        ".width>=8&&r.height>=8)return true;continue;}if(tg==='INPUT'||tg==='SELECT'||tg==='TEXTAREA'){if(e.type!=='hid",
        "den')return true;continue;}if(tg==='svg'||tg==='SVG'){if(r.width>=24&&r.height>=24&&!(e.closest&&e.closest('bu",
        "tton')))return true;continue;}var bg=cs.backgroundImage||'';if(bg.indexOf('url(')>=0&&r.width>=24&&r.height>=2",
        "4){var m=bg.match(/url\\([\"']?([^\"')]+)/);if(!(m&&isAdUrl(m[1])))return true;}if(r.width<2||r.height<2)continue",
        ";for(var c=e.firstChild;c;c=c.nextSibling){if(c.nodeType!==3)continue;var t=(c.nodeValue||'').replace(/\\s+/g,'",
        "');if(!t)continue;if(__museCloseTxt(t))continue;var bt=e.closest?e.closest('button,[role=\"button\"]'):null;if(b",
        "t&&__museIsCloseBtn(bt))continue;return true;}}return false;}function killEmptyAdShells(){var L=window.__museS",
        "hellCand||(window.__museShellCand=[]);var ms=document.querySelectorAll('img[src],iframe[src]');for(var i=0;i<m",
        "s.length&&i<2000;i++){var s=ms[i].getAttribute('src')||'';if(s&&s.indexOf('data:')!==0&&isAdUrl(s))__museShell",
        "Reg(ms[i]);}var keep=[],left=0;for(var j=0;j<L.length;j++){var f=L[j];if(!f||!f.isConnected||f===document.body",
        "||f===document.documentElement)continue;if(f.__museShellDone)continue;try{if(isChallenge(f)||inAgeGate(f)||isA",
        "geGate(f)||__museKeep(f))continue;if(f.querySelector('video,form'))continue;var ps=getComputedStyle(f).positio",
        "n;if(ps!=='fixed'&&ps!=='sticky')continue;if(getComputedStyle(f).display==='none')continue;if(__museShellHasCo",
        "ntent(f)){keep.push(f);left++;continue;}f.__museShellDone=true;f.style.setProperty('display','none','important",
        "');f.style.setProperty('pointer-events','none','important');noteHide('emptyAdShell',f);}catch(e){}}window.__mu",
        "seShellCand=keep;if(left&&!window.__museShellT){window.__museShellT=1;setTimeout(function(){try{killEmptyAdShe",
        "lls();}catch(e){}setTimeout(function(){window.__museShellT=0;try{killEmptyAdShells();}catch(e){}},1700);},800)",
        ";}}function colla",
        "pse(el){var p=el,i=0;while(p&&i<3&&p!==document.body){if(txt(p).length===0&&!p.querySelector('img,video,iframe",
        ",form,input,button,select,textarea,a[href]')&&(p.textContent||'').trim().length===0){var n=p.parentElement;kil",
        "l(p);p=n;i++;}else break;}}/*push v52 justporn*/function __museUiCtlN(p){if(!p||!p.querySelectorAll)return 0;r",
        "eturn p.querySelectorAll('a:not([href]),button,[role=button],[role=slider],input:not([type=hidden]),textarea,s",
        "elect').length;}function __museFixedAnc(el){var n=el?el.parentElement:null;while(n&&n!==document.documentEleme",
        "nt){var ps='';try{ps=getComputedStyle(n).position;}catch(e){}if(ps==='fixed'||ps==='sticky')return true;n=n.pa",
        "rentElement;}return false;}function __museTimeTxt(el){return /(^|[^0-9])[0-9]{1,2}:[0-9]{2}([^0-9]|$)/.test(el",
        ".textContent||'');}function __musePlayerBox(el){if(!el||!el.querySelector)return false;if(el.tagName==='VIDEO'",
        "?el.hasAttribute('controls'):!!el.querySelector('video[controls]'))return true;return __museUiCtlN(el)>=3&&__m",
        "useTimeTxt(el);}function __museInPlayer(el){var n=el,d=0;while(n&&n!==document.body&&n!==document.documentElem",
        "ent&&d<8){if(__musePlayerBox(n))return true;n=n.parentElement;d++;}return false;}function __musePlayerMenu(el){try{if((location.hostname||'').indexOf('xhamster')<0)return false;var t=el.textContent||'';return t.indexOf('画质')>=0&&(t.indexOf('速度')>=0||t.indexOf('字幕')>=0||t.indexOf('自动')>=0);}catch(e){return false;}}function __musePlayerMenuOpen(){try{if((location.hostname||'').indexOf('xhamster')<0)return false;var dvs=document.querySelectorAll('div,section,aside');for(var i=0;i<dvs.length;i++){var d=dvs[i];var cs;try{cs=getComputedStyle(d);}catch(e){continue;}if(cs.display==='none'||cs.visibility==='hidden')continue;if(cs.position!=='fixed'&&cs.position!=='absolute')continue;var r=d.getBoundingClientRect();if(r.width<2||r.height<2)continue;if(__musePlayerMenu(d))return true;}return false;}catch(e){return false;}}function __museFlowAbs(el){if",
        "(!el||el.nodeType!==1)return false;var ps='';try{ps=getComputedStyle(el).position;}catch(e){}return ps==='abso",
        "lute'&&!__museFixedAnc(el);}function isFixedBottomAd(el){if(!__museFbaOrig(el))return false;return !__museKeep",
        "(el);}function isFixedBottomBareMedia(el){if(!__museFbmOrig(el))return false;if(__museFlowAbs(el)||__museInPla",
        "yer(el)||inSameHostLink(el))return false;return true;}function isBottomAd(el){if(!__museBaOrig(el))return fals",
        "e;return !__museKeep(el);}/*push v52 unified guard*/function __museFlowPos(el){if(!el||el.nodeType!==1)return ",
        "false;var n=el,d=0,abs=false;while(n&&n!==document.documentElement){var ps='';try{ps=getComputedStyle(n).posit",
        "ion;}catch(e){}if(ps==='fixed'||ps==='sticky')return false;if(ps==='absolute'&&d<=2)abs=true;n=n.parentElement",
        ";d++;}return abs;}function __musePlayerAny(el){if(!el||el.nodeType!==1)return false;if(el.tagName==='VIDEO')re",
        "turn true;if(el.querySelector&&el.querySelector('video'))return true;return __museUiCtlN(el)>=3&&__museTimeTxt",
        "(el);}function __museKeep(el){try{return __museFlowPos(el)||__musePlayerAny(el)||isNavMenu(el);}catch(e){retur",
        "n false;}}function isFixedBottomIframe(el){if(!__museO_isFixedBottomIframe(el))return false;return !__museKeep",
        "(el);}function isBottomBar(el){if(!__museO_isBottomBar(el))return false;return !__museKeep(el);}function isFlo",
        "atAd(el){if(!__museO_isFloatAd(el))return false;return !__museKeep(el);}function isGenericBottomBanner(el){if(",
        "!__museO_isGenericBottomBanner(el))return false;return !__museKeep(el);}function isFixedBottomImageCardRow(el)",
        "{if(!__museO_isFixedBottomImageCardRow(el))return false;return !__museKeep(el);}function isFixedBottomImageAd(",
        "el){if(!__museO_isFixedBottomImageAd(el))return false;return !__museKeep(el);}function isBottomPornAd(el){if(!",
        "__museO_isBottomPornAd(el))return false;return !__museKeep(el);}/*push v53 close-btn*/function __museIsCloseBt",
        "n(b){try{var s=((b.getAttribute('aria-label')||'')+' '+(b.getAttribute('title')||'')+' '+String(b.className&&b",
        ".className.baseVal!==undefined?b.className.baseVal:(b.className||''))+' '+(b.id||'')).toLowerCase();if(s.index",
        "Of('close')>=0)return true;var t=(b.textContent||'').trim();return t==='×'||t==='✕'||t==='✖'||t==='X'||t==='x'",
        "||t==='关闭';}catch(e){return false;}}function __museUiCtlStop(p){if(!p||!p.querySelectorAll)return false;var l=",
        "p.querySelectorAll('a:not([href]),button,[role=button],[role=slider],input:not([type=hidden]),textarea,select'",
        ");var n=0;for(var i=0;i<l.length;i++){var b=l[i];var tg=b.tagName;if((tg==='A'||tg==='BUTTON'||b.getAttribute(",
        "'role')==='button')&&__museIsCloseBtn(b))continue;n++;}return n>=2;}function collapseCard(a){var p=a,i=0;while",
        "(p&&i<3&&p!==document.body){var links=p.querySelectorAll('a[href]');var hasReal=false;for(var k=0;k<links.leng",
        "th;k++){var h=links[k].getAttribute('href')||'';if(!h)continue;if(isPlaceholderHref(h))continue;if(!foreign(li",
        "nks[k].href)){hasReal=true;break;}}if(hasReal)break;if(__museUiCtlStop(p))break;if(p.querySelector('img,video,",
        "iframe'))break;if(txt(p).length>200)break;",
        // main v2026-12-03（垫条修复）：页顶占位容器（如 P 站 .bottomNav：padding-top:60px 给绝对定位的 #mobileHeader 让位，里面是付费外链 tab）
        // 外链删掉后容器本身不删——删了内容整体上移 60px，置顶标签条（sticky top:58px）就盖住播放器上部，播放区“矮一截”。
        "try{var __museSc=getComputedStyle(p);if((parseFloat(__museSc.paddingTop)||0)>=24&&p.getBoundingClientRect().top+(window.scrollY||0)<8)break;}catch(e){}",
        "var n=p.parentElement;kill(p);p=n;i++;}}function killLoaderP",
        "adding(){var ss=document.querySelectorAll('style');for(var i=0;i<ss.length;i++){var st=ss[i];var id=st.id||'';",
        "if(id.slice(-9)!=='_style_id')continue;var t=(st.textContent||'').replace(/\\s/g,'');if(t.indexOf('padding-bott",
        "om:100px')>=0&&st.parentNode)st.parentNode.removeChild(st);}}function mainLink(card){var as=card.querySelector",
        "All('a[href]');for(var i=0;i<as.length;i++){var a=as[i];if(isPlaceholderHref(a.getAttribute('href')))continue;",
        "if(txt(a).length>=4)return a;}return as.length?as[0]:null;}\nfunction hideMixedForeignCards(){var lists=documen",
        "t.querySelectorAll('ul,ol');for(var li=0;li<lists.length;li++){var list=lists[li];if(!list.isConnected)continu",
        "e;if(list.closest('nav,header,footer'))continue;if(isAgeGate(list))continue;var cards=[];var kids=list.childre",
        "n;for(var k=0;k<kids.length;k++){var c=kids[k];if(c.nodeType!==1)continue;if(!c.querySelector('a[href]'))conti",
        "nue;cards.push(c);}if(cards.length<8)continue;var same=0,total=0;for(var m=0;m<cards.length;m++){var a=mainLin",
        "k(cards[m]);if(!a)continue;var href=a.getAttribute('href')||'';if(isPlaceholderHref(href))continue;total++;if(",
        "!foreign(href))same++;}if(total<8)continue;if(same<=total*0.5)continue;for(var n=0;n<cards.length;n++){var a2=",
        "mainLink(cards[n]);if(!a2||!a2.isConnected)continue;var h2=a2.getAttribute('href')||'';if(!h2)continue;if(fore",
        "ign(h2)&&__museMixAd(a2,h2))kill(cards[n]);}}}function __museMixAd(a,h){try{if(isAdUrl(h))return true;var rel=",
        "(a.getAttribute('rel')||'').toLowerCase();var tg=(a.getAttribute('target')||'').toLowerCase();if(/\\b(nofollow|",
        "sponsored)\\b/.test(rel)&&tg==='_blank')return true;return false;}catch(e){return true;}}\nfunction hideNoidDiv(",
        "){var n=document.getElementById('noiddiv');if(!n||!n.isConnect",
        "ed||n===document.body)return;if(n.querySelector&&n.querySelector('video'))return;n.style.display='none';}\nfunc",
        "tion hideHeadingPromoLinks(){var hs=document.querySelectorAll('h1 a[href],h2 a[href],h3 a[href],h4 a[href],h5 ",
        "a[href],h6 a[href]');for(var i=0;i<hs.length;i++){var a=hs[i];if(!a.isConnected)continue;if(inAgeGate(a))conti",
        "nue;var href=a.getAttribute('href')||'';if(!href)continue;if(foreign(href))a.style.display='none';}}\nfunction ",
        "noteHide(rule,el){try{if(el&&el.parentElement)__museShellReg(el.parentElement);}catch(e){}}/*push v30 R32-1*/function lfReg(h",
        "){h=String(h||'').toLowerCase().replace(/^www\\./,'');var p=h.split('.');return p.length>2?p.slice(-2).join('.'",
        "):h;}function killLinkFarms(){var hr=lfReg(location.hostname);function same(u){try{var x=new URL(u,location.hr",
        "ef);return lfReg(x.hostname)===hr;}catch(e){return true;}}function real(a){var h=(a.getAttribute('href')||'').",
        "trim().toLowerCase();return !!h&&h.charAt(0)!=='#'&&h.indexOf('javascript:')!==0;}var al=document.querySelecto",
        "rAll('a[href]');var tot=0,ss=0;for(var i=0;i<al.length;i++){if(!real(al[i]))continue;tot++;if(same(al[i].href)",
        ")ss++;}if(ss<2||ss<tot*0.1)return;var cs=document.querySelectorAll('p,div,ul,ol,footer,nav,section,td,li,dl');",
        "var hit=[];for(var j=0;j<cs.length;j++){var e=cs[j];if(e.getAttribute('data-muse-lf'))continue;if(e.querySelec",
        "tor('[data-muse-lf]'))continue;var as=e.querySelectorAll('a[href]');var n=0,sameN=0,hs={},hn=0;for(var k=0;k<a",
        "s.length;k++){var a=as[k];if(!real(a))continue;n++;if(same(a.href)){sameN++;break;}var rh='';try{rh=lfReg(new ",
        "URL(a.href,location.href).hostname);}catch(x){rh='';}if(rh&&!hs[rh]){hs[rh]=1;hn++;}}if(sameN>0||n<8||hn<8)con",
        "tinue;if(e.querySelector('img,picture,video,audio,iframe,canvas,form,input,button,select,textarea,svg'))contin",
        "ue;var c=e.cloneNode(true);var rm=c.querySelectorAll('a,script,style');for(var q=0;q<rm.length;q++)if(rm[q].pa",
        "rentNode)rm[q].parentNode.removeChild(rm[q]);var rest=(c.textContent||'').replace(/[\\s|｜/、，,·•:：\\-–—]+/g,'');i",
        "f(rest.length>12)continue;hit.push(e);}for(var m=0;m<hit.length;m++){var h0=hit[m];var deeper=false;for(var o=",
        "0;o<hit.length;o++){if(o!==m&&h0!==hit[o]&&h0.contains(hit[o])){deeper=true;break;}}if(deeper)continue;h0.setA",
        "ttribute('data-muse-lf','1');try{h0.style.setProperty('display','none','important');}catch(x){}try{noteHide('l",
        "f',h0);}catch(x){}}}",
        "/*mhbl R33*/function lfEmb(a){var h=String(a.getAttribute('href')||'').trim();return /\\S\\s+\\S/.test(h)&&/https",
        "?:\\/\\//i.test(h);}function lfHostOf(a){var h=String(a.getAttribute('href')||'').trim();if(lfEmb(a)){var m=/htt",
        "ps?:\\/\\/([^\\/?#:\\s]+)/i.exec(h);return m?m[1].toLowerCase():'';}try{return new URL(a.href,location.href).hostn",
        "ame.toLowerCase();}catch(e){return '';}}function lfFix(){var hr=lfReg(location.hostname);function real(a){var ",
        "h=(a.getAttribute('href')||'').trim().toLowerCase();return !!h&&h.charAt(0)!=='#'&&h.indexOf('javascript:')!==",
        "0;}function fo(a){if(lfEmb(a))return true;var h=lfHostOf(a);return !!h&&lfReg(h)!==hr;}var al=document.querySe",
        "lectorAll('a[href]');var tot=0,ss=0,em=[];for(var i=0;i<al.length;i++){var a=al[i];if(!real(a))continue;tot++;",
        "if(lfEmb(a)){em.push(a);continue;}if(!fo(a))ss++;}if(ss<20||ss*4<tot)return;for(var j=0;j<em.length;j++){var e",
        "=em[j].parentElement;if(!e||e===document.body||e.closest('[data-muse-lf]'))continue;if(!/^(P|DIV|UL|OL|NAV|SEC",
        "TION|TD|LI|DL|FOOTER)$/.test(e.tagName))continue;var as=e.querySelectorAll('a[href]');var n=0,bad=false,hs={},",
        "hn=0;for(var k=0;k<as.length;k++){var b=as[k];if(!real(b))continue;n++;if(!fo(b)){bad=true;break;}var rh=lfReg",
        "(lfHostOf(b));if(rh&&!hs[rh]){hs[rh]=1;hn++;}}if(bad||n<8||hn<8)continue;if(e.querySelector('img,picture,video",
        ",audio,iframe,canvas,form,input,button,select,textarea,svg'))continue;var c=e.cloneNode(true);var rm=c.querySe",
        "lectorAll('a,script,style');for(var q=0;q<rm.length;q++)if(rm[q].parentNode)rm[q].parentNode.removeChild(rm[q]",
        ");if((c.textContent||'').replace(/[\\s|｜/、，,·•:：\\-–—]+/g,'').length>12)continue;e.setAttribute('data-muse-lf','",
        "2');try{e.style.setProperty('display','none','important');}catch(x){}try{noteHide('lfe',e);}catch(x){}}var hid",
        "=document.querySelectorAll('[data-muse-lf=\\'2\\'] a[href]');var set={},sn=0;for(var u=0;u<hid.length;u++){var h",
        "h=String(hid[u].getAttribute('href')||'').trim();if(hh&&!set[hh]){set[hh]=1;sn++;}}if(sn>=8){for(var v=0;v<al.",
        "length;v++){var d=al[v];if(!d.isConnected||d.closest('[data-muse-lf]')||d.getAttribute('data-muse-lfd'))contin",
        "ue;var dh=String(d.getAttribute('href')||'').trim();if(!set[dh]||!fo(d))continue;if(d.querySelector('img,pictu",
        "re,video,svg,canvas'))continue;if((d.textContent||'').replace(/\\s+/g,'').length>20)continue;d.setAttribute('da",
        "ta-muse-lfd','1');try{d.style.setProperty('display','none','important');}catch(x){}try{noteHide('lfd',d);}catc",
        "h(x){}}}var ct=document.querySelectorAll('div[style*=fixed]');for(var w=0;w<ct.length;w++){var t=ct[w];if(t.ge",
        "tAttribute('data-muse-ct'))continue;if(t.children.length||(t.textContent||'').replace(/\\s+/g,'').length)contin",
        "ue;var cs=null;try{cs=getComputedStyle(t);}catch(x){continue;}if(cs.position!=='fixed'||cs.display==='none')co",
        "ntinue;var op=parseFloat(cs.opacity);if(!(op<0.05))continue;var r=t.getBoundingClientRect();if(r.width<4||r.he",
        "ight<4)continue;t.setAttribute('data-muse-ct','1');try{t.style.setProperty('display','none','important');}catc",
        "h(x){}try{noteHide('ct',t);}catch(x){}}}",
        "/*push v30 R32-2*/function brandOf(h){var l=lfReg(h).split('.')[0]||'';return l.replace(/[",
        "0-9]+/g,'');}function sameBrand(u){try{var x=new URL(u,location.href);var a=brandOf(x.hostname),b=brandOf(loca",
        "tion.hostname);return a.length>=3&&a===b;}catch(e){return false;}}/*push v28 F1*/function adFrameDoc(d){try{if",
        "(!d||!d.body)return false;var loc='';try{loc=String(d.location&&d.location.href||'');}catch(e){}if(/cdn-cgi\\/c",
        "hallenge|captcha|turnstile|challenges\\.cloudflare/i.test(loc))return false;if(d.querySelector('[class*=captcha",
        "],[id*=captcha],.cf-turnstile,[class*=turnstile],[id*=challenge]'))return false;var site='';try{site=String(d.",
        "location.hostname||'').toLowerCase().replace(/^www\\./,'');}catch(e){}var ad=0,els=d.querySelectorAll('script[s",
        "rc],iframe[src]');for(var i=0;i<els.length;i++){var s=els[i].getAttribute('src')||'';if(/^\\s*\\/\\//.test(s))s='",
        "https:'+s.trim();var m=/^\\s*https?:\\/\\/([^\\/?#:]+)/i.exec(s);if(m&&isAdDomain(m[1].toLowerCase()))ad++;}if(!ad",
        ")return false;var as=d.querySelectorAll('a[href]');for(var j=0;j<as.length;j++){var h=(as[j].getAttribute('hre",
        "f')||'').trim();if(!h||h.charAt(0)==='#'||/^javascript:/i.test(h))continue;var hm=/^\\s*(?:https?:)?\\/\\/([^\\/?#",
        ":]+)/i.exec(h);if(!hm)return false;var hh=hm[1].toLowerCase().replace(/^www\\./,'');if(site&&(hh===site||hh.sli",
        "ce(-site.length-1)==='.'+site||site.slice(-hh.length-1)==='.'+hh))return false;}if(d.querySelector('video,audi",
        "o,form,input,button,textarea,select'))return false;var c=d.body.cloneNode(true);var rm=c.querySelectorAll('scr",
        "ipt,style,noscript,template');for(var k=0;k<rm.length;k++)if(rm[k].parentNode)rm[k].parentNode.removeChild(rm[",
        "k]);if((c.textContent||'').replace(/\\s+/g,'').length>0)return false;return true;}catch(e){return false;}}/*pus",
        "h v29 R31-2*/function f1Judge(f){if(f.__museF1)return;var d=null;try{d=f.contentDocument;}catch(e){d=null;}if(",
        "!d){f.__museF1=1;return;}var lh='';try{lh=String(d.location.href||'');}catch(e){}if(!lh||lh==='about:blank')re",
        "turn;var rs=d.readyState;if(rs!=='interactive'&&rs!=='complete')return;if(rs==='interactive'){if(f.__museF1I==",
        "=lh)return;f.__museF1I=lh;}if(adFrameDoc(d)){f.__museF1=1;try{f.style.setProperty('display','none','important'",
        ");}catch(e){}try{f.src='about:blank';}catch(e){}return;}if(rs==='complete')f.__museF1=1;}function f1Hook(f){if",
        "(f.__museF1H)return;f.__museF1H=1;try{f.addEventListener('load',function(){try{f1Judge(f);}catch(e){}});}catch",
        "(e){}var raf=window.requestAnimationFrame?function(cb){window.requestAnimationFrame(cb);}:function(cb){setTime",
        "out(cb,16);};var n=0;(function poll(){if(f.__museF1||!f.isConnected||n++>1800)return;var d=null;try{d=f.conten",
        "tDocument;}catch(e){d=null;}if(!d){f.__museF1=1;return;}var lh='';try{lh=String(d.location.href||'');}catch(e)",
        "{}if(lh&&lh!=='about:blank'&&d.readyState!=='loading'){try{f1Judge(f);}catch(e){}if(f.__museF1||f.__museF1I)re",
        "turn;}raf(poll);})();}function killAdFrames(){var fs=document.querySelectorAll('iframe');for(var i=0;i<fs.leng",
        "th;i++){var f=fs[i];if(f.__museF1)continue;f1Hook(f);f1Judge(f);}}/*push v29 R31-3*/function f3Style(){try{var",
        " st=document.getElementById('__museF3Style');if(st&&st.isConnected)return;st=document.createElement('style');s",
        "t.id='__museF3Style';st.textContent='[data-cl-spot],[data-muse-f3]{display:none!important}';(document.head||do",
        "cument.documentElement).appendChild(st);}catch(e){}}function pureAdWrap(p){var c=p.cloneNode(true);var rm=c.qu",
        "erySelectorAll('[data-cl-spot],script,style,noscript,template,[data-muse-f3]');for(var k=0;k<rm.length;k++)if(",
        "rm[k].parentNode)rm[k].parentNode.removeChild(rm[k]);if((c.textContent||'').replace(/\\s+/g,'').length>0)return",
        " false;if(c.querySelector('a[href],img,picture,svg,video,audio,iframe,canvas,embed,object,form,input,button,te",
        "xtarea,select'))return false;return true;}function killClSpots(){f3Style();var ss=document.querySelectorAll('[",
        "data-cl-spot]');for(var i=0;i<ss.length;i++){var s=ss[i];if(s.getAttribute('data-muse-f3'))continue;s.setAttri",
        "bute('data-muse-f3','1');var p=s.parentElement;while(p&&p!==document.body&&p!==document.documentElement){if(!p",
        "ureAdWrap(p))break;p.setAttribute('data-muse-f3','1');p=p.parentElement;}}}/*push v39 P1*/function isRemoveAds",
        "Btn(c){if(!c)return false;var ns=[c];var d=c.querySelectorAll?c.querySelectorAll('*'):[];for(var i=0;i<d.lengt",
        "h&&i<30;i++)ns.push(d[i]);for(var j=0;j<ns.length;j++){var n=ns[j];var cl=String((n.className&&n.className.bas",
        "eVal!==undefined)?n.className.baseVal:(n.className||''));var dh=(n.getAttribute&&(n.getAttribute('data-href')|",
        "|n.getAttribute('href')))||'';if(/adsremove|removebutton|remove-?cta/i.test(cl)||/premium_?signup/i.test(dh))r",
        "eturn txt(c).length<=20;}return false;}function insShellOk(p,ins){if(!p||p===document.body||p===document.docum",
        "entElement)return false;if(isChallenge(p)||inAgeGate(p))return false;if(p.querySelector('form,input,select,tex",
        "tarea'))return false;var as=p.querySelectorAll('a[href]');for(var i=0;i<as.length;i++){var a=as[i];if(ins.cont",
        "ains(a))continue;var h=a.getAttribute('href')||'';if(isPlaceholderHref(h))continue;if(!foreign(a.href)){var pa",
        "='';try{pa=new URL(a.href,location.href).pathname;}catch(e){}if(pa.indexOf('/_xa/')!==0)return false;}}var vs=",
        "p.querySelectorAll('video');for(var v=0;v<vs.length;v++){if(!ins.contains(vs[v]))return false;}var cs=p.childr",
        "en;for(var k=0;k<cs.length;k++){var c=cs[k];if(c===ins||c.contains(ins))continue;if(isRemoveAdsBtn(c))continue",
        ";if(txt(c).length===0&&!c.querySelector('img,video,iframe,canvas,picture'))continue;return false;}return true;",
        "}function killInsAds(){var ins=document.querySelectorAll('ins');for(var i=0;i<ins.length;i++){var el=ins[i];if",
        "(!el.isConnected)continue;var cn=String(el.className||'');if(!/(^|\\s)adsby/i.test(cn))continue;if(isChallenge(",
        "el)||inAgeGate(el))continue;var top=el,p=el.parentElement;for(var d=0;d<3&&p;d++){if(!insShellOk(p,el))break;t",
        "op=p;p=p.parentElement;}noteHide('insAd',top);kill(top);}}/*push v39 P2*/function isPaidMark(a){var mk=(a.getA",
        "ttribute('data-event')||'')+' '+String(a.className||'');return /paid_?tabs?/i.test(mk);}function isPaidLink(a)",
        "{if(isPaidMark(a))return true;var h=a.getAttribute('href')||'';if(isPlaceholderHref(h))return false;return for",
        "eign(a.href)&&isAdUrl(a.href);}function paidBox(p){if(!p||p===document.body||p===document.documentElement)retu",
        "rn false;if(isChallenge(p)||inAgeGate(p))return false;if(p.querySelector('form,input,select,textarea,video,ifr",
        "ame'))return false;var ls=p.querySelectorAll('a[href]');var n=0;for(var i=0;i<ls.length;i++){var a=ls[i];if(is",
        "PlaceholderHref(a.getAttribute('href')||''))continue;if(!isPaidLink(a))return false;n++;}if(n<2)return false;r",
        "eturn txt(p).length<=200;}function killPaidLinks(){var as=document.querySelectorAll('a[href]');var hits=[];for",
        "(var i=0;i<as.length;i++){var a=as[i];if(!a.isConnected)continue;if(isChallenge(a)||inAgeGate(a))continue;if(i",
        "sPaidLink(a))hits.push(a);}for(var j=0;j<hits.length;j++){var b=hits[j];if(!b.isConnected)continue;var top=b,p",
        "=b.parentElement;for(var d=0;d<3&&p;d++){if(!paidBox(p))break;top=p;p=p.parentElement;}if(top===b&&!isPaidMark",
        "(b))continue;noteHide(top===b?'paidLink':'paidBox',top);kill(top);}}/*push v39 M1*/function fixedAnc(el){var n",
        "=el,d=0;while(n&&n!==document.body&&n!==document.documentElement&&d<6){var ps='';try{ps=getComputedStyle(n).po",
        "sition;}catch(e){}if(ps==='fixed'||ps==='sticky')return n;n=n.parentElement;d++;}return null;}function adFloat",
        "ShellOk(b){if(isChallenge(b)||inAgeGate(b))return false;if(b.querySelector('form,input,select,textarea'))retur",
        "n false;var ls=b.querySelectorAll('a[href]');for(var i=0;i<ls.length;i++){if(isPlaceholderHref(ls[i].getAttrib",
        "ute('href')||''))continue;if(!foreign(ls[i].href))return false;}var ms=b.querySelectorAll('img,iframe,video,so",
        "urce');for(var j=0;j<ms.length;j++){var s=ms[j].getAttribute('src')||'';if(!s||s.indexOf('data:')===0||s.index",
        "Of('blob:')===0)continue;if(!isAdUrl(s))return false;}return true;}function killAdFloatShells(){var es=documen",
        "t.querySelectorAll('a[href],img[src],iframe[src],video[src],source[src]');var seen=[];for(var i=0;i<es.length;",
        "i++){var e=es[i];if(!e.isConnected)continue;var u=e.tagName==='A'?e.href:(e.getAttribute('src')||'');if(!u||!i",
        "sAdUrl(u))continue;var b=fixedAnc(e);if(!b||seen.indexOf(b)>=0)continue;seen.push(b);if(!adFloatShellOk(b))con",
        "tinue;noteHide('adFloatShell',b);kill(b);}}/*push v40 S1*/function bkSrcBlank(f){var s=(f.getAttribute('src')|",
        "|'').trim();return !s||/^about:blank/i.test(s)||/^javascript:/i.test(s);}function bkHostOf(s){s=String(s||'').",
        "trim();if(/^\\/\\//.test(s))s='https:'+s;var m=/^https?:\\/\\/([^\\/?#:]+)/i.exec(s);return m?m[1].toLowerCase():''",
        ";}function bkSameSite(hh){var site=String(host||'').toLowerCase().replace(/^www\\./,'');hh=String(hh||'').toLow",
        "erCase().replace(/^www\\./,'');if(!hh||!site)return false;return hh===site||hh.slice(-site.length-1)==='.'+site",
        "||site.slice(-hh.length-1)==='.'+hh;}function bkAdDoc(d){try{if(!d||!d.body)return null;if(String(d.designMode",
        "||'').toLowerCase()==='on'||d.body.isContentEditable)return null;if(d.querySelector('[class*=captcha],[id*=cap",
        "tcha],.cf-turnstile,[class*=turnstile],[id*=challenge],[contenteditable]'))return null;if(d.querySelector('vid",
        "eo,audio,form,input,textarea,select'))return null;var fl=0,first='';var as=d.querySelectorAll('a[href]');for(v",
        "ar i=0;i<as.length;i++){var h=(as[i].getAttribute('href')||'').trim();if(isPlaceholderHref(h))continue;var hh=",
        "bkHostOf(h);if(!hh)return null;if(bkSameSite(hh))return null;fl++;if(!first)first=hh;}var af=0,of=0;var fs=d.q",
        "uerySelectorAll('iframe');for(var j=0;j<fs.length;j++){var fh=bkHostOf(fs[j].getAttribute('src')||'');if(!fh)c",
        "ontinue;if(bkSameSite(fh))return null;if(isAdDomain(fh)){af++;if(!first)first=fh;continue;}var al=String(fs[j]",
        ".getAttribute('allow')||'').toLowerCase();if(fs[j].hasAttribute('allowfullscreen')||fs[j].hasAttribute('webkit",
        "allowfullscreen')||al.indexOf('fullscreen')>=0)return null;of++;if(!first)first=fh;}var asc=0;var ss=d.querySe",
        "lectorAll('script[src]');for(var k=0;k<ss.length;k++){var sh=bkHostOf(ss[k].getAttribute('src')||'');if(sh&&is",
        "AdDomain(sh)){asc++;if(!first)first=sh;}}if(fl>0)return {why:'links'+fl,to:first};if(af>0)return {why:'adframe",
        "',to:first};if(of>0)return {why:'frame',to:first};if(asc>0)return {why:'adscript',to:first};return null;}catch",
        "(e){return null;}}function bkLog(r){try{window.__museBKN=(window.__museBKN||0)+1;if(window.__museBKN>20)return",
        ";if(window.museClickGuard&&window.museClickGuard.mark)window.museClickGuard.mark(String(r.to||''),String(locat",
        "ion.href||''),String(r.why||''),'adslot');}catch(e){}}function bkSiteLink(p){var as=p.querySelectorAll('a[href",
        "]');for(var i=0;i<as.length;i++){var h=as[i].getAttribute('href')||'';if(isPlaceholderHref(h))continue;if(!for",
        "eign(as[i].href))return true;}return false;}function bkNoText(p){try{var c=p.cloneNode(true);var rm=c.querySel",
        "ectorAll('script,style,noscript,template');for(var k=0;k<rm.length;k++)if(rm[k].parentNode)rm[k].parentNode.re",
        "moveChild(rm[k]);return (c.textContent||'').replace(/\\s+/g,'').length===0;}catch(e){return false;}}function bk",
        "Kill(f,r){var p=f.parentElement;noteHide('blankAdFrame',f);bkLog(r);kill(f);for(var i=0;i<2&&p&&p!==document.b",
        "ody&&p!==document.documentElement;i++){if(isChallenge(p)||inAgeGate(p))break;var n=p.parentElement;if(txt(p).l",
        "ength===0&&bkNoText(p)&&!p.querySelector('img,video,audio,iframe,canvas,picture,svg,form,input,select,textarea",
        ",button')&&!bkSiteLink(p)){kill(p);p=n;}else break;}}function bkCheck(f){if(!f||f.__museBK||!f.isConnected)ret",
        "urn;if(!bkSrcBlank(f))return;if(isChallenge(f)||inAgeGate(f)){f.__museBK=1;return;}var d=null;try{d=f.contentD",
        "ocument;}catch(e){d=null;}if(!d)return;var r=bkAdDoc(d);if(r){f.__museBK=1;bkKill(f,r);}}function bkHook(f){if",
        "(!f||f.__museBKH)return;f.__museBKH=1;try{f.addEventListener('load',function(){try{bkCheck(f);}catch(e){}});}c",
        "atch(e){}var ts=[300,1000,2500,5000,10000];for(var i=0;i<ts.length;i++)setTimeout(function(){try{bkCheck(f);}c",
        "atch(e){}},ts[i]);try{var d=f.contentDocument;if(d&&window.MutationObserver){var mo=new MutationObserver(funct",
        "ion(){try{bkCheck(f);if(f.__museBK||!f.isConnected)mo.disconnect();}catch(e){}});mo.observe(d.documentElement|",
        "|d,{childList:true,subtree:true,attributes:true});setTimeout(function(){try{mo.disconnect();}catch(e){}},30000",
        ");}}catch(e){}}function killBlankAdFrames(){var fs=document.getElementsByTagName('iframe');var a=[];for(var i=",
        "0;i<fs.length;i++)a.push(fs[i]);for(var j=0;j<a.length;j++){var f=a[j];if(f.__museBK||!bkSrcBlank(f))continue;",
        "bkHook(f);bkCheck(f);}}/*push v41 S2*/function sspCss(){try{var st=document.getElementById('__museSspCss');if(",
        "st&&st.isConnected)return;st=document.createElement('style');st.id='__museSspCss';st.textContent='.ssp-layout:",
        "not(.__museSspKeep),[data-ssp-slot-key]:not(.__museSspKeep),.ssp-overlay-popup:not(.__museSspKeep),.modal.ad-d",
        "ialog:not(.__museSspKeep),#tip_modal.dx-modal:not(.__museSspKeep){display:none!important}';(document.head||doc",
        "ument.documentElement).appendChild(st);}catch(e){}}function sspKeep(el){try{el.classList.add('__museSspKeep');",
        "var ds=el.querySelectorAll('[data-ssp-slot-key],.ssp-layout,.ssp-overlay-popup');for(var i=0;i<ds.length;i++)d",
        "s[i].classList.add('__museSspKeep');}catch(e){}}function sspGuard(el){try{if(isChallenge(el)||inAgeGate(el))re",
        "turn true;if(el.querySelector('video,audio,form,input,textarea,select,[class*=captcha],[id*=captcha],.cf-turns",
        "tile,[class*=turnstile],[contenteditable]'))return true;}catch(e){}return false;}function sspLog(why,el){try{w",
        "indow.__museSSN=(window.__museSSN||0)+1;if(window.__museSSN>20)return;var k='';try{k=el.getAttribute('data-ssp",
        "-slot-key')||el.getAttribute('data-ssp-layout-role')||el.id||'';if(!k){var s=el.querySelector('[data-ssp-slot-",
        "key]');if(s)k=s.getAttribute('data-ssp-slot-key')||'';}if(!k)k=String(el.className||'').slice(0,40);}catch(x){",
        "}if(window.museClickGuard&&window.museClickGuard.mark)window.museClickGuard.mark(String(k||''),String(location",
        ".href||''),String(why||''),'sspslot');}catch(e){}}function sspTipModal(m){try{if(!m||!m.classList||!m.classLis",
        "t.contains('modal'))return false;if(m.id==='tip_modal'&&m.classList.contains('dx-modal'))return true;var t=m.q",
        "uerySelector('.modal-title');return !!(t&&/秒后将会自动关闭/.test(t.textContent||''));}catch(e){return false;}}functio",
        "n sspModalOpen(){try{var ms=document.querySelectorAll('.modal');for(var i=0;i<ms.length;i++){var m=ms[i];if(m.",
        "classList.contains('in')||m.classList.contains('show'))return true;var ds='';try{ds=getComputedStyle(m).displa",
        "y;}catch(e){ds=m.style.display||'';}if(ds&&ds!=='none')return true;}}catch(e){}return false;}function sspUnloc",
        "k(){try{if(sspModalOpen())return;if(__musePlayerMenuOpen())return;var bd=document.querySelectorAll('.modal-backdrop');for(var i=0;i<bd.length;i",
        "++)kill(bd[i]);var b=document.body;if(b&&!document.querySelector('.dx-drawer--open')){if(b.classList)b.classLi",
        "st.remove('modal-open');if(b.style){b.style.overflow='';b.style.paddingRight='';}}}catch(e){}}function killSsp",
        "Slots(){sspCss();var n=0,mk=0;var q=[];try{q=document.querySelectorAll('.ssp-layout,[data-ssp-layout-role],[da",
        "ta-ssp-slot-key],.ssp-overlay-popup,.ssp-overlay-popup-slot,.modal.ad-dialog');}catch(e){q=[];}var a=[];for(va",
        "r i=0;i<q.length;i++)a.push(q[i]);for(var j=0;j<a.length;j++){var el=a[j];if(!el.isConnected)continue;var t=nu",
        "ll;try{t=el.closest('.modal.ad-dialog,.ssp-overlay-popup')||el.closest('.ssp-layout');}catch(e){t=null;}if(!t)",
        "t=el;if(t===document.body||t===document.documentElement)continue;if(t.__museSSP)continue;t.__museSSP=1;if(sspG",
        "uard(t)){sspKeep(t);continue;}var isM=!!(t.classList&&t.classList.contains('modal'));noteHide(isM?'sspPopup':'",
        "sspSlot',t);sspLog(isM?'popup':'slot',t);kill(t);n++;if(isM)mk++;}var ms=[];try{ms=document.querySelectorAll('",
        ".modal');}catch(e){ms=[];}var b=[];for(var k=0;k<ms.length;k++)b.push(ms[k]);for(var m=0;m<b.length;m++){var m",
        "d=b[m];if(!md.isConnected||md.__museTip)continue;if(!sspTipModal(md))continue;md.__museTip=1;if(md.querySelect",
        "or('form,input,textarea,select')||isChallenge(md)){sspKeep(md);continue;}noteHide('tipModal',md);sspLog('tipMo",
        "dal',md);kill(md);n++;mk++;}if(mk){window.__museSSPDone=1;sspUnlock();}return n;}function sweep(){try{killAdFr",
        "ames();}catch(e){}try{killClSpots();}catch(e){}try{killLinkFarms();}catch(e){}try{lfFix();}catch(e){}try{killInsAds();}catch(e){}try{",
        "killPaidLinks();}catch(e){}try{killAdFloatShells();}catch(e){}try{killBlankAdFrames();}catch(e){}try{killSspSl",
        "ots();}catch(e){}try{killEmptyAdShells();}catch(e){}try{killLoaderPadding();}catch(e){}try{killPreRoll();}catch(e){}try{pruneExtraVideos();}catch(e){}",
        // v76：假分类/假视频（跳转完成后，外链 <a> 藏掉；真分类/真视频是站内相对路径）+ 赌博横幅墙（javascript:void(0) 含图 <a> 藏掉）。
        // v77：直接进站也激活——isRealSite()（页含 ≥2 站内正片链接即真实站）时同样触发；发布站页无站内正片链接，不触发。
        "try{/*v77*/if(window.__museJumpDone||isRealSite()){var __museFAs=document.querySelectorAll('a[href]');for(var __museFI=0;__museFI<__museFAs.length;__museFI++){var __museFA=__museFAs[__museFI];if(!__museFA.isConnected)continue;if(inAgeGate(__museFA))continue;if(isContent(__museFA))continue;if(!foreign(__museFA.href))continue;/*push v30 R32-2*/if(sameBrand(__museFA.href))continue;var __museFP=__museFA.parentElement;kill(__museFA);collapseCard(__museFP);}var __museVAs=document.querySelectorAll('a[href^=\"javascript:void(0)\"]');for(var __museVI=0;__museVI<__museVAs.length;__museVI++){var __museVA=__museVAs[__museVI];if(!__museVA.isConnected)continue;if(inAgeGate(__museVA))continue;if(!__museVA.querySelector('img'))continue;var __museVP=__museVA.parentElement;kill(__museVA);collapseCard(__museVP);}}}catch(e){}",
        "try{var as=document.querySelectorAll('a[href]');for(var i=0;i<as.length;i++){v",
        "ar a=as[i];if(!a.isConnected)continue;if(inAgeGate(a))continue;if((location.hostname||'').indexOf('xhamster')>=0&&a.href.indexOf('/ff/out')>=0){var p=a.parentElement;kill(a);collapseCard(p);continue;}if(!isAdUrl(a.href)&&((a.getAttribute('rel')||'').toLowerCase().indexOf('sponsored')<0)&&(a.getAttribute('data-ad_type')||'')!=='banner')continue;var rel=(a.getAttr",
        "ibute('rel')||'').toLowerCase();var spon=rel.indexOf('sponsored')>=0;var hasImg=!!a.querySelector('img');var h",
        "asBg=false;if(!spon){var dv2=a.querySelectorAll('div');for(var q=0;q<dv2.length;q++){var de=dv2[q];if(de.getAt",
        "tribute('x-bg-loader-url')||de.getAttribute('data-bg')){hasBg=true;break;}var dc=getComputedStyle(de);if((dc.b",
        "ackgroundImage||'').indexOf('url(')>=0){hasBg=true;break;}}}if(!spon&&!hasImg&&!hasBg)continue;if(!spon&&hasIm",
        "g&&!hasBg&&txt(a).length>8)continue;var p=a.parentElement;kill(a);collapse(p);}}catch(e){}try{var bas=document.querySelectorA",
        "ll('a[href]');for(var i=0;i<bas.length;i++){var a=bas[i];if(!a.isConnected)continue;if(inAgeGate(a))continue;i",
        "f(isAdUrl(a.href))continue;if(isBannerAd(a)){var p=a.parentElement;kill(a);collapse(p);}}}catch(e){}try{var imgs=document.que",
        "rySelectorAll('img');for(var j=0;j<imgs.length;j++){var im=imgs[j];if(!im.isConnected)continue;if(inAgeGate(im",
        "))continue;if(im.closest('a'))continue;var s=im.currentSrc||im.src||im.getAttribute('data-original')||'';if(s&",
        "&isAdUrl(s)){var q=im.parentElement;var w2=im.parentElement,hid2=false;while(w2&&w2!==document.body){var csw2=",
        "getComputedStyle(w2);if(csw2.position==='fixed'||csw2.position==='absolute'){var rw2=w2.getBoundingClientRect(",
        ");if(rw2.width>=window.innerWidth*0.6&&rw2.height>=window.innerHeight*0.35){w2.style.display='none';hid2=true;",
        "}else if(rw2.width>=window.innerWidth*0.4&&rw2.bottom>=window.innerHeight-2&&rw2.top>=window.innerHeight*0.5&&",
        "rw2.height>=60){w2.style.display='none';hid2=true;}break;}w2=w2.parentElement;}if(!hid2){kill(im);collapse(q);",
        "}continue;}if(s&&isOpaqueImg(s)){if(im.__museLb)continue;if(recentTap()&&window.__museTapImg){im.__museLb=1;co",
        "ntinue;}var cs2=getComputedStyle(im);if(cs2.position==='fixed'||cs2.position==='absolute'){var r2=im.getBoundi",
        "ngClientRect();if(r2.width>=window.innerWidth*0.4||r2.height>=window.innerHeight*0.5){var w=im.parentElement,h",
        "id=false;while(w&&w!==document.body){var csw=getComputedStyle(w);if(csw.position==='fixed'||csw.position==='ab",
        "solute'){var rw=w.getBoundingClientRect();if(rw.width>=window.innerWidth*0.4||rw.height>=window.innerHeight*0.",
        "5){w.style.display='none';hid=true;}break;}w=w.parentElement;}if(!hid)kill(im);}}}}}catch(e){}try{var dvs=document.querySelec",
        "torAll('div');for(var k=0;k<dvs.length;k++){var d=dvs[k];if(!d.isConnected)continue;if(inAgeGate(d))continue;i",
        "f(inSameHostLink(d))continue;if(isContent(d))continue;if(d.querySelector&&d.querySelector('video'))continue;if(__museInPlayer(d)||__musePlayerMenu(d))continue;if",
        "(isClickTrap(d)){kill(d);continue;}if(isChallenge(d))continue;if(isModal(d)||isOpaqueModal(d)||isBigOverlay(d)",
        ")d.style.display='none';}}catch(e){}try{var all=document.querySelectorAll('div,section,aside,ins,iframe');for(var m=0;m<all.l",
        "ength;m++){var el=all[m];if(!el.isConnected)continue;if(inAgeGate(el))continue;if(isChallenge(el))continue;if(",
        "inSameHostLink(el))continue;if(isContent(el))continue;if(el.querySelector&&el.querySelector('video'))continue;if(__musePlayerMenu(el))continue;",
        "var hr=null;if(isAdIframe(el))hr='isAdIframe';else if(isFixedBottomIframe(el))hr='isFixedBottomIframe';else if",
        "(isBottomBar(el))hr='isBottomBar';else if(isBottomAd(el))hr='isBottomAd';else if(isBottomFlowAd(el))hr='isBott",
        "omFlowAd';else if(isFloatAd(el))hr='isFloatAd';else if(isAdLinkGrid(el))hr='isAdLinkGrid';else if(isFixedBotto",
        "mAd(el))hr='isFixedBottomAd';else if(isGenericBottomBanner(el))hr='isGenericBottomBanner';else if(isFixedBottomImageCardRow(el))hr='isFixedBottomImageCardRow';else if(isFixedBotto",
        "mImageAd(el))hr='isFixedBottomImageAd';else if(isGenericMidBanner(el))hr='isGenericMidBanner';else if(isFixedT",
        "opBanner(el))hr='isFixedTopBanner';else if(isBottomPornAd(el))hr='isBottomPornAd';if(hr){noteHide(hr,el);el.st",
                "yle.display=\'none\';}}}catch(e){}",
                "try{var bare=document.querySelectorAll(\'img,video\');for(var bm=0;bm<bare.length;bm++){var be=bare[bm];if(!be.isCon",
                "nected)continue;if(isFixedBottomBareMedia(be)){noteHide(\'isFixedBottomBareMedia\',be);be.style.display=\'none\';}}}catch(e){}",
                "try{hideSpriteBarGroup();}catch(e){}try{var links=document.querySelectorAll(\'a[href]\');for(var q=0;q<links.l",
        "ength;q++){var lk=lin",
        "ks[q];if(!lk.isConnected)continue;if(inAgeGate(lk))continue;if(isAdImageLink(lk)||isBottomPornAd(lk)){lk.style",
        ".display='none';continue;}if(foreign(lk.href)||isAdUrl(lk.href)){var fbr=fixedBottomAdRoot(lk);if(fbr){noteHid",
        "e('isFixedBottomAd',fbr);fbr.style.display='none';}}}}catch(e){}try{var cbs=document.querySelectorAll('[class*=\"close\"],[id*=",
        "\"close\"]');for(var n=0;n<cbs.length;n++){var cb=cbs[n];if(!isAdClose((cb.className&&cb.className.baseVal!==und",
        "efined?cb.className.baseVal:cb.className||'')+' '+(cb.id||'')))continue;var slot=cb.closest('div,section,aside",
        ",ins');if(slot&&slot!==document.body&&!slot.querySelector('video'))slot.style.display='none';}}catch(e){}try{hideMixedForeign",
        "Cards();}catch(e){}try{hideNoidDiv();}catch(e){}try{hideHeadingPromoLinks();}catch(e){}try{hideMyavliveIframes();}catch(e){}}function hideMyavliveIframes(){var frs=do",
        "cument.querySelectorAll('iframe');for(var i=0;i<frs.length;i++){var fr=frs[i];if(!fr.isConnected)continue;if(i",
        "sChallenge(fr))continue;if(inAgeGate(fr))continue;var s=(fr.src||fr.getAttribute('src')||'').toLowerCase();if(",
        "s.indexOf('myavlive')<0&&s.indexOf('mavrtracktor')<0)continue;var p=fr.parentElement;noteHide('myavliveIframe'",
        ",fr);kill(fr);if(p)collapse(p);}}function isNavMenu(el){if(!el||!el.querySelectorAll)return false;if(el.tagNam",
        "e==='NAV')return true;if(el.closest){try{var nv=el.closest('nav,[role=\"navigation\"]');if(nv)return true;}catch",
        "(e){}}try{var __nb=el.querySelectorAll('button,[role=\"tab\"],[role=\"button\"],a:not([href])');if(__nb.length>=4){var __nn=0,__nf=false;for(var __ni=0;__ni<__nb.length;__ni++){var __nt=(__nb[__ni].textContent||'').trim();if(__nt&&__nt.length<=16)__nn++;}var __na=el.querySelectorAll('a[href]');for(var __nj=0;__nj<__na.length;__nj++){if(foreign(__na[__nj].href)){__nf=true;break;}}if(__nn>=4&&!__nf){var __ncs=getComputedStyle(el);var __nr=el.getBoundingClientRect();if((__ncs.position==='fixed'||__ncs.position==='sticky'||__ncs.position==='absolute')&&__nr.height>0&&__nr.height<=window.innerHeight*0.2&&__nr.width>=window.innerWidth*0.5&&(__nr.top<=window.innerHeight*0.15||__nr.bottom>=window.innerHeight*0.85))return true;}}}catch(e){}var as=el.querySelectorAll('a[href]');if(as.length<3)return false;var same=0;for(var i=0;i<as.length;i++",
        "){if(!foreign(as[i].href))same++;}return same>=3&&same/as.length>0.6;}\nfunction isModal(el){if(!el||el===docum",
        "ent.body)return false;if(isAgeGate(el))return false;if(isChallenge(el))return false;if(isNavMenu(el))return fa",
        "lse;if(el.querySelector('video,iframe'))return false;var cs=getComputedStyle(el);if(cs.position!=='fixed'&&cs.",
        "position!=='absolute')return false;var r=el.getBoundingClientRect();if(r.width<window.innerWidth*0.6||r.height",
        "<window.innerHeight*0.35)return false;var as=el.querySelectorAll('a[href]');for(var i=0;i<as.length;i++){if(is",
        "AdUrl(as[i].href))return true;}var ims=el.querySelectorAll('img');for(var j=0;j<ims.length;j++){var s=ims[j].c",
        "urrentSrc||ims[j].src||'';if(s&&isAdUrl(s))return true;}return false;}function __museO_isBottomBar(el){if(!el||el===do",
        "cument.body)return false;if(el.querySelector('.dplayer'))return false;var cs=getComputedStyle(el);if(cs.positi",
        "on!=='fixed'&&cs.position!=='sticky'&&cs.position!=='absolute')return false;var r=el.getBoundingClientRect();i",
        "f(r.width<window.innerWidth*0.4)return false;if(r.bottom<window.innerHeight-2)return false;if(r.top<window.inn",
        "erHeight*0.5)return false;var as=el.querySelectorAll('a[href]');for(var i=0;i<as.length;i++){if(isAdUrl(as[i].",
        "href))return true;}var ims=el.querySelectorAll('img');for(var j=0;j<ims.length;j++){var s=ims[j].currentSrc||i",
        "ms[j].src||'';if(s&&isAdUrl(s))return true;}var frs=el.querySelectorAll('iframe');for(var k=0;k<frs.length;k++",
        "){var f=frs[k].src||'';if(f&&isAdUrl(f))return true;}if(el.tagName==='IFRAME'){var s2=el.src||'';if(s2&&isAdUr",
        "l(s2))return true;}return false;}function __museBaOrig(el){if(!el||el===document.body)return false;if(isAgeGate(",
        "el))return false;if(el.querySelector('.dplayer'))return false;var cs=getComputedStyle(el);if(cs.position!=='fi",
        "xed'&&cs.position!=='sticky'&&cs.position!=='absolute')return false;var r=el.getBoundingClientRect();if(r.widt",
        "h<window.innerWidth*0.4)return false;if(r.bottom<window.innerHeight-2)return false;if(r.top<window.innerHeight",
        "*0.5)return false;if(r.height<60&&r.height<window.innerHeight*0.08)return false;if(el.tagName==='IFRAME')retur",
        "n true;var im=el.querySelector('img');var vd=el.querySelector('video');var bg=cs.backgroundImage||'';var bgF=f",
        "alse;if(bg.indexOf('url(')>=0){var bm=bg.match(/url\\(['\"]?([^'\")]+)['\"]?\\)/);if(bm&&bm[1]&&isAdUrl(bm[1]))bgF=",
        "true;}var fl=false;var fas=el.querySelectorAll('a[href]');for(var fi=0;fi<fas.length;fi++){if(isAdUrl(fas[fi].",
        "href)){fl=true;break;}}if(!im&&!vd&&!bgF&&!fl)return false;if(cs.position==='absolute'){var fa=false;var abs=e",
        "l.querySelectorAll('a[href]');for(var ai=0;ai<abs.length;ai++){if(isAdUrl(abs[ai].href)){fa=true;break;}}var f",
        "src='';if(im)fsrc=im.currentSrc||im.src||'';if(!vd&&!fa&&!(fsrc&&isAdUrl(fsrc)))return false;}return true;}fun",
        "ction pruneExtraVideos(){var players=document.querySelectorAll('div.dplayer');for(var i=0;i<players.length;i++",
        "){var d=players[i];if(!d.isConnected)continue;var vs=d.querySelectorAll('video');if(vs.length<2)continue;var k",
        "eep=null;for(var k=0;k<vs.length;k++){if(!vs[k].classList.contains('ads_video')){keep=vs[k];break;}}if(!keep)k",
        "eep=vs[0];for(var j=0;j<vs.length;j++){var av=vs[j];if(av===keep)continue;var wp=av.parentElement;if(av.parent",
        "Node)av.parentNode.removeChild(av);if(wp&&wp!==d&&wp.children.length===0&&wp.parentNode)wp.parentNode.removeCh",
        "ild(wp);}}}function isBottomFlowAd(el){if(!el||el===document.body)return false;if(isAgeGate(el))return false;i",
        "f(el.querySelector('video,iframe'))return false;var cs=getComputedStyle(el);if(cs.position==='fixed'||cs.posit",
        "ion==='sticky')return false;var r=el.getBoundingClientRect();if(r.width>=window.innerWidth*0.9&&r.height>=wind",
        "ow.innerHeight*0.9)return false;var _ims0=el.querySelectorAll('img');if(_ims0.length>=10)return false;var _cx=",
        "window.innerWidth/2,_cy=window.innerHeight/2;if(r.left<=_cx&&_cx<=r.right&&r.top<=_cy&&_cy<=r.bottom)return fa",
        "lse;var docBot=r.top+(window.scrollY||0)+r.height;var dh=document.documentElement.scrollHeight||0;if(docBot<dh",
        "-400)return false;if(r.width<window.innerWidth*0.5||r.height<80)return false;var cn=((el.className&&el.classNa",
        "me.baseVal!==undefined)?el.className.baseVal:(el.className||''))+' '+(el.id||'');if(/footer|copyright/i.test(c",
        "n))return false;var ims=el.querySelectorAll('img');for(var i=0;i<ims.length;i++){var s=ims[i].currentSrc||ims[",
        "i].src||'';if(isOpaqueImg(s))return true;}var as=el.querySelectorAll('a[href]');for(var j=0;j<as.length;j++){v",
        "ar a=as[j];if(isAdUrl(a.href)&&a.querySelector('img'))return true;}for(var j2=0;j2<as.length;j2++){var a2=as[j",
        "2];if(foreign(a2.href)){var im2=a2.querySelector('img');if(im2)return true;}}var fbg=cs.backgroundImage||'';if",
        "(fbg.indexOf('url(')>=0){var fbm=fbg.match(/url\\(['\"]?([^'\")]+)['\"]?\\)/);if(fbm&&fbm[1]&&isAdUrl(fbm[1]))retur",
        "n true;}return false;}function __museO_isBottomPornAd(el){if(!el||el===document.body)return false;if(inAgeGate(el))ret",
        "urn false;if(isContent(el))return false;var cs=getComputedStyle(el);var r=el.getBoundingClientRect();var isFix",
        "ed=cs.position==='fixed'||cs.position==='sticky'||cs.position==='absolute';if(isFixed){if(r.bottom<window.inne",
        "rHeight-2)return false;if(r.top<window.innerHeight*0.5)return false;}else{if(r.top<window.innerHeight*0.7)retu",
        "rn false;}if(r.width<window.innerWidth*0.4)return false;if(r.height<40||r.height>300)return false;var t=(el.in",
        "nerText||'');if(!/(约炮|兼职上门|国产自拍|性感少妇|裸聊)/.test(t))return false;if(el.querySelector('img,video'))return true;va",
        "r bg=cs.backgroundImage||'';if(bg.indexOf('url(')>=0)return true;var kids=el.querySelectorAll('*');for(var k=0",
        ";k<kids.length;k++){var kb=getComputedStyle(kids[k]).backgroundImage||'';if(kb.indexOf('url(')>=0)return true;",
        "}return false;}\nfunction isAdImageLink(el){if(!el||el.tagName!=='A')return false;if(inAgeGate(el))return false",
        ";if(isContent(el))return false;var href=el.getAttribute('href')||'';if(!href)return false;if(!foreign(href)&&!",
        "isAdUrl(href))return false;var txt=(el.innerText||'').trim();if(txt.length>8)return false;var cs=getComputedSt",
        "yle(el);var bg=cs.backgroundImage||'';if(bg.indexOf('url(')>=0)return true;var im=el.querySelector('img');if(i",
        "m){var ir=im.getBoundingClientRect();if(ir.width>=100&&ir.height>=60)return true;var src=im.currentSrc||im.src",
        "||'';if(src&&(foreign(src)||isAdUrl(src)))return true;}return false;}\nfunction isAdIframe(el){if(!el||el.tagNa",
        "me!=='IFRAME')return false;if(isAgeGate(el))return false;if(inAgeGate(el))return false;var src=el.src||el.getA",
        "ttribute('src')||'';if(!src)return false;var h='';try{h=new URL(src,location.href).hostname.toLowerCase();}cat",
        "ch(e){}if(h.indexOf('cloudflare')>=0||h.indexOf('hcaptcha')>=0||h.indexOf('recaptcha')>=0)return false;var r=e",
        "l.getBoundingClientRect();if(r.width<100||r.height<40)return false;var ar=r.width/Math.max(1,r.height);if(r.wi",
        "dth>=300&&r.height>=150&&ar>1.5&&ar<1.9)return false;if(el.hasAttribute&&el.hasAttribute('allowfullscreen')&&r",
        ".width>=300&&r.height>=150)return false;if(isAdUrl(src))return true;if(ar>=3)return true;if(!foreign(src)&&!is",
        "AdUrl(src))return false;if(ar>=1.0&&ar<=1.4&&r.width>=250&&r.height>=200)return true;return false;}function __museO_is",
        "FixedBottomIframe(el){if(!el||el.tagName!=='IFRAME')return false;if(isAgeGate(el))return false;if(isContent(el",
        "))return false;var cs=getComputedStyle(el);if(cs.position!=='fixed'&&cs.position!=='absolute'&&cs.position!=='",
        "sticky')return false;var r=el.getBoundingClientRect();if(r.width<window.innerWidth*0.4)return false;if(r.botto",
        "m<window.innerHeight-2)return false;if(r.top<window.innerHeight*0.5)return false;if(r.height<60||r.height>250)",
        "return false;var ar=r.width/Math.max(1,r.height);if(r.width>=300&&r.height>=150&&ar>1.5&&ar<1.9)return false;i",
        "f(el.hasAttribute&&el.hasAttribute('allowfullscreen')&&r.width>=300&&r.height>=150)return false;var src=el.src",
        "||el.getAttribute('src')||'';var h='';try{h=new URL(src,location.href).hostname.toLowerCase();}catch(e){}if(h.",
        "indexOf('cloudflare')>=0||h.indexOf('hcaptcha')>=0||h.indexOf('recaptcha')>=0)return false;if(src&&(foreign(sr",
        "c)||isAdUrl(src)))return true;if(!src)return true;if(ar>=3)return true;return false;}\nfunction fixedBottomAdRo",
        "ot(el){if(!el)return null;if(isAgeGate(el))return null;if(inAgeGate(el))return null;var cur=el,depth=0;while(c",
        "ur&&cur!==document.body&&depth<4){if(isFixedBottomAd(cur))return cur;cur=cur.parentElement;depth++;}return nul",
        "l;}\nfunction __museFbaOrig(el){if(!el||el===document.body)return false;if(isAgeGate(el))return false;if(isCo",
        "ntent(el))return false;var cs=getComputedStyle(el);if(cs.position!=='fixed'&&cs.position!=='absolute'&&cs.posi",
        "tion!=='sticky')return false;var r=el.getBoundingClientRect();if(r.width<window.innerWidth*0.4)return false;if",
        "(r.bottom<window.innerHeight-2)return false;if(r.top<window.innerHeight*0.5)return false;if(r.height<60||r.hei",
        "ght>250)return false;var hasForeign=false;if(el.tagName==='IFRAME'){var fs=el.src||'';if(fs&&(foreign(fs)||isA",
        "dUrl(fs)))hasForeign=true;}var as=el.querySelectorAll('a[href]');for(var j=0;j<as.length;j++){if(foreign(as[j]",
        ".href)){hasForeign=true;break;}}if(!hasForeign){var ims=el.querySelectorAll('img');for(var i=0;i<ims.length;i+",
        "+){var s=ims[i].currentSrc||ims[i].src||'';if(s&&(foreign(s)||isAdUrl(s))){hasForeign=true;break;}}}if(!hasFor",
        "eign){var frs=el.querySelectorAll('iframe');for(var k=0;k<frs.length;k++){var f=frs[k].src||'';if(f&&(foreign(",
        "f)||isAdUrl(f))){hasForeign=true;break;}}}if(!hasForeign){var bg=cs.backgroundImage||'';if(bg.indexOf('url(')>",
        "=0){var bm=bg.match(/url\\(['\"]?([^'\")]+)['\"]?\\)/);if(bm&&bm[1]&&(foreign(bm[1])||isAdUrl(bm[1])))hasForeign=tr",
        "ue;}}if(!hasForeign)return false;var hasVisual=false;if(el.tagName==='IFRAME')hasVisual=true;else if(el.queryS",
        "elector('img'))hasVisual=true;if(!hasVisual){var bg2=cs.backgroundImage||'';if(bg2.indexOf('url(')>=0)hasVisua",
        "l=true;}if(!hasVisual){var kids=el.querySelectorAll('*');for(var k2=0;k2<kids.length;k2++){var kb=getComputedS",
        "tyle(kids[k2]).backgroundImage||'';if(kb.indexOf('url(')>=0){hasVisual=true;break;}}}if(!hasVisual&&el.querySe",
        "lector('iframe'))hasVisual=true;if(!hasVisual)return false;return true;}\nfunction __museO_isFixedBottomImageAd(el){if(",
        "!el||el===document.body)return false;if(isAgeGate(el))return false;if(isChallenge(el))return false;if(isConten",
        "t(el))return false;if(isNavMenu(el))return false;if(el.querySelector&&el.querySelector('video'))return false;v",
        "ar cs=getComputedStyle(el);if(cs.position!=='fixed'&&cs.position!=='absolute'&&cs.position!=='sticky')return f",
        "alse;var r=el.getBoundingClientRect();if(r.width<window.innerWidth*0.4)return false;if(r.bottom<window.innerHe",
        "ight-2)return false;if(r.top<window.innerHeight*0.5)return false;if(r.height<60)return false;var",
        " hasVisual=false;if(el.tagName==='IMG'||el.tagName==='IFRAME')hasVisual=true;else if(el.querySelector&&el.quer",
        "ySelector('img,iframe'))hasVisual=true;if(!hasVisual){var bg=cs.backgroundImage||'';if(bg.indexOf('url(')>=0)h",
        "asVisual=true;}if(!hasVisual){var kids=el.querySelectorAll('*');for(var k=0;k<kids.length;k++){var kb=getCompu",
        "tedStyle(kids[k]).backgroundImage||'';if(kb.indexOf('url(')>=0){hasVisual=true;break;}}}if(!hasVisual)return f",
                "alse;return true;}\n",
                "function __museFbmOrig(el){if(!el||el===document.body)return false;if(el.tagName!==\'IMG\'&&el.tagName!",
                "==\'VIDEO\')return false;if(isAgeGate(el))return false;if(isChallenge(el))return false;if(isContent(el))return f",
                "alse;if(isNavMenu(el))return false;if(el.closest){try{if(el.closest(\'.dplayer\'))return false;}catch(e){}}var c",
                "s=getComputedStyle(el);if(cs.position!==\'fixed\'&&cs.position!==\'absolute\'&&cs.position!==\'sticky\')return false",
                ";var r=el.getBoundingClientRect();if(r.width<window.innerWidth*0.4)return false;if(r.bottom<window.innerHeight",
                "-2)return false;if(r.top<window.innerHeight*0.5)return false;var s=\'\';try{s=el.currentSrc||el.src||\'\';}catch(e",
                "){s=el.src||\'\';}var cross=false;if(s&&(foreign(s)||isAdUrl(s)))cross=true;var click=false;if(el.getAttribute){",
                "try{if(el.getAttribute(\'onclick\'))click=true;}catch(e2){}}if(!click){try{if(el.onclick)click=true;}catch(e3){}",
                "}if(!cross&&!click)return false;return true;}\n",
                "function isImageCard(c){if(!c||c.nodeType!==1)return false;if(c.tagName===\'IMG\')return fals",
        "e;var hasImg=false;var ch=c.children;for(var i=0;i<ch.length;i++){if(ch[i].tagName===\'IMG\'){hasImg=true;break;",
        "}}if(!hasImg){var b=getComputedStyle(c).backgroundImage||\'\';if(b.indexOf(\'url(\')>=0)hasImg=true;}if(!hasImg)re",
        "turn false;return txt(c).length<=16;}\nfunction __museO_isFixedBottomImageCardRow(el){if(!el||el===document.body)return",
        " false;if(isAgeGate(el)||inAgeGate(el))return false;if(isChallenge(el))return false;if(isContent(el))return fa",
        "lse;if(el.tagName===\'NAV\')return false;if(el.closest){try{if(el.closest(\'nav,[role=\"navigation\"]\'))return fals",
        "e;}catch(e){}}var isClose=function(n){if(!n||n.nodeType!==1)return false;var t=((n.textContent||\'\')+(n.value||",
        "\'\')).replace(/\\s+/g,\'\');if(t===\'\\u00d7\'||t===\'\\u2715\'||t===\'\\u2716\'||t===\'\\u2573\'||t===\'x\'||t===\'X\'||t===\'\\u51",
        "73\\u95ed\')return true;var s=((n.id||\'\')+\' \'+((n.className&&n.className.baseVal!==undefined)?n.className.baseVa",
        "l:(n.className||\'\'))+\' \'+(n.getAttribute?n.getAttribute(\'aria-label\')||\'\':\'\')).toLowerCase();if(s.indexOf(\'clo",
        "se\')>=0||s.indexOf(\'dismiss\')>=0)return true;return false;};if(el.querySelector&&el.querySelector(\'video,.dpla",
        "yer\'))return false;if(el.querySelector){if(el.querySelector(\'form,select,textarea\'))return false;var bs=el.que",
        "rySelectorAll(\'button,input\');for(var bi=0;bi<bs.length;bi++){if(bs[bi].tagName===\'INPUT\'&&(bs[bi].type||\'\').t",
        "oLowerCase()===\'hidden\')continue;if(!isClose(bs[bi]))return false;}}var an=el,depth=0,found=false;while(an&&an",
        "!==document.body&&depth<=2){var cs=getComputedStyle(an);if(cs.position===\'fixed\'||cs.position===\'absolute\'||cs",
        ".position===\'sticky\'){found=true;break;}an=an.parentElement;depth++;}if(!found)return false;var r=an.getBoundi",
        "ngClientRect();if(r.width<window.innerWidth*0.02||r.height<window.innerHeight*0.01)return false;if(r.bottom<wi",
        "ndow.innerHeight-2)return false;if(r.top<window.innerHeight*0.5)return false;var as=el.querySelectorAll(\'a[hre",
        "f]\');for(var i=0;i<as.length;i++){var h=as[i].getAttribute(\'href\')||\'\';if(isPlaceholderHref(h))continue;if(!fo",
        "reign(as[i].href))return false;}var cards=0;var kids=el.children;for(var k=0;k<kids.length;k++){if(kids[k].tag",
        "Name===\'BUTTON\'||kids[k].tagName===\'INPUT\')continue;if(isClose(kids[k]))continue;if(isImageCard(kids[k])){card",
        "s++;continue;}var gcs=kids[k].children;for(var g=0;g<gcs.length;g++){if(gcs[g].tagName===\'BUTTON\'||gcs[g].tagN",
        "ame===\'INPUT\')continue;if(isClose(gcs[g]))continue;if(isImageCard(gcs[g]))cards++;}}if(cards<2)return false;re",
        "turn true;}\nfunction hideSpriteBarGroup(){var hidden=0;var isSpriteLike=function(el){if(!el||el.nodeType!==1||",
        "el===document.body)return false;var tag=el.tagName;if(tag===\'IMG\'||tag===\'VIDEO\'||tag===\'BUTTON\'||tag===\'INPUT",
        "\'||tag===\'FORM\'||tag===\'SELECT\'||tag===\'TEXTAREA\'||tag===\'A\'||tag===\'IFRAME\'||tag===\'SCRIPT\'||tag===\'STYLE\'||t",
        "ag===\'NAV\')return false;try{if(isContent(el))return false;if(isAgeGate(el)||inAgeGate(el))return false;if(isCh",
        "allenge(el))return false;if(el.closest){var nv=el.closest(\'nav,[role=\"navigation\"]\');if(nv)return false;}}catc",
        "h(e){return false;}if(txt(el).length>0)return false;if(el.children&&el.children.length>0)return false;if(el.qu",
        "erySelector&&el.querySelector(\'a[href],img,video,button,input,form,select,textarea,iframe\'))return false;var c",
        "s;try{cs=getComputedStyle(el);}catch(e2){return false;}if(!cs)return false;var pos=cs.position;if(pos!==\'fixed",
        "\'&&pos!==\'absolute\'&&pos!==\'sticky\')return false;if(__museFlowPos(el))return false;var bg=cs.backgroundImage||\'\';if(bg.indexOf(\'url(\')<0)return ",
        "false;var r=el.getBoundingClientRect();if(r.width<window.innerWidth*0.02||r.height<window.innerHeight*0.01)ret",
        "urn false;return true;};var isSeed=function(el){if(!isSpriteLike(el))return false;var r=el.getBoundingClientRe",
        "ct();if(r.bottom<window.innerHeight-2)return false;if(r.top<window.innerHeight*0.5)return false;return true;};",
        "var fire=function(el,type){try{el.dispatchEvent(new Event(type));return;}catch(e){}try{var ev=document.createE",
        "vent(\'Event\');ev.initEvent(type,false,false);el.dispatchEvent(ev);}catch(e2){}};var removeSpriteStyle=function",
        "(tag){var low=tag.toLowerCase();var styles=document.querySelectorAll(\'style\');for(var s=0;s<styles.length;s++)",
        "{var st=styles[s];var tx=st.textContent||\'\';if(tx.length>2000)continue;var lx=tx.toLowerCase();if(lx.indexOf(l",
        "ow)<0)continue;if(lx.indexOf(\'background-image\')<0)continue;if(lx.indexOf(\'url(\')<0)continue;if(st.parentNode)",
        "st.parentNode.removeChild(st);}};try{var body=document.body;if(!body)return 0;var kids=body.children;if(!kids|",
        "|kids.length===0)return 0;var groups={};var order=[];var i,j,k;for(i=0;i<kids.length;i++){var t=kids[i].tagNam",
        "e;if(!groups[t]){groups[t]=[];order.push(t);}groups[t].push(kids[i]);}for(var g=0;g<order.length;g++){var tagG",
        "=order[g];var members=groups[tagG];var likes=[];var seeds=0;var top=1000000000;for(j=0;j<members.length;j++){v",
        "ar m=members[j];if(isSpriteLike(m)){likes.push(m);var rr=m.getBoundingClientRect();if(rr.top<top)top=rr.top;if",
        "(isSeed(m))seeds++;}}if(seeds<4||likes.length<4)continue;var barH=window.innerHeight-top;var closeEl=null;var ",
        "tol=window.innerHeight*0.05;for(k=0;k<kids.length;k++){var c=kids[k];if(c.tagName===tagG)continue;if(groups[c.",
        "tagName].length!==1)continue;var ct=c.tagName;if(ct===\'IMG\'||ct===\'VIDEO\'||ct===\'BUTTON\'||ct===\'INPUT\'||ct===\'",
        "FORM\'||ct===\'SELECT\'||ct===\'TEXTAREA\'||ct===\'A\'||ct===\'IFRAME\'||ct===\'SCRIPT\'||ct===\'STYLE\'||ct===\'NAV\')contin",
        "ue;if(txt(c).length>0)continue;if(c.children&&c.children.length>0)continue;if(c.querySelector&&c.querySelector",
        "(\'a[href],img,video,button,input,form,select,textarea,iframe\'))continue;var bad=false;try{if(isContent(c)||isA",
        "geGate(c)||inAgeGate(c)||isChallenge(c))bad=true;}catch(e3){bad=true;}if(bad)continue;var cs2;try{cs2=getCompu",
        "tedStyle(c);}catch(e4){continue;}if(!cs2)continue;var pos2=cs2.position;if(pos2!==\'fixed\'&&pos2!==\'absolute\'&&",
        "pos2!==\'sticky\')continue;var bg2=cs2.backgroundImage||\'\';if(bg2.indexOf(\'url(\')<0)continue;var r2=c.getBoundin",
        "gClientRect();if(r2.width<=0||r2.height<=0)continue;if(r2.bottom>=window.innerHeight-2)continue;if(r2.bottom<t",
        "op-tol||r2.bottom>top+tol)continue;closeEl=c;break;}if(closeEl){fire(closeEl,\'touchstart\');if(closeEl.isConnec",
        "ted)fire(closeEl,\'click\');}for(j=0;j<likes.length;j++){likes[j].style.display=\'none\';hidden++;}if(likes.length",
        ">0)noteHide(\'hideSpriteBarGroup\',likes[0]);removeSpriteStyle(tagG);var pb=body.style.paddingBottom||\'\';if(pb){",
        "var n=parseInt(pb,10);if(!isNaN(n)&&Math.abs(n-barH)<=2)body.style.paddingBottom=\'\';}}}catch(e){}return hidden",
        ";}\nfunction __museO_isGenericBottomBanner(el){if(!el||el===document.body)return false;if(isAgeGate(el)",
        ")return false;if(isChallenge(el))return false;if(isContent(el))return false;if(isNavMenu(el))return false;if(e",
        "l.querySelector&&el.querySelector('video'))return false;var cs=getComputedStyle(el);if(cs.position!=='fixed'&&",
        "cs.position!=='absolute'&&cs.position!=='sticky')return false;var r=el.getBoundingClientRect();if(r.width<wind",
        "ow.innerWidth*0.4)return false;if(r.bottom<window.innerHeight-60)return false;if(r.top<window.innerHeight*0.5)",
        "return false;if(r.height<60||r.height>250)return false;var hasForeign=false;if(el.tagName==='IFRAME'){var fs=e",
        "l.src||'';if(fs&&foreign(fs))hasForeign=true;}var as=el.querySelectorAll('a[href]');for(var j=0;j<as.length;j+",
        "+){if(foreign(as[j].href)){hasForeign=true;break;}}if(!hasForeign){var ims=el.querySelectorAll('img');for(var ",
        "i=0;i<ims.length;i++){var s=ims[i].currentSrc||ims[i].src||'';if(s&&foreign(s)){hasForeign=true;break;}}}if(!h",
        "asForeign){var frs=el.querySelectorAll('iframe');for(var k=0;k<frs.length;k++){var f=frs[k].src||'';if(f&&fore",
        "ign(f)){hasForeign=true;break;}}}if(!hasForeign)return false;var hasVisual=false;if(el.tagName==='IFRAME')hasV",
        "isual=true;else if(el.querySelector('img'))hasVisual=true;if(!hasVisual){var bg2=cs.backgroundImage||'';if(bg2",
        ".indexOf('url(')>=0)hasVisual=true;}if(!hasVisual){var kids=el.querySelectorAll('*');for(var k2=0;k2<kids.leng",
        "th;k2++){var kb=getComputedStyle(kids[k2]).backgroundImage||'';if(kb.indexOf('url(')>=0){hasVisual=true;break;",
        "}}}if(!hasVisual&&el.querySelector('iframe'))hasVisual=true;if(!hasVisual)return false;return true;}\nvar __mus",
        "eSameHostStats=null;function sameHostLinkStats(){if(__museSameHostStats)return __museSameHostStats;var as=docu",
        "ment.querySelectorAll('a[href]');var same=0,total=0;for(var i=0;i<as.length;i++){var h=as[i].getAttribute('hre",
        "f')||'';if(isPlaceholderHref(h))continue;total++;if(!foreign(as[i].href))same++;}__museSameHostStats={same:sam",
        "e,total:total};return __museSameHostStats;}\nfunction isGenericMidBanner(el){if(!el||el===document.body)return ",
        "false;var __st=sameHostLinkStats();if(__st.same<2||__st.same*10<__st.total)return false;if(isAgeGate(el))retur",
        "n false;if(isChallenge(el))return false;if(isContent(el))return false;if(isNavMenu(el))return false;if(el.quer",
        "ySelector&&el.querySelector('video'))return false;if(el.querySelector&&el.querySelector('iframe'))return false",
        ";var cs=getComputedStyle(el);if(cs.position==='fixed'||cs.position==='sticky')return false;var r=el.getBoundin",
        "gClientRect();if(r.width<window.innerWidth*0.02||r.height<window.innerHeight*0.01)return false;var pe=el.paren",
        "tElement;if(!pe)return false;var pr=pe.getBoundingClientRect();if(r.width<pr.width*0.8)return false;var gp=pe.",
        "parentElement;if(gp){var gr=gp.getBoundingClientRect();if(pr.width<gr.width*0.5)return false;}var hasForeign=f",
        "alse;var as=el.querySelectorAll('a[href]');for(var j=0;j<as.length;j++){var h=as[j].getAttribute('href')||'';i",
        "f(isPlaceholderHref(h))continue;if(foreign(as[j].href))hasForeign=true;else return false;}if(!hasForeign)retur",
        "n false;var hasVisual=false;if(el.querySelector('img'))hasVisual=true;if(!hasVisual){var bg=cs.backgroundImage",
        "||'';if(bg.indexOf('url(')>=0)hasVisual=true;}if(!hasVisual){var kids=el.querySelectorAll('*');for(var k2=0;k2",
        "<kids.length;k2++){var kb=getComputedStyle(kids[k2]).backgroundImage||'';if(kb.indexOf('url(')>=0){hasVisual=t",
        "rue;break;}}}if(!hasVisual)return false;return true;}\nfunction isFixedTopBanner(el){if(!el||el===document.body",
        ")return false;if(isAgeGate(el))return false;if(isChallenge(el))return false;if(isContent(el))return false;if(i",
        "sNavMenu(el))return false;if(el.querySelector&&el.querySelector('video'))return false;var cs=getComputedStyle(",
        "el);if(cs.position!=='fixed')return false;var r=el.getBoundingClientRect();if(r.width<window.innerWidth*0.4)re",
        "turn false;if(r.bottom>=window.innerHeight-60)return false;if(r.height<60||r.height>250)return false;var hasFo",
        "reign=false;var as=el.querySelectorAll('a[href]');for(var j=0;j<as.length;j++){if(foreign(as[j].href)){hasFore",
        "ign=true;break;}}if(!hasForeign){var ims=el.querySelectorAll('img');for(var i=0;i<ims.length;i++){var s=ims[i]",
        ".currentSrc||ims[i].src||'';if(s&&foreign(s)){hasForeign=true;break;}}}if(!hasForeign)return false;var hasVisu",
        "al=false;if(el.querySelector('img'))hasVisual=true;if(!hasVisual){var bg=cs.backgroundImage||'';if(bg.indexOf(",
        "'url(')>=0)hasVisual=true;}if(!hasVisual){var kids=el.querySelectorAll('*');for(var k2=0;k2<kids.length;k2++){",
        "var kb=getComputedStyle(kids[k2]).backgroundImage||'';if(kb.indexOf('url(')>=0){hasVisual=true;break;}}}if(!ha",
        "sVisual&&el.querySelector('iframe'))hasVisual=true;if(!hasVisual)return false;return true;}\nfunction isAdLinkG",
        "rid(el){if(!el||el===document.body)return false;if(isAgeGate(el))return false;if(isContent(el))return false;if",
        "(el.querySelector('video,iframe'))return false;if(el.querySelector('p'))return false;var as=el.querySelectorAl",
        "l('a[href]');if(as.length<8)return false;var total=0,foreignCount=0,shortText=0;for(var i=0;i<as.length;i++){v",
        "ar a=as[i];var href=a.getAttribute('href')||'';if(!href)continue;total++;if(foreign(href))foreignCount++;var t",
        "=txt(a);if(t.length>0&&t.length<=6)shortText++;}if(total<8)return false;if(foreignCount<total*0.7)return false",
        ";if(shortText<total*0.7)return false;return true;}\nfunction isBannerAd(a){if(!a||a===document.body)return fals",
        "e;if(inAgeGate(a))return false;if(isContent(a))return false;var href=a.getAttribute('href')||'';if(!href)retur",
        "n false;if(!foreign(href))return false;var im=a.querySelector('img');if(!im)return false;if(txt(a).length>8)re",
        "turn false;var r=im.getBoundingClientRect();if(r.width<window.innerWidth*0.4)return false;if(r.height<20)retur",
        "n false;return true;}\nfunction __museO_isFloatAd(el){if(!el||el===document.body)return false;if(isAgeGate(el))return f",
        "alse;if(el.querySelector('.dplayer'))return false;var cs=getComputedStyle(el);if(cs.position!=='fixed'&&cs.pos",
        "ition!=='absolute')return false;var r=el.getBoundingClientRect();if(r.width>=window.innerWidth*0.6)return fals",
        "e;if(r.height>=window.innerHeight*0.4)return false;if(r.width<20||r.height<20)return false;if(r.bottom<window.",
        "innerHeight-120)return false;if(r.top<window.innerHeight*0.4)return false;var hasClose=false;var cbs=el.queryS",
        "electorAll('[class*=\"close\"],[id*=\"close\"]');if(cbs.length>0)hasClose=true;if(!hasClose){var t0=txt(el);if(t0.",
        "indexOf('\\u00d7')>=0||t0.indexOf('\\u2715')>=0||t0.indexOf('\\u2573')>=0)hasClose=true;}if(!hasClose)return fals",
        "e;var hasCarousel=false;var t=txt(el);if(/\\d+\\s*\\/\\s*\\d+/.test(t))hasCarousel=true;if(!hasCarousel){var pg=el.",
        "querySelectorAll('[class*=\"pagination\"],[class*=\"swiper-pagination\"],[class*=\"dot\"],[class*=\"dots\"],[class*=\"i",
        "ndicator\"]');if(pg.length>0)hasCarousel=true;}var hasForeign=false;var as=el.querySelectorAll('a[href]');for(v",
        "ar i=0;i<as.length;i++){var h=as[i].href||'';if(h&&(foreign(h)||isAdUrl(h))){hasForeign=true;break;}}if(!hasFo",
        "reign){var ims=el.querySelectorAll('img');for(var j=0;j<ims.length;j++){var s2=ims[j].currentSrc||ims[j].src||",
        "'';if(s2&&(foreign(s2)||isAdUrl(s2))){hasForeign=true;break;}}}if(!hasForeign&&el.tagName==='A'){var h0=el.hre",
        "f||'';if(h0&&(foreign(h0)||isAdUrl(h0)))hasForeign=true;}if(hasForeign||hasCarousel)return true;return false;}",
        "function isAdClose(cls){var t=(' '+cls+' ').toLowerCase().split(/[\\s_-]+/);var a=false,c=false;for(var i=0;i<t",
        ".length;i++){if(t[i]==='ad'||t[i]==='ads')a=true;if(t[i].indexOf('close')>=0)c=true;}return a&&c;}window.__mus",
        "eLastTap=0;window.__museTapImg=false;document.addEventListener('click',function(e){window.__museLastTap=Date.n",
        "ow();var t=e?e.target:null;var ti=false;if(t&&t.closest){if(t.closest('img'))ti=true;else{var a=t.closest('a')",
        ";if(a&&a.querySelector('img'))ti=true;}}window.__museTapImg=ti;},true);function recentTap(){return (Date.now()",
        "-(window.__museLastTap||0))<1500;}function isClickTrap(el){if(!el||el===document.body)return false;if(el.query",
        "Selector('video,iframe,img'))return false;if(txt(el).length>0)return false;var cs=getComputedStyle(el);if(cs.p",
        "osition!=='fixed')return false;var op=parseFloat(cs.opacity);if(!(op<0.05))return false;var r=el.getBoundingCl",
        "ientRect();if(r.width<window.innerWidth*0.02&&r.height<window.innerHeight*0.02)return false;return true;}funct",
        "ion isOpaqueModal(el){if(!el||el===document.body)return false;if(el.__museLb)return false;if(isAgeGate(el))ret",
        "urn false;if(isChallenge(el))return false;if(isNavMenu(el))return false;if(el.querySelector('video,iframe'))re",
        "turn false;var cs=getComputedStyle(el);if(cs.position!=='fixed'&&cs.position!=='absolute')return false;var r=e",
        "l.getBoundingClientRect();if(r.width<window.innerWidth*0.4&&r.height<window.innerHeight*0.5)return false;var i",
        "ms=el.querySelectorAll('img');var hasOpaque=false;for(var i=0;i<ims.length;i++){var s=ims[i].currentSrc||ims[i",
        "].src||'';if(isOpaqueImg(s)){var __oir=ims[i].getBoundingClientRect();if(__oir.width>=window.innerWidth*0.4||__oir.height>=window.innerHeight*0.25){hasOpaque=true;break;}}}if(!hasOpaque)return false;if(recentTap()&&window.__museTa",
        "pImg){el.__museLb=1;return false;}return true;}function isBigOverlay(el){if(!el||el===document.body)return fal",
        "se;if(el.__museLb)return false;if(isAgeGate(el))return false;if(isChallenge(el))return false;if(isNavMenu(el))",
        "return false;if(el.querySelector('video,iframe'))return false;var cs=getComputedStyle(el);if(cs.position!=='fi",
        "xed'&&cs.position!=='absolute')return false;var r=el.getBoundingClientRect();if(r.width<window.innerWidth*0.8|",
        "|r.height<window.innerHeight*0.7)return false;if(!el.querySelector('img'))return false;if(recentTap()&&window.",
        "__museTapImg){el.__museLb=1;return false;}return true;}function preRollBox(cd){var n=cd;while(n&&n!==document.",
        "body){if(n.querySelector&&n.querySelector('video'))return n;n=n.parentElement;}return cd.parentElement||cd;}fu",
        "nction adOverlay(cd,box){if(!box||!cd)return null;var v=box.querySelector('video');if(!v)return null;var cur=c",
        "d;while(cur.parentElement&&cur.parentElement!==box){cur=cur.parentElement;}if(cur===cd)return null;if(cur.cont",
        "ains&&cur.contains(v))return null;return cur;}function clickNeutral(el){if(!el)return;var oo=window.open;try{w",
        "indow.open=function(){return null;};el.click();}catch(e){}try{window.open=oo;}catch(e){}}function killPreRollO",
        "ne(cd){if(!cd||!cd.isConnected)return;var box=preRollBox(cd);if(!box)return;var ov=adOverlay(cd,box);var scope",
        "=ov||box;var img=scope.querySelector('.dplayer-pre-img');if(!img){var ims=scope.querySelectorAll('img'),best=n",
        "ull,ba=0;for(var i=0;i<ims.length;i++){var r=ims[i].getBoundingClientRect(),a=r.width*r.height;if(a>ba){ba=a;b",
        "est=ims[i];}}img=best;}if(img)clickNeutral(img);var cd2=cd,box2=box,ov2=ov,img2=img;setTimeout(function(){if(!",
        "cd2.isConnected)return;if(ov2&&ov2.parentNode){ov2.parentNode.removeChild(ov2);}else{var ns=box2.querySelector",
        "All('.dplayer-pre-bg,.dplayer-pre-img,.dplayer-pre-countdown');for(var k=0;k<ns.length;k++){if(ns[k].parentNod",
        "e)ns[k].parentNode.removeChild(ns[k]);}var vs=box2.querySelectorAll('video');for(var vi=1;vi<vs.length;vi++){v",
        "ar av=vs[vi];var wp=av.parentElement;if(av.parentNode)av.parentNode.removeChild(av);if(wp&&wp!==box2&&wp.child",
        "ren.length===0&&wp.parentNode)wp.parentNode.removeChild(wp);}if(img2&&img2.parentNode){var ip=img2.parentEleme",
        "nt;img2.parentNode.removeChild(img2);if(ip&&ip!==box2&&ip.children.length===0&&ip.parentNode)ip.parentNode.rem",
        "oveChild(ip);}if(cd2.parentNode)cd2.parentNode.removeChild(cd2);}box2.classList.remove('dplayer-pre-playing');",
        "box2.classList.remove('dplayer-pre-clickable');var v=box2.querySelector('video');if(v){try{v.play();}catch(e){",
        "}}},200);}function killPreRoll(){try{__museAdStructInit();}catch(e){}var cds=document.querySelectorAll('.dplayer-pre-countdown');for(var i=0;i<cds",
        ".length;i++){killPreRollOne(cds[i]);}var els=document.querySelectorAll((location.hostname||'').indexOf('xhamster')>=0?'div,span,button,a':'div,span,button');for(var j=0;j<els.le",
        "ngth;j++){var el2=els[j];if(!el2.isConnected)continue;if(el2.querySelector('video,iframe'))continue;var t=txt(",
        "el2);if(t.length>16)continue;if(/^(广告)?(\\d{1,2}:\\d{2}|\\d+s?|\\d+秒)后(自动)?(关闭|关)$/.test(t)){killPreRollOne(el2);}",
        "else if(__museSkipRe().test(t)){/*2026-11-29 C/D：跳过按钮多语言（简繁日英韩，可带倒计时数字）；倒计时未完不点、完了再点；贴片视频静音跳到结尾*/if(/^Skip(in)?([›»>▶⏭→]{1,3}|…|\\.{3})?$/i.test(t.replace(/\\d+(seconds?|secs?|s|秒)?/gi,''))&&!__museSkipBox(el2))continue;try{__museAdVidSkip(el2,'跳过按钮:'+t);}catch(e){}if(__museSkipCd(el2)){__museSkipWatch(el2);continue;}__museSkipClick(el2);}}}function __museSkipRe(){return /^(\\d{1,2}(seconds?|secs?|s|秒)?)?(跳过广告|跳過廣告|広告をスキップ(する)?|Skip(Ads?)?(in)?|광고건너뛰기)(\\d{1,2}(seconds?|secs?|s|秒)?)?([›»>▶⏭→]{1,3}|…|\\.{3})?$/i;}function __museSkipClick(el){var h=el.tagName==='A'?(el.getAttribute('href')||''):'';if(el.tagName!=='A'||h.indexOf('javascript:')===0)clickNeutral(el);}function __museSkipCd(el){var t=txt(el);if(/\\d/.test(t))return true;var p=el.parentElement;if(p){var pt=txt(p);if(pt.length<=20&&__museSkipRe().test(pt)&&/\\d/.test(pt))return true;}try{if(__museSkipSideCd(el))return true;}catch(e){}return false;}/*2026-11-30 贴片1-3批：播放器框内独立倒计时短元素（如「15 sec」）也算倒计时未完*/function __museSkipSideCd(el){var box=__museSkipBox(el);if(!box)return false;var es=box.querySelectorAll('div,span,p,b,i,em,strong,small,label');for(var i=0;i<es.length&&i<400;i++){var e=es[i];if(e===el||el.contains(e)||e.contains(el))continue;if(e.children.length>0)continue;var t=txt(e);if(!t||t.length>14)continue;if(!/^\\d{1,2}(seconds?|secs?|s|秒)$/i.test(t)&&!/^(可在)?\\d{1,2}(秒|s)后?(可)?(跳过|跳過)(广告|廣告)?$/i.test(t))continue;var r=e.getClientRects();if(!r||!r.length)continue;var cs=null;try{cs=getComputedStyle(e);}catch(x){}if(cs&&(cs.visibility==='hidden'||cs.display==='none'))continue;return true;}return false;}function __museSkipWatch(el){if(el.__museSkW)return;el.__museSkW=1;var n=0;var iv=setInterval(function(){n++;if(n>60||!el.isConnected){clearInterval(iv);return;}try{__museAdVidSkip(el,'跳过按钮(倒计时)');}catch(e){}try{if(!__museSkipCd(el)&&__museSkipRe().test(txt(el))){clearInterval(iv);__museSkipClick(el);}}catch(e){}},1000);}function __museSkipBox(el){var a=el.parentElement;for(var d=0;d<8&&a&&a!==document.body;d++){if(a.querySelector('video'))return a;a=a.parentElement;}return null;}function __museDeclStreams(){var out=[];function add(v){if(typeof v==='string'){if(/^https?:\\/\\//i.test(v))out.push(v);}else if(v&&typeof v==='object'&&v.length!==undefined){for(var i=0;i<v.length&&i<20;i++)add(v[i]);}}try{var sd=window.stream_data;if(sd&&typeof sd==='object'){for(var k in sd){if(Object.prototype.hasOwnProperty.call(sd,k))add(sd[k]);}}}catch(e){}try{var fv=window.flashvars;if(fv&&typeof fv==='object'){for(var k2 in fv){if(/^video_(alt_)?url/i.test(k2))add(String(fv[k2]||'').replace(/^function\\/0\\//,''));}}}catch(e){}/*2026-11-30 贴片1-3批：XVideos 播放器 html5player.setVideoHLS/UrlHigh/UrlLow 声明（只正则抽字符串、不执行；按页缓存、script 数变才重算）*/try{if(window.html5player){var ss=document.scripts;if(window.__museXvN!==ss.length){window.__museXvN=ss.length;var xs=[];for(var xi=0;xi<ss.length&&xi<400;xi++){var sx=ss[xi];if(sx.src)continue;var tx=sx.text||'';if(tx.indexOf('html5player.setVideo')<0)continue;var re=/html5player\\.setVideo(HLS|UrlHigh|UrlLow)\\(\\s*['\\x22]([^'\\x22]+)['\\x22]/g;var mm;while((mm=re.exec(tx))&&xs.length<6)xs.push(mm[2]);}window.__museXvD=xs;}var xd=window.__museXvD||[];for(var xj=0;xj<xd.length;xj++)add(xd[xj]);}}catch(e){}/*Eporner：页面同步声明 EP.video.player.vid，正片各档由站方 /xhr/video 下发、均在站方同主域 CDN，故登记本页主机*/try{var ep=window.EP&&window.EP.video&&window.EP.video.player;if(ep&&typeof ep.vid==='string'&&/^[A-Za-z0-9]{6,16}$/.test(ep.vid))add(location.protocol+'//'+location.hostname+'/');}catch(e){}try{var pls=document.querySelectorAll('link[rel=preload]');for(var pi=0;pi<pls.length;pi++){var ph=pls[pi].getAttribute('href')||'';if(ph.indexOf('.m3u8')>=0&&/^https?:\\/\\//i.test(ph))add(ph);}}catch(e){}return out;}function __museRegDom(h){var p=String(h||'').toLowerCase().split('.');return p.length>=2?p.slice(-2).join('.'):String(h||'').toLowerCase();}function __museIsDecl(s,dec){if(!dec.length)return false;var ns=String(s).split('#')[0].split('?')[0];var hs='';try{hs=new URL(s,location.href).hostname;}catch(e){}for(var i=0;i<dec.length;i++){var d=dec[i];if(String(d).split('#')[0].split('?')[0]===ns)return true;try{if(hs&&__museRegDom(new URL(d).hostname)===__museRegDom(hs))return true;}catch(e){}}return false;}function __museAdVidSkip(el,why){var box=__museSkipBox(el);if(!box)return;var vs=box.querySelectorAll('video');for(var i=0;i<vs.length;i++){try{__museAdOne(vs[i],why);}catch(e){}}}/*2026-11-29 贴片按结构认（不看文字）：页面有站方声明正片地址时，正在播、地址非声明且非同主域的视频=贴片广告→静音跳尾（被拉回则16倍速），换回正片地址恢复声音/倍速/附属元素；跳过按钮按「播放器框内短文字+倒计时数字消失」认；外链CTA与短角标在贴片期间隐藏*/function __museAdStructInit(){if(window.__museAdSI)return;window.__museAdSI=1;var n=0;var iv=setInterval(function(){n++;if(n>170){clearInterval(iv);return;}try{var vs=document.getElementsByTagName('video');for(var i=0;i<vs.length;i++){try{__museAdOne(vs[i],'定时');}catch(e){}}}catch(e){}},700);try{var h=function(ev){var t=ev&&ev.target;if(t&&t.tagName==='VIDEO'){try{__museAdOne(t,'事件:'+ev.type);}catch(e){}}};var ks=['play','playing','loadedmetadata','durationchange','loadstart','emptied'];for(var k=0;k<ks.length;k++)document.addEventListener(ks[k],h,true);document.addEventListener('ended',function(ev){var t=ev&&ev.target;if(t&&t.tagName==='VIDEO'&&t.__museAdSrc){try{__museAdResume(t);}catch(e){}}},true);}catch(e){}}function __museAdIsAd(v,s){if(!s||/^(blob|data|mediasource):/i.test(s))return false;var dec=__museDeclStreams();if(!dec.length)return false;if(__museIsDecl(s,dec))return false;if(v.closest&&v.closest('a[href]'))return false;if(inAgeGate(v))return false;try{if(isChallenge(v.parentElement||v))return false;}catch(e){}return true;}function __museAdOne(v,why){if(!v||v.tagName!=='VIDEO')return;var s='';try{s=v.currentSrc||v.src||'';}catch(e){}var ad=__museAdIsAd(v,s);if(v.__museAdSrc&&v.__museAdSrc!==s){if(!s)return;if(!ad){__museAdRestore(v);return;}v.__museAdSrc='';}if(!ad)return;if(v.paused)return;if(v.__museAdSrc!==s){if(v.__museAdMu===undefined){v.__museAdMu=!!v.muted;v.__museAdRate=v.playbackRate||1;}v.__museAdSrc=s;v.__museAdN=0;try{if(window.museClickGuard&&window.museClickGuard.mark)window.museClickGuard.mark(String(s).slice(0,300),String(location.href||''),String(why).slice(0,60),'preroll');}catch(e){}}try{v.muted=true;}catch(e){}try{__museAdBox(v);}catch(e){}var du=v.duration;if(!(du>0)||!isFinite(du))return;if(v.currentTime<du-0.5){v.__museAdN++;if(v.__museAdN<=2){try{v.currentTime=du;}catch(e){}}else{try{if(v.playbackRate<16)v.playbackRate=16;}catch(e){}}}}function __museAdRestore(v){try{if(v.__museAdMu===false)v.muted=false;}catch(e){}try{var r=v.__museAdRate||1;if(v.playbackRate!==r)v.playbackRate=r;}catch(e){}v.__museAdSrc='';v.__museAdMu=undefined;v.__museAdRate=undefined;var hs=v.__museAdHid||[];for(var i=0;i<hs.length;i++){try{hs[i].style.removeProperty('visibility');}catch(e){}}v.__museAdHid=[];__museAdResume(v);}function __museAdResume(v){var n=0;var iv=setInterval(function(){n++;if(n>12){clearInterval(iv);return;}try{var vs=document.getElementsByTagName('video');var mainPlaying=false;for(var i=0;i<vs.length;i++){var x=vs[i];if(!x.isConnected)continue;var s='';try{s=x.currentSrc||x.src||'';}catch(e){}if(!s||x.__museAdSrc)continue;if(__museAdIsAd(x,s))continue;if(!x.paused){mainPlaying=true;continue;}if(x.readyState>0&&!x.ended&&x.currentTime<2){try{var p=x.play();if(p&&p.catch)p.catch(function(){});}catch(e){}}}if(mainPlaying){clearInterval(iv);}}catch(e){}},500);}function __museVidBox(v){var b=v.parentElement;if(!b)return null;for(var d=0;d<6;d++){var p=b.parentElement;if(!p||p===document.body||p===document.documentElement)break;if(isContent(p))break;b=p;}return b;}function __museAdBox(v){var box=__museVidBox(v);if(!box)return;var scope=[box];var sb=box.nextElementSibling;for(var q=0;q<2&&sb;q++){scope.push(sb);sb=sb.nextElementSibling;}for(var si=0;si<scope.length;si++){var as=scope[si].tagName==='A'?[scope[si]]:scope[si].querySelectorAll('a[href]');for(var i=0;i<as.length;i++){var a=as[i];if(!a.isConnected||a.__museAdCta)continue;if(a.contains(v))continue;if(inAgeGate(a))continue;try{if(isChallenge(a))continue;}catch(e){}var h=a.getAttribute('href')||'';if(isPlaceholderHref(h))continue;if(!foreign(a.href)||(typeof sameBrand==='function'&&sameBrand(a.href)))continue;if(isContent(a))continue;if(txt(a).length>40)continue;a.__museAdCta=1;try{a.style.setProperty('display','none','important');}catch(e){}}}var els=box.querySelectorAll('div,span,button,a,p');for(var j=0;j<els.length;j++){var el=els[j];if(!el.isConnected||el.querySelector('video,iframe,input,select,textarea'))continue;var t=txt(el);if(!t||t.length>24)continue;var leaf=true;for(var c=0;c<el.children.length;c++){if(txt(el.children[c])===t){leaf=false;break;}}if(!leaf)continue;var hasD=/\\d/.test(t);var idc=((el.id||'')+' '+(typeof el.className==='string'?el.className:'')).toLowerCase();if(t.length<=3&&!hasD&&idc.indexOf('skip')<0&&!__museSkipRe().test(t)){var cs=null;try{cs=getComputedStyle(el);}catch(e){}if(cs&&(cs.position==='absolute'||cs.position==='fixed')&&!el.querySelector('button,[role=button],svg')&&el.tagName!=='BUTTON'){if(el.style.visibility!=='hidden'){try{el.style.setProperty('visibility','hidden','important');}catch(e){}(v.__museAdHid=v.__museAdHid||[]).push(el);}continue;}}if(el.__museSkS)continue;if(!/[^\\d\\s:\\/.,()\\-+%]/.test(t))continue;if(hasD){el.__museSkS=1;__museSkipWatchAd(el,v);}else if(idc.indexOf('skip')>=0){el.__museSkS=1;__museSkipClick(el);}}}function __museSkipWatchAd(el,v){var src=v.__museAdSrc;var n=0;var iv=setInterval(function(){n++;if(n>120||!el.isConnected||v.__museAdSrc!==src){clearInterval(iv);return;}var t=txt(el);if(t&&!/\\d/.test(t)&&!v.paused){var sc=false;try{sc=__museSkipSideCd(el);}catch(e){}if(!sc){clearInterval(iv);__museSkipClick(el);}}},500);}",
        "/*push v40 S1*/try{if(window.MutationObserver&&document.documentElement&&!window.__museBKOb){window.__museBKOb=new MutationObserver(function(ms){for(var i=0;i<ms.length;i++){var ns=ms[i].addedNodes;for(var j=0;j<ns.length;j++){var n=ns[j];if(!n||n.nodeType!==1)continue;var l=n.tagName==='IFRAME'?[n]:(n.getElementsByTagName?n.getElementsByTagName('iframe'):[]);for(var k=0;k<l.length;k++){var f=l[k];if(f.__museBK||!bkSrcBlank(f))continue;try{bkHook(f);bkCheck(f);}catch(e){}}}}});window.__museBKOb.observe(document.documentElement,{childList:true,subtree:true});setTimeout(function(){try{window.__museBKOb.disconnect();}catch(e){}window.__museBKOb=null;},600000);}}catch(e){}/*push v41 S2*/try{if(window.MutationObserver&&document.documentElement&&!window.__museSSPOb){window.__museSSPOb=new MutationObserver(function(ms){var hit=false,bd=false;for(var i=0;i<ms.length;i++){var ns=ms[i].addedNodes;for(var j=0;j<ns.length;j++){var n=ns[j];if(!n||n.nodeType!==1)continue;var c=String(n.className||'');if(c.indexOf('modal-backdrop')>=0)bd=true;if(c.indexOf('ssp-')>=0||c.indexOf('ad-dialog')>=0||n.id==='tip_modal'||(n.hasAttribute&&(n.hasAttribute('data-ssp-slot-key')||n.hasAttribute('data-ssp-layout-role')))){hit=true;continue;}try{if(n.querySelector&&n.querySelector('.ssp-layout,[data-ssp-slot-key],[data-ssp-layout-role],.ad-dialog,#tip_modal'))hit=true;}catch(e){}}}if(hit){try{killSspSlots();}catch(e){}}if(bd&&window.__museSSPDone){setTimeout(function(){try{sspUnlock();}catch(e){}},600);}});window.__museSSPOb.observe(document.documentElement,{childList:true,subtree:true});setTimeout(function(){try{window.__museSSPOb.disconnect();}catch(e){}window.__museSSPOb=null;},600000);}}catch(e){}function killChiguaAds(){try{var r=document.querySelectorAll('.recommend-layer');for(var i=0;i<r.length;i++){kill(r[i]);}}catch(e){}try{var f=document.getElementById('adFloat');if(f)kill(f);}catch(e){}}function __museXhAutoPlay(){if((location.hostname||'').indexOf('xhamster')<0)return;try{var dec=__museDeclStreams();if(!dec.length)return;var vs=document.getElementsByTagName('video');for(var i=0;i<vs.length;i++){var v=vs[i];if(!v.isConnected)continue;var s='';try{s=v.currentSrc||v.src||'';}catch(e){}if(!s||!v.paused)continue;if(__museAdIsAd(v,s)){try{var p=v.play();if(p&&p.catch)p.catch(function(){});}catch(e){}}else if(!v.__museAdSrc&&v.readyState>0&&!v.ended&&v.currentTime<2){try{var p2=v.play();if(p2&&p2.catch)p2.catch(function(){});}catch(e){}}}}catch(e){}}function run(){__museSameHostStats=null;if(document.fu",
        "llscreenElement)return;try{sweep();}catch(e){}try{killChiguaAds();}catch(e){}try{__museXhAutoPlay();}catch(e){}}run();setTimeout(run,1200);setTimeout(run,3500);var sweepTimer=",
        "setInterval(run,2000);setTimeout(function(){try{clearInterval(sweepTimer);}catch(e){}},300000);if(document.add",
        "EventListener){document.addEventListener('fullscreenchange',function(){if(!document.fullscreenElement){var vs=",
        "document.querySelectorAll('video');for(var i=0;i<vs.length;i++){var v=vs[i];if(v.style&&v.style.display==='non",
        "e')v.style.display='';var p=v.parentElement;while(p&&p!==document.body){if(p.style&&p.style.display==='none')p",
        ".style.display='';p=p.parentElement;}}setTimeout(function(){run();},300);}});}if(window.addEventListener){wind",
        "ow.addEventListener('pageshow',function(){run();});}if(document.addEventListener){document.addEventListener('v",
        // 审计 P2-1：CLEAN_JS 的 MutationObserver（style 属性）防抖 100ms→500ms，页面有 video 正在播放时
        // 延到 2000ms（进度条样式持续变化不再高频触发全量扫）；仍跑同一个 run()，pass 集合不变，
        // 定时器（手机 2 秒/电视 5 秒）与贴片/SSP/陷阱等专用 observer 不受影响。
        "isibilitychange',function(){if(!document.hidden)run();});}function __museObDelay(){try{var vs=document.getElementsByTagName('video');for(var i=0;i<vs.length;i++){if(!vs[i].paused&&!vs[i].ended&&vs[i].readyState>0)return 2000;}}catch(e){}return 500;}var pending=null;var ob=new MutationObserver(functio",
        "n(){if(pending)return;pending=setTimeout(function(){pending=null;run();},__museObDelay());});if(document.documentElement)o",
        "b.observe(document.documentElement,{childList:true,subtree:true,attributes:true,attributeFilter:['style']});se",
        "tTimeout(function(){try{ob.disconnect();}catch(e){}},300000);var preOb=new MutationObserver(function(muts){for",
        "(var i=0;i<muts.length;i++){var ns=muts[i].addedNodes;for(var j=0;j<ns.length;j++){var n=ns[j];if(!n||n.nodeTy",
        "pe!==1)continue;var cd=null;if(n.classList&&n.classList.contains('dplayer-pre-countdown'))cd=n;else if(n.query",
        "Selector)cd=n.querySelector('.dplayer-pre-countdown');if(cd){killPreRollOne(cd);return;}}}});if(document.docum",
        "entElement)preOb.observe(document.documentElement,{childList:true,subtree:true});setTimeout(function(){try{pre",
        "Ob.disconnect();}catch(e){}},600000);/*push v29 R31-2*/var f1Ob=new MutationObserver(function(muts){for(var i=0;i<muts.length;i++){var ns=muts[i].addedNodes;for(var j=0;j<ns.length;j++){var n=ns[j];if(!n||n.nodeType!==1)continue;if(n.hasAttribute&&n.hasAttribute('data-cl-spot')){try{killClSpots();}catch(e){}}var l=n.tagName==='IFRAME'?[n]:(n.querySelectorAll?n.querySelectorAll('iframe'):[]);for(var k=0;k<l.length;k++){try{f1Hook(l[k]);f1Judge(l[k]);}catch(e){}}}}});if(document.documentElement)f1Ob.observe(document.documentElement,{childList:true,subtree:true});setTimeout(function(){try{f1Ob.disconnect();}catch(e){}},600000);})();",
        // push v49/v33（123av 弹窗修法 2）：全屏透明点击陷阱（固定/绝对定位盖满视口、无文字图片视频表单验证、指向外站或 # 加开窗）→ 移除并盯重插。
        "(function(){try{if(window.__museTrapOn)return;var __t0=(document.title||'').toLowerCase();if(__t0.indexOf('请稍候')>=0||__t0.indexOf('just a moment')>=0)return;window.__museTrapOn=1;function reg(h){var p=String(h||'').toLowerCase().split('.');return p.length>=2?p.slice(-2).join('.'):String(h||'').toLowerCase();}function foreignHref(h){try{var u=new URL(h,location.href);if(u.protocol!=='http:'&&u.protocol!=='https:')return false;return reg(u.hostname)!==reg(location.hostname);}catch(e){return false;}}function placeholder(h){h=String(h||'').trim().toLowerCase();return h===''||h.charAt(0)==='#'||h.indexOf('javascript:')===0;}function opensWindow(a){if(String(a.getAttribute('target')||'').toLowerCase()==='_blank')return true;if(typeof a.onclick==='function')return true;if(a.getAttribute('onclick'))return true;return false;}function guarded(el){var n=el,d=0;while(n&&n.nodeType===1&&d<8){var c=(typeof n.className==='string')?n.className:((n.className&&n.className.baseVal)||'');var id=((n.id||'')+' '+c).toLowerCase();if(/agedisclaimer|age[-_]?verif|age[-_]?gate|age[-_]?check|over18|under18|age[-_]?confirm|challenge|captcha|turnstile|cf-/.test(id))return true;if(n!==document.body&&n!==document.documentElement&&n.querySelector&&n.querySelector('video,iframe'))return true;n=n.parentElement;d++;}return false;}function blankEl(el){if((el.textContent||'').trim()!=='')return false;if(el.querySelector('img,video,iframe,svg,canvas,picture,object,embed,form,input,button,select,textarea,label'))return false;var cs=getComputedStyle(el);if(cs.backgroundImage&&cs.backgroundImage!=='none')return false;return true;}function coversViewport(el){var cs=getComputedStyle(el);if(cs.position!=='fixed'&&cs.position!=='absolute')return false;if(cs.display==='none'||cs.visibility==='hidden'||cs.pointerEvents==='none')return false;var r=el.getBoundingClientRect();var de=document.documentElement;var W=(de&&de.clientWidth)||window.innerWidth;var H=(de&&de.clientHeight)||window.innerHeight;if(!(W>0&&H>0))return false;return r.left<=1&&r.top<=1&&r.right>=W-1&&r.bottom>=H-1;}function trapWhy(a){if(!a||a.tagName!=='A'||!a.isConnected)return '';if(!coversViewport(a))return '';if(!blankEl(a))return '';if(guarded(a))return '';var h=a.getAttribute('href')||'';if(foreignHref(h))return '全屏透明外站链接';if(placeholder(h)&&opensWindow(a))return '全屏透明开窗链接';return '';}function note(a,why){try{window.__museTrapN=(window.__museTrapN||0)+1;if(window.__museTrapN>20)return;if(window.museClickGuard&&window.museClickGuard.mark)window.museClickGuard.mark(String(a.getAttribute('href')||''),String(location.href||''),why,'trap');}catch(e){}}function zap(a){var why=trapWhy(a);if(!why)return false;var p=a.parentElement;note(a,why);if(a.parentNode)a.parentNode.removeChild(a);try{if(p&&p!==document.body&&p!==document.documentElement&&p.children.length===0&&blankEl(p)&&coversViewport(p)&&!guarded(p))p.parentNode.removeChild(p);}catch(e){}return true;}function sweep(root){try{var l=(root&&root.tagName==='A')?[root]:((root||document).querySelectorAll?(root||document).querySelectorAll('a'):[]);for(var i=0;i<l.length;i++){try{zap(l[i]);}catch(e){}}}catch(e){}}sweep(document);setTimeout(function(){sweep(document);},1000);setTimeout(function(){sweep(document);},3000);if(window.MutationObserver&&document.documentElement){var ob=new MutationObserver(function(ms){for(var i=0;i<ms.length;i++){var m=ms[i];if(m.type==='attributes'){if(m.target&&m.target.tagName==='A')sweep(m.target);continue;}var ns=m.addedNodes;for(var j=0;j<ns.length;j++){var n=ns[j];if(n&&n.nodeType===1)sweep(n);}}});ob.observe(document.documentElement,{childList:true,subtree:true,attributes:true,attributeFilter:['style','href','target','class']});setTimeout(function(){try{ob.disconnect();}catch(e){}},600000);}}catch(e){}})();"
    };
    private static final String CLEAN_JS;
    static {
        StringBuilder sb = new StringBuilder();
        for (String p : CLEAN_JS_PARTS) sb.append(p);
        CLEAN_JS = sb.toString();
    }
    // push v1: fuzi 多线探针（MacCMS 播放页全部线路 + 每线选集表）与页面 video 直取探针——逐字取自 fuzi BrowserActivity，不转录。
    private static final String[] PROBE_JS_PARTS = {
        "(function(){function txt(el){return el?(el.innerText||'').trim():'';}function cleanName(t){return (t||'').replace(/[\\uE000-\\uF8FF]/g,'').replace(/\\s+/g,' ').trim();}function tabText(el){if(!el)return '';var parts=[];var ns=el.childNodes;for(var i=0;i<ns.length;i++){var n=ns[i];if(n.nodeType===3)parts.push(n.textContent||'');else if(n.nodeType===1){var tg=n.tagName;var cl=n.getAttribute('class')||'';if(tg==='I'||/badge|num|count/i.test(cl))continue;parts.push(n.innerText||n.textContent||'');}}return cleanName(parts.join(' '));}function __museEpState(s){return /^(?:第)?(?:\\d{1,4}|[零〇一二三四五六七八九十百千两]+)(?:[-~～至到](?:\\d{1,4}|[零〇一二三四五六七八九十百千两]+))?[集话回期季部篇]全?$/.test(s)||/^\\d{1,4}[-~～]\\d{1,4}$/.test(s)||/^(?:EP|E|P|PART)\\.?\\d{1,4}(?:[-~～](?:EP|E|P|PART)?\\.?\\d{1,4})?$/i.test(s)||/^S\\d{1,2}(?:E\\d{1,4})?$/i.test(s)||/^SEASON\\.?\\d{1,2}$/i.test(s)||/^(?:上|下|前|后)(?:一)?[集话回期]$/.test(s)||/^(?:全|共)\\d{1,4}[集话回期](?:全|完结)?$/.test(s)||/^\\d{1,4}[集话回期](?:全|完结)$/.test(s)||/^(?:已)?更新(?:至|到)?第?(?:\\d{1,4}|[零〇一二三四五六七八九十百千两]+)[集话回期]$/.test(s)||/^\\d+(?:\\.\\d+)?(?:[xX倍]|倍速|%|帧)$/.test(s)||/^\\d+\\.\\d+(?:声道|环绕|CH)?$/i.test(s)||/^\\d+(?:\\.\\d+)?(?:Mbps|kbps)$/i.test(s)||/^\\d+[xX×*]\\d+$/.test(s)||/^\\d{3,4}[pP]\\d{2,3}$/.test(s)||/^\\d+[kK]\\d+$/.test(s)||/^episode\\.?\\d{1,4}$/i.test(s)||/^(?:试看|预览|免费试看)\\d+(?:分钟|分|秒)$/.test(s)||/^\\d+(?:分钟|秒)$/.test(s);}function __museOptComp(s,toks){var rest=s;while(rest){var hit='';for(var i=0;i<toks.length;i++){var t=toks[i];if(t.length>hit.length&&rest.length>=t.length&&rest.substr(0,t.length).toLowerCase()===t.toLowerCase())hit=t;}if(!hit)return false;rest=rest.substr(hit.length);}return true;}var __museActToks=['播放源','敬请期待','画中画','更新至','更新到','已更新','给朋友','给好友','请选择','剧集','集数','选集','播放','收藏','分享','下载','详情','返回','首页','展开','收起','更多','全部','列表','加入','点击','立即','马上','开始','完结','撒花','连载','更新','最新','热门','预告','点赞','纠错','评论','清空','倒序','正序','排序','切换','倍速','全屏','小窗','投屏','弹幕','音量','静音','跳过','片头','片尾','自动','连播','循环','亮度','截图','举报','反馈','设置','关闭','开启','打开','选择','线路','来源','上一','下一','即将','上线','会员','免费','付费','试看','广告','片单','智能','专享','观看','追剧','速度','抢先','花絮','特辑','番外','正片','合集','继续','从头','重新','暂停','停止','取消','复制','链接','微信','开通','换','热播','独播','首播','重播','点播','全集','大结局','结局','成功','episodes','episode','trailer','teaser','preview','dub','subbed','VIP','看','片','省流','请','页','已','中','至','到','开','关','fullscreen','download','favorite','favourite','expand','collapse','settings','volume','speed','share','watch','play','more','cast','mute','close','open','now'];var __museOptToks=['超高清','杜比视界','原画质','全景声','立体声','环绕声','清晰度','分辨率','高帧率','普通话','西班牙语','闽南语','潮汕话','客家话','台湾','华语','闽南','潮汕','客家','台语','方言','高清','超清','标清','普清','蓝光','原画','原盘','原版','修复','画质','码率','高码','低码','流畅','极速','高速','低速','杜比','音效','帧率','音质','影院','臻彩','臻享','视界','环绕音','环绕','无损','音源','IMAX','dolby','atmos','dts','vision','audio','language','english','chinese','season','part','国语','粤语','英语','英文','日语','韩语','泰语','法语','德语','中文','中字','双字','双语','中英','日英','简中','繁中','英字','日字','韩字','泰字','粤字','软字幕','硬字幕','软字','硬字','台配','港配','韩配','字幕','原声','原音','国配','粤配','日配','英配','配音','音轨','声道','外挂','内嵌','简体','繁体','简繁','2160P','1440P','1080P','720P','480P','360P','240P','2160','1440','1080','720','480','360','240','HDR10','FHD','UHD','HDR','4K','8K','2K','HD','SD','3D','2D','VR','subtitles','subtitle','subs','sub','dubbed','original','quality','无','有','版','源','线','话'];var __museAllToks=__museActToks.concat(__museOptToks);function __museSubOpt(nm){var s=(nm||'').replace(/\\s+/g,'');if(!s)return true;if(__museEpState(s))return true;s=s.replace(/[·•\\-_\\/|]+/g,'').replace(/\\++$/,'');if(!s)return true;if(__museOptComp(s,__museAllToks))return true;var m=s.match(/^(.*\\D)\\d{1,2}$/);return !!(m&&__museOptComp(m[1],__museOptToks));}var __museOwnToks=__museActToks.concat(['片源','视频源','播放地址','推荐线路','默认线路','在线播放','主线路','备用线路','高清线路','极速线路','超清线路','标清线路','蓝光线路','流畅线路','高速线路','播放线路','视频线路','线路列表','片源列表','资源','推荐','默认','在线','备用','视频','地址','源','组']);function __museOwnBlock(t){var s=(t||'').replace(/\\s+/g,'').replace(/[:：]+$/,'');if(!s||!/[\\u4e00-\\u9fffA-Za-z0-9]/.test(s))return true;if(__museEpState(s))return true;if(/^(?:分组(?:\\d+|[零〇一二三四五六七八九十百千两]+)?|第(?:\\d+|[零〇一二三四五六七八九十百千两]+)组|组\\d+)$/.test(s))return true;if(/^(?:线路|播放源)\\d{1,2}$/.test(s))return true;if(/^[^\\s]{1,6}组$/.test(s))return true;s=s.replace(/[·•\\-_\\/|]+/g,'');return !!s&&__museOptComp(s,__museOwnToks);}function __museTabInfo(d,loose){try{var cl=' '+(d.getAttribute('class')||'')+' ';var nm=tabText(d).replace(/\\s+\\d+$/,'').trim();if(!nm||/^\\d+$/.test(nm))return '';var weak=__museSubOpt(nm);if(loose)return weak?'\\u0001'+nm:nm;return (d.getAttribute('href')||d.getAttribute('data-target')||d.getAttribute('aria-controls')||d.getAttribute('role')==='tab'||d.getAttribute('data-toggle')==='tab'||d.getAttribute('onclick')||d.getAttribute('data-form')||d.tagName==='BUTTON'||cl.indexOf(' tab-item ')>=0||cl.indexOf(' tab_item ')>=0||!!(d.querySelector&&d.querySelector('[href],[data-target],[role=\"tab\"]')))?(weak?'\\u0001'+nm:nm):'';}catch(e){return '';}}function __museTabCap(d,loose){var v=__museTabInfo(d,loose);return v&&v.charAt(0)==='\\u0001'?'':v;}function __museTabKind(d){try{var cl=' '+(d.getAttribute('class')||'')+' ';if(d.getAttribute('role')==='tab'||d.getAttribute('data-toggle')==='tab')return 'role';if(cl.indexOf(' tab-item ')>=0||cl.indexOf(' tab_item ')>=0)return 'item';var tg=d.tagName;if(tg==='A'){var h=d.getAttribute('href')||'';return (h&&!/^(?:javascript:|#|void)/i.test(h))?'a':'ax';}if(tg==='BUTTON')return 'btn';if(tg==='LI')return (d.getAttribute('data-target')||d.getAttribute('aria-controls')||d.getAttribute('onclick')||d.getAttribute('data-form'))?'lix':'li';return 'oth'+tg;}catch(e){return 'oth';}}function __museTabDepth(el,d){var n=0,p=d;while(p&&p!==el&&n<=20){n++;p=p.parentElement;}return n;}function __museTabOwn(el,sel){try{var parts=[],len=0;function skip(d){var tg=d.tagName;if(tg==='A'||tg==='BUTTON'||tg==='LI'||tg==='SELECT'||tg==='INPUT'||tg==='TEXTAREA'||tg==='SCRIPT'||tg==='STYLE'||tg==='IMG'||tg==='SVG'||tg==='VIDEO'||tg==='IFRAME'||tg==='I')return true;if(d.getAttribute('role')==='tab'||d.getAttribute('data-toggle')==='tab')return true;var cl=d.getAttribute('class')||'';if(cl.indexOf('tab-item')>=0||cl.indexOf('tab_item')>=0||/badge|num|count/i.test(cl))return true;try{if(sel&&d.matches&&d.matches(sel))return true;}catch(e){}return false;}function walk(n){var ns=n.childNodes;for(var i=0;i<ns.length&&len<=24;i++){var c=ns[i];if(c.nodeType===3){var t=(c.textContent||'').trim();if(t){parts.push(t);len+=t.length+1;}}else if(c.nodeType===1&&!skip(c))walk(c);}}walk(el);if(len>24)return '';var t=cleanName(parts.join(' ')).replace(/\\s+\\d+$/,'').trim();if(!t||t.length>24||/^\\d+$/.test(t.replace(/\\s+/g,'')))return '';return __museOwnBlock(t)?'':t;}catch(e){return '';}}function __museTabBox(el,sel,loose){try{if(!el||!el.querySelectorAll)return false;var ds=el.querySelectorAll(sel);var seen=[],weak=[];for(var i=0;i<ds.length;i++){var v=__museTabInfo(ds[i],loose);if(!v)continue;var isW=v.charAt(0)==='\\u0001';var nm=isW?v.substr(1):v;var arr=isW?weak:seen;if(isW&&weak.length>=8)continue;var key=nm.replace(/\\d+$/,'');var dup=false;for(var k=0;k<arr.length;k++){if(arr[k].key===key&&arr[k].el.contains&&arr[k].el.contains(ds[i])){dup=true;break;}}if(dup)continue;arr.push({el:ds[i],key:key,kind:__museTabKind(ds[i]),depth:__museTabDepth(el,ds[i]),idx:i});if(seen.length>=16)break;}if(seen.length<2)return false;if(__museTabOwn(el,sel))return false;function hi(kd){return kd!=='btn';}var counts={},minD=99;for(var a=0;a<seen.length;a++){counts[seen[a].kind]=(counts[seen[a].kind]||0)+1;if(seen[a].depth<minD)minD=seen[a].depth;}var groups=0,singles=[];for(var kd in counts){if(counts[kd]>=2)groups++;else{for(var b=0;b<seen.length;b++)if(seen[b].kind===kd)singles.push(seen[b]);}}var minCnt=0,minEl=null;for(var c=0;c<seen.length;c++)if(seen[c].depth===minD){minCnt++;minEl=seen[c];}if(minCnt===1&&seen.length>=2){var restLow=true;for(var d2=0;d2<seen.length;d2++)if(seen[d2]!==minEl&&hi(seen[d2].kind))restLow=false;if(hi(minEl.kind)||restLow)return false;}for(var e2=0;e2<singles.length;e2++){var sg=singles[e2];if(sg.idx===seen[0].idx&&hi(sg.kind))return false;}if(groups<=1&&singles.length){if(groups===0)return false;var gk='';for(var kd2 in counts)if(counts[kd2]>=2)gk=kd2;if(!hi(gk))for(var f=0;f<singles.length;f++)if(hi(singles[f].kind))return false;}if(groups===1&&!singles.length&&weak.length){var wk=weak[0];if(wk.idx<seen[0].idx&&hi(wk.kind))return false;}return true;}catch(e){return false;}}function cleanCand(L){var c=L.cand||'';if(!c)return c;var cnt=L.order.length;va",
        "r m=c.match(/^(.*?)[-_\\s·]*?(\\d+)$/);if(m&&parseInt(m[2],10)===cnt&&m[1]&&m[1].trim())c=m[1].trim();return c.replace(/[-_\\s·]+$/,'');}function picOf(){try{var m=document.querySelector('meta[property=\"og:image\"],meta[name=\"twitter:image\"]');if(m&&m.content){try{return new URL(m.content,location.href).href}catch(e){return m.content}}var ps=['.vodpic img','.detail-pic img','.poster img','[class*=\"vodpic\"] img','[class*=\"poster\"] img','.detail .pic img','.video-info .pic img','.stui-content__thumb img','.myui-content__thumb img','.vod-detail img','.detail-box img','.play-pic img','[class*=\"thumb\"] img','[class*=\"cover\"] img','.thumb img','.cover img'];for(var i=0;i<ps.length;i++){var im=document.querySelector(ps[i]);if(!im)continue;var u=im.getAttribute('data-src')||im.getAttribute('data-original')||im.getAttribute('src')||'';if(u&&u.indexOf('data:')!==0){try{return new URL(u,location.href).href}catch(e){return u}}}var imgs=document.images;for(var g=0;g<imgs.length&&g<6;g++){var gi=imgs[g];var gu=gi.getAttribute('data-src')||gi.getAttribute('src')||'';if(!gu||gu.indexOf('data:')===0)continue;var okN=(gi.naturalWidth||0)>=400&&(gi.naturalHeight||0)>=150;var okC=(gi.clientWidth||0)>=300&&(gi.clientHeight||0)>=140;if(!okN&&!okC)continue;var ga=gi.closest?gi.closest('a'):null;if(ga){var gh=ga.getAttribute('href')||'';if(/^https?:\\/\\//i.test(gh)&&gh.indexOf(location.host)<0)continue;}try{return new URL(gu,location.href).href}catch(e){return gu}}var bs=['.this-pic-bj','[class*=\"pic-bj\"]','[class*=\"backdrop\"]'];for(var j=0;j<bs.length;j++){var be=document.querySelector(bs[j]);if(!be)continue;var bg='';try{bg=getComputedStyle(be).backgroundImage||''}catch(e){}var bm=/url\\([\"']?([^\"')]+)[\"']?\\)/.exec(bg);if(bm&&bm[1]&&bm[1].indexOf('data:')!==0){try{return new URL(bm[1],location.href).href}catch(e){return bm[1]}}}}catch(e){}return '';}function epName(t){var __en=__museEpNum(t);if(__en>=0)return '第'+__en+'集';var m=t.match(/第\\s*\\d+\\s*[集期话回]|\\d+\\s*[集期]/);if(m)return m[0].replace(/\\s+/g,'');if(/^\\d{1,4}$/.test(t))return '第'+parseInt(t,10)+'集';return '';}function tabEpName(t){var s=cleanName(t||'');return /^(?:第\\s*(?:\\d{1,4}|[零〇一二三四五六七八九十百千两]+)\\s*[集话回期]|(?:\\d{1,4}|[零〇一二三四五六七八九十百千两]+)\\s*[集话回期])$/.test(s)?s:'';}var STOP=/上一|下一|预告|播放|详情|首页|返回|收藏|分享|评论|清空|倒序|正序|排序|切换|展开|收起|更多|全部|点赞|纠错|下载|下集|上集/;function stopWord(t){return STOP.test(t)||/^(线路|来源)\\d{0,2}$/.test(t);}function isSourceTab(t){return /^播放源\\d{1,2}$/.test(t);}var pm=location.pathname.match(/([A-Za-z0-9]+)-(\\d+)-(\\d+)\\.html/);var vid=pm?pm[1]:'',sid=pm?pm[2]:'',curEp=pm?parseInt(pm[3],10):-1;if(!vid){var dv=location.pathname.match(/\\/(?:voddetail|vodplay|movie|detail|view|watch|[vV]ideo[dD]etail)\\/(\\d+)/);if(dv)vid=dv[1];}var __museOwnV=vid||((__museSelfPlay(location.href)||{}).v)||'';var lines={},lineOrder=[];function lineOf(s){if(!lines[s]){lines[s]={sid:s,cand:'',candRaw:'',raws:[],eps:{},order:[],singles:[]};lineOrder.push(lines[s]);}return lines[s];}function put(s,aep,name,url,id,path){var L=lineOf(s);var old=L.eps[aep];if(old){if(!old.clean&&name.clean){old.name=name.text;old.clean=true;old.url=url;}return;}var en={name:name.text,url:url,ep:aep,cur:(sid!==''&&s===sid&&aep===curEp),clean:name.clean,id:(id||''),path:(path||'')};L.eps[aep]=en;L.order.push(en);}function nameOf(raw){var en=epName(raw);if(en)return{text:en,clean:true};return{text:raw,clean:false};}var links=document.querySelectorAll('a[href]');for(var j=0;j<links.length;j++){var a=links[j];var h=a.href||'';var m=h.match(/([A-Za-z0-9]+)-(\\d+)-(\\d+)\\.html($|\\?)/);if(!m)continue;if(vid&&m[1]!==vid)continue;if(!vid){if(__museOwnV){if(m[1]!==__museOwnV)continue;}else if(__musePosterCard(a,null))continue;}var raw=txt(a);if(!raw)continue;var aep=parseInt(m[3],10);if(epName(raw)){put(m[2],aep,nameOf(raw),h);}else{var craw=tabText(a);var inBox=false;try{inBox=!!(a.closest&&a.closest('.anthology-list-box,.anthology-list,.tab-pane,[id^=\"down\"],[id^=\"playlist\"],.playlist-box,[class*=\"playlist-box\"],.stui-content__playlist'));}catch(e){}if(inBox&&craw&&craw.length<=20&&craw.indexOf(':')<0&&!/^\\d+(\\.\\d+)?\\s*(小时|分钟|秒)$/.test(craw)&&!stopWord(craw)&&!/^[[【]/.test(craw)){var L2=lineOf(m[2]);if(!L2.cand){L2.cand=craw;L2.candRaw=craw;}if(L2.singles.length<50)L2.singles.push({name:craw,url:h,ep:aep});}else{var L3=lineOf(m[2]);var rt=(raw||'').replace(/\\s+/g,' ').trim().slice(0,30);if(rt&&L3.raws.length<2&&L3.raws.indexOf(rt)<0)L3.raws.push(rt);}}}var nids=document.querySelectorAll('[data-nid]');for(var q=0;q<nids.length;q++){var el2=nids[q];var nid=parseInt(el2.getAttribute('data-nid'),10);if(isNaN(nid))continue;var oc=el2.getAttribute('onclick')||(el2.parentElement?el2.parentElement.getAttribute('onclick')||'':'');var om=oc.match(/play\\((\\d+)\\D+(\\d+)\\)/);var esid=om?om[1]:(el2.getAttribute('data-sid')||sid);if(!esid||!pm)continue;var raw2=txt(el2);var url2=location.origin+location.pathname.replace(/([A-Za-z0-9]+)-(\\d+)-(\\d+)\\.html/,vid+'-'+esid+'-'+nid+'.html');if(!epName(raw2)){var craw2=tabText(el2);if(craw2&&craw2.length<=20&&craw2.indexOf(':')<0&&!/^\\d+(\\.\\d+)?\\s*(小时|分钟|秒)$/.test(craw2)&&!stopWord(craw2)&&!/^[[【]/.test(craw2)){var L9=lineOf(esid);if(L9.singles.length<50)L9.singles.push({name:craw2,url:url2,ep:nid});}continue;}put(esid,nid,nameOf(raw2),url2);}for(var si=0;si<lineOrder.length;si++){var SL=lineOrder[si];if(!vid||SL.order.length>0||!SL.singles.length)continue;for(var gi=0;gi<SL.singles.length;gi++){var sg=SL.singles[gi];put(SL.sid,sg.ep,{text:sg.name,clean:false},sg.url);}}var sels=['.play_source .active','.play-source .active','.player_source .active','.myui-player__source .active','.stui-player__source .active','.source-list .active','[class*=\"source\"] .active','[class*=\"source\"] .on','[class*=\"source\"] .current'];var activeName='';for(var i=0;i<sels.length;i++){var e=document.querySelector(sels[i]);if(e&&!__museTabBox(e,'[role=\"tab\"],[data-toggle=\"tab\"],[class*=\"tab-item\"],[class*=\"tab_item\"],a[href],button,li',1)){var t=tabText(e);if(t&&t.length<=24&&!tabEpName(t)&&(!stopWord(t)||isSourceTab(t))){activeName=t;break;}}}var sorted=lineOrder.filter(function(L){return L.order.length>0;});sorted.sort(function(a,b){return parseInt(a.sid,10)-parseInt(b.sid,10);});var tabNames=[],tabActive=-1,tabRaw=[],tabSel=-1,tabEls=[];(function(){var ts=['.anthology-tab a','[class*=\"anthology-tab\"] a','[class*=\"anthology-tab\"] li','a[data-form]','[class*=\"source\"] a','[class*=\"source\"] li','[class*=\"from_list\"] li','[class*=\"from_list\"] a','[class*=\"play_from\"] li','a[data-toggle=\"tab\"]'];var tabs=null;for(var i=0;i<ts.length;i++){var c=document.querySelectorAll(ts[i]);if(c.length>=2){tabs=c;tabSel=i;break;}}if(!tabs)return;for(var j=0;j<tabs.length;j++){var el=tabs[j];try{if(tabSel>=0&&__museTabBox(el,ts[tabSel]+',button,li',1))continue;}catch(e){}var nm2=tabText(el);if(!nm2||nm2.length>24||tabEpName(nm2)||(stopWord(nm2)&&!isSourceTab(nm2))||/^[[【]/.test(nm2)){if(nm2&&tabRaw.length<3)tabRaw.push(nm2.slice(0,24));nm2='';}tabNames.push(nm2);tabEls.push(el);var cls=el.getAttribute('class')||'';if(tabActive<0&&/(^|\\s)(on|active|current|cur|selected)(\\s|$)/.test(cls))tabActive=j;}})();function boxSid(box){if(!box)return '';try{var as=box.querySelectorAll('a[href]');for(var bi=0;bi<as.length;bi++){var hm=(as[bi].href||'').match(/([A-Za-z0-9]+)-(\\d+)-(\\d+)\\.html($|\\?)/);if(hm&&(!vid||hm[1]===vid))return hm[2];var sp=__museSelfPlay(as[bi].href);if(sp&&__museOwnV&&sp.v===__museOwnV)return sp.s;}}catch(e){}return '';}var tabFor={};for(var ta=0;ta<tabEls.length;ta++){var tn0=tabNames[ta]||'';if(!tn0)continue;var tel0=tabEls[ta];var taEl=(tel0.tagName==='A')?tel0:(tel0.querySelector?tel0.querySelector('a'):null);if(!taEl)continue;var tgt=(taEl.getAttribute('href')||taEl.getAttribute('data-target')||'').trim();if(!tgt||tgt.charAt(0)!=='#')continue;var bx=null;try{bx=document.getElementById(tgt.slice(1));}catch(e){}var bs=boxSid(bx);if(bs&&!tabFor[bs])tabFor[bs]=tn0;}var boxSels=['.anthology-list-box','.tab-pane','[id^=\"down\"]','[id^=\"playlist\"]','.playlist-box','[class*=\"playlist-box\"]'];var sortedSids={};for(var ss=0;ss<sorted.length;ss++)sortedSids[sorted[ss].sid]=1;for(var bsi=0;bsi<boxSels.length;bsi++){var boxes=null;try{boxes=document.querySelectorAll(boxSels[bsi]);}catch(e){continue;}if(!boxes||boxes.length!==tabNames.length)continue;var bSids=[];var okB=true;var seenB={};for(var bj=0;bj<boxes.length;bj++){var bs2=boxSid(boxes[bj]);if(!bs2||!sortedSids[bs2]||seenB[bs2]){okB=false;break;}seenB[bs2]=1;bSids.push(bs2);}if(!okB)continue;for(var bk=0;bk<tabNames.length;bk++){var nmB=tabNames[bk]||'';if(!nmB)continue;",
        "if(!tabFor[bSids[bk]])tabFor[bSids[bk]]=nmB;}break;}var genTabsFound=0,genEpsFound=0,genSidSeq=0,genTabList=[];function genTabName(el){if(!el)return '';var parts=[];var ns=el.childNodes;for(var i=0;i<ns.length;i++){var n=ns[i];if(n.nodeType===3){parts.push(n.textContent||'');}else if(n.nodeType===1){var tg=n.tagName;var cl=n.getAttribute('class')||'';var tx=(n.innerText||n.textContent||'').trim();if(tg==='I'||/(^|[\\s_\\-])(badge|num|count|gm)([\\s_\\-]|$)/i.test(cl))continue;if(tx==='广告'||tabEpName(tx))continue;parts.push(n.innerText||n.textContent||'');}}var s=cleanName(parts.join(' '));s=s.replace(/广告/g,'').replace(/(^|\\s)(?:第\\s*)?(?:\\d+|[零〇一二三四五六七八九十百千两]+)\\s*[集话回期](?=\\s|$)/g,' ').replace(/\\s+/g,' ').trim();s=s.replace(/[-_\\s·]+$/,'');return tabEpName(s)?'':s;}function panelOfTab(el){var id='';try{id=el.getAttribute('aria-controls')||'';}catch(e){}var tgt='';try{tgt=el.getAttribute('data-target')||el.getAttribute('href')||'';}catch(e){}if(tgt&&tgt.charAt(0)==='#')id=tgt.slice(1);if(id){try{var pp=document.getElementById(id);if(pp)return pp;}catch(e){}}try{var par=el.parentElement;if(!par)return null;var sibs=par.querySelectorAll('[role=\"tab\"]');var idx=-1;for(var k=0;k<sibs.length;k++){if(sibs[k]===el){idx=k;break;}}if(idx<0)return null;var anc=par;for(var d=0;d<4&&anc;d++){var panels=anc.querySelectorAll('[role=\"tabpanel\"]');if(panels.length===sibs.length)return panels[idx];anc=anc.parentElement;}}catch(e){}return null;}function genTabActive(el){try{var cl=el.getAttribute('class')||'';return/(^|\\s)(active|current|cur|selected|on)(\\s|$)/.test(cl)||el.getAttribute('aria-selected')==='true';}catch(e){return false;}}function __museSelfPlay(u){try{u=String(u||'');var m=u.match(/([A-Za-z0-9]+)-(\\d+)-(\\d+)\\.html($|[?#])/);if(m)return{v:m[1],s:m[2],n:parseInt(m[3],10)};m=u.match(/\\/id\\/(\\d+)\\/sid\\/(\\d+)\\/nid\\/(\\d+)/);if(m)return{v:m[1],s:m[2],n:parseInt(m[3],10)};m=u.match(/\\/(?:vodplay|play|video|vod|v)\\/(\\d+)[-_\\/](\\d+)[-_\\/](\\d+)(\\.html?|\\/)?($|[?#])/);if(m)return{v:m[1],s:m[2],n:parseInt(m[3],10)};var vd=u.match(/\\/[vV]ideo[dD]etail\\/(\\d+)(?:[\\/?#]|$)/);if(vd){var vq=(u.split('#')[0].split('?')[1]||'').match(/(^|&)(episode|ep|nid|num)=(\\d+)/);if(vq)return{v:vd[1],s:'1',n:parseInt(vq[3],10)};}var q=u.split('#')[0].split('?')[1]||'';if(q){var gv=q.match(/(^|&)(id|vid|vod_id)=(\\d+)/),gs=q.match(/(^|&)(sid|line|source)=(\\d+)/),gn=q.match(/(^|&)(nid|ep|num|episode)=(\\d+)/);if(gv&&gs&&gn)return{v:gv[3],s:gs[3],n:parseInt(gn[3],10)};}}catch(e){}return null;}function __museVodOf(u){var p=__museSelfPlay(u);if(p)return p.v;var m=String(u||'').match(/\\/(?:voddetail|vodplay|detail|movie|vod|view|watch|play|video)\\/(?:id\\/)?(\\d+)([\\/.\\-_?#]|$)/);return m?m[1]:'';}function __musePosterCard(el,stop){try{if(el.querySelector&&el.querySelector('img,picture'))return true;var n=el,d=0;while(n&&n.nodeType===1&&d<3){if(n.getAttribute('data-original')||n.getAttribute('data-src')||/background(-image)?\\s*:[^;]*url\\(/i.test(n.getAttribute('style')||''))return true;if(n===stop)break;if(n!==el&&n.querySelector&&n.querySelector('img,picture'))return true;n=n.parentElement;d++;}}catch(e){}return false;}function __museLinkKind(el,href,stop){try{if(!href||/^\\s*(#|javascript:)/i.test(href))return '';var abs=href;try{abs=new URL(href,location.href).href;}catch(e){}if(__museOwnV){var p=__museSelfPlay(abs);if(p)return p.v===__museOwnV?'self':'foreign';if(abs.split('#')[0]===location.href.split('#')[0])return '';return 'foreign';}if(abs.split('#')[0]===location.href.split('#')[0])return '';return __musePosterCard(el,stop)?'foreign':'';}catch(e){return '';}}function __museTpl(u){try{var o=new URL(u,location.href);var p=o.pathname.replace(/\\/+$/,'');var i=p.lastIndexOf('/');var ks=[];o.searchParams.forEach(function(v,k){ks.push(k);});ks.sort();return o.host+p.slice(0,i+1)+'*'+((p.slice(i+1).match(/\\.[a-z0-9]{2,5}$/i)||[''])[0])+'?'+ks.join('&');}catch(e){return '';}}function __museRecPanel(cs){try{if(__museOwnV||cs.length<2)return false;var here=location.href.split('#')[0];var tp=__museTpl(here);if(!tp)return false;var n=0;for(var i=0;i<cs.length;i++){var c=cs[i];if(c.act||c.self||c.id||c.path)return false;if(!c.rawHref||/^\\s*(#|javascript:)/i.test(c.rawHref))return false;var cu=(c.href||'').split('#')[0];if(!cu||cu===here)return false;if(__museTpl(cu)!==tp)return false;n++;}return n>=2;}catch(e){return false;}}function __museUntabbed(){try{var here=location.href.split('#')[0];var as=document.querySelectorAll('a[href]');var gs=[];for(var i=0;i<as.length&&i<5000;i++){var a=as[i];var t=cleanName(txt(a));if(!t||t.length>30)continue;var bn=__museEpNum(__museStripBadge(t));if(bn<0)continue;var h='';try{h=new URL(a.getAttribute('href'),location.href).href.split('#')[0];}catch(e){continue;}if(!/^https?:/i.test(h))continue;var p=a.parentElement;if(!p)continue;var g=null;for(var k=0;k<gs.length;k++)if(gs[k].p===p){g=gs[k];break;}if(!g){g={p:p,it:[]};gs.push(g);}g.it.push({a:a,n:bn,u:h});}var tpH=__museTpl(here);for(var q=0;q<gs.length;q++){var it=gs[q].it;if(it.length<2)continue;var okT=true,hasHere=false,seen={},dupN=false;for(var j=0;j<it.length;j++){if(__museTpl(it[j].u)!==tpH){okT=false;break;}if(seen[it[j].n]){dupN=true;break;}seen[it[j].n]=1;if(it[j].u===here||it[j].a.getAttribute('aria-current')==='page')hasHere=true;}if(!okT||dupN||!hasHere)continue;var __ns=it.map(function(x){return x.n;});if(!__museEpNumsOk(__ns))continue;var __mn=Math.min.apply(null,__ns);if(__mn===0&&(it.length<3||__ns.indexOf(1)<0||__ns.indexOf(2)<0))continue;if(it.length===2&&!(__ns.indexOf(1)>=0&&__ns.indexOf(2)>=0))continue;it.sort(function(x,y){return x.n-y.n;});var eps=[];for(var e=0;e<it.length&&e<3000;e++){eps.push({name:'第'+it[e].n+'集',url:it[e].u,cur:(it[e].u===here||it[e].a.getAttribute('aria-current')==='page')?1:0,id:'musebare'+it[e].n,path:''});}return {sid:'1',name:'选集',cur:1,episodes:eps};}}catch(e){}return null;}function __museHex(s){var o='';s=String(s||'');for(var i=0;i<s.length;i++){var c=s.charCodeAt(i);var h=c.toString(16);o+='0000'.slice(h.length)+h;}return o;}function scanGenPanel(panel,sid,tabName,isActive,strict){if(!panel)return 0;var items=null;try{items=panel.querySelectorAll('button,a');}catch(e){return 0;}var cands=[];for(var i=0;i<items.length;i++){var el=items[i];var raw=cleanName(txt(el));if(!raw||raw.length>24)continue;if(stopWord(raw))continue;if(/^[[【]/.test(raw))continue;if(/^\\d+(\\.\\d+)?\\s*(小时|分钟|秒)$/.test(raw))continue;if(raw.indexOf(':')>=0)continue;var rawHref='';try{rawHref=el.getAttribute('href')||'';}catch(e){}var href=rawHref;if(href){try{href=new URL(href,location.href).href;}catch(e){}}var en=epName(raw);var hm=rawHref.match(/([A-Za-z0-9]+)-(\\d+)-(\\d+)\\.html/);var lk=__museLinkKind(el,rawHref,panel);if(lk==='foreign')continue;if(/^\\d+$/.test(String(sid))){var __museLs=hm?hm[2]:'';if(!__museLs&&href){var __museSp=__museSelfPlay(href);if(__museSp&&(!__museOwnV||__museSp.v===__museOwnV))__museLs=__museSp.s;}if(__museLs&&__museLs!==String(sid))continue;}var __museUn=-1;if(hm&&(!vid||hm[1]===vid))__museUn=parseInt(hm[3],10);else if(href){var __museSp2=__museSelfPlay(href);if(__museSp2&&__museOwnV&&__museSp2.v===__museOwnV)__museUn=__museSp2.n;}if(strict&&!en&&!hm&&lk!=='self')continue;var epNum=-1;if(__museUn>=0)epNum=__museUn;else if(en){var dm=en.match(/(\\d+)/);if(dm)epNum=parseInt(dm[1],10);}else{if(hm)epNum=parseInt(hm[3],10);else if(lk==='self'){var sp0=__museSelfPlay(href);if(sp0)epNum=sp0.n;}}var act=false;try{var cl2=el.getAttribute('class')||'';act=/(^|\\s)(active|current|cur|selected|on|yH)(\\s|$)/.test(cl2)||el.getAttribute('aria-current')==='true'||el.getAttribute('aria-selected')==='true';}catch(e){}var eid='',epath='';try{if(el.tagName==='BUTTON'||!rawHref){eid=el.getAttribute('data-id')||'';epath=el.getAttribute('data-path')||'';}}catch(e){}if(!eid&&(!rawHref||/^\\s*(#|javascript:)/i.test(rawHref))&&en){var __pk=(panel&&panel.id)||tabName||'';try{if(panel&&panel.querySelector&&panel.querySelector('[role=\"tabpanel\"]'))__pk='';}catch(e){}if(__pk)eid='musepnl'+__museHex(__pk)+'x'+__museHex(en);}cands.push({el:el,raw:raw,href:href,rawHref:rawHref,en:en,ep:epNum,act:act,id:eid,path:epath,self:lk==='self'});}if(!cands.length)return 0;if(__museRecPanel(cands))return 0;try{var __anyAct=false;for(var __ai=0;__ai<cands.length;__ai++)if(cands[__ai].act)__anyAct=true;var __decor=/^(new|hot|first|last|watched|seen|vip|free|ad|ads|badge|tag|label|icon|num|count|definition|quality|hd|sd|uhd|fhd|update|updated|latest|recommend|rec|top|pin|pinned|lock|locked|paid|trial|preview)$/i;if(isActive&&!__anyAct&&cands.length>=3){var __tf={},__named2=0;for(var __ti=0;__ti<cands.length;__ti++){if(!cands[__ti].en||!cands[__ti].el||(cands[__ti].rawHref&&!/^\\s*(#|javascript:)/i.test(cands[__ti].rawHref)))continue;__named2++;var __toks=String(cands[__ti].el.getAttribute('class')||'').split(/\\s+/);var __seenT={};for(var __tj=0;__tj<__toks.length;__tj++){var __tk=__toks[__tj];if(!__tk||__seenT[__tk])continue;__seenT[__tk]=1;__tf[_",
        "_tk]=(__tf[__tk]||0)+1;}}if(__named2>=3){var __uniq=[];for(var __ui=0;__ui<cands.length;__ui++){if(!cands[__ui].en||!cands[__ui].el||(cands[__ui].rawHref&&!/^\\s*(#|javascript:)/i.test(cands[__ui].rawHref)))continue;var __ut=String(cands[__ui].el.getAttribute('class')||'').split(/\\s+/);for(var __uj=0;__uj<__ut.length;__uj++){if(__ut[__uj]&&__tf[__ut[__uj]]===1&&!__decor.test(__ut[__uj])){__uniq.push(cands[__ui]);break;}}}if(__uniq.length===1)__uniq[0].act=true;}}}catch(e){}var L=lineOf(sid);if(tabName&&!L.genName)L.genName=tabName;if(isActive)L.genCur=1;var named=0;for(var j=0;j<cands.length;j++)if(cands[j].en)named++;if(named===0&&cands.length===1){var c0=cands[0];if(!c0.en&&!c0.id&&!c0.path&&(!c0.rawHref||/^\\s*(#|javascript:)/i.test(c0.rawHref)))return 0;var ep0=c0.ep>0?c0.ep:1;var u0=c0.href||location.href;var dup=false;for(var k=0;k<L.singles.length;k++)if(L.singles[k].name===c0.raw&&L.singles[k].url===u0)dup=true;if(!dup)L.singles.push({name:c0.raw,url:u0,ep:ep0});put(sid,ep0,{text:c0.raw,clean:false},u0,c0.id,c0.path);L.fromGeneric=1;if(c0.act){var eo=L.eps[ep0];if(eo)eo.cur=true;}return 1;}var n=0;for(var j2=0;j2<cands.length;j2++){var c=cands[j2];if((!c.en&&!c.self)||c.ep<0)continue;var u=c.href||location.href;put(sid,c.ep,{text:c.en||c.raw,clean:!!c.en},u,c.id,c.path);L.fromGeneric=1;if(c.act){var eo2=L.eps[c.ep];if(eo2)eo2.cur=true;}n++;}return n;}function __museInteractCtx(el){try{var n=el,d=0;while(n&&n.nodeType===1&&n!==document.body&&n!==document.documentElement&&d<8){if(/(^|[\\s_\\-])(comment|comments|respond|community)([\\s_\\-]|$)/i.test(ctxStr(n)))return true;n=n.parentElement;d++;}}catch(e){}return false;}function __musePanelForm(p){try{return !!(p&&p.querySelector&&p.querySelector('form,textarea'));}catch(e){return false;}}function __museSkipTabGrp(grp){try{if(__museInteractCtx(grp.par))return true;for(var i=0;i<grp.tabs.length;i++){var p=panelOfTab(grp.tabs[i]);if(p&&(__musePanelForm(p)||__museInteractCtx(p)))return true;}}catch(e){}return false;}function fallbackScope(tab){var n=tab.parentElement;for(var d=0;d<3&&n;d++){try{var bs=n.querySelectorAll('button,a');for(var i=0;i<bs.length;i++){var t2=cleanName(txt(bs[i]));if(epName(t2))return n;var h2=bs[i].getAttribute('href')||'';if(/([A-Za-z0-9]+)-(\\d+)-(\\d+)\\.html/.test(h2))return n;}}catch(e){}n=n.parentElement;}return null;}(function(){var all=document.querySelectorAll('[role=\"tab\"],[data-toggle=\"tab\"]');var groups=[],__musePnDone=[];for(var i=0;i<all.length;i++){var t=all[i];var par=t.parentElement;if(!par)continue;var g=null;for(var gi=0;gi<groups.length;gi++)if(groups[gi].par===par){g=groups[gi];break;}if(!g){g={par:par,tabs:[]};groups.push(g);}g.tabs.push(t);}for(var gi2=0;gi2<groups.length;gi2++){var grp=groups[gi2];if(grp.tabs.length<2)continue;if(__museSkipTabGrp(grp))continue;var grpGot=0;var grpTabs=[];for(var ti=0;ti<grp.tabs.length;ti++){var tab=grp.tabs[ti];if(__museTabBox(tab,'[role=\"tab\"],[data-toggle=\"tab\"],[class*=\"tab-item\"],[class*=\"tab_item\"],a[href],button'))continue;var nm=genTabName(tab);if(!nm||nm.length>24||tabEpName(nm))continue;var cnt=0;try{var tm=tabText(tab).match(/(\\d+)\\s*集/);if(tm)cnt=parseInt(tm[1],10);}catch(e){}var act2=genTabActive(tab);grpTabs.push({name:nm,count:cnt,active:act2?1:0});var pn=panelOfTab(tab);var fb=false;if(!pn){pn=fallbackScope(tab);fb=true;}if(!pn)continue;var sid2=boxSid(pn);if(!sid2)sid2='g'+(genSidSeq++);var got=scanGenPanel(pn,sid2,nm,act2,fb);if(got>0)__musePnDone.push(pn);genEpsFound+=got;grpGot+=got;}if(grpGot>0){genTabsFound+=grpTabs.length;for(var gi3=0;gi3<grpTabs.length;gi3++)genTabList.push(grpTabs[gi3]);}}var scanned={};for(var xi=0;xi<tabEls.length;xi++){var tel=tabEls[xi];var pn2=panelOfTab(tel);var fb2=false;if(!pn2){pn2=fallbackScope(tel);fb2=true;}if(!pn2)continue;if(__museInteractCtx(tel)||__museInteractCtx(pn2)||(!fb2&&__musePanelForm(pn2)))continue;if(__musePnDone.indexOf(pn2)>=0)continue;var id2=pn2.id||'';if(id2&&scanned[id2])continue;if(id2)scanned[id2]=1;var nm2=tabNames[xi]||genTabName(tel);var sid3=boxSid(pn2);if(!sid3)sid3='g'+(genSidSeq++);var act3=genTabActive(tel);var got2=scanGenPanel(pn2,sid3,nm2,act3,fb2);genEpsFound+=got2;}})();(function(){try{var els=document.querySelectorAll('[class*=\"tab-item\"],[class*=\"tab_item\"]');for(var i=0;i<els.length;i++){var el=els[i];try{if(__museTabBox(el,'[class*=\"tab-item\"],[class*=\"tab_item\"]'))continue;}catch(e){}var nm=genTabName(el);if(!nm)continue;nm=nm.replace(/\\s+\\d+$/,'').trim();if(!nm||nm.length>24||tabEpName(nm)||(stopWord(nm)&&!isSourceTab(nm)))continue;var href='';try{href=el.getAttribute('href')||'';if(!href&&el.querySelector){var ca=el.querySelector('a[href]');if(ca)href=ca.getAttribute('href')||'';}}catch(e){}var mm=href?href.match(/([A-Za-z0-9]+)-(\\d+)-(\\d+)\\.html($|[?#])/) :null;if(/^(高清|超清|蓝光|标清|流畅|原画|4K|1080P?|720P?|480P?)$/i.test(nm))continue;if(mm){if((!vid||mm[1]===vid)&&!tabFor[mm[2]])tabFor[mm[2]]=nm;}else if(!href&&sid&&!tabFor[sid]){var cl=' '+(el.getAttribute('class')||'')+' ';if(/\\s(active|current|cur|selected|on)\\s/.test(cl))tabFor[sid]=nm;}}}catch(e){}})();sorted=lineOrder.filter(function(L){return L.order.length>0;});sorted.sort(function(a,b){return parseInt(a.sid,10)-parseInt(b.sid,10);});var out=[];for(var z=0;z<sorted.length&&z<8;z++){var L=sorted[z];L.order.sort(function(x,y){return x.ep-y.ep;});L.cand=cleanCand(L);var tn=tabFor[L.sid]||'';var nm=tn||L.genName||((sid!==''&&L.sid===sid&&activeName)?activeName:(L.cand||('线路'+(out.length+1))));var eps=[];for(var w=0;w<L.order.length&&w<3000;w++){var o=L.order[w];eps.push({name:o.name,url:o.url,cur:o.cur?1:0,id:o.id||'',path:o.path||''});}out.push({sid:L.sid,name:nm,cur:((sid!==''&&L.sid===sid)||L.genCur)?1:0,episodes:eps});}var __museSc=-1;for(var __q=0;__q<out.length;__q++){if(sid!==''&&out[__q].sid===sid){__museSc=__q;break;}}if(__museSc>=0){for(var __q2=0;__q2<out.length;__q2++){if(__q2!==__museSc)out[__q2].cur=0;}}var genLines=0;for(var zg=0;zg<sorted.length&&zg<8;zg++){if(sorted[zg].fromGeneric)genLines++;}if(!out.length&&!__museOwnV){var __museUl=__museUntabbed();if(__museUl){out.push(__museUl);genLines++;}}var curEpName='';for(var ce=0;ce<out.length;ce++){var epsC=out[ce].episodes;for(var cw=0;cw<epsC.length;cw++){if(epsC[cw].cur){curEpName=epsC[cw].name;break;}}if(curEpName)break;}var dp=null;try{dp=dplayerEpisodes();}catch(e){dp=null;}if(dp&&dp.lines&&dp.lines.length){for(var dq=0;dq<dp.lines.length;dq++)out.push(dp.lines[dq]);}else if(dp&&dp.line)out.push(dp.line);function __museEpNumsOk(ns){try{if(!ns||ns.length<2)return true;var a=ns.slice().sort(function(x,y){return x-y;});if(a[0]<0)return false;if(a.length===2)return a[0]===1&&a[1]===2;if(a[0]===0&&(a.length<3||a[1]!==1||a[2]!==2))return false;var span=a[a.length-1]-a[0]+1;var allow=a.length+Math.max(2,Math.floor(a.length/2));return span<=allow;}catch(e){return true;}}function __museStripBadge(t){var s=(t||'').trim();var re=/\\s*(?:最新|新|NEW|HOT|预告|VIP)\\s*$/i;var p=s;while(p&&re.test(p)){p=p.replace(re,'').trim();}return p;}function __museEpNum(t){try{var s=__museStripBadge(String(t||'').replace(/\\s+/g,''));var m=s.match(/^第?(\\d{1,4})[集话回期]?$/);if(m)return parseInt(m[1],10);m=s.match(/^第?([零〇一二三四五六七八九十百千两]+)[集话回期]?$/);if(!m)return -1;var cn=m[1];var dig={'零':0,'〇':0,'一':1,'二':2,'两':2,'三':3,'四':4,'五':5,'六':6,'七':7,'八':8,'九':9};if(/^[一二三四五六七八九]{2,}$/.test(cn)){var ds='';for(var i=0;i<cn.length;i++)ds+=dig[cn.charAt(i)];return parseInt(ds,10);}var unit={'十':10,'百':100,'千':1000};var sec=0,num=-1,last=10000;for(var j=0;j<cn.length;j++){var ch=cn.charAt(j);if(dig[ch]!==undefined){if(num>0)return -1;num=dig[ch];}else{var u=unit[ch];if(!u||u>=last)return -1;last=u;sec+=(num<0?1:num)*u;num=-1;}}var total=sec+(num>0?num:0);return total<=9999?total:-1;}catch(e){return -1;}}function __museCurSig(btns){var nums=null;if(btns){nums={};for(var i=0;i<btns.length;i++){var bn=btns[i]&&btns[i].n;if(bn>=0)nums[bn]=1;}}function okN(n){return n>=0&&(!nums||nums[n]);}var m,i,t;try{var hs=document.querySelectorAll('h1,h2,h3');for(i=0;i<hs.length;i++){t=cleanName(txt(hs[i]));m=t.match(/(第\\s*(?:\\d+|[零〇一二三四五六七八九十百千两]+)\\s*[集话回期])/);if(m&&okN(__museEpNum(m[1])))return __museEpNum(m[1]);}}catch(e){}try{var tw=document.createTreeWalker(document.body,NodeFilter.SHOW_TEXT,null,false);var tn,cnt=0;while((tn=tw.nextNode())&&cnt<4000){cnt++;t=(tn.nodeValue||'').trim();if(!t||t.length>40)continue;m=t.match(/(第\\s*(?:\\d+|[零〇一二三四五六七八九十百千两]+)\\s*[集话回期])/);if(!m||!okN(__museEpNum(m[1])))continue;var pe=tn.parentElement;var pt=pe?cleanName(pe.textContent||''):'';if(pt.length>60)continue;try{if(pe&&pe.closest&&pe.closest('button,a,[role=button]'))continue;if(pe&&/(episode|ep-btn|btn|button)/i.test(String(pe.className||''))&&__museEpNum(pt)>=0)continue;}catch(e2){}var ctx='';try{ctx=((pe&&pe.className)||'')+' '+((pe&&pe.id)||'');}catch(e2){}if(t.indexOf('>')>=0||t.indexOf('›')>=0||/title|name|head|episode|play/i.test(ctx))return __museEpNum(m[1]);}}catch(e){}if(btns){var hl=-1,hn=0;for(i=0;i<btns.length;i++){var el=btns[i].el;var cl=' '+String(el.className||'')+' ';if(/(^|\\s)(active|current|cur|selected|on)(\\s|$)/.test(cl)||el.getAttribute('aria-current')==='page'||el.getAttribute('aria-selected')==='true'",
        "){hl=btns[i].n;hn++;}}if(hn===1&&okN(hl))return hl;if(btns.length>=3){var sigs=[],counts={};for(i=0;i<btns.length;i++){var sg='';try{var cs=getComputedStyle(btns[i].el);sg=cs.color+'|'+cs.backgroundColor+'|'+cs.borderTopColor+'|'+cs.borderTopWidth+'|'+cs.outlineColor+'|'+cs.outlineWidth;}catch(e3){}sigs.push(sg);counts[sg]=(counts[sg]||0)+1;}var uniq=[];for(i=0;i<btns.length;i++)if(counts[sigs[i]]===1)uniq.push(i);if(uniq.length===1&&okN(btns[uniq[0]].n))return btns[uniq[0]].n;}}try{var tt=String(document.title||'').trim();var segs=[tt].concat(tt.split(/\\s+[-|_–—]\\s+|\\s*\\|\\s*/));for(i=0;i<segs.length;i++){var tm=/(?:^|[^\\d])0*(\\d{1,4})\\s*[集话回期]?\\s*$/.exec(segs[i].trim())||/(?:第\\s*)?([零〇一二三四五六七八九十百千两]+)\\s*[集话回期]\\s*$/.exec(segs[i].trim());if(tm){var __tn=__museEpNum(tm[1]);if(okN(__tn))return __tn;}}}catch(e){}return -1;}function __museBareUrl(el){try{var here=location.href.split('#')[0];var h=el.getAttribute('href');if(!h){try{var anc=el.closest?el.closest('a'):null;if(anc)h=anc.getAttribute('href');}catch(e){}}if(h){try{return new URL(h,here).href;}catch(e){return h;}}var du=el.getAttribute('data-url')||el.getAttribute('data-href');if(du){try{return new URL(du,here).href;}catch(e){return du;}}var sd=el.getAttribute('data-sid')||el.getAttribute('data-id');if(sd){var m=here.match(/^(.*\\/sid\\/)\\d+(.*)$/);if(m)return m[1]+sd+m[2];return '';}var ep=el.getAttribute('data-episode');if(ep){var n=parseInt(ep,10);if(n>0){var m2=here.match(/^(.*-)(\\d+)(\\.html.*)$/);if(m2)return m2[1]+n+m2[3];if(/[?&](episode|ep|nid|num)=\\d+/.test(here))return here.replace(/([?&](?:episode|ep|nid|num)=)\\d+/,'$1'+n);}}return '';}catch(e){return '';}}function __museIsDetailPage(){try{var p=location.pathname+'#'+(location.hash||'');if(/\\/(?:vod\\/play|vodplay|play)\\//.test(p))return false;if(/\\/(?:videodetails?|video-details?|video_details?)(?:\\/|\\.|-|_|$|#)/i.test(p)&&/[?&#](?:episode|ep|nid|num)=\\d+/i.test(location.search+'#'+(location.hash||'')))return false;return /\\/(?:voddetails?|details?|vod\\/details?|videodetails?|video-details?|video_details?)(?:\\/|\\.|-|_|$|#)/i.test(p);}catch(e){return false;}}function __museEmbeddedEps(){try{if(__museIsDetailPage())return null;var here=location.href.split('#')[0];var toks=[];function addTok(t){try{t=decodeURIComponent(String(t||''));}catch(e){t=String(t||'');}if(t&&toks.indexOf(t)<0)toks.push(t);}try{location.pathname.split('/').forEach(addTok);var qs=location.search?location.search.slice(1).split('&'):[];for(var qi=0;qi<qs.length;qi++){var eq=qs[qi].indexOf('=');if(eq>0)addTok(qs[qi].slice(eq+1));}var hs=String(location.hash||'').replace(/^#\\/?/,'');hs.split(/[/?&=]/).forEach(addTok);}catch(e){}function hex(t){var h='';t=String(t);for(var q=0;q<t.length;q++){var c=t.charCodeAt(q).toString(16);while(c.length<4)c='0'+c;h+=c;}return h;}function pick(o,ks){for(var i=0;i<ks.length;i++){var v=o[ks[i]];if(v!==undefined&&v!==null&&String(v).trim()!=='')return{ k:ks[i],v:v};}return null;}var NAMEK=['name','epName','episodeName','episode_name','ep_name','title','label'];var IDK=['nid','episodeId','epId','recordId','episode_id','ep_id','id'];var SORTK=['sort','order','index','seq','episodeNumber','epNum','number','no'];var BADK=/^(pic|poster|cover|image|img|thumb|thumbnail|vodPic|vod_pic|actor|director|year|remarks|vodName|vod_name)$/i;var STREAMK=['m3u8_url','mp4_url','play_url','playUrl','video_url','videoUrl','stream_url','streamUrl','m3u8Url','m3u8','m3u8_link','hls_url','hlsUrl','media_url','url','video','stream','source','link','src','file'];var domCur=-1;try{var pm=String(document.body?document.body.innerText||'':'').match(/正在播放\\s*(第\\s*(?:\\d{1,4}|[零〇一二三四五六七八九十百千两]+)\\s*[集话回期])/);if(pm)domCur=__museEpNum(pm[1]);else{var els=document.querySelectorAll('button,a,[role=button]');var found={};for(var di=0;di<els.length;di++){var dt=cleanName(els[di].textContent||'');var dn=__museEpNum(dt);if(dn<0)continue;var dcl=' '+(typeof els[di].className==='string'?els[di].className:'')+' ';if(/(^|\\s)(active|current|cur|selected|on)(\\s|$)/.test(dcl)||els[di].getAttribute('aria-current')||els[di].getAttribute('aria-selected')==='true')found[dn]=1;}var fk=Object.keys(found);if(fk.length===1)domCur=parseInt(fk[0],10);}}catch(e){}function stripSign(u){try{var x=new URL(u);var ks=[];x.searchParams.forEach(function(v,k){ks.push(k);});if(!ks.length)return u;var SIGNK=/^(sign|signature|sig|expires?|expiry|timestamp|ts|time|auth_?sign|sign_?key)$/i;for(var i=0;i<ks.length;i++)if(!SIGNK.test(ks[i]))return u;x.search='';return x.href;}catch(e){return u;}}function validate(arr,hint){if(!Array.isArray(arr)||arr.length<2||arr.length>3000)return null;var items=[],seenId={},seenName={},seenStream={},strong=0,sortedCnt=0,streamCnt=0,allNum=true,nums=[];for(var i=0;i<arr.length;i++){var o=arr[i];if(!o||typeof o!=='object'||Array.isArray(o))return null;var keys=Object.keys(o);if(keys.length>10)return null;for(var b=0;b<keys.length;b++)if(BADK.test(keys[b]))return null;var np=pick(o,NAMEK),ip=pick(o,IDK);if(!np||!ip)return null;var nm=cleanName(String(np.v));var nid=String(ip.v).trim();if(!nm||nm.length>30||!/^[A-Za-z0-9_-]{1,64}$/.test(nid))return null;if(seenId[nid])return null;seenId[nid]=1;if(ip.k!=='id')strong++;var sp=pick(o,SORTK);var sv=sp?Number(sp.v):NaN;if(isFinite(sv))sortedCnt++;var raw=__museStripBadge(nm);var num=__museEpNum(raw);if(num>=0)nums.push(num);else allNum=false;if(seenName[nm]&&num<0)return null;seenName[nm]=1;var stp=pick(o,STREAMK);var stv=stp?String(stp.v).trim():'';var stream='';if(stv&&isStreamUrl(stv)){try{stream=stripSign(new URL(stv,here).href);}catch(e){stream=stv;}if(seenStream[stream])return null;seenStream[stream]=1;streamCnt++;}items.push({raw:nm,num:num,nid:nid,sort:sv,idx:i,stream:stream});}var streamFull=(streamCnt===items.length&&allNum)?1:0;if(!strong&&!hint&&sortedCnt<items.length&&!streamFull)return null;if(allNum&&!__museEpNumsOk(nums))return null;if(sortedCnt===items.length){var seenS={},dupS=false;items.forEach(function(x){if(seenS[x.sort])dupS=true;seenS[x.sort]=1;});if(!dupS)items.sort(function(a,b){return a.sort-b.sort;});}var cur=-1;for(var c=0;c<items.length;c++)if(toks.indexOf(items[c].nid)>=0){if(cur>=0)return null;cur=c;}if(cur<0&&allNum){try{var tm=String(document.title||'').match(/(第\\s*(?:\\d{1,4}|[零〇一二三四五六七八九十百千两]+)\\s*[集话回期])/);if(tm){var tn=__museEpNum(tm[1]);for(var c2=0;c2<items.length;c2++)if(items[c2].num===tn)cur=c2;}}catch(e){}}if(cur<0&&allNum&&domCur>=0){for(var c3=0;c3<items.length;c3++)if(items[c3].num===domCur)cur=c3;}var score=(hint?3:0)+(strong?3:0)+(sortedCnt===items.length?2:0)+(streamFull?6:0)+(cur>=0?5:0);if(score<5)return null;var curKnown=cur>=0?1:0;if(cur<0&&streamFull){cur=0;for(var c4=0;c4<items.length;c4++)if(items[c4].num===1){cur=c4;break;}}var curId=cur>=0?items[cur].nid:'';function epUrl(nid){if(!curId||nid===curId)return here;try{var u=new URL(here);var segs=u.pathname.split('/');var done=false;for(var s=0;s<segs.length;s++){var dec=segs[s];try{dec=decodeURIComponent(segs[s]);}catch(e){}if(dec===curId){segs[s]=encodeURIComponent(nid);done=true;break;}}if(done){u.pathname=segs.join('/');return u.href;}var sp2=new URLSearchParams(u.search);var keys2=[];sp2.forEach(function(v,k){keys2.push(k);});for(var k2=0;k2<keys2.length;k2++)if(sp2.get(keys2[k2])===curId){sp2.set(keys2[k2],nid);u.search=sp2.toString();return u.href;}}catch(e){}return here;}var eps=items.map(function(x,i2){return{name:x.num>=0?('第'+x.num+'集'):x.raw,url:x.stream?x.stream:epUrl(x.nid),cur:i2===cur?1:0,id:'musenid'+hex(x.nid)+'x'+hex(x.raw),path:''};});return{sid:'1',name:'选集',cur:1,curKnown:curKnown,episodes:eps,_score:score,_stream:streamFull};}var cands=[];function consider(arr,hint){try{var v=validate(arr,hint);if(v){cands.push(v);return true;}}catch(e){}return false;}var nodes=0,seenObj=[];function walk(o,d,hint){if(!o||typeof o!=='object'||d>8||++nodes>30000)return;if(seenObj.indexOf(o)>=0)return;seenObj.push(o);if(Array.isArray(o)){consider(o,hint);for(var i=0;i<o.length&&i<100;i++)walk(o[i],d+1,false);return;}var keys=Object.keys(o);for(var k=0;k<keys.length&&k<300;k++){var key=keys[k];var v;try{v=o[key];}catch(e){continue;}if(v&&typeof v==='object'&&!v.nodeType)walk(v,d+1,/(episode|chapter|play_?list)/i.test(key));}}try{var GN=['__NEXT_DATA__','__NUXT__','__INITIAL_STATE__','__APOLLO_STATE__','__PRELOADED_STATE__','__INITIAL_DATA__'];for(var g=0;g<GN.length;g++){try{if(window[GN[g]])walk(window[GN[g]],0,false);}catch(e){}}}catch(e){}function balanced(t,start){var depth=0,inS=false,esc=false;for(var i=start;i<t.length;i++){var ch=t.charAt(i);if(inS){if(esc)esc=false;else if(ch==='\\\\')esc=true;else if(ch==='\"')inS=false;continue;}if(ch==='\"')inS=true;else if(ch==='['||ch==='{')depth++;else if(ch===']'||ch==='}'){depth--;if(depth===0)return t.slice(start,i+1);}}return '';}try{var scripts=document.querySelectorAll('script');var total=0;for(var si=0;si<scripts.length&&total<4000000;si++){var sc=scripts[si];var txt2=sc.textContent||'';if(!txt2||txt2.length>200000",
        "0)continue;total+=txt2.length;var typ=(sc.getAttribute('type')||'').toLowerCase();if(typ.indexOf('json')>=0||sc.id==='__NEXT_DATA__'){try{walk(JSON.parse(txt2),0,false);}catch(e){}continue;}if(!/(episode|chapter|m3u8|mp4_url|play_?url|video_?url|stream_?url|hls_?url|media_url|\\\\?\"(?:url|video|stream|source|link|src|file)\\\\?\"\\s*:)/i.test(txt2))continue;var variants=[txt2];try{variants.push(txt2.replace(/\\\\\"/g,'\"').replace(/\\\\\\//g,'/'));}catch(e){}for(var vi=0;vi<variants.length;vi++){var t2=variants[vi];var re=/\"(episodeList|episodes|epList|episode_list|playList|chapterList|chapters|vodEpisodes|seriesEpisodes)\"\\s*:\\s*\\[/g;var m;var cnt=0,att=0;while((m=re.exec(t2))&&cnt<20&&att<100){att++;var arrTxt=balanced(t2,re.lastIndex-1);if(!arrTxt)continue;try{if(consider(JSON.parse(arrTxt),true))cnt++;}catch(e){}}var sres=[/\"(?:m3u8_url|mp4_url|play_url|playUrl|video_url|videoUrl|stream_url|streamUrl|m3u8Url|m3u8|m3u8_link|hls_url|hlsUrl|media_url)\"\\s*:/g,/\"(?:url|video|stream|source|link|src|file)\"\\s*:/g];var cov=[],scnt=0,satt=0;var inCov=function(p){for(var ci=0;ci<cov.length;ci++)if(p>=cov[ci][0]&&p<cov[ci][1])return true;return false;};for(var spi=0;spi<sres.length&&scnt<20&&satt<300;spi++){var sre=sres[spi];var sm;while((sm=sre.exec(t2))&&scnt<20&&satt<300){if(inCov(sm.index))continue;satt++;var st=t2.lastIndexOf('[{',sm.index);if(st<0||sm.index-st>2000)continue;var sarr=balanced(t2,st);if(!sarr)continue;cov.push([st,st+sarr.length]);try{if(consider(JSON.parse(sarr),false))scnt++;}catch(e){}}}}}}catch(e){}if(!cands.length)return null;cands.sort(function(a,b){return b._score-a._score||b.episodes.length-a.episodes.length;});var usable=cands.filter(function(c){return c.curKnown||c._stream;});if(!usable.length)return null;var best=usable[0];var curNameOf=function(c){for(var i=0;i<c.episodes.length;i++)if(c.episodes[i].cur)return c.episodes[i].name;return '';};var matchCnt=function(a,b){var bn={};b.episodes.forEach(function(e){bn[e.name]=1;});var n=0;a.episodes.forEach(function(e){if(bn[e.name])n++;});return n;};if(!best._stream){for(var sci=0;sci<usable.length;sci++){var sc=usable[sci];if(!sc._stream)continue;if(matchCnt(best,sc)<Math.ceil(best.episodes.length/2))continue;var bCur=curNameOf(best),sCur=curNameOf(sc);var byName={};sc.episodes.forEach(function(e){byName[e.name]=e.url;});if(sc.episodes.length>=best.episodes.length&&(sc.curKnown||!best.curKnown||byName[bCur])){if(best.curKnown&&bCur&&byName[bCur]){sc.episodes.forEach(function(e){e.cur=e.name===bCur?1:0;});sc.curKnown=1;}best=sc;break;}if(bCur&&bCur===sCur){best.episodes.forEach(function(e){if(byName[e.name])e.url=byName[e.name];});best._stream=1;break;}}}else{for(var oci=0;oci<usable.length;oci++){var oc=usable[oci];if(oc===best||oc._stream||!oc.curKnown)continue;if(oc.episodes.length<=best.episodes.length)continue;if(matchCnt(best,oc)<Math.ceil(best.episodes.length/2))continue;var sByName={};best.episodes.forEach(function(e){sByName[e.name]=e.url;});oc.episodes.forEach(function(e){if(sByName[e.name])e.url=sByName[e.name];});oc._stream=1;best=oc;break;}}delete best._score;return best;}catch(e){return null;}}function __museLangBtn(){try{if(__museIsDetailPage())return null;var LANG=/^(普通话|国语|粤语|英语|英文|日语|韩语|法语|德语|俄语|西班牙语|泰语|印地语|阿拉伯语|葡萄牙语|意大利语|台语|闽南语|客家话|蓝光|超清|高清|标清|流畅|原画|HD|SD|FHD|UHD|1080P|720P|480P|4K)$/i;var here=location.href.split('#')[0];function __musePlayerUi(el){try{var r=el.getBoundingClientRect();var vis=r.width>=8&&r.height>=8;if(vis){var cs=getComputedStyle(el);if(cs.display==='none'||cs.visibility==='hidden'||cs.opacity==='0')vis=false;}var mv=null;try{mv=mainVideo();}catch(e){}if(mv){var vr=mv.getBoundingClientRect();if(vr.width>0&&vr.height>0){if(vis){var ow=Math.min(r.right,vr.right)-Math.max(r.left,vr.left);var oh=Math.min(r.bottom,vr.bottom)-Math.max(r.top,vr.top);if(ow>0&&oh>0&&ow*oh>r.width*r.height*0.5)return true;}if(!vis){var n=el.parentElement,d=0;while(n&&n!==document.body&&d<8){if(n.contains&&n.contains(mv)){var nr=n.getBoundingClientRect();if(nr.width*nr.height<=vr.width*vr.height*1.6)return true;break;}n=n.parentElement;d++;}}}}if(!vis){var n2=el,d2=0;while(n2&&n2!==document.body&&d2<6){if(/(^|[\\s_\\-])(menu|settings|setting|gear|popup|dropdown|options)([\\s_\\-]|$)/i.test(ctxStr(n2)))return true;n2=n2.parentElement;d2++;}}}catch(e){}return false;}var tw=document.createTreeWalker(document.body,NodeFilter.SHOW_TEXT,null,false);var cands=[],tn;while((tn=tw.nextNode())){var tv=(tn.nodeValue||'').trim();if(!tv||tv.length>20)continue;var s=__museStripBadge(tv);if(!LANG.test(s))continue;var el=tn.parentElement,lv=0;while(el&&lv<3){var tg=el.tagName;if(tg==='A'&&el.getAttribute('href')){el=null;break;}if(tg==='BUTTON'||tg==='DIV'||tg==='SPAN'||el.getAttribute('role')==='button')break;el=el.parentElement;lv++;}if(!el)continue;var unit=el;for(var up=0;up<4;up++){var par=unit.parentElement;if(!par||par===document.body)break;if(par.tagName==='A'&&par.getAttribute('href')){unit=null;break;}if(__museStripBadge((par.textContent||'').replace(/\\s+/g,''))!==s)break;unit=par;}if(!unit||__musePlayerUi(unit))continue;var dup=false;for(var dc=0;dc<cands.length;dc++)if(cands[dc].el===unit&&cands[dc].name===s){dup=true;break;}if(!dup)cands.push({el:unit,name:s});}if(cands.length<2)return null;var groups=[];for(var i=0;i<cands.length;i++){var pp=cands[i].el.parentElement;if(!pp)continue;var g=null;for(var j=0;j<groups.length;j++)if(groups[j].p===pp){g=groups[j];break;}if(!g){g={p:pp,items:[]};groups.push(g);}g.items.push(cands[i]);}var best=null;for(var gi=0;gi<groups.length;gi++){var it=groups[gi].items;if(it.length<2||it.length>12)continue;var seen={},dup2=false;for(var k=0;k<it.length;k++){if(seen[it[k].name]){dup2=true;break;}seen[it[k].name]=1;}if(dup2)continue;try{if(hasAdMark(groups[gi].p)||inRecCtx(groups[gi].p))continue;}catch(e){}if(!best||it.length>best.items.length)best=groups[gi];}if(!best)return null;var items=best.items;var cur=-1,hn=0;for(var a=0;a<items.length;a++){var el2=items[a].el;var cl=' '+String(el2.className||'')+' ';if(/(^|\\s)(active|current|cur|selected|on)(\\s|$)/.test(cl)||el2.getAttribute('aria-current')||el2.getAttribute('aria-selected')==='true'){cur=a;hn++;}}if(hn!==1){cur=-1;var sigs=[],counts={};for(var b=0;b<items.length;b++){var sg='';try{var cs=getComputedStyle(items[b].el);sg=cs.color+'|'+cs.backgroundColor+'|'+cs.borderTopColor+'|'+cs.borderTopWidth+'|'+cs.outlineColor;}catch(e){}sigs.push(sg);counts[sg]=(counts[sg]||0)+1;}var uniq=[];for(var c=0;c<items.length;c++)if(counts[sigs[c]]===1)uniq.push(c);if(uniq.length===1&&items.length>=3)cur=uniq[0];else if(items.length===2&&sigs[0]!==sigs[1]){var tt=String(document.title||'');for(var d=0;d<2;d++)if(tt.indexOf(items[d].name)>=0)cur=d;}}var eps=[];for(var e2=0;e2<items.length;e2++){var u=__museBareUrl(items[e2].el);if(!u)u=here;eps.push({name:items[e2].name,url:u,cur:e2===cur?1:0,id:'musebtn'+(function(t){var h='';for(var q=0;q<t.length;q++){var c=t.charCodeAt(q).toString(16);while(c.length<4)c='0'+c;h+=c;}return h;})(items[e2].name),path:''});}return{sid:'1',name:'选集',cur:1,curKnown:(cur>=0?1:0),episodes:eps};}catch(e){return null;}}function __museBareBtn(){try{if(__museIsDetailPage())return null;var NUM=/^\\d{1,4}$/;function ctxS(e){var s='';try{s=(typeof e.className==='string'?e.className:'')+' '+(e.id||'')+' '+(e.getAttribute('role')||'')+' '+(e.getAttribute('aria-label')||'');}catch(x){}return s.toLowerCase();}var PAG=/(^|[\\s_\\-])(pag|pager|paging|pagination|paginate|pagenav|page-nav|page_nav|pages|pagelist|page-list|pagenum|page-num|pagebar|page-bar)([\\s_\\-]|$)|分页|翻页/;var CMT=/(^|[\\s_\\-])(comment|comments|respond|community|reply|replies)([\\s_\\-]|$)|评论/;var NAV=/^(上一页|下一页|首页|尾页|末页|前一页|后一页|›|»|‹|«|>|<|>>|<<|next|prev|previous|next page|previous page)$/i;var here=location.href.split('#')[0];var hereDir=here.split('?')[0];hereDir=hereDir.slice(0,hereDir.lastIndexOf('/')+1);var vidOk=!!__museOwnV||/\\/(?:vod\\/play|play|detail)\\/\\d+/.test(location.pathname);function badCtx(p){try{if(hasAdMark(p)||inRecCtx(p))return true;}catch(e){}var e1=p;for(var l1=0;e1&&e1!==document.body&&l1<=4;l1++,e1=e1.parentElement){if(PAG.test(ctxS(e1)))return true;}var e2=p;for(var l2=0;e2&&e2!==document.body&&l2<8;l2++,e2=e2.parentElement){if(CMT.test(ctxS(e2)))return true;if(e2!==p&&e2.tagName==='FORM')return true;}var near=[p,p.previousElementSibling,p.nextElementSibling];for(var nz=0;nz<near.length;nz++){var ne=near[nz];if(!ne)continue;var ds0=ne.getElementsByTagName('*');for(var nk=-1;nk<ds0.length&&nk<60;nk++){var ee=nk<0?ne:ds0[nk];if(nz===0&&nk<0)continue;if(ee.children&&ee.children.length>3)continue;if(NAV.test(cleanName(ee.textContent||'')))return true;}}return false;}function nearTxt(p){var s='';try{s+=(p.textContent||'').slice(0,2000);}catch(e){}try{var pa=p.parentElement;if(pa){var pt=(pa.textContent||'');if(pt.length<=3000)s+='\\n'+pt;}}catch(e){}try{var pv=p.previousElementSibling;if(pv)s+='\\n'+((pv.textContent||'').slice(0,500));}catch(e){}try{var nx=p.nextElementSibling;if(nx)s+='\\n'+",
        "((nx.textContent||'').slice(0,500));}catch(e){}return s;}var tw=document.createTreeWalker(document.body,NodeFilter.SHOW_TEXT,null,false);var cands=[];var tn;while((tn=tw.nextNode())){var tv=(tn.nodeValue||'').trim();if(!tv||tv.length>80)continue;var s=__museStripBadge(tv);var en=__museEpNum(s);if(en<0)continue;var el=tn.parentElement,lv=0;while(el&&lv<3){var tg=el.tagName;if(tg==='BUTTON'||tg==='DIV'||tg==='SPAN'||tg==='A'||el.getAttribute('role')==='button')break;el=el.parentElement;lv++;}if(!el)continue;var unit=el;for(var up=0;up<4;up++){if(unit.tagName==='A')break;var par=unit.parentElement;if(!par||par===document.body)break;if(__museEpNum(par.textContent||'')!==en)break;unit=par;}if(!unit)continue;try{if(unit.querySelector&&unit.querySelector('img,video,picture'))continue;}catch(e){}var href='';if(unit.tagName==='A'){try{href=new URL(unit.getAttribute('href')||'',here).href.split('#')[0];}catch(e){continue;}if(!/^https?:/i.test(href))continue;var hdir=href.split('?')[0];hdir=hdir.slice(0,hdir.lastIndexOf('/')+1);var sp=null;try{sp=__museSelfPlay(href);}catch(e){}if(href!==here&&hdir!==hereDir&&!(sp&&__museOwnV&&sp.v===__museOwnV))continue;}var dupU=false;for(var dc=0;dc<cands.length;dc++)if(cands[dc].el===unit&&cands[dc].n===en){dupU=true;break;}if(!dupU)cands.push({el:unit,n:en,href:href});}if(cands.length<2)return null;var best=null,bestLevel=99;for(var level=0;level<3;level++){var groups=[];for(var i=0;i<cands.length;i++){var pp=cands[i].el;for(var up2=0;up2<=level&&pp;up2++)pp=pp.parentElement;if(!pp||pp===document.body)continue;var g=null;for(var j=0;j<groups.length;j++)if(groups[j].p===pp){g=groups[j];break;}if(!g){g={p:pp,items:[]};groups.push(g);}if(g.items.indexOf(cands[i])<0)g.items.push(cands[i]);}for(var gi=0;gi<groups.length;gi++){var it=groups[gi].items;if(it.length<2)continue;var seen={},dup=false,mn=1e9;for(var k=0;k<it.length;k++){if(seen[it[k].n]){dup=true;break;}seen[it[k].n]=1;if(it[k].n<mn)mn=it[k].n;}if(dup)continue;if(mn===0&&(it.length<3||!seen[1]||!seen[2]))continue;if(it.length===2&&!(seen[1]&&seen[2]))continue;if(!__museEpNumsOk(it.map(function(x){return x.n;})))continue;var monoA=true,monoD=true;for(var mi=1;mi<it.length;mi++){if(it[mi].n<it[mi-1].n)monoA=false;if(it[mi].n>it[mi-1].n)monoD=false;}if(!monoA&&!monoD)continue;if(badCtx(groups[gi].p))continue;var ok=vidOk;if(!ok){var nt=nearTxt(groups[gi].p);var rm=/(?:^|[^\\d])(\\d{1,4})\\s*-\\s*(\\d{1,4})(?:[^\\d]|$)/.exec(nt);var hasRange=rm&&parseInt(rm[1],10)<=1000&&parseInt(rm[2],10)<=1000;var xm=/\\(\\s*(\\d+)\\s*\\/\\s*(\\d+)\\s*\\)/.exec(nt);var hasXY=xm&&parseInt(xm[1],10)>=1&&parseInt(xm[1],10)<=parseInt(xm[2],10)&&parseInt(xm[1],10)<=1000;if(hasRange||hasXY||nt.indexOf('选集')>=0)ok=true;}if(!ok)continue;if(!best||it.length>best.items.length||(it.length===best.items.length&&level<bestLevel)){best=groups[gi];bestLevel=level;}}}if(!best)return null;var cur=-1,curHere=-1,hereCnt=0;for(var hi=0;hi<best.items.length;hi++)if(best.items[hi].href&&best.items[hi].href===here){curHere=best.items[hi].n;hereCnt++;}if(hereCnt===1)cur=curHere;else cur=__museCurSig(best.items);var eps=[];for(var e2=0;e2<best.items.length;e2++){var it2=best.items[e2];var u=it2.href||__museBareUrl(it2.el);var isCur=(cur>=0&&it2.n===cur);if(!u)u=here;eps.push({name:'第'+it2.n+'集',url:u,cur:isCur?1:0,id:'musebare'+it2.n,path:''});}return{sid:'1',name:'选集',cur:1,curKnown:(cur>=0?1:0),episodes:eps};}catch(e){return null;}}function __museDivEps(){var NUM=/^\\d{1,4}$/;var QRE=/^(\\d{3,4}[pPkK]|4[kK]|8[kK]|蓝光|超清|高清|标清|流畅|原画|自动)$/;var U_RE=/^https?:\\/\\/[^\\s'\"<>]+\\.(m3u8|mp4)([?#]|$)/i;function okTag(c){var t=c.tagName;return t==='DIV'||t==='SPAN'||t==='BUTTON';}function btnText(c){return cleanName(c.textContent||'');}var NUMT=null;var cands=[];try{var tw=document.createTreeWalker(document.body,NodeFilter.SHOW_TEXT);var tn;while(tn=tw.nextNode()){var tv=tn.nodeValue;if(tv.length>80||__museEpNum(tv)<0)continue;var be=tn.parentElement;for(var dd0=0;be&&dd0<3&&!okTag(be);dd0++)be=be.parentElement;for(var up=0,pe=be&&be.parentElement;pe&&up<2;up++,pe=pe.parentElement){if(cands.indexOf(pe)<0)cands.push(pe);}if(cands.length>200)break;}}catch(e){return null;}var best=null;for(var i=0;i<cands.length;i++){var p=cands[i];var ch=p.children;if(!ch||ch.length<2||ch.length>3000)continue;var nb=0,nn=0;for(var j=0;j<ch.length;j++){var c=ch[j];if(!okTag(c)||c.getAttribute('href')||c.childElementCount>6)continue;var t=btnText(c);if(!t||t.length>24)continue;if(c.querySelector('a,img,video,picture'))continue;nb++;if(__museEpNum(t)>=0)nn++;}if(nn<2||nn*2<=ch.length||nb<ch.length*0.8)continue;if(p.querySelector('a'))continue;if(!best||nn>best.nn)best={p:p,nn:nn};}if(!best)return null;var hp=false;try{hp=hasMainPlayer();}catch(e){}var ms='';try{ms=mainStream()||'';}catch(e){}if(!hp&&!ms)return null;var P=best.p;try{if(hasAdMark(P)||inRecCtx(P))return null;}catch(e){}if(P.querySelector('form,textarea,input'))return null;function ctxS(e){var s='';try{s=(typeof e.className==='string'?e.className:'')+' '+(e.id||'')+' '+(e.getAttribute('role')||'')+' '+(e.getAttribute('aria-label')||'');}catch(x){}return s.toLowerCase();}var PAG=/(^|[\\s_\\-])(pag|pager|paging|pagination|paginate|pagenav|page-nav|page_nav|pages|pagelist|page-list|pagenum|page-num|pagebar|page-bar)([\\s_\\-]|$)|分页|翻页/;var CMT=/(^|[\\s_\\-])(comment|comments|respond|community|reply|replies)([\\s_\\-]|$)|评论/;var e1=P;for(var l1=0;e1&&e1!==document.body&&l1<=4;l1++,e1=e1.parentElement){if(PAG.test(ctxS(e1)))return null;}var e2=P;for(var l2=0;e2&&e2!==document.body&&l2<8;l2++,e2=e2.parentElement){if(CMT.test(ctxS(e2)))return null;if(e2!==P&&e2.tagName==='FORM')return null;}var NAV=/^(上一页|下一页|首页|尾页|末页|前一页|后一页|›|»|‹|«|>|<|>>|<<|next|prev|previous|next page|previous page)$/i;var near=[P,P.previousElementSibling,P.nextElementSibling];for(var nz=0;nz<near.length;nz++){var ne=near[nz];if(!ne)continue;var ds0=ne.getElementsByTagName('*');for(var nk=-1;nk<ds0.length&&nk<60;nk++){var ee=nk<0?ne:ds0[nk];if(nz===0&&nk<0)continue;if(ee.children&&ee.children.length>3)continue;if(NAV.test(cleanName(ee.textContent||'')))return null;}}var btns=[],names=[];for(var b=0;b<P.children.length;b++){var c2=P.children[b];if(!okTag(c2)||c2.getAttribute('href')||c2.childElementCount>6)continue;var t2=btnText(c2);if(!t2||t2.length>24||c2.querySelector('a,img,video,picture'))continue;btns.push(c2);names.push(t2);}var N=btns.length;var q=0;for(var b2=0;b2<N;b2++)if(QRE.test(names[b2]))q++;if(q===N)return null;function segOf(ns,NB){if(ns.length<2)return null;var mn=1e9,mx=0;for(var i=0;i<ns.length;i++){if(ns[i]<mn)mn=ns[i];if(ns[i]>mx)mx=ns[i];}var RT=/^\\s*(\\d{1,4})\\s*[-~\\u2013\\u2014]\\s*(\\d{1,4})\\s*$/;var rs={},cnt=0;try{var w=document.createTreeWalker(document.body,NodeFilter.SHOW_TEXT);var t;while(t=w.nextNode()){var v=t.nodeValue;if(v.length>60)continue;var m=RT.exec(v);if(!m)continue;var a=parseInt(m[1],10),b=parseInt(m[2],10);if(!(a>=1&&b>a))continue;if(rs[a]===undefined){rs[a]=b;if(++cnt>400)return null;}else if(rs[a]!==b)return null;}}catch(e){return null;}if(rs[1]===undefined)return null;var e0=1,T=0,inC=false,na=0;while(rs[e0]!==undefined&&na<400){var b0=rs[e0];if(e0===mn)inC=true;T=b0;na++;e0=b0+1;}if(na<2||!inC)return null;var rb=rs[mn];if(mx>rb||NB!==rb-mn+1||T<=NB||T>3000)return null;return{a:mn,b:rb,T:T};}var nums=[],seenN={},maxN=0,numIdx=[];for(var r=0;r<N;r++){var nv=__museEpNum(names[r]);if(nv<0)continue;if(seenN[nv])return null;seenN[nv]=1;nums.push(nv);numIdx.push(r);if(nv>maxN)maxN=nv;}var SEG=segOf(nums,N);if(SEG){for(var so=0;so<N;so++){if(__museEpNum(names[so])>=0&&__museEpNum(names[so])!==SEG.a+so){SEG=null;break;}}}for(var cn=(SEG?SEG.a:1);cn<=maxN;cn++){if(!seenN[cn])return null;}function isCur(el){try{var c=el.getAttribute('class')||'';if(/(^|\\s)(active|current|cur|selected|on|yH)(\\s|$)/.test(c))return true;if(el.getAttribute('aria-current'))return true;if(el.getAttribute('aria-selected')==='true')return true;}catch(e){}return false;}var a1=[];for(var s=0;s<N;s++)if(isCur(btns[s]))a1.push(s);var sel=-1;if(a1.length===1)sel=a1[0];else if(a1.length===0){var IND=/(^|[\\s_\\-])(playing|wave|now|current|active|selected|checked)([\\s_\\-]|$)/i;var bb=[];for(var s2=0;s2<N;s2++){var dd=btns[s2].querySelectorAll('[class]');for(var k=0;k<dd.length&&k<10;k++){var cnm=dd[k].className;if(typeof cnm==='string'&&IND.test(cnm)){var hid=false;try{hid=getComputedStyle(dd[k]).display==='none';}catch(x){}if(!hid){bb.push(s2);break;}}}}var sc=[];for(var s3=0;s3<N;s3++){var c3c='';try{c3c=btns[s3].getAttribute('class')||'';}catch(x){}if(/(^|\\s)select(\\s|$)/.test(c3c))sc.push(s3);}if(sc.length===1){if(bb.length===1&&bb[0]!==sc[0])return null;sel=sc[0];}else if(bb.length===1)sel=bb[0];}if(sel<0||__museEpNum(names[sel])<0)return null;var selN=__museEpNum(names[sel]);var here=location.href.split('#')[0];var qs=location.search?location.search.slice(1).split('&'):[];var PGP=/^(page|p|pg|pn|pageno|pagenum|pageindex|page_no|page_num|cpage|offset|start|limit|size)$/i;var pk=null,pv='',pc=0;for(var qi=0;qi<qs.l",
        "ength;qi++){var eq=qs[qi].indexOf('=');if(eq<=0)continue;var nmq=qs[qi].slice(0,eq),vq=qs[qi].slice(eq+1);if(!/^0*\\d{1,4}$/.test(vq)||parseInt(vq,10)!==selN||PGP.test(nmq))continue;pk=nmq;pv=vq;pc++;}var tok=false;try{var tt=String(document.title||'').trim();var segs=[tt].concat(tt.split(/\\s+[-|_–—]\\s+|\\s*\\|\\s*/));for(var si=0;si<segs.length&&!tok;si++){var tm=/(?:^|[^\\d])0*(\\d{1,4})\\s*[集话回期]?\\s*$/.exec(segs[si].trim())||/(?:第\\s*)?([零〇一二三四五六七八九十百千两]+)\\s*[集话回期]\\s*$/.exec(segs[si].trim());if(tm&&__museEpNum(tm[1])===selN)tok=true;}}catch(e){}if(!tok&&pc!==1)return null;function nmOf(t){var en2=__museEpNum(t);return en2>=0?('第'+en2+'集'):t;}var objs=[];var el=P;for(var lv=0;el&&lv<9;lv++,el=el.parentElement){try{var vm=el.__vue__;var addVm=function(m,dn){if(!m||objs.indexOf(m.$data)>=0)return;objs.push(m.$props);objs.push(m.$data);if(dn<2&&m.$children){for(var vk=0;vk<m.$children.length&&vk<12;vk++)addVm(m.$children[vk],dn+1);}};for(var v1=0;vm&&v1<3;v1++,vm=vm.$parent)addVm(vm,v1===0?0:2);}catch(e){}try{var vc=el.__vueParentComponent;for(var v2=0;vc&&v2<3;v2++,vc=vc.parent){objs.push(vc.props);objs.push(vc.setupState);objs.push(vc.data);}}catch(e){}try{for(var rk in el){if(rk.indexOf('__reactProps$')===0)objs.push(el[rk]);else if(rk.indexOf('__reactFiber$')===0){var fb=el[rk];for(var r1=0;fb&&r1<8;r1++,fb=fb.return)objs.push(fb.memoizedProps);}}}catch(e){}}function urlOf(o){var ks=['url','src','file','play_url','playUrl','link','m3u8','video'];for(var a=0;a<ks.length;a++){var v=o[ks[a]];if(typeof v==='string'&&U_RE.test(v))return v;}for(var kk in o){var v2=o[kk];if(typeof v2==='string'&&U_RE.test(v2))return v2;}return '';}function nameOk(o,nm){for(var kk in o){var v=o[kk];if((typeof v==='string'||typeof v==='number')&&cleanName(String(v))===nm)return true;}return false;}var seen=[];var hit=null;function scan(o,d){if(hit||!o||typeof o!=='object'||d>4)return;if(seen.indexOf(o)>=0)return;seen.push(o);if(seen.length>4000)return;if(Array.isArray(o)){if(o.length===N){var nmok=0,uc=0;for(var x=0;x<N;x++){var it=o[x];if(!it||typeof it!=='object')continue;if(nameOk(it,names[x]))nmok++;if(urlOf(it))uc++;}if(nmok>=N*0.9&&uc>=N*0.5&&uc>=2){hit=o;return;}}if(o.length>5000)return;for(var y=0;y<o.length&&y<50;y++)scan(o[y],d+1);return;}var c3=0;for(var kk in o){if(++c3>300)break;if(kk.charAt(0)==='_'||kk.charAt(0)==='$')continue;var v;try{v=o[kk];}catch(e){continue;}if(v&&typeof v==='object'&&!(v.nodeType))scan(v,d+1);}}for(var oi=0;oi<objs.length&&!hit;oi++){try{scan(objs[oi],0);}catch(e){}}if(!hit){try{var e3=P,rt=null;for(var lv3=0;e3&&lv3<12&&!rt;lv3++,e3=e3.parentElement){if(e3.__vue__)rt=e3.__vue__.$root;}if(rt){var qq=[rt],qn=0;while(qq.length&&qn<400&&!hit){var cm=qq.shift();qn++;try{scan(cm.$props,0);scan(cm.$data,0);}catch(e){}if(cm.$children)for(var ck=0;ck<cm.$children.length;ck++)qq.push(cm.$children[ck]);}}}catch(e){}}var pvid='';var pm2=/\\/(\\d+)(?:\\.html?)?\\/?$/.exec(location.pathname);if(pm2)pvid=pm2[1];var eps=[];var qok=false,wd=0,PRE=null;if(pc===1&&numIdx.length===N){wd=(pv.length>1&&pv.charAt(0)==='0')?pv.length:0;var ekey=pk.replace(/[.*+?^${}()|[\\]\\\\]/g,'\\\\$&');PRE=new RegExp('([?&]'+ekey+'=)'+pv+'(?=&|$)');qok=PRE.test(here);}function pageOf(w){if(w===sel)return here;var sv=String(__museEpNum(names[w]));while(wd&&sv.length<wd)sv='0'+sv;return here.replace(PRE,'$1'+sv);}if(SEG){var sT=SEG.T,sOff=SEG.a-1,sAbs=sOff+sel+1;var sFull=[],sNm=[];var sSeen=[];function sNameOf(o){var ks=['name','title','label','episode_name','ep_name'];for(var a=0;a<ks.length;a++){var v=o[ks[a]];if(typeof v==='string'||typeof v==='number'){var c=cleanName(String(v));if(c&&c.length<=24)return c;}}return '';}function sPut(arr){var k0=-1;for(var i=0;i<arr.length;i++){var it=arr[i];if(!it||typeof it!=='object')return;var nm=sNameOf(it);var __sn=nm?__museEpNum(nm):-1;if(__sn>=0){var s0=__sn-i;if(k0<0)k0=s0;else if(k0!==s0)return;}}if(k0<1)return;for(var i2=0;i2<arr.length;i2++){var p=k0-1+i2;if(p>=sT)return;var u=urlOf(arr[i2]);if(!u)continue;if(sFull[p]&&sFull[p]!==u)continue;sFull[p]=u;var n2=sNameOf(arr[i2]);if(n2)sNm[p]=n2;}}function sColl(o,d){if(!o||typeof o!=='object'||d>5)return;if(sSeen.indexOf(o)>=0)return;sSeen.push(o);if(sSeen.length>6000)return;if(Array.isArray(o)){if(o.length>=2&&o.length<=3000&&o[0]&&typeof o[0]==='object'&&urlOf(o[0])&&sNameOf(o[0])){sPut(o);return;}for(var y=0;y<o.length&&y<50;y++)sColl(o[y],d+1);return;}var c=0;for(var kk in o){if(++c>300)break;if(kk.charAt(0)==='_'||kk.charAt(0)==='$')continue;var v;try{v=o[kk];}catch(e){continue;}if(v&&typeof v==='object'&&!v.nodeType)sColl(v,d+1);}}for(var so2=0;so2<objs.length;so2++){try{sColl(objs[so2],0);}catch(e){}}try{var e4=P,rt4=null;for(var l4=0;e4&&l4<12&&!rt4;l4++,e4=e4.parentElement){if(e4.__vue__)rt4=e4.__vue__.$root;}if(rt4){var q4=[rt4],n4=0;while(q4.length&&n4<400){var cm4=q4.shift();n4++;try{sColl(cm4.$props,0);sColl(cm4.$data,0);}catch(e){}if(cm4.$children)for(var c4=0;c4<cm4.$children.length;c4++)q4.push(cm4.$children[c4]);}}}catch(e){}var sCov=0;for(var sp=0;sp<sT;sp++)if(sFull[sp])sCov++;var sPre=null,sWd=0,sQ=false;if(pc===1){sWd=(pv.length>1&&pv.charAt(0)==='0')?pv.length:0;var sk=pk.replace(/[.*+?^${}()|[\\]\\\\]/g,'\\\\$&');sPre=new RegExp('([?&]'+sk+'=)'+pv+'(?=&|$)');sQ=sPre.test(here);}function sPage(n){if(n===sAbs)return here;var sv=String(n);while(sWd&&sv.length<sWd)sv='0'+sv;return here.replace(sPre,'$1'+sv);}if(sCov===sT||sQ){for(var sz=0;sz<sT;sz++){var sn=sNm[sz]||String(sz+1);var snm=nmOf(sn);var su=sFull[sz]||'';var sc0=(sz+1===sAbs)?1:0;if(sQ&&su)eps.push({name:snm,url:sPage(sz+1),stream:su,cur:sc0,id:'',path:''});else if(sQ)eps.push({name:snm,url:sPage(sz+1),cur:sc0,id:'',path:''});else eps.push({name:snm,url:su,cur:sc0,id:'',path:''});}return{line:{sid:'1',name:'选集',cur:1,episodes:eps},curName:eps[sAbs-1].name,vid:pvid,mode:sQ?(sCov===sT?'seg-state+page':'seg-page'):'seg-state'};}if(SEG.a!==1)return null;}if(hit){for(var z=0;z<N&&z<3000;z++){var du=urlOf(hit[z]);if(qok&&du)eps.push({name:nmOf(names[z]),url:pageOf(z),stream:du,cur:z===sel?1:0,id:'',path:''});else if(qok)eps.push({name:nmOf(names[z]),url:pageOf(z),cur:z===sel?1:0,id:'',path:''});else eps.push({name:nmOf(names[z]),url:du,cur:z===sel?1:0,id:'',path:''});}return{line:{sid:'1',name:'选集',cur:1,episodes:eps},curName:eps[sel].name,vid:pvid,mode:qok?'state+page':'state'};}if(!qok)return null;for(var w=0;w<N&&w<3000;w++)eps.push({name:nmOf(names[w]),url:pageOf(w),cur:w===sel?1:0,id:'',path:''});return{line:{sid:'1',name:'选集',cur:1,episodes:eps},curName:eps[sel].name,vid:pvid,mode:'query'};}if(genEpsFound===0&&!out.length){var __museDE=null;try{__museDE=__museDivEps();}catch(e){__museDE=null;}if(__museDE){out.push(__museDE.line);curEpName=__museDE.curName;if(!vid&&__museDE.vid)vid=__museDE.vid;}}{var __museEmbUsed=0;var __museEb=null;try{__museEb=__museEmbeddedEps();}catch(e){__museEb=null;}if(__museEb&&(__museEb.curKnown||__museEb._stream)){var __embStream=__museEb._stream?1:0;__museEb.streamTable=__embStream;delete __museEb._stream;var __totE=0;for(var __tei=0;__tei<out.length;__tei++)__totE+=(out[__tei].episodes||[]).length;var __embLonger=__embStream&&out.length===1&&__museEb.episodes.length>__totE&&__museEb.episodes.length>=__totE+2;var __embSameAddr=0;try{if(__embStream&&out.length===1&&__totE>=2&&__museEb.episodes.length>=__totE){var __oe=out[0].episodes||[];var __ou=__oe.length?(__oe[0].url||\"\"):\"\";var __same=!!__ou;for(var __osi=0;__osi<__oe.length;__osi++){if((__oe[__osi].url||\"\")!==__ou||__oe[__osi].stream){__same=0;break;}}if(__same&&!/\\.(?:m3u8|mp4|mkv|ts|flv|mov|webm|m4s|mpd)(?:$|[?#&]|%22|%27)/i.test(__ou))__embSameAddr=1;}}catch(e){__embSameAddr=0;}if(__embLonger||__embSameAddr){var __outCur='';for(var __oci=0;__oci<(out[0].episodes||[]).length;__oci++)if(out[0].episodes[__oci].cur){__outCur=out[0].episodes[__oci].name;break;}if(__outCur){var __hasCur=0;for(var __eci=0;__eci<__museEb.episodes.length;__eci++)if(__museEb.episodes[__eci].name===__outCur)__hasCur=1;if(__hasCur){for(var __ecj=0;__ecj<__museEb.episodes.length;__ecj++)__museEb.episodes[__ecj].cur=__museEb.episodes[__ecj].name===__outCur?1:0;__museEb.curKnown=1;}}}if(!out.length||(__totE<=2&&__museEb.episodes.length>__totE)||__embLonger||__embSameAddr){out=[__museEb];genLines++;__museEmbUsed=1;curEpName='';for(var __ebi=0;__ebi<__museEb.episodes.length;__ebi++)if(__museEb.episodes[__ebi].cur){curEpName=__museEb.episodes[__ebi].name;break;}}}if(!__museEmbUsed){var __museBb=null;try{__museBb=__museBareBtn();}catch(e){__museBb=null;}if(__museBb){var __tot=0;for(var __ti=0;__ti<out.length;__ti++)__tot+=(out[__ti].episodes||[]).length;if(!out.length||(__museBb.curKnown&&__museBb.episodes.length>=3&&__tot<=2&&__museBb.episodes.length>__tot)){out=[__museBb];genLines++;curEpName='';for(var __bbi=0;__bbi<__museBb.episodes.length;__bbi++)if(__museBb.episodes[__bbi].cur){curEpName=__museBb.episodes[__bbi].name;break;}}}}}if(!out.length){var __museLb=null;try{__museLb=__museLangBtn();}catch(e){__museLb=null;}if(__museLb){out.push(__museLb);genLines++;for(var __lbi=0;__lbi<__museLb.episodes.length;__lbi++)if(__museLb.episodes[__lbi].cur){curEpName=__museLb.episodes[__lbi].name;break;}}}try{var __here2=location.href.split('#')[0];for(var __li=0;__li<out.length;__li++){var __eps=out[__li].episodes||[];var __seenN={},__keep=[];function __score(__e){return (__e.cur?2:0)+(__e.url===__here2?1:0);}for(var __ei=0;__ei<__eps.length;__ei++){var __e=__eps[__ei];var __nm=String(__e.name||'').trim();var __q=/^(?:\\d{3,4}[pPkK]|4[kK]|8[kK]|蓝光|超清|高清|标清|流畅|原画|HD|SD|FHD|UHD|普通话|国语|粤语|英语|英文|日语|韩语)$/i.test(__nm);if(!__q){__keep.push(__e);continue;}if(__seenN[__nm]===undefined){__seenN[__nm]=__keep.length;__keep.push(__e);}else if(__score(__e)>__score(__keep[__seenN[__nm]]))__keep[__seenN[__nm]]=__e;}out[__li].episodes=__keep;}}catch(e){}try{(function(){function __rg(nm){var m=String(nm||'').replace(/\\s+/g,'').match(/^(?:第)?(\\d{1,4})[-—–~～](\\d{1,4})(?:集)?$/);if(!m)return null;var a=parseInt(m[1],10),b=parseInt(m[2],10);return a>=1&&a<1900&&b-a>=1&&b-a<=200?{a:a,b:b}:null;}var __ri=[];for(var i=0;i<out.length;i++)if(__rg(out[i].name))__ri.push(i);if(__ri.length<2)return;{var __rs=__ri.map(function(i2){return __rg(out[i2].name);}).sort(function(x,y){return x.a-y.a||x.b-y.b;});var __chain=true,__hi=__rs[0].b;for(var j=1;j<__rs.length;j++){if(__rs[j].a>__hi+1)__chain=false;if(__rs[j].b>__hi)__hi=__rs[j].b;}var __seen={},__ov=false;for(var k=0;k<__ri.length;k++){var __eps=out[__ri[k]].episodes||[];for(var e=0;e<__eps.length;e++){var __n=__museEpNum(__eps[e].name);if(__n>=0){if(__seen[__n])__ov=true;__seen[__n]=1;}}}var __dupRg=false,__rgSeen={};for(var dj=0;dj<__rs.length;dj++){var __rk=__rs[dj].a+'-'+__rs[dj].b;if(__rgSeen[__rk])__dupRg=true;__rgSeen[__rk]=1;}if(!__chain||__dupRg)return;}var __abs=[];var __segKeys={};for(var sk=0;sk<__ri.length;sk++){var __se=out[__ri[sk]].episodes||[];for(var se2=0;se2<__se.length;se2++){if(__se[se2].url)__segKeys['u'+__se[se2].url.split('#')[0]]=1;if(__se[se2].id)__segKeys['i'+__se[se2].id]=1;}}for(var ai=0;ai<out.length;ai++)if(__ri.indexOf(ai)<0&&out[ai].name==='选集'){var __ae=out[ai].episodes||[],__ovl=false;for(var ae2=0;ae2<__ae.length;ae2++){if((__ae[ae2].url&&__segKeys['u'+__ae[ae2].url.split('#')[0]])||(__ae[ae2].id&&__segKeys['i'+__ae[ae2].id]))__ovl=true;}if(__ovl)__abs.push(ai);}var __all=__ri.concat(__abs);var __here=location.href.split('#')[0];function __sc(ep){var s=0;if(ep.__lineCur)s+=16;if(ep.cur)s+=8;if(ep.id)s+=4;if(ep.stream)s+=4;if(ep.url&&ep.url.split('#')[0]!==__here)s+=2;if(/^第\\d+集$/.test(ep.name||''))s+=1;return s;}var __by={},__ord=[];for(var k2=0;k2<__all.length;k2++){var __es=out[__all[k2]].episodes||[];for(var e2=0;e2<__es.length;e2++){var __ep=__es[e2];__ep.__lineCur=out[__all[k2]].cur?1:0;var __nn=__museEpNum(__ep.name);var __key=__nn>=0?'n'+__nn:'t'+__ep.name;var __old=__by[__key];if(!__old){__by[__key]=__ep;__ord.push(__key);}else{var __cur=__old.cur||__ep.cur;if(__sc(__ep)>__sc(__old))__by[__key]=__ep;__by[__key].cur=__cur?1:0;}}}var __merged=__ord.map(function(k3){var __me2=__by[k3];delete __me2.__lineCur;return __me2;});__merged.sort(function(x,y){var a=__museEpNum(x.name),b=__museEpNum(y.name);return (a<0?1000000000:a)-(b<0?1000000000:b);});for(var m2=0;m2<__merged.length;m2++){var __me=__merged[m2];var __mn=__museEpNum(__me.name);if(__mn>=0){__me.name='第'+__mn+'集';if(!__me.id&&(!__me.url||__me.url.split('#')[0]===__here))__me.id='musebare'+__mn;}}var __anyCur=0;for",
        "(var c=0;c<__all.length;c++)if(out[__all[c]].cur)__anyCur=1;var __newOut=[],__placed=false;for(var o=0;o<out.length;o++){if(__all.indexOf(o)>=0){if(!__placed){__newOut.push({sid:'1',name:'选集',cur:__anyCur,episodes:__merged});__placed=true;}}else __newOut.push(out[o]);}out=__newOut;for(var q=0;q<__merged.length;q++)if(__merged[q].cur)curEpName=__merged[q].name;})();}catch(e){}var subs=[];try{subs=subEpsList();}catch(e){subs=[];}var diag='';if((sorted.length>1&&tabNames.length!==sorted.length)||tabRaw.length){var dc=[];for(var d1=0;d1<sorted.length;d1++)dc.push(sorted[d1].sid+':'+(sorted[d1].candRaw||'-'));diag='tabs='+tabNames.length+' srcA='+document.querySelectorAll('[class*=\"source\"] a').length+' srcLi='+document.querySelectorAll('[class*=\"source\"] li').length+' cand='+dc.join('|');var dr=[];for(var d2=0;d2<sorted.length;d2++){var Lr=sorted[d2];if(!Lr.candRaw&&Lr.raws.length)dr.push(Lr.sid+'='+Lr.raws.join('~'));}if(dr.length)diag+=(diag?' ':'')+'raw='+dr.join('|');if(tabRaw.length)diag+=(diag?' ':'')+'tabRaw='+tabRaw.join('|');if(tabSel>=0)diag+=(diag?' ':'')+'tsel='+tabSel;if(tabNames.length!==sorted.length){var hs=[];var cs=document.querySelectorAll('ul,ol,div');for(var hi=0;hi<cs.length&&hi<80;hi++){var c0=cs[hi];var ch=c0.children;if(!ch||ch.length<2||ch.length>8)continue;var ts2=[];var bad=false;for(var hj=0;hj<ch.length;hj++){var tt=tabText(ch[hj]);if(!tt||tt.length>12||epName(tt)){bad=true;break;}ts2.push(tt);}if(bad||ts2.length<2)continue;hs.push(((c0.getAttribute('class')||c0.tagName)||'').slice(0,30)+':'+ts2.slice(0,3).join('~'));if(hs.length>=3)break;}if(hs.length)diag+=(diag?' ':'')+'hunt='+hs.join('|');}}function articleBody(){try{var a=document.querySelector('.post-content[itemprop=\"articleBody\"]');if(a)return a;return document.querySelector('.post-content');}catch(e){return null;}}function inRemovedZone(el){try{var n=el;while(n&&n!==document.body){if(n.matches&&n.matches('.post-near,.content-copyright,.hot-news-section,.tags,.content-tabs,.txt-apps,.horizontal-banner,.article-ads-btn,.btn-app,.line,blockquote,table'))return true;n=n.parentElement;}return false;}catch(e){return false;}}function dplayerCfg(el){var c='';try{c=el.getAttribute('data-config')||'';}catch(e){}if(!c)return null;try{return JSON.parse(c);}catch(e){try{var m=/\\\"video\\\"\\s*:\\s*\\{[^}]*?\\\"url\\\"\\s*:\\s*\\\"((?:[^\\\"\\\\]|\\\\.)*)\\\"/.exec(c);if(m)return{video:{url:m[1].replace(/\\\\\\//g,'/')}};var m2=/\\\"video_h265\\\"\\s*:\\s*\\{[^}]*?\\\"url\\\"\\s*:\\s*\\\"((?:[^\\\"\\\\]|\\\\.)*)\\\"/.exec(c);if(m2)return{video_h265:{url:m2[1].replace(/\\\\\\//g,'/')}};}catch(e2){}return null;}}function dplayerUrl(cfg){try{var u=cfg&&cfg.video&&cfg.video.url;if(u&&/^https?:/i.test(u))return u;var h=cfg&&cfg.video_h265&&cfg.video_h265.url;if(h&&/^https?:/i.test(h))return h;}catch(e){}return '';}function dplayerLines(cfg){try{var v=cfg&&cfg.video;var arr=null;if(v&&Array.isArray(v.urls)&&v.urls.length)arr=v.urls;else if(cfg&&Array.isArray(cfg.lines)&&cfg.lines.length)arr=cfg.lines;if(!arr)return [];var r=[];for(var i=0;i<arr.length;i++){var x=arr[i];if(!x||typeof x.url!=='string'||!/^https?:/i.test(x.url))continue;var nm='';try{nm=cleanName((typeof x.name==='string'&&x.name)||(typeof x.label==='string'&&x.label)||'');}catch(e){}r.push({id:(x.id!=null?String(x.id):''),name:nm,url:x.url});}return r;}catch(e){return [];}}function dplayerSelLine(el,ls){try{var sc=(el.closest&&el.closest('.opt-shell'))||el.parentElement||document;var os=sc.querySelectorAll('[data-line-id]');for(var i=0;i<os.length;i++){var o=os[i];var cl=o.getAttribute('class')||'';if(!(/(^|\\s)(is-selected|selected|active|current|on)(\\s|$)/.test(cl)||o.getAttribute('aria-checked')==='true'||o.getAttribute('aria-selected')==='true'))continue;var lid=o.getAttribute('data-line-id')||'';var lt=cleanName(txt(o));for(var k=0;k<ls.length;k++){if(lt&&ls[k].name&&ls[k].name===lt)return k;}for(var k2=0;k2<ls.length;k2++){if(lid&&ls[k2].id===lid)return k2;}for(var k3=0;k3<ls.length;k3++){if(lid&&('l'+(k3+1))===lid)return k3;}}}catch(e){}return 0;}function dplayerEpisodes(){try{var dps=document.querySelectorAll('.dplayer[data-config]');if(!dps||!dps.length)return null;var eps=[];for(var i=0;i<dps.length;i++){var el=dps[i];try{if(hasAdMark(el)||inRecCtx(el))continue;}catch(e){}var cfg=dplayerCfg(el);var ls=dplayerLines(cfg);var u=dplayerUrl(cfg);if(!u&&ls.length)u=ls[0].url;if(!u)continue;eps.push({url:u,el:el,ls:ls});}if(!eps.length)return null;var art=articleBody();var atxt='';try{atxt=art?(art.innerText||art.textContent||''):'';}catch(e){}if(!atxt){try{atxt=document.body?(document.body.innerText||document.body.textContent||''):'';}catch(e){}}var epNames=atxt.match(/第[一二三四五六七八九十百]+集/g)||[];var curIdx=0;for(var j=0;j<eps.length;j++){var v=null;try{v=eps[j].el.querySelector('video');}catch(e){}if(v&&v.paused===false){curIdx=j;break;}}var lineName='';try{lineName=cleanName(document.title||'');}catch(e){}if(!lineName)lineName='视频';var epNm=[];for(var k=0;k<eps.length;k++){epNm.push(epNames.length>=eps.length?epNames[k]:(eps.length===1?'正片':('第'+(k+1)+'集')));}var nL=0;for(var q=0;q<eps.length;q++){if(eps[q].ls.length>nL)nL=eps[q].ls.length;}if(nL>=2){var curL=dplayerSelLine(eps[curIdx].el,eps[curIdx].ls);if(curL<0||curL>=nL)curL=0;var dls=[];for(var li=0;li<nL&&li<8;li++){var lnm='';for(var q2=0;q2<eps.length;q2++){var x2=eps[q2].ls[li];if(x2&&x2.name){lnm=x2.name;break;}}if(!lnm)lnm='线路'+(li+1);var les=[];for(var k4=0;k4<eps.length;k4++){var E=eps[k4];var lu=(E.ls.length>=2&&E.ls[li])?E.ls[li].url:E.url;les.push({name:epNm[k4],url:lu,cur:k4===curIdx?1:0});}dls.push({sid:(li===0?'dp':('dp'+(li+1))),name:lnm,cur:li===curL?1:0,episodes:les});}if(curL>=dls.length)curL=0;return{line:dls[curL],lines:dls,curUrl:dls[curL].episodes[curIdx].url,curName:epNm[curIdx]};}var out_eps=[];for(var k5=0;k5<eps.length;k5++){out_eps.push({name:epNm[k5],url:eps[k5].url,cur:k5===curIdx?1:0});}return{line:{sid:'dp',name:lineName,cur:1,episodes:out_eps},curUrl:eps[curIdx].url,curName:out_eps[curIdx].name};}catch(e){return null;}}function subEpsList(){try{var dps=document.querySelectorAll('.dplayer[data-config]');if(dps&&dps.length)return [];}catch(e){}try{var art=articleBody();if(!art)return [];var as=art.querySelectorAll('a[href]');var out2=[],seen={};for(var i=0;i<as.length&&out2.length<20;i++){var a=as[i];if(inRemovedZone(a))continue;var raw='';try{raw=a.getAttribute('href')||'';}catch(e){}if(!raw)continue;var u='';try{u=new URL(raw,location.href).href;}catch(e){continue;}var uu=null;try{uu=new URL(u);}catch(e){continue;}if(uu.host!==location.host)continue;if(!/^\\/archives\\/\\d+(\\/|\\.html)/.test(uu.pathname))continue;var norm=u.split('#')[0].split('?')[0];if(norm.charAt(norm.length-1)==='/')norm=norm.slice(0,-1);var cur=location.href.split('#')[0].split('?')[0];if(cur.charAt(cur.length-1)==='/')cur=cur.slice(0,-1);if(norm===cur)continue;if(seen[norm])continue;seen[norm]=1;var nm='';try{nm=cleanName(a.innerText||a.textContent||'');}catch(e){}out2.push({name:nm,url:u});}return out2;}catch(e){return [];}}function __museSlashSfx(u){var l=(''+u).toLowerCase();var sf=['.m3u8/','.mp4/'];for(var k=0;k<sf.length;k++){var i=l.indexOf(sf[k]);while(i>=0){var a=i+sf[k].length;var c=l.charAt(a);if(a>=l.length||c==='?'||c==='&'||c==='#')return true;i=l.indexOf(sf[k],a);}}return false;}function isStreamUrl(u){if(!u)return false;var __su=(''+u).trim();try{var __lq=__su.toLowerCase();var __bp=__lq.split(/[?#]/)[0].replace(/\\/+$/,'');var __bn=__bp.substring(__bp.lastIndexOf('/')+1).replace(/%(?:22|27)$/,'');try{__bn=decodeURIComponent(__bn);}catch(e){}if(/^(?:(?:.*[-_])?init(?:[0-9]+p?|[._-].*)?|(?:seg|segment|chunk|frag|fragment|part)[._-]?[0-9]+(?:[._-].*)?)\\.(?:mp4|m4s|m4v|ts|webm|mkv|mov|flv)$/.test(__bn)||/\\.m4s$/.test(__bn))return false;var __qi=__lq.indexOf('?');if(__qi>0&&!/(?:\\.m3u8|\\.mp4)$/.test(__lq.substring(0,__qi))&&/%2f[^&#]*\\.(?:m3u8|mp4)(?:$|&|#)/.test(__lq.substring(__qi+1)))return false;}catch(e){}if(/[\\x00-\\x20\\x7f\\\\]/.test(__su))return false;if(!/^(?:https?:\\/\\/[^\\/?#]+|\\/\\/[^\\/?#]+|\\/(?!\\/))/i.test(__su)){var __seg=__su.split(/[/?#]/)[0];if(!__seg||__seg.indexOf(':')>=0)return false;}if(__museSlashSfx(__su))return true;var l=__su.toLowerCase();var q=l.indexOf('?');var p=q>0?l.substring(0,q):l;if(p.slice(-5)==='.m3u8'||p.slice(-4)==='.mp4')return true;var i=l.indexOf('.m3u8');while(i>=0){var a=i+5;if(a>=l.length||l.charAt(a)==='&'||l.charAt(a)==='#'||l.substr(a,3)==='%22'||l.substr(a,3)==='%27'||l.charCodeAt(a)===34||l.charCodeAt(a)===39||l.charCodeAt(a)===41)return true;i=l.indexOf('.m3u8',a);}i=l.indexOf('.mp4');while(i>=0){var a2=i+4;if(a2>=l.length||l.charAt(a2)==='&'||l.charAt(a2)==='#'||l.substr(a2,3)==='%22'||l.substr(a2,3)==='%27'||l.charCodeAt(a2)===34||l.charCodeAt(a2)===39||l.charCodeAt(a2)===41)return true;i=l.indexOf('.mp4',a2);}return false;}function absUrl(u){if(!u)return '';try{return new URL(u,location.href).href;}catch(e){return u;}}function vidSrc(v){var s='';try{s=v.currentSrc||v.src||'';}catch(e){}if(s===location.href)s='';if(s&&/^https?:/i.test(s))return s;if(v.querySelector){try{var qs=v.querySelectorAll('source');for(var i=0;i<qs.length;i++){var q=qs[i].currentSrc||qs[i].src||'';if(q&&q!==location.href&&/^https?:/i.test(q))return q;}}catch(e){}}return s||'';}function vidSrcAny(v){var s='';try{s=v.currentSrc||v.src||'';}catch(e){}if(s===location.href)s='';if(s)return s;if(v.querySelector){try{var q=v.querySelector('source');if(q){var qs2=q.currentSrc||q.src||'';if(qs2&&qs2!==location.href)s=qs2;}}catch(e){}}return s||'';}function __museNeg(s){return String(s||'').replace(/(^|\\s)(?:no|not|non|without)[-_][^\\s]*/gi,' ');}function ctxStr(el){return __museNeg((el.getAttribute('class')||'')+' '+(el.getAttribute('id')||''));}function hasAdMark(el){var n=el;while(n&&n!==document.body){if(/(^|[\\s_\\-])(ad|ads|advert|adv",
        "ertisement|banner|sponsor|sponsored|promotion)([\\s_\\-]|$)/i.test(ctxStr(n)))return true;n=n.parentElement;}return false;}function inRecCtx(el){var n=el;while(n&&n!==document.body){if(/(^|[\\s_\\-])(recommend|recommended|related|thumbnail|thumbnails|preview|previews|more-videos|sidebar|also-watch)([\\s_\\-]|$)/i.test(ctxStr(n)))return true;n=n.parentElement;}return false;}function inPlayerCtx(el){var n=el;while(n&&n!==document.body){if(/(^|[\\s_\\-])(player|playbox|dplayer)([\\s_\\-]|$)/i.test(ctxStr(n)))return true;n=n.parentElement;}return false;}function isGifPrev(v){var c=v.getAttribute('class')||'';if(/gifVideo|lazyVideo/i.test(c))return true;if(v.hasAttribute&&v.hasAttribute('data-mp4'))return true;return false;}function elHidden(el){if(!el)return true;if(el.hidden)return true;if(/(^|[\\s_\\-])(displayNone|display-none|hidden|hide|invisible|collapsed)([\\s_\\-]|$)/i.test(ctxStr(el)))return true;var s=el.getAttribute?el.getAttribute('style')||'':'';if(/display\\s*:\\s*none/i.test(s)||/visibility\\s*:\\s*hidden/i.test(s))return true;try{var cs=getComputedStyle(el);if(cs&&(cs.display==='none'||cs.visibility==='hidden'))return true;}catch(e){}if(el.tagName==='VIDEO'){var w=el.getAttribute('width'),h=el.getAttribute('height');if((w!==null&&parseInt(w,10)===0)||(h!==null&&parseInt(h,10)===0))return true;}return false;}function vidArea(v){try{var r=v.getBoundingClientRect();if(r&&r.width>0&&r.height>0)return r.width*r.height;}catch(e){}var w=parseInt(v.getAttribute('width')||'0',10),h=parseInt(v.getAttribute('height')||'0',10);if(w>0&&h>0)return w*h;try{var a=v.videoWidth||0,b=v.videoHeight||0;if(a>0&&b>0)return a*b;}catch(e){}return 0;}function mainVideo(){var vs=document.querySelectorAll('video');var best=null,bs=-1;for(var i=0;i<vs.length;i++){var v=vs[i];if(isGifPrev(v)||hasAdMark(v)||inRecCtx(v)||elHidden(v))continue;var s=vidArea(v);if(s>bs){bs=s;best=v;}}return best;}function mainVideoSrc(){var mv=mainVideo();if(!mv)return '';var s=vidSrc(mv);if(!s)return '';if(/^blob:/i.test(s))return '';if(/^https?:/i.test(s))return s;return absUrl(s);}function playerScope(mv){if(!mv)return document;var sc=mv.parentElement||document;var n=mv.parentElement;for(var d=0;d<4&&n;d++){if(/(^|[\\s_\\-])player([\\s_\\-]|$)/i.test(ctxStr(n)))sc=n;n=n.parentElement;}return sc||document;}function adRollUi(mv){var n=mv.parentElement;for(var d=0;d<6&&n&&n!==document.body;d++){var c=ctxStr(n);if(/(^|[\\s_\\-])(adrollrunning|adroll-running|preroll-playing|vast-playing|ad-showing|ima-ad-showing)([\\s_\\-]|$)/i.test(c))return true;var ui=n.querySelectorAll('[class],[id]');for(var i=0;i<ui.length&&i<400;i++){var s=ctxStr(ui[i]);if(/adroll(skip|timeelapsed|container|link)|(^|[\\s_\\-])(skip-?ad|ad-?skip|vast-?skip)([\\s_\\-]|$)/i.test(s)&&!elHidden(ui[i]))return true;}n=n.parentElement;}return false;}function adPlaying(){try{var mv=mainVideo();if(!mv)return false;try{var cu=mv.currentSrc||mv.getAttribute('src')||'';if(cu&&/^https?:/i.test(cu)){var own=mv.querySelectorAll('source[src]');for(var oi=0;oi<own.length;oi++){if(absUrl(own[oi].getAttribute('src'))===cu)return false;}var kd=__museKvsDecl();if(kd&&kd.all){for(var ki=0;ki<kd.all.length;ki++){if(kd.all[ki].u===cu)return false;}}}}catch(e0){}if(adRollUi(mv))return true;var sc=playerScope(mv);var sk=sc.querySelectorAll('[class*=skip],[id*=skip]');for(var i=0;i<sk.length;i++){if(elHidden(sk[i]))continue;if(/(skip[-_ ]?(ad|ads|advert)|ad[-_ ]?skip|skipad|adskip)/i.test(ctxStr(sk[i])))return true;}var els=sc.querySelectorAll('button,a,div,span');for(var j=0;j<els.length;j++){var e=els[j];if(e.children&&e.children.length>0)continue;var t=txt(e);if(t&&t.length<40&&/^(\\d{1,2}\\s*(s|秒)?\\s*)?(skip\\s*ad|ad\\s*skip|跳过广告|跳過廣告|広告をスキップ|광고\\s*건너뛰기)/i.test(t))return true;}var ovs=sc.querySelectorAll('[class*=preroll],[class*=vast],[id*=preroll],[id*=vast]');for(var k=0;k<ovs.length;k++){if(!elHidden(ovs[k]))return true;}return false;}catch(e){return false;}}function adSrcs(){var out=[],seen={};function add(u){if(!u)return;u=absUrl(u);if(!/^https?:/i.test(u))return;if(!isStreamUrl(u))return;if(seen[u])return;seen[u]=1;out.push(u);}try{var vs=document.querySelectorAll('video');for(var i=0;i<vs.length;i++){var v=vs[i];var dm=v.getAttribute('data-mp4');if(dm)add(dm);if(!vidSrcAny(v)){var ds=v.getAttribute('data-src');if(ds)add(ds);var du=v.getAttribute('data-url');if(du)add(du);}if(isGifPrev(v)||hasAdMark(v)||inRecCtx(v)||(v.loop&&v.muted))add(vidSrcAny(v));}if(adPlaying()){var mv=mainVideo();if(mv)add(vidSrcAny(mv));}}catch(e){}return out.slice(0,50);}function mediaDefDefault(){try{var ss=document.querySelectorAll('script');for(var i=0;i<ss.length;i++){var t=ss[i].textContent||'';if(t.indexOf('mediaDefinitions')<0)continue;var m;var re1=/\"defaultQuality\"\\s*:\\s*true[^}]{0,300}?\"videoUrl\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"/g;while((m=re1.exec(t))!==null){var u=m[1].replace(/\\\\\\//g,'/');if(isStreamUrl(u))return u;}var re2=/\"videoUrl\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"[^}]{0,300}?\"defaultQuality\"\\s*:\\s*true/g;while((m=re2.exec(t))!==null){var u2=m[1].replace(/\\\\\\//g,'/');if(isStreamUrl(u2))return u2;}}return '';}catch(e){return '';}}function parseQuoted(s,pos){var q=s.charAt(pos);if(q!==\"'\"&&q!=='\"')return null;var out='',i=pos+1;while(i<s.length){var ch=s.charAt(i);if(ch==='\\\\'){var nx=s.charAt(i+1);if(nx==='u'){out+=String.fromCharCode(parseInt(s.substr(i+2,4),16));i+=6;continue;}if(nx==='x'){out+=String.fromCharCode(parseInt(s.substr(i+2,2),16));i+=4;continue;}if(nx==='n'){out+='\\n';i+=2;continue;}if(nx==='r'){out+='\\r';i+=2;continue;}if(nx==='t'){out+='\\t';i+=2;continue;}out+=nx;i+=2;continue;}if(ch===q)return [out,i+1];out+=ch;i++;}return null;}function tokOf(n,a){if(a<=36)return n.toString(a);var s='',c=n;do{var r=c%a;s=((r>35?String.fromCharCode(r+29):r.toString(36))+s);c=Math.floor(c/a);}while(c>0);return s;}function decodePacker(t){var start=t.indexOf('eval(function(p,a,c,k,e,d)');if(start<0)return '';var call=-1;for(var i=start;i<t.length-2;i++){if(t.charAt(i)==='}'){var j=i+1;while(j<t.length&&(t.charAt(j)===' '||t.charAt(j)==='\\t'||t.charAt(j)==='\\n'||t.charAt(j)==='\\r'))j++;if(t.charAt(j)==='('){var k2=j+1;while(k2<t.length&&(t.charAt(k2)===' '||t.charAt(k2)==='\\t'||t.charAt(k2)==='\\n'||t.charAt(k2)==='\\r'))k2++;if(t.charAt(k2)===\"'\"||t.charAt(k2)==='\"'){call=k2;break;}}}}if(call<0)return '';var p1=parseQuoted(t,call);if(!p1)return '';var rest=t.slice(p1[1]);var m=/^\\s*,\\s*(\\d+)\\s*,\\s*(\\d+)\\s*,\\s*/.exec(rest);if(!m)return '';var a=parseInt(m[1],10),c=parseInt(m[2],10);var k1=parseQuoted(t,p1[1]+m[0].length);if(!k1)return '';var p=p1[0],k=k1[0].split('|');for(var j2=c-1;j2>=0;j2--){var tok=tokOf(j2,a);var rep=(k[j2]!==undefined&&k[j2]!=='')?k[j2]:tok;if(rep===tok)continue;p=p.replace(new RegExp('\\\\b'+tok+'\\\\b','g'),rep);}return p;}function packedSource(){try{var ss=document.querySelectorAll('script');for(var i=0;i<ss.length;i++){var t=ss[i].textContent||'';if(t.indexOf('eval(function(p,a,c,k,e,d)')<0)continue;var dec=decodePacker(t);if(!dec)continue;var m=/source\\s*[:=]\\s*[^;]{0,400}?(https?:\\/\\/[^'\"\\s;]+\\.(?:m3u8|mp4)[^'\"\\s;]*)/.exec(dec);if(m&&isStreamUrl(m[1])){var rw=pageRw(m[1]);return (rw&&isStreamUrl(rw))?rw:m[1];}}}catch(e){}return '';}function pageRw(raw){try{var RW=/\\b([A-Za-z_$][\\w$]*)\\s*=\\s*\\1\\.replace\\(\\s*\\/((?:\\\\.|[^\\/\\\\\\n])+)\\/([gimsuy]*)\\s*,\\s*(['\"])([^'\"\\n]*)\\4\\s*\\)/g;var ss=document.querySelectorAll('script');for(var i=0;i<ss.length;i++){var t=ss[i].textContent||'';if(t.indexOf('.replace(')<0)continue;var m;RW.lastIndex=0;while((m=RW.exec(t))){if(m[1]!=='source')continue;var re;try{re=new RegExp(m[2],m[3]);}catch(e){continue;}var out=raw.replace(re,m[5]);if(out===raw)continue;try{if(new URL(out).origin===location.origin)return out;}catch(e){}}}}catch(e){}return '';}function perfM3u8(){try{if(!window.performance||!performance.getEntriesByType)return '';var es=performance.getEntriesByType('resource');var found=[];for(var i=0;i<es.length;i++){var u=es[i].name||'';if(es[i].initiatorType==='iframe'||es[i].initiatorType==='navigation'){var pu='';try{var uo=new URL(u);uo.searchParams.forEach(function(val){if(!pu&&/\\.m3u8($|[?#])/i.test(val)){try{pu=new URL(val,u).href;}catch(e2){}}});}catch(e1){}if(!pu)continue;u=pu;}if(/\\.m3u8($|[?&#])/i.test(u)&&found.indexOf(u)<0)found.push(u);}if(found.length===1)return found[0];return '';}catch(e){return '';}}function frameStream(){try{var AD=/(^|[\\s_\\-])(ad|ads|advert|advertisement|banner|sponsor|sponsored|promotion)([\\s_\\-]|$)/i;var PL=/(^|[\\s_\\-])(player|playbox|dplayer)([\\s_\\-]|$)/i;var RC=/(^|[\\s_\\-])(recommend|recommended|related|thumbnail|thumbnails|preview|previews|more-videos|sidebar|also-watch)([\\s_\\-]|$)/i;function cx(el){return __museNeg(((el.getAttribute&&el.getAttribute('class'))||'')+' '+((el.getAttribute&&el.getAttribute('id'))||''));}function up(el,re){var d=el.ownerDocument,n=el;while(n&&n!==d.body&&n!==d.documentElement){if(re.test(cx(n)))return true;n=n.parentElement;}return false;}var fr=document.querySelectorAll('iframe');for(var k=0;k<fr.length;k++){var f=fr[k];if(up(f,AD)||!up(f,PL))continue;var d=null,w=null;try{d=f.contentDocument;w=f.contentWindow;}catch(e){}if(!d||!d.body)conti",
        "nue;var vs=d.querySelectorAll('video'),best=null,bs=-1;for(var i=0;i<vs.length;i++){var v=vs[i];if(up(v,AD)||up(v,RC)||(v.loop&&v.muted))continue;var r=v.getBoundingClientRect(),a=r.width*r.height;if(a>bs){bs=a;best=v;}}if(best){var s='';try{s=best.currentSrc||best.getAttribute('src')||'';}catch(e){}if(/^https?:/i.test(s)&&isStreamUrl(s))return s;}try{var es=w.performance.getEntriesByType('resource'),fl=[];for(var j=0;j<es.length;j++){var u=es[j].name||'';if(/\\.m3u8($|[?&#])/i.test(u)&&fl.indexOf(u)<0)fl.push(u);}if(fl.length===1)return fl[0];}catch(e){}}return '';}catch(e){return '';}}/*2026-11-30 批2（借鉴 Hentai-Park 思路自写）：只新增认法——KVS 去 _redirect/优先 get_file、mediaDefinitions mp4 回落、混淆元组只做字典替换不执行；认不出照原路*/function __museKvsRedir(fv){var r={};try{if(fv&&typeof fv==='object'){for(var k in fv){var m=/^(video_(?:alt_)?url[0-9]*)_redirect$/.exec(k);if(m&&String(fv[k])==='1')r[m[1]]=1;}}}catch(e){}try{var ss=document.querySelectorAll('script');for(var i=0;i<ss.length;i++){var t=ss[i].textContent||'';if(t.indexOf('_redirect')<0)continue;var re=/(video_(?:alt_)?url[0-9]*)_redirect[ ]*:[ ]*['\"]?1['\"]?/g;var m2;while((m2=re.exec(t))!==null)r[m2[1]]=1;}}catch(e){}return r;}function __museKvsPick(list,fv){try{if(!list||!list.length)return list;var rd=__museKvsRedir(fv);var keep=[],gf=[];for(var i=0;i<list.length;i++){var x=list[i];var k=x.o===0?'video_url':x.o===1?'video_alt_url':'video_alt_url'+x.o;if(rd[k])continue;keep.push(x);if(/\\/get_file\\//.test(x.u))gf.push(x);}if(gf.length)return gf;if(keep.length)return keep;}catch(e){}return list;}function __museMdMp4(){try{var ss=document.querySelectorAll('script');for(var i=0;i<ss.length;i++){var t=ss[i].textContent||'';if(t.indexOf('mediaDefinitions')<0)continue;var re=/\\{[^{}]*\"videoUrl\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"[^{}]*\\}/g;var m,best=null;while((m=re.exec(t))!==null){var o=m[0];var u=m[1].replace(/\\\\\\//g,'/');if(!/^https?:/i.test(u))continue;if(/\"remote\"\\s*:\\s*true/.test(o))continue;var fm=/\"format\"\\s*:\\s*\"([^\"]*)\"/.exec(o);var f=fm?fm[1].toLowerCase():'';if(f!=='mp4'&&!(!f&&/\\.mp4(\\?|$)/i.test(u)))continue;if(!isStreamUrl(u))continue;var hm=/\"height\"\\s*:\\s*\"?(\\d+)/.exec(o)||/\"quality\"\\s*:\\s*\"?(\\d+)/.exec(o);var h=hm?parseInt(hm[1],10):0;var d=/\"defaultQuality\"\\s*:\\s*true/.test(o)?1:0;if(!best||d>best.d||(d===best.d&&h>best.h))best={u:u,h:h,d:d};}if(best)return best.u;}}catch(e){}return '';}function __musePkLit(s){return s.replace(/\\\\(u[0-9a-fA-F]{4}|x[0-9a-fA-F]{2}|[\\\\'\"nrt])/g,function(_,e){if(e.charAt(0)==='u'||e.charAt(0)==='x')return String.fromCharCode(parseInt(e.slice(1),16));return e==='n'?'\\n':e==='r'?'\\r':e==='t'?'\\t':e;});}function __musePackDec(t){var out=[];try{var re=/\\}\\s*\\(\\s*'((?:\\\\.|[^'\\\\])*)'\\s*,\\s*(\\d+)\\s*,\\s*(\\d+)\\s*,\\s*'((?:\\\\.|[^'\\\\])*)'\\.split\\(\\s*'\\|'\\s*\\)/g;var m;while((m=re.exec(t))!==null&&out.length<6){var a=parseInt(m[2],10),c=parseInt(m[3],10);if(a<2||a>62||c>20000)continue;var p=__musePkLit(m[1]),k=__musePkLit(m[4]).split('|');var dict={};for(var i=0;i<c;i++){if(k[i])dict[tokOf(i,a)]=k[i];}out.push(p.replace(/\\b[0-9a-zA-Z]+\\b/g,function(w){return Object.prototype.hasOwnProperty.call(dict,w)?dict[w]:w;}));}}catch(e){}return out;}function __musePackedAny(kind){try{var ss=document.querySelectorAll('script');for(var i=0;i<ss.length;i++){var t=ss[i].textContent||'';if(t.indexOf(\".split('|')\")<0)continue;var ps=__musePackDec(t);for(var j=0;j<ps.length;j++){var re=/(?:file|src|source|hls[0-9]?|videoUrl|url)['\"]?\\s*[:=]\\s*['\"](https?:\\/\\/[^'\"\\s\\\\]+)['\"]/g;var m,first='';while((m=re.exec(ps[j]))!==null){var u=m[1];if(!isStreamUrl(u))continue;if(/\\.m3u8/i.test(u))return u;if(!first)first=u;}if(first&&kind!=='m3u8')return first;}}}catch(e){}return '';}/*push v53 KVS*/function __museKvsDecl(){try{if(window.__museKvsC!==undefined&&window.__museKvsC.h===location.href)return window.__museKvsC.v;var list=[];function add(u,t,ord,sz){if(!u||typeof u!=='string')return;u=u.trim();if(u.indexOf('function/')===0)return;var a=absUrl(u);if(!/^https?:/i.test(a)||!isStreamUrl(a))return;var h=0;var ts=String(t||'');var m=/([0-9]{3,4})[pP]/.exec(ts);if(m)h=parseInt(m[1],10);else{var mk=/([0-9])[kK]/.exec(ts);if(mk){var kn=parseInt(mk[1],10);h=kn===8?4320:kn===4?2160:kn===2?1440:kn*540;}else{var ms=/[0-9]+[xX]([0-9]+)/.exec(String(sz||''));if(ms)h=parseInt(ms[1],10);}}var w=0;var mw=/([0-9]+)[xX]([0-9]+)/.exec(String(sz||''));if(mw){w=parseInt(mw[1],10);if(!h)h=parseInt(mw[2],10);}list.push({u:a,h:h,w:w,t:ts,o:ord});}var fv=null;try{fv=window.flashvars;}catch(e){fv=null;}var ds='';try{if(fv&&fv.default_slot!=null)ds=String(fv.default_slot);}catch(e){}if(fv&&typeof fv==='object'){add(fv.video_url,fv.video_url_text,0,fv.video_url_size);for(var i=1;i<10;i++){var key=i===1?'video_alt_url':'video_alt_url'+i;add(fv[key],fv[key+'_text'],i,fv[key+'_size']);}}if(!list.length){var ss=document.querySelectorAll('script');for(var s=0;s<ss.length&&!list.length;s++){var tx=ss[s].textContent||'';if(tx.indexOf('video_url')<0||(tx.indexOf('kt_player')<0&&tx.indexOf('flashvars')<0))continue;if(!ds){var mds=/default_slot[ ]*:[ ]*'([0-9]+)'/.exec(tx);if(mds)ds=mds[1];}var mp={};var re=/(video_(?:alt_)?url[0-9]*)(_text|_size)?[ ]*:[ ]*'([^']*)'/g;var mm;while((mm=re.exec(tx))!==null){var kk=mm[1];if(!mp[kk])mp[kk]={};mp[kk][mm[2]==='_text'?'t':(mm[2]==='_size'?'s':'u')]=mm[3];}var ks=['video_url','video_alt_url'];for(var j=2;j<10;j++)ks.push('video_alt_url'+j);for(var q=0;q<ks.length;q++){var e2=mp[ks[q]];if(e2)add(e2.u,e2.t,q,e2.s);}}}if(!list.length){try{var sv=mainVideo();if(!sv||sv.querySelectorAll('source[src]').length<2){var vs0=document.querySelectorAll('video');sv=null;for(var vq=0;vq<vs0.length;vq++){if(vs0[vq].querySelectorAll('source[src]').length>=2&&!hasAdMark(vs0[vq])){sv=vs0[vq];break;}}}if(sv){var so=sv.querySelectorAll('source[src]');var at=['size','label','res','data-res','data-quality','quality','data-label','title'];for(var si=0;si<so.length;si++){var sE=so[si];var su=sE.getAttribute('src')||'';var st='';for(var ai=0;ai<at.length&&!st;ai++){st=String(sE.getAttribute(at[ai])||'').trim();}if(/^[0-9]{3,4}$/.test(st))st+='p';if(!/[0-9]{3,4}[pP]|[0-9][kK]/.test(st)){var um=/(?:^|[^0-9])([0-9]{3,4})[pP](?:[^a-zA-Z0-9]|$)/.exec(su);if(um)st=(st?st+' ':'')+um[1]+'p';}add(su,st,so.length-1-si,'');}var kq={},l2=[];for(var x0=0;x0<list.length;x0++){var kx=list[x0].h>0?('h'+list[x0].h):('t'+(list[x0].t||list[x0].u));if(kq[kx])continue;kq[kx]=1;l2.push(list[x0]);}list=l2.length>=2?l2:[];if(list.length&&!ds)ds=String(so.length);}}catch(e){list=[];}}if(!list.length){try{var a2=__museScriptTiers();for(var a2i=0;a2i<a2.length;a2i++)add(a2[a2i].u,a2[a2i].t,a2.length-1-a2i,'');if(list.length>=2){if(!ds)ds=String(a2.length);}else list=[];}catch(e){list=[];}}list=__museKvsPick(list,fv);var best=null;for(var b=0;b<list.length;b++){var x=list[b];if(!best||x.h>best.h||(x.h===best.h&&x.o>best.o))best=x;}var v=best?{u:best.u,t:best.t||(best.h?best.h+'p':''),n:list.length,all:list,ds:ds}:null;window.__museKvsC={h:location.href,v:v};return v;}catch(e){return null;}}function preloadM3u8(){try{var ls=document.querySelectorAll('link[rel=\"preload\"][href*=\".m3u8\"]');for(var i=0;i<ls.length;i++){var h=ls[i].href||'';if(/^https?:/i.test(h)&&isStreamUrl(h))return h;}}catch(e){}return '';}function mainStream(){try{var md0=mediaDefDefault();if(md0)return md0;var kv0=__museKvsDecl();if(kv0&&kv0.u)return kv0.u;var pm=preloadM3u8();if(pm)return pm;var h5=__museH5Hls();if(h5)return h5;var mv=mainVideo();if(mv&&!adPlaying()){var s=vidSrc(mv);if(s&&/^https?:/i.test(s)&&isStreamUrl(s))return s;}try{var c=window.player_aaaa||window.player_data||window.player_config||window.MacPlayer;if(c&&c.url&&isStreamUrl(c.url))return absUrl(c.url);}catch(e){}var md=mediaDefDefault();if(md)return md;var pk=packedSource();if(pk)return pk;var pf=perfM3u8();if(pf)return pf;var fsr=frameStream();if(fsr)return fsr;var mp4d=__museMdMp4();if(mp4d)return mp4d;var pka=__musePackedAny('');if(pka)return pka;return '';}catch(e){return '';}}function mediaDefAll(){var out=[];try{var ss=document.querySelectorAll('script');var seenKey=location.href.split('#')[0];for(var i=0;i<ss.length;i++){var sc=ss[i];if(sc.__museTierSeen&&sc.__museTierSeen!==seenKey)continue;if(!sc.__museTierSeen){try{sc.__museTierSeen=seenKey;}catch(e){}}var t=sc.textContent||'';var k=t.indexOf('mediaDefinitions');if(k<0)continue;var a=t.indexOf('[',k);if(a<0||a-k>40)continue;var dep=0,q='',e=-1;for(var p=a;p<t.length;p++){var ch=t.charAt(p);if(q){if(ch==='\\\\'){p++;continue;}if(ch===q)q='';continue;}if(ch==='\"'||ch===\"'\"){q=ch;continue;}if(ch==='[')dep++;else if(ch===']'){dep--;if(dep===0){e=p;break;}}}if(e<0)continue;var seg=t.substring(a,e+1);var objs=[],od=0,oq='',os=-1;for(var c=0;c<seg.length;c++){var cc=seg.charAt(c);if(oq){if(cc==='\\\\'){c++;continue;}if(cc===oq)oq='';continue;}if(cc==='\"'||cc===\"'\"){oq=cc;continue;}if(cc==='{'){if(od===0)os=c;od++;}else if(cc==='}'){od--;if(od===0&&os>=0){objs.push(seg.substring(os,c+1));os=-1;}}}for(var oi=0;oi<objs.length&&out.length<8;oi++){var o=objs[oi];var m=/\"videoUrl\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"/.exec(o);if(!m)continue;var u=m[1].replace(/\\\\\\//g,'/');if(!/^https?:/i.test(u))continue;if(/\"remote\"\\s*:\\s*true/.test(o))continue;var fm=/\"format\"\\s*:\\s*\"([^\"]*)\"/.exec(o);var isH=fm?fm[1].toLowerCase()==='hls':/\\.m3u8/i.test(u);if(!isH)continue;var hm=/\"height\"\\s*:\\s*\"?(\\d+)/.exec(o)||/\"quality\"\\s*:\\s*\"?(\\d+)/.exec(o);var dq=/\"defaultQuality\"\\s*:\\s*true/.test(o)?1:0;var dup=false;for(var j=0;j<out.length;j++)if(out[j].u===u)dup=true;if(!dup)out.push({u:u,h:hm?parseInt(hm[1],10):0,d:dq});}if(out.length)return out;}}catch(e){}return out;}function __museDeclScan(){try{var strong={},weak={},banned={},ns=0,nw=0;function rg(x){x=(x||'').toLowerCase().replace(/\\.+$/,'');var p=x.split('.');if(p.length<3)return x;for(var i=1;i<p.length-1;i++){if(p[i]==='s3'||p[i].indexOf('s3-website')===0)return p.slice(i-1).join('.');}if(p[0]==='s3'&&p.length>=4)return x;var l2=p[p.length-2]+'.'+p[p.length-1];var priv=',github.io,gitlab.io,appspot.com,herokuapp.com,netlify.app,vercel.app,blogspot.com,wordpress.com,pages.dev,workers.dev,cloudfront.net,firebaseapp.com,azurewebsites.net,b-cdn.net,web.app,r2.dev,deno.dev,fly.dev,onrender.com,railway.app,glitch.me,repl.co,replit.dev,hf.space,streamlit.app,bitbucket.io,gitbook.io,readthedocs.io,surge.sh,amazonaws.com,';if(priv.indexOf(','+l2+',')>=0)return p[p.length-3]+'.'+l2;if(/^(co|com|org|net|ac|gov|edu|me|ltd|plc|nhs|police|mod|gob|gen|nom|ind|emp|firm|info|k12|lg|parliament|ne|or|go|sch|mil)\\.[a-z]{2}$/.test(l2))return p[p.length-3]+'.'+l2;if(p[p.length-1]==='cn'&&/^(ah|bj|cq|fj|gd|gs|gx|gz|ha|hb|he|hi|hl|hn|jl|js|jx|ln|nm|nx|qh|sc|sd|sh|sn|sx|tj|xj|xz|yn|zj|hk|mo|tw)$/.test(p[p.length-2]))return p[p.length-3]+'.'+l2;return l2;}var BADWORD=/(recommend|related|sidebar|advert|sponsor|trailer|preroll|pre-roll|itemlist|adsbygoogle|banner|promo|popup|pop-up|guess|ranking|preview(?!(image|img|pic|thumb))|广告|推广|推荐|相关|预告|贴片|赞助|热门|排行|猜你喜欢)/i;var BADKEY=/(^|[^a-z0-9])((?:ad|ads|adlist|advert|recommend|related|trailer|preroll|itemlist|banner|promo|sponsor|preview(?!(?:image|img|pic|thumb)))[\\w-]*(?: [\\w-]+)?|(?:推荐|相关推荐|广告|预告|贴片)[\\u4e00-\\u9fff]{0,6})\\\\?[\"']?\\s*[:=：]/i;function badCtx(near,far){var c1=String(near||'');if(BADWORD.test(c1)||BADKEY.test(c1))return true;var c2=String(far||'');return BADKEY.test(c2);}function adPath(a){try{var pp=new URL(a).pathname.toLowerCase().split('/');for(var i=0;i<pp.length;i++){var s=pp[i];if(s==='ad'||s==='ads'||s==='advert'||s==='advertising'||s==='preroll'||s==='pre-roll'||s==='sponsor'||s==='sponsored'||s==='promo'||s==='banner'||s==='trailer'||s==='preview')return true;}}catch(e){}return false;}function banKey(a){try{var u=new URL(a);var h=u.hostname.toLowerCase().replace(/\\.+$/,'');var p=u.pathname;try{p=decodeURIComponent(p);}catch(e){}p=p.toLowerCase().replace(/\\/{2,}/g,'/');var port=u.port;if(port==='80'||port==='443')port='';return h+(port?':'+port:'')+p;}catch(e){return String(a||'').toLowerCase();}}function ban(a){var k=banKey(a);if(banned[k])return;banned[k]=1;for(var w in weak){if(banKey(w)===k){delete weak[w];nw--;}}}function commentSpans(t,mode){var spans=[],n=t.length,i=0;if(mode==='html'){while(i<n){var hs=t.indexOf('<!--',i);if(hs<0)break;var he=t.indexOf('-->',hs+4);var hend=he<0?n:he+3;spans.push([hs,hend]);i=hend;}return spans;}var last='';while(i<n){var c=t.charAt(i),c2=t.charAt(i+1);if(c==='/'&&c2==='/'){var s=i;i+=2;while(i<n&&t.charAt(i)!=='\\n'&&t.charAt(i)!=='\\r')i++;spans.push([s,i]);last='';continue;}if(c==='/'&&c2==='*'){var s2=i;var e=t.indexOf('*/',i+2);i=e<0?n:e+2;spans.push([s2,i]);last='';continue;}if(c==='<'&&t.substr(i,4)==='<!--'){var s3=i;if(mode==='json'){var e3=t.indexOf('-->',i+4);i=e3<0?n:e3+3;}else{while(i<n&&t.charAt(i)!=='\\n'&&t.charAt(i)!=='\\r')i++;}spans.push([s3,i]);last='';continue;}if(c==='\"'||c===\"'\"||c==='`'){var q=c;i++;while(i<n){var d=t.charAt(i);if(d==='\\\\'){i+=2;continue;}if(d===q){i++;break;}if(q!=='`'&&(d==='\\n'||d==='\\r'))break;i++;}last=q;continue;}if(c==='/'){if(mode!=='json'&&(!last||'(,=:[!&|?{};+-*%<>^~'.indexOf(last)>=0||last==='return'||last==='typeof'||last==='case'||last==='in'||last==='of'||last==='new'||last==='delete'||last==='void'||last==='instanceof'||last==='do'||last==='else'||last==='yield'||last==='await')){i++;var inClass=false;while(i<n){var d2=t.charAt(i);if(d2==='\\\\'){i+=2;continue;}if(d2==='\\n'||d2==='\\r')break;if(d2==='[')inClass=true;else if(d2===']')inClass=false;else if(d2==='/'&&!inClass){i++;break;}i++;}while(i<n&&/[a-z]/i.test(t.charAt(i)))i++;last='/';continue;}last='/';i++;continue;}if(/[A-Za-z_$]/.test(c)){var s4=i;while(i<n&&/[\\w$]/.test(t.charAt(i)))i++;last=t.slice(s4,i);continue;}if(/[0-9]/.test(c)){while(i<n&&/[\\w.]/.test(t.charAt(i)))i++;last='0';continue;}if(!/\\s/.test(c))last=c;i++;}return spans;}function inComment(sp,pos){var lo=0,hi=sp.length-1;while(lo<=hi){var mid=(lo+hi)>>1;if(pos<sp[mid][0])hi=mid-1;else if(pos>=sp[mid][1])lo=mid+1;else return true;}return false;}function reg(u,near,far,isStrong,forceBad){try{if(!u||u.length>2048)return;u=(''+u).replace(/&amp;/gi,'&').replace(/\\\\\\//g,'/').replace(/\\\\u002f/gi,'/');var a=absUrl(u);if(!/^https?:/i.test(a))return;var pu;try{pu=new URL(a);}catch(e){return;}if(!/\\.m3u8$/i.test(pu.pathname))return;if(!isStreamUrl(a))return;if(adPath(a)){ban(a);return;}if(forceBad||badCtx(near,far)){ban(a);return;}if(!isStrong&&banned[banKey(a)])return;if(!isStrong){var h=pu.hostname.toLowerCase();if(rg(h)!==rg(location.hostname.toLowerCase()))return;if(!weak[a]){weak[a]=1;nw++;}}else if(!strong[a]){strong[a]=1;ns++;}}catch(e){}}var ss=document.querySelectorAll('script');var budget=3000000;for(var i=0;i<ss.length&&budget>0;i++){var t=ss[i].textContent||'';if(!t||t.length>600000||!/\\.m3u8/i.test(t))continue;budget-=t.length;var ty=String(ss[i].type||'').toLowerCase();var mode=ty.indexOf('json')>=0?'json':((ty.indexOf('html')>=0||ty.indexOf('template')>=0)?'html':'js');var itemList=/\\\\?[\"']?@type\\\\?[\"']?\\s*[:=]\\s*(?:\\[\\s*(?:\\\\?[\"'][^\"']{0,64}\\\\?[\"']\\s*,\\s*){0,4})?\\\\?[\"']ItemList\\\\?[\"']/i.test(t);var spans=commentSpans(t,mode);var m,re=/(?:contentUrl|embedUrl)[\"']?\\s*[:=]\\s*[\"']([^\"']{1,2048}?\\.m3u8(?:[?#][^\"']{0,1024})?)[\"']/gi;while((m=re.exec(t))!==null){var near=t.slice(Math.max(0,m.index-160),m.index)+' '+t.slice(m.index+m[0].length,m.index+m[0].length+400);var far=t.slice(Math.max(0,m.index-1280),m.index);reg(m[1],near,far,true,itemList||inComment(spans,m.index)||inComment(spans,m.index+m[0].length-1));if(ns>1)return '';}var re2=/master\\.m3u8/gi;var hits=0;while((m=re2.exec(t))!==null){if(++hits>64)break;var idx=m.index;var after=t.charAt(idx+11);if(after&&after!=='?'&&after!=='#'&&!/[\\s\"'<>`\\\\]/.test(after))continue;var start=idx;var lim=Math.max(0,idx-1024);while(start>lim&&!/[\\s\"'<>`]/.test(t.charAt(start-1)))start--;if(start===lim&&lim>0&&!/[\\s\"'<>`]/.test(t.charAt(start-1)))continue;var end=idx+11;var elim=Math.min(t.length,end+1024);while(end<elim&&!/[\\s\"'<>`]/.test(t.charAt(end)))end++;var tok=t.slice(start,end);var norm=tok.replace(/\\\\\\//g,'/');if(!/^(https?:\\/\\/|\\/)[^\\s\"'<>]+\\/master\\.m3u8(?:[?#][^\\s\"'<>]*)?$/i.test(norm)&&!/^[A-Za-z0-9._~-]+(\\/[A-Za-z0-9._~-]+)+\\/master\\.m3u8(?:[?#][^\\s\"'",
        "<>]*)?$/i.test(norm))continue;var near2=t.slice(Math.max(0,start-160),start)+' '+t.slice(end,end+400);var far2=t.slice(Math.max(0,start-1280),start);reg(norm,near2,far2,false,itemList||inComment(spans,start)||inComment(spans,idx));if(ns===0&&nw>1)return '';}if(ns>1)return '';}if(ns===1){for(var k in strong)return k;}if(ns===0&&nw===1){for(var k2 in weak)return k2;}return '';}catch(e){return '';}}function declMasterSrc(){try{var s=packedSource();if(s&&/\\.m3u8/i.test(s))return s;}catch(e){}/*2026-11-29 A：站方 stream_data 声明的全档主清单（m3u8 键）*/try{var sd=window.stream_data;if(sd&&typeof sd==='object'){var m=sd.m3u8;if(m&&typeof m==='object'&&m.length!==undefined)m=m[0];if(typeof m==='string'&&/^https?:\\/\\//i.test(m)&&/\\.m3u8/i.test(m))return m;}}catch(e){}try{var pkm=__musePackedAny('m3u8');if(pkm)return pkm;}catch(e){}try{var h5m=__museH5Hls();if(h5m&&/\\.m3u8/i.test(h5m))return h5m;}catch(e){}try{var ds2=__museDeclScan();if(ds2)return ds2;}catch(e){}return '';}function __museScriptTiers(){try{var docs=[document];try{var fr=document.querySelectorAll('iframe');for(var i=0;i<fr.length&&docs.length<6;i++){try{var fd=fr[i].contentDocument;if(fd&&fd.documentElement)docs.push(fd);}catch(e){}}}catch(e){}for(var di=0;di<docs.length;di++){var d=docs[di];var base=d.URL||location.href;var ss=d.querySelectorAll('script');for(var s=0;s<ss.length;s++){var t=ss[s].textContent||'';if(t.length>300000||!/\\.(m3u8|mp4)/i.test(t))continue;var re=/\\{[^{}]{0,600}?\\}/g;var m,run=[],lastEnd=-1,best=[];while((m=re.exec(t))!==null){var o=m[0];var um=/(?:^|[{,\\s])['\"]?(?:src|file|url)['\"]?\\s*:\\s*['\"]([^'\"\\s]+\\.(?:m3u8|mp4)(?:[?#][^'\"\\s]*)?)['\"]/i.exec(o);var lm=/(?:^|[{,\\s])['\"]?(?:size|label|res|quality|height)['\"]?\\s*:\\s*['\"]?([^'\",}\\s][^'\",}]{0,15})/i.exec(o);if(!um||!lm){if(run.length>best.length)best=run;run=[];lastEnd=-1;continue;}if(lastEnd>=0&&!/^\\s*,\\s*$/.test(t.slice(lastEnd,m.index))){if(run.length>best.length)best=run;run=[];}var u='';try{u=new URL(um[1],base).href;}catch(e){}if(!u){lastEnd=-1;continue;}var lb=String(lm[1]).trim();if(/^[0-9]{3,4}$/.test(lb))lb+='p';run.push({u:u,t:lb});lastEnd=m.index+o.length;}if(run.length>best.length)best=run;if(best.length>=2){var seen={},outA=[];for(var k=0;k<best.length;k++){if(seen[best[k].u]||seen['t'+best[k].t])continue;seen[best[k].u]=1;seen['t'+best[k].t]=1;outA.push(best[k]);}if(outA.length>=2)return outA;}}}}catch(e){}return [];}function __museH5Hls(){try{var ss=document.querySelectorAll('script');for(var i=0;i<ss.length;i++){var t=ss[i].textContent||'';if(t.indexOf('setVideoHLS')<0)continue;var m=/setVideoHLS\\(\\s*['\"]([^'\"]+)['\"]/.exec(t);if(m){var u=absUrl(m[1]);if(/^https?:/i.test(u)&&isStreamUrl(u))return u;}}}catch(e){}return '';}function hasMainPlayer(){try{try{if(__museKvsDecl())return true;}catch(e){}var mv=mainVideo();if(mv){var s=vidSrc(mv);if(s&&/^https?:/i.test(s))return true;}try{var c=window.player_aaaa||window.player_data||window.player_config||window.MacPlayer;if(c&&c.url)return true;}catch(e){}if(packedSource())return true;try{var dps=document.querySelectorAll('.dplayer[data-config]');for(var i=0;i<dps.length;i++){if(dplayerUrl(dplayerCfg(dps[i])))return true;}}catch(e){}if(out&&out.length)return true;if(subs&&subs.length)return true;try{var frs=document.querySelectorAll('iframe[src]');for(var j=0;j<frs.length;j++){var f=frs[j].getAttribute('src')||'';if(/\\/static\\/player\\//i.test(f)||/dplayer\\.html/i.test(f))return true;if(/^https?:/i.test(absUrl(f))&&!hasAdMark(frs[j])&&inPlayerCtx(frs[j]))return true;}}catch(e){}try{var vids=document.querySelectorAll('video');var mv2=mainVideo();for(var vi=0;vi<vids.length;vi++){var vv=vids[vi];if(isGifPrev(vv)||hasAdMark(vv)||inRecCtx(vv)||elHidden(vv))continue;if(vv.closest&&vv.closest('video-player,[data-playback-player]'))return true;var anc=vv.parentElement,plc=false;while(anc&&anc!==document.body){if(/(^|[\\s_\\-])(player|playbox|dplayer)([\\s_\\-]|$)/i.test(ctxStr(anc))){plc=true;break;}anc=anc.parentElement;}if(plc&&vidSrcAny(vv))return true;if(mv2&&vv===mv2&&vidSrcAny(vv))return true;}}catch(e){}return false;}catch(e){return false;}}function playerCfg(){try{var c=window.player_aaaa||window.player_data||window.player_config||window.MacPlayer;if(!c)return '';return JSON.stringify(c);}catch(e){return '';}}function __museHlsTierDefs(){try{var anchors=[];try{var a0=mainStream();if(a0)anchors.push(a0);}catch(e){}try{var a1=declMasterSrc();if(a1)anchors.push(a1);}catch(e){}try{var a2=mainVideoSrc();if(a2&&/^https?:/i.test(a2))anchors.push(a2);}catch(e){}var ckey=location.href+'|'+(anchors[0]||'');if(window.__museTierC&&window.__museTierC.h===ckey)return window.__museTierC.v;var docs=[document];try{var fr=document.querySelectorAll('iframe');for(var i=0;i<fr.length&&docs.length<6;i++){try{var fd=fr[i].contentDocument;if(fd&&fd.documentElement)docs.push(fd);}catch(e){}}}catch(e){}function heightOf(lb){var s=String(lb||'');var m=/([0-9]{3,4})[pP](?:[0-9]{2,3})?(?![0-9])/.exec(s);if(m)return parseInt(m[1],10);m=/([0-9]{3,4})[xX]([0-9]{3,4})/.exec(s);if(m)return Math.min(parseInt(m[1],10),parseInt(m[2],10));m=/(?:^|[^0-9a-zA-Z])([248])[kK](?![0-9a-zA-Z])/.exec(s);if(m){var k=parseInt(m[1],10);return k===8?4320:k===4?2160:1440;}if(/^[0-9]{3,4}$/.test(s.trim())){var n=parseInt(s,10);if(n>=144&&n<=4320)return n;}var w=s.toLowerCase().replace(/[^a-z]/g,'');if(w==='uhd'||w==='ultrahd')return 2160;if(w==='fhd'||w==='fullhd')return 1080;if(w==='hd')return 720;if(w==='sd')return 480;return 0;}function groupOf(lb){var s=String(lb||'').toLowerCase().trim();if(/^[0-9]{3,4}$/.test(s))return '';s=s.replace(/[0-9]{3,4}[xX][0-9]{3,4}/g,'').replace(/[0-9]{3,4}p(?:[0-9]{2,3})?/g,'').replace(/[0-9]+(?:kbps|mbps|bps|k)(?![0-9a-z])/g,'').replace(/[248]k(?![0-9a-z])/g,'');s=s.replace(/ultrahd|fullhd|uhd|fhd|hd|sd|high|medium|low|ultra/g,'');s=s.replace(/标清|高清|超清|蓝光|原画|流畅|极清|清晰/g,'');s=s.replace(/[^a-z0-9\\u4e00-\\u9fff]+/g,'');return s;}function fpsOf(lb){var m=/[0-9]{3,4}[pP]([0-9]{2,3})(?![0-9])/.exec(String(lb||''));return m?m[1]:'';}function tierUrl(u){if(!/^https?:\\/\\//i.test(u))return false;var p=u.split(/[?#]/)[0].toLowerCase();if(/\\.m3u8$/.test(p))return true;var bn=p.slice(p.lastIndexOf('/')+1);if(/^(index|playlist|master|manifest|main|stream|hls|video|play)\\.txt$/.test(bn))return true;return false;}function identOf(v){var s=String(v||'').toLowerCase();s=s.replace(/[0-9]{3,4}[xX][0-9]{3,4}/g,'').replace(/[0-9]{3,4}p(?:[0-9]{2,3})?/g,'').replace(/[0-9]+(?:kbps|mbps|bps|k)(?![0-9a-z])/g,'').replace(/[248]k(?![0-9a-z])/g,'');s=s.replace(/ultrahd|fullhd|uhd|fhd|hd|sd|high|medium|low|ultra/g,'');s=s.replace(/标清|高清|超清|蓝光|原画|流畅|极清|清晰/g,'');s=s.replace(/[^a-z0-9\\u4e00-\\u9fff]+/g,'');return s;}function isAdObj(o){var km=/['\"]?([A-Za-z][A-Za-z0-9_-]{0,24})['\"]?\\s*[:=]\\s*['\"]?(true|1|yes)['\"]?(?=[,}\\s])/gi;var m;while((m=km.exec(o))!==null){var k=m[1].toLowerCase().replace(/[_-]/g,'');if(/^(ad|ads|isad|hasad|is(?:sponsored|advert\\w*|ads)|advert\\w*|sponsor\\w*|commercial|iscommercial|preroll|midroll|postroll|promo|ispromo|preview|ispreview|trailer|istrailer|teaser|sample|issample)$/.test(k))return true;}var vm=/(?:^|[{,\\s])['\"]?(?:type|kind|category|name|label|format|variant|source|profile|contentType|videoType|mediaType|tag|role)['\"]?\\s*:\\s*['\"]([^'\"]{1,40})['\"]/gi;while((m=vm.exec(o))!==null){if(/(?:^|[^a-z])(preroll|midroll|postroll|sponsored|trailers?|preview|teaser|promo|advert\\w*)(?:[^a-z]|$)/i.test(m[1])&&!/^[0-9]{3,4}p/i.test(m[1]))return true;}var wm=/(?:^|[{,\\s])['\"]?(?:type|kind|category|format|variant|source|profile|contentType|videoType|mediaType|tag|role)['\"]?\\s*:\\s*['\"]([^'\"]{1,40})['\"]/gi;while((m=wm.exec(o))!==null){if(/(?:^|[^a-z])(ads?|commercial|sponsor)(?:[^a-z]|$)/i.test(m[1])||/广告|推广|赞助/.test(m[1]))return true;}var pm=/(?:^|[{,\\s])['\"]?(?:previewUrl|preview_url|trailerUrl|trailer_url)['\"]?\\s*:\\s*['\"]([^'\"\\s]+)['\"]/i.exec(o);if(pm&&/(\\.m3u8|\\.txt)([?#]|$)/i.test(pm[1]))return true;return false;}var runs=[];for(var di=0;di<docs.length;di++){var d=docs[di];var base=d.URL||location.href;var ss=d.querySelectorAll('script');var seenKey=(d.URL||location.href).split('#')[0];for(var s=0;s<ss.length;s++){var sc=ss[s];if(sc.__museTierSeen&&sc.__museTierSeen!==seenKey)continue;if(!sc.__museTierSeen){try{sc.__museTierSeen=seenKey;}catch(e){}}var t=sc.textContent||'';if(t.length>600000)continue;var tl=t.toLowerCase();if(!/[0-9]{3,4}p|[248]k|quality|resolution|height|clarity|label|size|[0-9]{3,4}x[0-9]{3,4}|\\b(?:hd|fhd|uhd|sd)\\b/.test(tl))continue;if(tl.indexOf('.m3u8')<0&&tl.indexOf('.txt')<0)continue;t=t.replace(/\\\\u0026/g,'&').replace(/\\\\u002f/gi,'/').replace(/\\\\u003d/gi,'=').replace(/\\\\\\//g,'/').replace(/\\\\\"/g,'\"').replace(/&amp;/g,'&');var re=/\\{[^{}]{0,1600}?\\}/g;var m,run=[],lastEnd=-1;function flush(){if(run.length>=2){var hs={},nh=0,bad=false,byG={};for(var q=0;q<run.length;q++){if(!hs[run[q].h]){hs[run[q].h]=1;nh++;}var bg=byG[run[q].g]||(byG[run[q].g]={ti:{},nt:0,ep:{},ne:0});if(run[q].ti&&!bg.ti[run[q].ti]){bg.ti[run[q].ti]=1;bg.nt++;}if(run[q].ep&&!bg.ep[run[q].ep]){bg.ep[run[q].ep]=1;bg.ne++;}}for(var gk in byG)if(byG[gk].nt>=2||byG[gk].ne>=2)bad=true;if(nh>=2&&!bad)runs.push({list:run.slice(),doc:di});}run=[];lastEnd=-1;}while((m=re.exec(t))!==null){var o=m[0];if(isAdObj(o)){flush();continue;}var u='',uScore=-1;var ure=/(?:^|[{,\\s])['\"]?(url|src|file|href|path|stream|playUrl|play_url|videoUrl|video_url|hlsUrl|streamUrl|manifest|playlist|uri|link|hls|m3u8|playlistUrl|stream_url|contentUrl|source|hls_url|manifestUrl|file_url|playbackUrl|manifest_url|fileUrl)['\"]?\\s*:\\s*['\"]([^'\"\\s]+)['\"]/gi;var um;while((um=ure.exec(o))!==null){var cand=um[2];try{cand=new URL(cand,base).href;}catch(e){continue;}if(!tierUrl(cand))continue;if(/(?:^|[\\/_.-])(preview|trailer|teaser|sample|ad|ads|sponsor|sponsored|promo|preroll|midroll|commercial|advertising|advert)(?:[\\/_.-]|$)|(?:^|[\\/_.-])(?:ad|ads)[0-9]/i.test(cand.split(/[?#]/)[0]))continue;var us=/^(url|src|file|hlsUrl|streamUrl|playUrl|play_url|videoUrl|video_url|manifest|playlist|playlistUrl|hls|m3u8|stream)$/i.test(um[1])?2:1;if(us>uScore){uScore=us;u=cand;}}var lb='',h=0,lbScore=-1,rests=[];var lre=/(?:^|[{,\\s])['\"]?(type|kind|name|label|qualityLabel|quality|res|resolution|size|height|title|format|variant|profile|rendition|clarity|id)['\"]?\\s*:\\s*['\"]?([^'\",}\\s][^'\",}]{0,47})/gi;var lm;while((lm=lre.exec(o))!==null){var v=String(lm[2]).trim();var hh=heightOf(v);if(!hh)continue;if(/^[0-9]{3,4}$/.test(v)&&!/^(quality|qualityLabel|height|res|resolution|size|clarity)$/i.test(lm[1]))continue;if(v.length>24)continue;var rest=groupOf(v);if(rest.length>(/^(title|name)$/i.test(lm[1])?6:12))continue;if(rest&&!/^(id|title)$/i.test(lm[1])&&rests.indexOf(rest)<0)rests.push(rest);var ls=(/^(type|quality|qualityLabel)$/i.test(lm[1])?40:/^(kind|rendition|clarity)$/i.test(lm[1])?30:/^(label|name)$/i.test(lm[1])?20:/^(format|variant|profile|size|res|resolution|height)$/i.test(lm[1])?10:0)+(rest?1:0);if(ls>lbScore){lbScore=ls;lb=v;h=hh;}}if(!u||!h||h<144||h>4320||/preview|trailer|sample|teaser|thumb|sprite/i.test(lb)){flush();continue;}if(lastEnd>=0&&!/^\\s*,\\s*$/.test(t.slice(lastEnd,m.index)))flush();var ti='';var tm=/(?:^|[{,\\s])['\"]?(?:title|name|vod_name|videoTitle|movieTitle)['\"]?\\s*:\\s*['\"]([^'\"]{1,80})['\"]/gi;var tmm,tis=[];while((tmm=tm.exec(o))!==null){var iv=identOf(tmm[1]);if(iv.length>1&&tis.indexOf(iv)<0)tis.push(iv);}ti=tis.sort().join('|');var ep='';var em=/(?:^|[{,\\s])['\"]?(?:episode|ep|part|nid|chapter)(?:Id|_id|Name|Title|No|Index|_no)?['\"]?\\s*:\\s*['\"]?([^'\",}]{1,24})/gi;var emm,eps=[];while((emm=em.exec(o))!==null){var ev=String(emm[1]).trim().toLowerCase();var nums=ev.match(/[0-9]+/g);var norm=nums?nums.map(function(x){return String(parseInt(x,10));}).join('-')+'|'+ev.replace(/[0-9]+/g,'').replace(/[^a-z\\u4e00-\\u9fff]+/g,''):identOf(ev);if(norm&&eps.indexOf(norm)<0)eps.push(norm);}ep=eps.sort().join('|');var pure=/(?:^|[{,\\s])['\"]?(?:type|kind|format|variant|profile|rendition|label)['\"]?\\s*:\\s*['\"]([^'\"]{1,16})['\"]/gi;var pm2;while((pm2=pure.exec(o))!==null){if(heightOf(pm2[1]))continue;var pv=identOf(pm2[1]);if(pv&&!/^(hls|mpegurl|video|audio|main|movie|film|stream|application|mp4|dash)$/.test(pv)&&rests.indexOf(pv)<0)rests.push(pv);}var g=rests.sort().join('+');var gkeys=['version','lang','language','group','line','edition','codec','audio','source','server','cdn'];for(var gi=0;gi<gkeys.length;gi++){var gm=new RegExp(\"(?:^|[{,\\\\s])['\\\"]?\"+gkeys[gi]+\"['\\\"]?\\\\s*:\\\\s*['\\\"]?([^'\\\",}]{1,24})\",'i').exec(o);if(gm)g=g+'+'+gkeys[gi]+identOf(gm[1]);}var fps=fpsOf(lb);if(fps)g=g+'f'+fps;var dup=false;for(var q2=0;q2<run.length;q2++)if(run[q2].u===u&&run[q2].g===g)dup=true;if(!dup&&run.length<16)run.push({u:u,h:h,g:g,ti:ti,ep:ep});lastEnd=m.index+o.length;}flush();}}var best=null,bestScore=-1;for(var r=0;r<runs.length;r++){var L=runs[r].list;var anchored=0;for(var q3=0;q3<L.length;q3++)if(anchors.indexOf(L[q3].u)>=0)anchored=1;var dh={},ndh=0;for(var q5=0;q5<L.length;q5++)if(!dh[L[q5].h]){dh[L[q5].h]=1;ndh++;}var score=(anchored?1000:0)+(runs[r].doc===0?100:0)+ndh*10+Math.min(L.length,9);if(score>bestScore){bestScore=score;best=L;}}var out=[];if(best)for(var q4=0;q4<best.length;q4++)out.push({u:best[q4].u,h:best[q4].h,g:best[q4].g});if(out.length)window.__museTierC={h:ckey,v:out};return out;}catch(e){return [];}}return JSON.stringify({lines:out,diag:diag,pic:picOf(),player:playerCfg(),curEpName:(dp&&dp.curName)||curEpName,origin:location.origin,vid:vid,sid:sid,ep:curEp,mainStream:(dp&&dp.curUrl)||mainStream(),mainVideo:mainVideoSrc(),kvsQ:(function(){var k=__museKvsDecl();return k?(k.t||'-'):'';})(),kvsU:(function(){var k=__museKvsDecl();return k?k.u:'';})(),kvsAll:(function(){var k=__museKvsDecl();return k&&k.all?k.all:[];})(),kvsDs:(function(){var k=__museKvsDecl();return k&&k.ds?k.ds:'';})(),adSrcs:adSrcs(),hlsDefs:(function(){var m=mediaDefAll();var t=__museHlsTierDefs();var a='';try{a=mainStream()||declMasterSrc()||'';}catch(e){}function has(L){if(!a)return false;for(var i=0;i<L.length;i++)if(L[i].u===a)return true;return false;}var me=has(m),te=has(t);if(m.length>=2&&me)return m;if(t.length>=2&&te)return t;if(m.length>=2)return m;if(t.length>=2)return t;if(me)return m;if(te)return t;return m.length>=t.length?m:t;})(),declMaster:declMasterSrc(),adPlaying:adPlaying()?1:0,subEps:subs,hasMainPlayer:hasMainPlayer()?1:0,tabsFound:genTabsFound,episodesFound:genEpsFound,genericLines:genLines,genTabs:genTabList});})()"
    };
    private static final String PROBE_JS;
    static {
        StringBuilder psb = new StringBuilder();
        for (String p : PROBE_JS_PARTS) psb.append(p);
        PROBE_JS = psb.toString();
    }
    // push v20：gaze 懒加载面板预加载——tab+按钮式线路有未加载面板（data-loaded=false）时逐个点开 tab 让站方填集、点回原 tab；返回 {"clicked":N,"pending":P}。
    private static final String PROBE_PRELOAD_JS = "(function(){try{var all=document.querySelectorAll('[role=\"tab\"],[data-toggle=\"tab\"]');var groups=[];for(var i=0;i<all.length;i++){var t=all[i];var par=t.parentElement;if(!par)continue;var g=null;for(var gi=0;gi<groups.length;gi++)if(groups[gi].par===par){g=groups[gi];break;}if(!g){g={par:par,tabs:[]};groups.push(g);}g.tabs.push(t);}if(!window.__museProbePreloadPanels)window.__museProbePreloadPanels=[];var clicked=0,pending=0;function alreadyClicked(p){var a=window.__museProbePreloadPanels;for(var k=0;k<a.length;k++)if(a[k]===p)return true;return false;}function panelOf(el){var id='';try{id=el.getAttribute('aria-controls')||'';}catch(e){}var tgt='';try{tgt=el.getAttribute('data-target')||el.getAttribute('href')||'';}catch(e){}if(tgt&&tgt.charAt(0)==='#')id=tgt.slice(1);if(id){try{var pp=document.getElementById(id);if(pp)return pp;}catch(e){}}try{var par2=el.parentElement;if(!par2)return null;var sibs=par2.querySelectorAll('[role=\"tab\"]');var idx=-1;for(var k=0;k<sibs.length;k++)if(sibs[k]===el){idx=k;break;}if(idx<0)return null;var anc=par2;for(var d=0;d<4&&anc;d++){var panels=anc.querySelectorAll('[role=\"tabpanel\"]');if(panels.length===sibs.length)return panels[idx];anc=anc.parentElement;}}catch(e){}return null;}function isActive(el){try{var cl=el.getAttribute('class')||'';return /(^|\\s)(active|current|cur|selected|on)(\\s|$)/.test(cl)||el.getAttribute('aria-selected')==='true';}catch(e){return false;}}function hasEps(p){try{var bs=p.querySelectorAll('button');for(var i=0;i<bs.length;i++){var b=bs[i];if(b.getAttribute('data-id'))return true;var tx=(b.innerText||b.textContent||'').trim();if(/^第\\d+集$/.test(tx)||/^\\d+$/.test(tx))return true;}return false;}catch(e){return false;}}for(var gi2=0;gi2<groups.length;gi2++){var grp=groups[gi2];if(grp.tabs.length<2)continue;var gaze=true;var panels=[];for(var ti=0;ti<grp.tabs.length;ti++){var tab=grp.tabs[ti];if(tab.tagName!=='BUTTON'){gaze=false;break;}var pn=panelOf(tab);if(!pn||!pn.dataset||pn.dataset.loaded===undefined){gaze=false;break;}panels.push(pn);}if(!gaze)continue;var orig=null;for(var ai=0;ai<grp.tabs.length;ai++)if(isActive(grp.tabs[ai])){orig=grp.tabs[ai];break;}if(!orig)orig=grp.tabs[0];var groupClicked=0;for(var pi=0;pi<panels.length;pi++){var p2=panels[pi];if(p2.dataset.loaded==='true')continue;if(hasEps(p2))continue;pending++;if(alreadyClicked(p2))continue;try{grp.tabs[pi].click();}catch(e){}window.__museProbePreloadPanels.push(p2);clicked++;groupClicked++;}if(groupClicked>0&&orig){try{orig.click();}catch(e){}}}return JSON.stringify({clicked:clicked,pending:pending});}catch(e){return '{\"clicked\":0,\"pending\":0}';}})()";
    // push v20：预加载轮询——返回还未出集的已点面板数（'0' 即齐了）。
    private static final String PROBE_PRELOAD_POLL_JS = "(function(){try{var a=window.__museProbePreloadPanels;if(!a||!a.length)return '0';var n=0;for(var i=0;i<a.length;i++){var p=a[i];try{if(!p||p.isConnected===false)continue;if(p.dataset&&p.dataset.loaded==='true')continue;var bs=p.querySelectorAll('button');var has=false;for(var j=0;j<bs.length;j++){var b=bs[j];if(b.getAttribute('data-id')){has=true;break;}var tx=(b.innerText||b.textContent||'').trim();if(/^第\\d+集$/.test(tx)||/^\\d+$/.test(tx)){has=true;break;}}if(!has)n++;}catch(e){}}return String(n);}catch(e){return '0';}})()";
    /** push v20：预加载轮询间隔 300ms、上限 20 轮（6 秒到顶即收表，不无限等站方接口）。 */
    private static final long PROBE_PRELOAD_POLL_MS = 300;
    private static final int PROBE_PRELOAD_MAX_TRIES = 20;
    private static final String VIDEO_PROBE = "(function(){try{function hasM(el){var n=el;while(n&&n!==document.body){var c=((n.getAttribute('class')||'')+' '+(n.getAttribute('id')||''));if(/(^|[\\s_\\-])(ad|ads|advert|advertisement|banner|sponsor|sponsored|promotion)([\\s_\\-]|$)/i.test(c))return "
                    + "true;n=n.parentElement;}return false;}function gif(v){var c=v.getAttribute('class')||'';if(/gifVideo|lazyVideo/i.test(c))return true;if(v.hasAttribute&&v.hasAttribute('data-mp4'))return true;return false;}function "
                    + "rec(el){var n=el;while(n&&n!==document.body){var c=((n.getAttribute('class')||'')+' '+(n.getAttribute('id')||''));if(/(^|[\\s_\\-])(recommend|recommended|related|thumbnail|thumbnails|preview|previews|more-videos|sidebar|also-watch)([\\s_\\-]|$)/i.test(c))return "
                    + "true;n=n.parentElement;}return false;}function hid(v){if(v.hidden)return true;if(/(^|[\\s_\\-])(displayNone|display-none|hidden|hide|invisible|collapsed)([\\s_\\-]|$)/i.test(((v.getAttribute('class')||'')+' "
                    + "'+(v.getAttribute('id')||''))))return true;var s=v.getAttribute('style')||'';if(/display\\s*:\\s*none/i.test(s)||/visibility\\s*:\\s*hidden/i.test(s))return true;try{var cs=getComputedStyle(v);if(cs&&(cs.display==='none'||cs.visibility==='hidden'))return "
                    + "true;}catch(e){}var w=v.getAttribute('width'),h=v.getAttribute('height');if((w!==null&&parseInt(w,10)===0)||(h!==null&&parseInt(h,10)===0))return true;return false;}function area(v){try{var r=v.getBoundingClientRect();if(r&&r.width>0&&r.height>0)return "
                    + "r.width*r.height;}catch(e){}var w=parseInt(v.getAttribute('width')||'0',10),h=parseInt(v.getAttribute('height')||'0',10);if(w>0&&h>0)return w*h;try{var a=v.videoWidth||0,b=v.videoHeight||0;if(a>0&&b>0)return "
                    + "a*b;}catch(e){}return 0;}function mainV(){var vs=document.querySelectorAll('video');var best=null,bs=-1;for(var i=0;i<vs.length;i++){var v=vs[i];if(gif(v)||hasM(v)||rec(v)||hid(v))continue;var s=area(v);if(s>bs){bs=s;best=v;}}return "
                    + "best;}var v=mainV();if(!v)return '';var s=v.currentSrc||v.src||'';if(s===location.href)s='';if(s&&/^https?:/i.test(s))return s;if(v.querySelector){var qs=v.querySelectorAll('source');for(var i=0;i<qs.length;i++){var "
                    + "q=qs[i].currentSrc||qs[i].src||'';if(q&&q!==location.href&&/^https?:/i.test(q))return q;}}return (s&&s!==location.href)?s:'';}catch(e){return ''}})()";
    // push v1: 浏览器转原生播放状态（嗅探到的直链 + 多线探针结果 + 当前页信息）。
    private volatile String mPushLastSniff;
    // 八修：换片前旧片流黑名单——SPA 换片后旧播放器仍请求旧 m3u8，嗅探不得把旧流重新锚到新页。
    private volatile java.util.Set<String> mPushPrevStreams = java.util.Collections.emptySet();
    private volatile String mPushPrevIdentity = "";
    // 十修：旧流按片累积（片 key -> 本片见过的全部流）。旧实现每换一次身份就整表替换黑名单，
    // 播放A->详情B->播放B 两跳后 A 的流就被洗掉，旧播放器迟到请求/变体地址重新锚到新页推旧片，
    // 刷新整页（旧播放器销毁）才正常。现累积不洗；回到某片时其流不算旧流。
    private final java.util.Map<String, java.util.Set<String>> mPushStreamsByFilm = new java.util.LinkedHashMap<>();
    private volatile long mPushIdentityChangedAt = 0;
    // O-33/吃瓜系：最近一次身份变化是否 SPA 路由（DOM 可能滞后）。整页导航落地 DOM 必是新页，
    // 文章多子页（/archives/{id} 子帖）不因 6 秒窗口被剥、钮不晚亮；SPA 换片仍剥无法验证子帖。
    private volatile boolean mPushIdentitySpa = false;
    // 十修：浏览器真实 UA 缓存（主线程刷新，拦截器线程只读）。Setting.getUa() 默认空，
    // 嗅头/推送头此前常整份无 UA，播放器用默认 UA 取流，只认 UA 的 CDN 直接 403 -> Decoding Failed。
    private volatile String mPushWebUa = "";
    private volatile long mPushSniffAt;
    // push v14：嗅流所属页——只认本页嗅到的流，跨页一律不认。
    private volatile String mPushSniffPageUrl = "";
    // push v15：探针判定的本页主播放器（主视频直链 / player_aaaa / packed source /
    // .dplayer 有效地址 / 线路表 / 子帖表 / 播放器型 iframe 任一成立，iframe 认 src
    // 含 /static/player/ 或 dplayer.html、或处在 player/playbox 容器内）；切页时重置。
    private volatile boolean mPushHasMainPlayer = false;
    // 十一修：最近一次探针的表信号（tab/集按钮/通用线计数）——lines 空时探针 json 不存表，
    // 这些信号此前随 json 一起丢掉，补跑长档与亮钮都看不见；单独存字段，切页清。
    private volatile int mPushProbeTabsFound = 0;
    private volatile int mPushProbeEpsFound = 0;
    private volatile int mPushProbeGenericLines = 0;
    // 十一修：最近一次探针开始时刻（嗅流重复请求节流重探用）。
    private volatile long mPushLastProbeAt = 0;
    // 十一修：身份滞后时被 Referer 门挡下的嗅流暂存（Referer 已是新片、状态还锚旧片）——
    // 清单请求常只发一次，挡掉就永不重发，只能刷新；身份追上后按 Referer 身份认领。
    private volatile String mPushPendingSniff = "";
    private volatile long mPushPendingSniffAt = 0;
    private volatile String mPushPendingSniffPage = "";
    private volatile Map<String, String> mPushPendingSniffHeaders;
    // 十一修：点推时正片流未就绪（片头广告在播/播放器未取流）等待轮询状态。
    private volatile int mPushPlayWaitCount = 0;
    private volatile String mPushPlayWaitPage = "";
    private volatile boolean mPushPlayWaiting = false;
    // 十二修 O-38-1：等待代次——复位即递增，旧延时轮询凭代次作废，
    // 切页复位后旧轮询不许在新页自动续推（method-ref/lambda 无法 removeCallbacks）。
    private volatile int mPushPlayWaitGen = 0;
    // push v11：探针带回的主片流（声明地址）+ 广告流黑名单 + 片头广告播放中（PROBE_JS 新字段；切页时清）。
    private volatile String mPushMainStream = "";
    /** push v43/v25：探针带回的站方各档 hls（JSON 数组 [{u,h,d}]）与页面声明的主清单——推送多画质升级用（PushMultiRes）。 */
    private volatile String mPushHlsDefs = "";
    private volatile String mPushDeclMaster = "";
    // youzidj v11 P1-2：decl->集名集合多值保存（同址 decl 全集同一 master 靠 grant
    // 区分时一址可绑多集；异址 decl 各绑各集）。映射/prev 上限 64，超限清最旧。
    // mPushDeclTrust：0=首见未绑集（只亮钮、切集交付须 grant 试取 200 才绑集）、
    // 1=已绑当前集、2=已知属别集（同址候选/静态旧 decl，交付须 seeding+试取 200）。
    private final java.util.Map<String, java.util.Set<String>> mPushDeclEpByUrl =
            java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<>());
    private volatile int mPushDeclTrust = 0;
    private volatile String mPushDeclLogged = null;
    // youzidj v16：decl 首见时刻/值与 decl 形所属片站键——身份路新鲜度与
    // decl 形不跨站残留（审计 P1-1/P1-2）。
    private volatile String mPushDeclSeenValue = "";
    private volatile long mPushDeclFirstSeenAt = 0;
    private volatile String mPushDeclFormKey = "";
    private final java.util.Set<String> mPushPrevEpDecls =
            java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());
    // push v53：探针取到的 KVS（kt_player）站方声明主片地址；切页时清。用于推送带 Cookie 与日志去重。
    private volatile String mPushKvsUrl = "";
    /** v54：站方 kt_player 声明的全部档位（探针 kvsAll 原样 JSON）与站方默认档序号（default_slot，1 起）；本次推的不是声明地址时清空。 */
    private volatile String mPushKvsAll = "";
    private volatile String mPushKvsDs = "";
    private volatile String mPushKvsLogged = "";
    private volatile java.util.Set<String> mPushAdSrcs = java.util.Collections.emptySet();
    private volatile boolean mPushAdPlaying = false;
    private volatile Map<String, String> mPushSniffedHeaders;
    // 2026-12-04 push rou：本页最近一条清单嗅流（见 notePushManifest / pushPreferManifest）。
    private volatile String mPushManifest = "";
    private volatile long mPushManifestAt;
    private volatile String mPushManifestPage = "";
    private volatile Map<String, String> mPushManifestHeaders;
    private volatile String mPushProbeLines = "";
    // 审计 P2-5：探针见到线路 tab 但选集未渲染（tabsFound>0 且无可用表）——补跑延长档的续跑信号（电视 tabsPending 的手机等价信号；
    // 手机 PROBE_JS 不产 tabsPending，用独立标志位承载，不往 mPushProbeLines 塞空表以免覆盖旧表/误亮按钮）。
    private volatile boolean mPushTabsPending = false;
    private volatile String mPushProbePageUrl = "";
    // 1.10.40 旧表小修（同 TV 1.8.38）：探针写入非空线路表时 web.getUrl() 的地址（页内 pushState 切集不触发 onPageStarted，mPushPageUrl 不变）；
    // 点推重探拿到空表且当前地址已与它不同 → 旧表作废，按无线路处理。切页时清。
    private volatile String mPushLinesWebUrl = "";
    private volatile boolean mPushPlayPending = false;
    private volatile String mPushPagePic = "";
    // push v33 M1：推送带简介/年份/地区——页完时从当前页 DOM 只读取一次（零网络请求），切页即清。
    private volatile String mPushPageContent = "";
    private volatile String mPushPageYear = "";
    private volatile String mPushPageArea = "";
    private volatile String mPushPageOgPic = "";
    private volatile String mPushMetaPageUrl = "";
    private static final String PUSH_META_JS = "(function(){try{function cl(s){return (s||'').replace(/[\\s\\u00a0\\u3000]+/g,' ').trim();}function codey(s){return /window\\.|function\\s*\\(|=\\s*\\[|[{}]|=>|\\bvar\\s/.test(s);}var c='';var m=document.querySelector('meta[property=\"og:description\"]');if(m&&cl(m.content).length>=20)c=cl(m.content);if(!c){m=document.querySelector('meta[name=\"description\"]');if(m&&cl(m.content).length>=20)c=cl(m.content);}if(!c){var ds=document.querySelectorAll('div[class*=\"desc\"],div[class*=\"content\"],div[class*=\"intro\"]');for(var i=0;i<ds.length&&i<40;i++){var cn=ds[i].getAttribute('class')||'';if(/^list/i.test(cn))continue;var t=cl(ds[i].innerText||'');if(t.length>=20&&t.length<=3000&&!codey(t)){c=t;break;}}}if(codey(c))c='';var y='',a='';var es=document.querySelectorAll('li,dd,p,span,div');for(var k=0;k<es.length&&k<4000&&(!y||!a);k++){var tx=cl(es[k].textContent||'');if(tx.length>40)continue;var lb=tx.match(/^(年份|年代|地区)[：:]$/);if(lb&&es[k].parentElement){var pt=cl(es[k].parentElement.textContent||'');var ix=pt.indexOf(tx);tx=ix>=0?(tx+pt.slice(ix+tx.length).slice(0,40)):tx;}var ym=tx.match(/^(?:年份|年代)[：:]\\s*([0-9]{4})(?![0-9])/);if(ym&&!y)y=ym[1];var am=tx.match(/^地区[：:]\\s*([^\\s：:]{1,12})(?:\\s|$)/);if(am&&!a&&!/[：:]/.test(tx.slice(am[0].length).split(' ')[0]||''))a=am[1];}var p='';var og=document.querySelector('meta[property=\"og:image\"]');if(og&&og.content){try{p=new URL(og.content,location.href).href}catch(e){p=og.content}}return JSON.stringify({c:c.slice(0,1500),y:y,a:a,p:p});}catch(e){return '';}})()";
    private volatile String mPushPageUrl = "";
    // 批 A R1（2026-12-01）：当前主文档主机命中的内置广告名单项（未命中为空）。页面自己的域名、同站子请求不按名单拦——
    // 名单里误收的站主域（eporner/youporn/redtube…）以后即使再混进来，也不会把整站首页拦成空白。主框请求与 onPageStarted 各记一次。
    private volatile String mAdPageHit = "";
    // push v18 (c)：后台浏览器内点集解流——播放器点无 href 按钮式选集（带 data-id，如 gaze）
    // 时，不新建隐藏 WebView，用留在后台栈里的本实例点按钮、站方自己解流、嗅探抓回播放器。
    // 点按会切掉浏览器自己的当前播放（Liu 已知情并点头）；后台 WebView 媒体加载可能被节流，
    // 本次只做原型：解流期间先恢复计时器（web.onResume），解完/超时/失败再按活动状态恢复暂停。
    // 审计 P2-8：静态入口可能在非主线程读实例；待解单三字段主线程写、maybeDeliverBrowserResolve 在拦截器/桥线程读，volatile 保可见性。
    private static volatile WeakReference<WebPlayActivity> sBrowserInstance;
    private volatile BrowserResolveCallback mBrowserResolveCallback;
    private volatile String mBrowserResolveKnownStream = "";
    private String mBrowserResolveKnownMain = "";
    private String mBrowserResolveKnownDecl = ""; // youzidj v6：现解前声明 master 基线
    private volatile long mBrowserResolveAt;
    private String mBrowserResolveEpId = "";
    private boolean mBrowserResolveFellBack;
    private final Handler mBrowserResolveHandler = new Handler(Looper.getMainLooper());
    private Runnable mBrowserResolveTimeout;
    private Runnable mBrowserResolveMute;
    private boolean mBrowserResolveWebResumed;
    // youzidj v18：交付后延迟暂停浏览器（停播 JS 须在 web 唤醒态跑完+守卫压住站方自恢复）。
    private Runnable mBrowserResolveStopRestore;
    // push v25 (B)：页面兜底导航（page-resolve）模式——落地后探针主片优先，嗅流只在无主片时用。
    private boolean mBrowserResolvePageMode;
    private boolean mBrowserResolvePageStarted;
    private boolean mBrowserResolvePageDone;
    private String mBrowserResolveSniff = "";
    private Runnable mBrowserResolveForce;
    private Runnable mBrowserResolvePoll;
    private boolean mBrowserResolveReloaded;
    private long mBrowserResolveTriggeredAt;
    private long mBrowserResolveDeadlineAt;
    private String mBrowserResolveStartUrl = "";
    private String mBrowserResolveTargetPage = "";
    private String mBrowserResolveBaselineDeclSig = "";
    private volatile int mResolveProbeSeq = 0;
    private static final long BROWSER_RESOLVE_SNIFF_WAIT_MS = 3000;
    private boolean mActivityResumed;
    // push v3：探针补跑状态（选集表可能是 JS 后渲染的，页完那一刻还没进 DOM）。
    private Runnable mPushProbeRetry;
    private int mPushProbeRetryCount;
    private String mPushProbeRetryPageUrl = "";
    // push v20：gaze 懒加载面板预加载状态（tab+按钮式线路、面板 data-loaded=false 时先点开等站方填集）。
    private Runnable mPushProbePreloadPoll;
    private int mPushProbePreloadTries;
    private String mPushProbePreloadPageUrl = "";
    // 审计 P2-8：mBinding/mEmpty 主线程写、拦截器与静态入口（可能非主线程）读，volatile 保可见性。
    private volatile ActivityWebPlayBinding mBinding;
    private volatile WebResourceResponse mEmpty;
    // 审计 P1-4：shouldInterceptRequest 在 Chromium 多个网络线程并发回调，普通 HashSet 并发 add
    // （尤其扩容时）会损坏内部结构；改并发集。只用作「已记过日志」去重，语义不变。
    private final java.util.Set<String> mBlockedHosts = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private HashSet<String> mResErrUrls = new HashSet<>();
    private HashSet<String> mConsoleErrSeen = new HashSet<>();
    private Runnable mForceShowWeb;
    // 黑屏修复 F：v96 首扫前“藏页面”改用近透明（不再设 INVISIBLE）。INVISIBLE 会让 WebView 内核把页面当后台，
    // 站方播放器若在藏着时自动起播，视频画面层挂不上（有声无画、控制栏点不出）。近透明下页面始终在前台。
    // mWebHidden=true 期间吞掉触摸，等同原来 INVISIBLE 不可点。
    private boolean mWebHidden;
    // 非 0：alpha=0 时系统渲染层可能整块跳过 WebView 绘制，等于又让页面停画；1% 透明度肉眼看不见（hsck 横幅照样不闪）。
    private static final float WEB_HIDE_ALPHA = 0.01f;
    private WebChromeClient mChromeClient;
    private View mCustomView;
    private WebChromeClient.CustomViewCallback mCustomCallback;
    private ArrayList<String> mNames = new ArrayList<>();
    private ArrayList<String> mIds = new ArrayList<>();
    private ArrayList<WebFlag> mWebFlags = new ArrayList<>();
    private HashMap<String, String> mHeader;
    private String mTitle = "";
    private String mKey = "";
    private String mFlag = "";
    private String mClick = "";
    private String mAnchorUrl = "";
    /** v61：主页是发布站/跳转页时其 host（VideoActivity 传进来）；该页上的人工点按跳转放行。 */
    private String mJumpHost = "";
    /** v72：用户是否已点按——mJumpHost 只在用户点按前跟进初始页跳转。 */
    private boolean mUserGestured = false;
    /** v73:经放行的点按/新窗口到达新页时,让 mJumpHost 跟到新页一次(修 v72 mUserGestured 缺陷)。 */
    private boolean mFollowJumpHost = false;
    /** v76：跳转已用——v61/v74/v92 放行一次跨站跳转后记下起跳 host；真实站落地时清 mJumpHost，之后真实站上的跨站点击不再放行（假分类/假视频）。 */
    private boolean mJumpUsed = false;
    private String mJumpOriginHost = null;
    /** push v49/v33（123av 弹窗修法 1）：已按结构核实是「跳转页」的 host（站内深链少、不是真实站）。v61 带手势放行只在
     * mJumpHost == 当前 host 且已核实时才生效——入口按 host 兜底默认出来的 mJumpHost 不再凭空享有放行；核实为真实站则清 mJumpHost。 */
    private String mJumpPageHost = null;
    /** push v49/v33：本页「拦外站跳转」日志计数（每页上限 20 行，新页清零）。 */
    private int mAdJumpLogN = 0;
    /** push v23 P2'：点按意图记录——{所点本站 <a> 的地址, 点按所在页地址}；页面 window 捕获阶段 click 监听经 JS 桥写入
     * （只记录，永不放行）。非链接点按写 {"", 页}；新页开始导航即清。字段跟本浏览器实例走，不是全局状态。 */
    private volatile String[] mClickMark = null;
    /** push v28 F2a：按下记录（mousedown/pointerdown 捕获阶段，格式同 mClickMark）——广告脚本可能在按下那一刻就开窗，
     * 早于 click 记录；只用于新窗口路径判定，主框路径不用（主框照 v23 只认 click）。新页开始导航即清。 */
    private volatile String[] mPressMark = null;
    /** 2026-12-04 x99dh：站方按钮自身点击处理发起的 window.open 记录 {目标地址, 所在页, 时刻}；只给新窗口路径用，新页开始导航即清。 */
    private volatile String[] mOwnOpen = null;
    /** push v23 P2'：主框最近一次开始导航的地址——拦下劫持后还原用户本意前，判断主框是否已在去那个链接的路上。 */
    private volatile String mClickLastStarted = "";
    // v93 跳转链路(v73 起放 Activity 层:onCreateWindow 放行中转跳转后也要记,供 302 跟进认)。
    // 审计 P2-8：跳转链字段主线程写、isAdForPage 在拦截器网络线程读，volatile 保可见性。
    private volatile String mJumpAnchorHost = null;
    private String mJumpRelayHost = null;
    private volatile long mJumpChainUntil = 0;
    private boolean mBlankRecovered = false;
    private Runnable mBlankRecheck; // v56: delayed blank re-check, cancelled on new navigation
    // 审计 P2-8：mValidatorLogs 在 shouldInterceptRequest 的网络线程自增，volatile 保可见性（计数上限为近似值）。
    private volatile int mValidatorLogs = 0;
    // 审计 P2-4：探针/CLEAN_JS 异常限频日志的时间戳（主线程回调里读写）。
    private long mProbeErrLogAt;
    private long mCleanErrLogAt;
    private int mPosition;
    private boolean mBarsVisible = true;
    // 二十一修：浏览器动作卡会话（游戏/工具卡）全屏横屏、无工具栏、不用卡片桌面 UA、不亮推送钮。
    private boolean mBrowserActionSession = false;
    private int mBrowserTextZoom = 100;
    private String mBrowserOrientation = "";
    private boolean mBrowserClean = false;

    /** 一条线路：名 + 该线路的集列表（名/标识），页内切线路时整组换。 */
    private static class WebFlag {
        final String flag;
        final ArrayList<String> names;
        final ArrayList<String> ids;

        WebFlag(String flag, ArrayList<String> names, ArrayList<String> ids) {
            this.flag = flag;
            this.names = names;
            this.ids = ids;
        }
    }

    /**
     * 十九修：浏览器动作卡（vod_tag="action" + {"type":"browser",…}，见 Vod.isBrowserAction）
     * 直接开壳内浏览器。是浏览器卡返回 true（入口不再走详情/播放器），否则 false 走原路径。
     * textZoom 壳子暂无对应参数，忽略，不阻塞打开。
     */
    public static boolean startBrowserAction(Activity activity, Vod item, String key, String click) {
        if (activity == null || item == null || !item.isBrowserAction()) return false;
        // 二十一修：卡 header 多为 py 抓取头（桌面 UA），进 WebView 会拿到桌面布局（游戏竖屏拉伸），
        // 与浏览器模式（壳子浏览器 UA）不一致。默认剥掉 UA、与浏览器模式同 UA；卡声明 forceUa 才保留。
        Map<String, String> headers = new HashMap<>(item.getBrowserHeaders());
        if (!item.getBrowserForceUa()) headers.keySet().removeIf(k -> "User-Agent".equalsIgnoreCase(k));
        String url = item.getBrowserUrl();
        String host = "";
        try {
            host = Uri.parse(url).getHost();
        } catch (Exception ignored) {
        }
        start(activity, item.getBrowserTitle(), url, headers,
                new ArrayList<>(), new ArrayList<>(), 0, key, "", click, new ArrayList<>(),
                host == null ? "" : host, false, true, item.getBrowserTextZoom(), item.getBrowserOrientation(), item.getBrowserClean());
        return true;
    }

    public static void start(Activity activity, String title, String url, Map<String, String> header, ArrayList<String> names, ArrayList<String> ids, int position, String key, String flag, String click, ArrayList<String> flags) {
        // v75：不传 jumpHost 的入口也按入口 URL 的 host 算——主页浏览器入口（HomeActivity.openBrowser）
        // 走这条重载，之前传 "" 导致 mJumpHost 为空，v61/v74 永远不生效，发布站/中间页跳转全被拦。
        String host = "";
        try {
            if (!TextUtils.isEmpty(url)) host = Uri.parse(url).getHost();
        } catch (Exception ignored) {
        }
        start(activity, title, url, header, names, ids, position, key, flag, click, flags, host == null ? "" : host);
    }



    // 切源清理（Liu 2026-12-22 定版）：切源 = 真浏览器关闭当前网站——清旧站历史/缓存/站点存储，
    // 重新开新网站；当前（新选）源不受影响，同源重选不动。Cookie 不清（登录/年龄确认/CF 状态保留）。
    private static final java.util.Set<String> sBrowserOrigins = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static volatile int sBrowserGen = 0;
    private int mBrowserGen;
    private boolean mHomeEntry;

    private static String originOf(String url) {
        try {
            if (TextUtils.isEmpty(url)) return "";
            Uri uri = Uri.parse(url);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (host == null || scheme == null) return "";
            if (!"http".equals(scheme) && !"https".equals(scheme)) return "";
            return uri.getPort() > 0 ? scheme + "://" + host + ":" + uri.getPort() : scheme + "://" + host;
        } catch (Exception e) {
            return "";
        }
    }

    private void noteBrowserOrigin(String url) {
        if (!mHomeEntry || mBrowserGen != sBrowserGen) return;
        String origin = originOf(url);
        if (!origin.isEmpty()) sBrowserOrigins.add(origin);
    }

    private static String hostOf(String origin) {
        try {
            String host = Uri.parse(origin).getHost();
            if (host == null) return "";
            return host.startsWith("www.") ? host.substring(4) : host;
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 用户在切源列表选中新源时调用（网页源/常规源都走）：只清切走的旧站，当前源不动。
     * 同源重选直接返回；旧浏览器实例还活着（推送后留在播放器下层等）则停载、清历史、finish，
     * 返回时不会再回到旧站页面。站点存储按旧 origin 逐个删（新源 origin 跳过）；
     * HTTP 缓存无按站 API，只能整清——在新源尚未打开时清，新源随后全新加载，
     * 与既有「换 host 进站清缓存」同口径；切常规源时同样整清，不让网页缓存只涨不落。
     */
    public static void onSourceSwitch(android.content.Context context, String oldKey, String newKey, String newHomeUrl) {
        try {
        String key = newKey == null ? "" : newKey;
        if (!key.isEmpty() && key.equals(oldKey == null ? "" : oldKey)) return;
        String newOrigin = originOf(newHomeUrl);
        WebPlayActivity old = sBrowserInstance == null ? null : sBrowserInstance.get();
        boolean clearedCache = false;
        if (old != null && !old.isFinishing() && !old.isDestroyed()) {
            old.noteBrowserOrigin(old.mAnchorUrl);
            if (old.mBinding != null && old.mBinding.web != null) {
                old.noteBrowserOrigin(old.mBinding.web.getUrl());
                try { old.mBinding.web.stopLoading(); } catch (Throwable ignored) {}
                try { old.mBinding.web.clearHistory(); } catch (Throwable ignored) {}
                try { old.mBinding.web.clearCache(true); clearedCache = true; } catch (Throwable ignored) {}
            }
            old.finish();
        }
        sBrowserGen++;
        if (!clearedCache && context != null) {
            // 旧浏览器已关（顶栏切源先 finish）或切常规源时没有活实例：临时 WebView 整清 HTTP 缓存后销毁。
            try {
                WebView tmp = new WebView(context);
                tmp.clearCache(true);
                tmp.destroy();
            } catch (Throwable ignored) {}
        }
        try {
            android.webkit.WebStorage storage = android.webkit.WebStorage.getInstance();
            String newHost = hostOf(newOrigin);
            for (String origin : sBrowserOrigins) {
                if (!hostOf(origin).equals(newHost)) storage.deleteOrigin(origin);
            }
        } catch (Throwable ignored) {}
        sBrowserOrigins.clear();
        // 新源进站时不要再整清一次（刚清过）；记下新 host，保住新源加载后的 CF/缓存状态。
        try {
            String host = TextUtils.isEmpty(newHomeUrl) ? "" : Uri.parse(newHomeUrl).getHost();
            Setting.putLastWebHost(host == null ? "" : host);
        } catch (Throwable ignored) {}
        } catch (Throwable ignored) {
            // 清理失败不阻断切源主流程。
        }
    }

    /** 顶栏「切源」：先关当前网站（停载+清历史）再回主页选源；点切源即关站，取消选源重进同源也是全新主页；缓存等真正选中新源时再清。 */
    private void closeCurrentSite() {
        if (mBinding == null || mBinding.web == null) return;
        noteBrowserOrigin(mAnchorUrl);
        noteBrowserOrigin(mBinding.web.getUrl());
        try { mBinding.web.stopLoading(); } catch (Throwable ignored) {}
        try { mBinding.web.clearHistory(); } catch (Throwable ignored) {}
    }

    /**
     * 纯网页源进站主页（Liu 2026-11-23 方案 A）：主页入口专用——与上面 11 参 start 同路（jumpHost 按入口 host），
     * 只多带 homeEntry，顶栏才显示「切源」。蜘蛛源 VideoActivity 的网页播放入口不走这里，不显示切源。
     */
    public static void startHome(Activity activity, String title, String url, String key, String click) {
        String host = "";
        try {
            if (!TextUtils.isEmpty(url)) host = Uri.parse(url).getHost();
        } catch (Exception ignored) {
        }
        start(activity, title, url, null, null, null, 0, key, "", click, null, host == null ? "" : host, true, false, 100, "", false);
    }

    /** v61：带跳转页 host 的重载——主页是发布站/跳转页时，把其 host 传进来放行该页上的人工点按跳转。 */
    public static void start(Activity activity, String title, String url, Map<String, String> header, ArrayList<String> names, ArrayList<String> ids, int position, String key, String flag, String click, ArrayList<String> flags, String jumpHost) {
        start(activity, title, url, header, names, ids, position, key, flag, click, flags, jumpHost, false, false, 100, "", false);
    }

    private static void start(Activity activity, String title, String url, Map<String, String> header, ArrayList<String> names, ArrayList<String> ids, int position, String key, String flag, String click, ArrayList<String> flags, String jumpHost, boolean homeEntry, boolean browserAction, int textZoom, String orientation, boolean clean) {
        Intent intent = new Intent(activity, WebPlayActivity.class);
        // v91：切源进新浏览器时，先关掉已在栈里的旧浏览器页（只留一个 webview 在跑；否则换 20 条站源就攒 20 个 webview，内存先爆）。
        // standard 模式 + CLEAR_TOP = 旧实例 finish（onDestroy 里 web.destroy()）再建新实例；正常流程（已按返回关掉旧页）下是空操作。
        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
        intent.putExtra("title", title == null ? "" : title);
        intent.putExtra("url", url == null ? "" : url);
        if (header != null && !header.isEmpty()) intent.putExtra("header", new HashMap<>(header));
        intent.putStringArrayListExtra("names", names == null ? new ArrayList<>() : names);
        intent.putStringArrayListExtra("ids", ids == null ? new ArrayList<>() : ids);
        intent.putExtra("position", position);
        intent.putExtra("key", key == null ? "" : key);
        intent.putExtra("flag", flag == null ? "" : flag);
        intent.putExtra("click", click == null ? "" : click);
        intent.putStringArrayListExtra("flags", flags == null ? new ArrayList<>() : flags);
        intent.putExtra("jumpHost", jumpHost == null ? "" : jumpHost);
        intent.putExtra("homeEntry", homeEntry);
        intent.putExtra("browserAction", browserAction);
        intent.putExtra("textZoom", textZoom);
        intent.putExtra("browserOrientation", orientation == null ? "" : orientation);
        intent.putExtra("browserClean", clean);
        activity.startActivity(intent);
    }

    @Override
    protected ViewBinding getBinding() {
        return mBinding = ActivityWebPlayBinding.inflate(getLayoutInflater());
    }

    @Override
    protected boolean customWall() {
        return false;
    }

    @Override
    protected void initView(Bundle savedInstanceState) {
        // push v18 (c)：本实例即后台浏览器入口（播放器点集时经静态方法找到它）。
        sBrowserInstance = new WeakReference<>(this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        Intent intent = getIntent();
        mTitle = intent.getStringExtra("title");
        if (mTitle == null) mTitle = "";
        mKey = intent.getStringExtra("key");
        if (mKey == null) mKey = "";
        mBrowserGen = sBrowserGen;
        mHomeEntry = intent.getBooleanExtra("homeEntry", false);
        mFlag = intent.getStringExtra("flag");
        if (mFlag == null) mFlag = "";
        mClick = intent.getStringExtra("click");
        if (mClick == null) mClick = "";
        mBrowserActionSession = intent.getBooleanExtra("browserAction", false);
        mBrowserTextZoom = Math.max(50, Math.min(200, intent.getIntExtra("textZoom", 100)));
        mBrowserOrientation = intent.getStringExtra("browserOrientation");
        if (mBrowserOrientation == null) mBrowserOrientation = "";
        mBrowserClean = intent.getBooleanExtra("browserClean", false);
        mJumpHost = intent.getStringExtra("jumpHost");
        if (mJumpHost == null) mJumpHost = "";
        // v75：兜底——没传 jumpHost 的入口按入口 URL 的 host 算，mJumpHost 永不为空。
        if (TextUtils.isEmpty(mJumpHost)) {
            try {
                String entryUrl = intent.getStringExtra("url");
                if (!TextUtils.isEmpty(entryUrl)) {
                    String h = Uri.parse(entryUrl).getHost();
                    if (!TextUtils.isEmpty(h)) mJumpHost = h;
                }
            } catch (Exception ignored) {
            }
        }
        mJumpUsed = false;
        mJumpOriginHost = null;
        mJumpPageHost = null;
        ArrayList<String> names = intent.getStringArrayListExtra("names");
        if (names != null) mNames = names;
        ArrayList<String> ids = intent.getStringArrayListExtra("ids");
        if (ids != null) mIds = ids;
        ArrayList<String> flags = intent.getStringArrayListExtra("flags");
        if (flags != null) {
            for (String json : flags) {
                try {
                    JSONObject object = new JSONObject(json);
                    ArrayList<String> flagNames = new ArrayList<>();
                    ArrayList<String> flagIds = new ArrayList<>();
                    JSONArray jNames = object.optJSONArray("names");
                    JSONArray jIds = object.optJSONArray("ids");
                    if (jNames != null) for (int i = 0; i < jNames.length(); i++) flagNames.add(jNames.optString(i));
                    if (jIds != null) for (int i = 0; i < jIds.length(); i++) flagIds.add(jIds.optString(i));
                    mWebFlags.add(new WebFlag(object.optString("flag"), flagNames, flagIds));
                } catch (Exception ignored) {
                }
            }
        }
        mPosition = Math.clamp(intent.getIntExtra("position", 0), 0, Math.max(0, mNames.size() - 1));
        try {
            Object header = intent.getSerializableExtra("header");
            if (header instanceof HashMap) mHeader = (HashMap<String, String>) header;
        } catch (Exception ignored) {
        }
        mEmpty = new WebResourceResponse("text/plain", "utf-8", new ByteArrayInputStream(new byte[0]));
        initInsets();
        initWebView();
        // v56：只在换站时清缓存——v105 的无条件 clearCache(true) 会把 CF 验证关联的缓存状态一起清掉，
        // 导致每次进站都像全新浏览器、反复验证。同站重进不再清缓存，验证状态得以保留。
        String openUrl = intent.getStringExtra("url");
        String openHost = "";
        if (!TextUtils.isEmpty(openUrl)) {
            String h = Uri.parse(openUrl).getHost();
            if (h != null) openHost = h;
        }
        String lastHost = Setting.getLastWebHost();
        if (!TextUtils.isEmpty(openHost) && openHost.equals(lastHost)) {
        } else {
            mBinding.web.clearCache(true);
            if (!TextUtils.isEmpty(openHost)) Setting.putLastWebHost(openHost);
        }
        updateNav();
        // 纯网页源进站主页：主页入口打开的浏览器顶栏显示「切源」（回主页并打开源列表）；其他入口不显示。
        mBinding.switchSite.setVisibility(intent.getBooleanExtra("homeEntry", false) ? View.VISIBLE : View.GONE);
        // 二十一修：动作卡进页即全屏横屏、无工具栏遮挡。必须在 loadPage 前定尺寸/方向，
        // 已加载页面再改 WebView 尺寸会整页 resize（十八修死机教训）。
        if (mBrowserActionSession) enterBrowserActionFullscreen();
        mBinding.getRoot().post(this::applyBarOffset);
        String url = intent.getStringExtra("url");
        if (!TextUtils.isEmpty(url)) {
            mAnchorUrl = url;
            noteBrowserOrigin(url);
            if (UrlUtil.isWebUrl(url)) loadPage(url, mHeader);
            else {
                Notify.show(R.string.web_load_fail);
                finish();
            }
        } else if (!mIds.isEmpty()) playEpisode(mPosition);
    }

    @Override
    protected void initEvent() {
        mBinding.back.setOnClickListener(view -> {
            // 顶栏返回直回壳子播放器，不在网页历史里退。
            if (mCustomView != null) mChromeClient.onHideCustomView();
            else finish();
        });
        mBinding.refresh.setOnClickListener(view -> {
            showBars();
            mBinding.web.reload();
        });
        mBinding.flag.setOnClickListener(view -> showFlags());
        mBinding.episodes.setOnClickListener(view -> showEpisodes());
        // 纯网页源进站主页：顶栏「切源」= 关浏览器回主页并打开切源对话框（Cookie 落盘照走 onPause）。
        mBinding.switchSite.setOnClickListener(view -> {
            closeCurrentSite();
            HomeActivity.requestSiteDialog();
            finish();
        });
        // push v1：悬浮「播放视频」钮——MacCMS 播放页探到可用线路表时才亮起，点后转原生播放器。
        mBinding.pushPlay.setOnClickListener(view -> playNative());
        // 点页面只用来唤回/续住上下栏，手势原样透传给页面（不消费）
        mBinding.web.setOnTouchListener((view, event) -> {
            // 黑屏修复 F：首扫前页面近透明，触摸一律吞掉，不穿透到看不见的页面。
            if (mWebHidden) return true;
            if (event.getAction() == MotionEvent.ACTION_UP) showBars();
            return false;
        });
    }




    private int browserActionOrientation() {
        if ("landscape".equals(mBrowserOrientation)) return ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE;
        if ("portrait".equals(mBrowserOrientation)) return ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT;
        return ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
    }

    /** 二十一修全屏沉浸 + 二十二修方向：默认不锁方向（UNSPECIFIED，与浏览器模式一致，
     *  站方自旋转的竖屏游戏布局不再被强制横屏叠加成倒置）；卡声明 orientation 才锁。 */
    private void enterBrowserActionFullscreen() {
        mBarsVisible = false;
        mBinding.topBar.setVisibility(View.GONE);
        mBinding.pushPlay.setVisibility(View.GONE);
        setRequestedOrientation(browserActionOrientation());
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    /** 只留顶栏：常驻不自动隐藏（像浏览器一样）；全屏播放时顶栏由全屏视图接管隐藏。 */
    private void showBars() {
        if (mCustomView != null || mBrowserActionSession) return;
        mBarsVisible = true;
        mBinding.topBar.setVisibility(View.VISIBLE);
        mBinding.topBar.post(this::applyBarOffset);
    }

    /** 顶栏在时把页面整体往下顶出顶栏的高度，视频排在顶栏下方不被遮；栏收起则回到全屏。 */
    private void applyBarOffset() {
        if (mBinding == null) return;
        if (!(mBinding.web.getLayoutParams() instanceof FrameLayout.LayoutParams lp)) return;
        int target = mBarsVisible && !mBrowserActionSession ? mBinding.topBar.getHeight() : 0;
        if (lp.topMargin != target) {
            lp.topMargin = target;
            mBinding.web.setLayoutParams(lp);
        }
    }

    private void initInsets() {
        int padH = dp(4);
        int padTop = dp(3);
        ViewCompat.setOnApplyWindowInsetsListener(mBinding.getRoot(), (v, insets) -> {
            int top = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top;
            mBinding.topBar.setPadding(padH, top + padTop, padH, dp(3));
            return insets;
        });
    }

    private int dp(int value) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics());
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void initWebView() {
        // 十三修增补：显式接受 Cookie（原靠默认值）——用户手点年龄确认后站方 cookie 要能写下并记住。
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(mBinding.web, true);
        WebSettings setting = mBinding.web.getSettings();
        setting.setJavaScriptEnabled(true);
        setting.setDomStorageEnabled(true);
        setting.setDatabaseEnabled(true);
        setting.setSupportZoom(true);
        setting.setBuiltInZoomControls(true);
        setting.setDisplayZoomControls(false);
        setting.setUseWideViewPort(true);
        if (mBrowserActionSession) setting.setTextZoom(mBrowserTextZoom);
        setting.setLoadWithOverviewMode(true);
        setting.setMediaPlaybackRequiresUserGesture(false);
        setting.setSupportMultipleWindows(true);
        setting.setJavaScriptCanOpenWindowsAutomatically(false);
        setting.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        String ua = Setting.getUa();
        if (!TextUtils.isEmpty(ua)) setting.setUserAgentString(ua);
        mPushWebUa = setting.getUserAgentString() == null ? "" : setting.getUserAgentString();
        mBinding.web.setWebViewClient(webViewClient());
        // push v23 P2'：点按意图记录桥（只有一个 mark 方法，只写 mClickMark，不能放行任何东西）。
        mBinding.web.addJavascriptInterface(new ClickMarkBridge(), "museClickGuard");
        mChromeClient = webChromeClient();
        mBinding.web.setWebChromeClient(mChromeClient);
    }

    private WebViewClient webViewClient() {
        return new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                String host = request.getUrl().getHost();
                String reqUrl = request.getUrl().toString();
                // v92 金牌诊断：验证挑战——站点的 /api 被 307 到 /GE/CC/VALIDATOR 时，跟过去的请求会在这里出现；
                // 记下来才知道接口是不是被验证拦了（只记前 20 次，接口重试循环时不刷屏）。
                if (reqUrl.toLowerCase(Locale.US).contains("/ge/cc/validator") && mValidatorLogs < 20) {
                    mValidatorLogs++;
                    DebugLogStore.add("WebPlay", "validator hit url=" + reqUrl);
                }
                // 奇优广告脚本（gdw.js 加载器 / xs.js、xs2.js 插卡器）：不 gate 站点，按结构化 path 拦
                // （/static/ 段 + basename，见 isQiyouAdScript）。wdbay.com 三项站点识别皆无、旧 gate 整条
                // 漏过（2026-12-08 横幅实证），与下方 /static/jquery.js 同口径去 gate；query 不参与判定。
                if (isQiyouAdScript(request.getUrl())) {
                    if (mBlockedHosts.add(host)) DebugLogStore.add(LogCategory.AD, "WebPlay", "blocked qiyou ad-loader url=" + request.getUrl(), false);
                    return mEmpty;
                }
                // v53 奇优：/static/jquery.js 是底部横幅的 WebSocket 通道（解析阶段同步开 WS，早于 CLEAN_JS 注入；
                // WS 握手不走 shouldInterceptRequest，只能拦加载器本身）。完整路径匹配：只拦 path 恰好是
                // /static/jquery.js 的请求；页面真 jQuery 走 CDN（path 不是这条），不误伤。
                // 不 gate 站点识别：新奇优域名（如 wdbay.com）key/title 里没有 qiyou/奇优，站点识别认不出，
                // 门一关加载器就漏过去、WS 就开了；WS 域名轮换拦不住，按 path 拦才管用。
                if ("/static/jquery.js".equals(request.getUrl().getPath())) {
                    if (mBlockedHosts.add(host)) DebugLogStore.add(LogCategory.AD, "WebPlay", "blocked qiyou static jquery url=" + request.getUrl(), false);
                    return mEmpty;
                }
                // 广告加载器（混淆 js 拉的远程广告脚本，域名按日期轮换）：按子串拦，通用、不只麦田。
                // push v39（P站贴片）：MGP 播放器的贴片配置走同站 /_xa/ads?…preroll_type=json，按「路径 + 贴片专用参数」拦，
                // 播放器拿不到配置就走自带失败分支直接起播正片；广告片本身（evtubescms.phncdn.com/pre_videos/）作第二道，
                // 只拦这一主机 + 路径（正片在 em-h.phncdn.com，不整拦 phncdn）。不看时长。
                if (isPrerollAdRequest(request.getUrl())) {
                    if (mBlockedHosts.add("preroll:" + host)) DebugLogStore.add(LogCategory.AD, "WebPlay", "blocked preroll ad url=" + request.getUrl(), false);
                    return mEmpty;
                }
                if (isAdLoaderUrl(request.getUrl().toString())) {
                    if (mBlockedHosts.add(host)) DebugLogStore.add(LogCategory.AD, "WebPlay", "blocked ad-loader url=" + request.getUrl(), false);
                    return mEmpty;
                }
                // 底部广告轮询脚本（如 Mirages 主题 bottom_ad_poll.js）：只拉广告 feed，不承载正片，直接拦。
                String path = request.getUrl().getPath();
                if (path != null && path.toLowerCase(Locale.US).contains("ad_poll")) {
                    if (mBlockedHosts.add(host)) DebugLogStore.add(LogCategory.AD, "WebPlay", "blocked ad_poll script=" + request.getUrl(), false);
                    return mEmpty;
                }
                // 骚火（v7 net）：/back_flow 是广告加载器劫持返回键的通道，按 path 子串拦，通用。
                if (path != null && path.toLowerCase(Locale.US).contains("/back_flow")) {
                    if (mBlockedHosts.add(host)) DebugLogStore.add(LogCategory.AD, "WebPlay", "blocked back_flow url=" + request.getUrl(), false);
                    return mEmpty;
                }
                // 批 A R1：主文档本身不按名单拦（跳转链进行中照旧拦）；子请求命中项与页面自身命中项同站不拦。
                boolean adMainFrame = request.isForMainFrame();
                boolean adBlock = !TextUtils.isEmpty(host) && isAdForPage(host, adMainFrame);
                if (adMainFrame && !adBlock && !TextUtils.isEmpty(host)) {
                    String ph = AdDomains.adHit(host);
                    mAdPageHit = ph == null ? "" : ph;
                }
                if (adBlock) {
                    // 视频流地址永不拦截：广告是图片/脚本/iframe，流本身不是广告。
                    // 有的站视频走轮换域名，域名单误伤时播放器只剩 0:00 空壳。
                    if (isMediaUrl(request.getUrl().getPath())) return super.shouldInterceptRequest(view, request);
                    if (mBlockedHosts.add(host)) DebugLogStore.add(LogCategory.AD, "WebPlay", "blocked host=" + host + " url=" + request.getUrl(), false);
                    return mEmpty;
                }
                // push v1：嗅探 MacCMS 播放页媒体直链——只记录、不拦截（媒体地址永不拦）；嗅到新流后探一次多线表。
                // push v8：放宽——流地址的 .m3u8/.mp4 后缀可能在问号后的参数里（麦田 NB 真流
                // getM3u8?name=…&url=NBY-xxx.m3u8，路径是 /nby/m3u8/getM3u8）；见 isPushStreamUrl。
                // push v11：探针黑名单里的广告流不记为候选（只不记、不拦截；浏览器里广告照常放）。
                // 十修：嗅流 Referer 是可识别的另一部片的播放/详情页时，这是旧播放器迟到请求，
                // 不许锚到当前页（锚了就推旧片）；顺带在主线程核对当前地址，SPA 换片漏检时补清状态。
                noteResolveSegRequest(reqUrl, request);
                if (isPushStreamUrl(reqUrl) && pushSniffRefererStale(request)) {
                    // 十一修：不直接丢弃——Referer 是新片说明状态滞后，清单请求常只发一次；
                    // 暂存待身份追上后认领（adoptPendingPushSniff），否则首次点推无流、只能刷新。
                    capturePushSniffHeaders(request, reqUrl);
                    mPushPendingSniff = reqUrl;
                    mPushPendingSniffAt = System.currentTimeMillis();
                    mPushPendingSniffPage = pushSniffReferer(request);
                    mPushPendingSniffHeaders = mPushSniffedHeaders;
                    if (mBinding != null && mBinding.web != null) mBinding.web.post(() -> { String cur = curWebUrl(); if (!cur.isEmpty() && !pushPageIdentity(cur).equals(pushPageIdentity(mPushPageUrl))) handleVisitedHistory(cur); else adoptPendingPushSniff(); });
                    return super.shouldInterceptRequest(view, request);
                }
                if (isPushStreamUrl(reqUrl) && !mPushAdSrcs.contains(reqUrl) && !reqUrl.equals(mPushLastSniff) && !isPrevPushStream(reqUrl)) {
                    notePushStreamSeen(reqUrl);
                    mPushLastSniff = reqUrl;
                    mPushSniffAt = System.currentTimeMillis();
                    mPushSniffPageUrl = mPushPageUrl;
                    capturePushSniffHeaders(request, reqUrl);
                    if (reqUrl.toLowerCase(Locale.US).contains(".m3u8")) notePushManifest(reqUrl);
                    maybeDeliverBrowserResolve(reqUrl);
                    // 十一修：嗅到流先直接按现有信号亮钮（主播放器此前已认出时不必等探针回调），再探针刷新表。
                    if (mBinding != null && mBinding.web != null) mBinding.web.post(WebPlayActivity.this::updatePushButton);
                    probePageInfo();
                } else if (isPushStreamUrl(reqUrl) && reqUrl.equals(mPushLastSniff)
                        && !mPushAdSrcs.contains(reqUrl) && !isPrevPushStream(reqUrl)) {
                    // 十一修：同一清单地址重复请求（播放器已起播/刷新清单）而钮还没亮时节流重探——
                    // 此前同址嗅流被去重挡掉，播放器后认出也再无探针触发，只能刷新页面碰运气。
                    // kankanya v3：同址流也是待解单的交付信号（目标集流与上一集同址时此前被去重
                    // 吞掉、永不交付，后台播着播放器没反应）；锚到当前页后交 maybeDeliver 判定，
                    // 探针仍节流。
                    mPushSniffAt = System.currentTimeMillis();
                    mPushSniffPageUrl = mPushPageUrl;
                    maybeDeliverBrowserResolve(reqUrl);
                    if (System.currentTimeMillis() - mPushLastProbeAt > 4000) {
                        if (mBinding != null && mBinding.web != null) mBinding.web.post(WebPlayActivity.this::updatePushButton);
                        probePageInfo();
                    }
                }
                return super.shouldInterceptRequest(view, request);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                // v72：记下用户是否已点按——mJumpHost 只在用户点按前跟进初始页跳转。
                if (request.hasGesture()) mUserGestured = true;
                String scheme = request.getUrl().getScheme();
                // 只放行网页本身；intent://、market://、tel: 等外部唤起一律堵死
                if (!"http".equals(scheme) && !"https".equals(scheme) && !"blob".equals(scheme)) return true;
                // 挡广告跳转：整页跳到别的站，一律不放行——不管带不带手势。
                // 广告常劫持点击（点播放也跳广告），带手势照样是广告；本片的选集/片名/站内导航
                // 都在本站内，放行；站内跳转与子域也放行。
                String targetHost = request.getUrl().getHost();
                String currentHost = null;
                try {
                    String cur = view.getUrl();
                    if (!TextUtils.isEmpty(cur)) currentHost = Uri.parse(cur).getHost();
                } catch (Exception ignored) {
                }
                if (TextUtils.isEmpty(currentHost)) {
                    try {
                        if (!TextUtils.isEmpty(mAnchorUrl)) currentHost = Uri.parse(mAnchorUrl).getHost();
                    } catch (Exception ignored) {
                    }
                }
                // v107：拦弹窗广告路径——MissAV 点播调 window.open('/pop')，壳子关了多窗口，
                // 弹窗地址被当成主框导航，同站放行后主框被空白 /pop 劫走（片页丢、全页按钮死）。
                // /pop 本身空白且立即跳广告域名，不是正片/分类内容。
                if (isPopunderPath(request.getUrl().getPath())) {
                    return true;
                }
                // 2026-12-03 hsck：广告点击链接（/a?akey=&wkey=&aid=&wid=）主框跳转一律不放行。
                if (isAdClickUrl(request.getUrl().toString())) {
                    logAdJump("主框", request.getUrl().toString());
                    return true;
                }
                // push v23 P2'：点按劫持守卫（放在 v61/v74 之前，只会多拦）——用户点的是本站 <a>，去向却是外站
                // （广告脚本在同一次点击里改走 location.href）→ 拦；服务器 301/302（isRedirect）与 v92 中转豁免；
                // 点外站链接/按钮/没点按一律不介入（发布页、防丢页自动跳不受影响）。拦下后打开用户实际点的本站链接。
                String[] clickMark = mClickMark;
                if (isClickHijack(clickMark, view.getUrl(), request.getUrl().toString(), request.isRedirect())) {
                    mClickMark = null;
                    DebugLogStore.add(LogCategory.AD, "WebPlay", "push v23 点按劫持拦截(主框) 点=" + clickMark[0] + " 去=" + request.getUrl(), false);
                    restoreClickTarget(view, clickMark[0]);
                    return true;
                }
                // push v30 R32-3：外站链接被改道——用户点（或按下）的是外站 <a>，带手势的主框导航去的却是第三个站
                //（既不是所点链接的站、也不是本站；非 301/302、非 v92 中转、去向地址里不带所点域名）→ 广告脚本把这一下
                // 送进了广告链：拦下，打开用户实际点的那个外站链接。只认带链接地址的点/按记录（javascript: 按钮如
                // PLMM「无需等待」记录为空、不介入）；无手势的自动跳转（发布页、防丢页）不介入。
                if (request.isForMainFrame() && request.hasGesture()) {
                    String reqUrl3 = request.getUrl().toString();
                    String[] fm = mClickMark;
                    if (!isForeignClickDetour(fm, view.getUrl(), reqUrl3, request.isRedirect())) fm = null;
                    if (fm == null && isForeignClickDetour(mPressMark, view.getUrl(), reqUrl3, request.isRedirect())) fm = mPressMark;
                    if (fm != null) {
                        mClickMark = null;
                        mPressMark = null;
                        DebugLogStore.add(LogCategory.AD, "WebPlay", "push v30 外站点击被改道 点=" + fm[0] + " 去=" + reqUrl3, false);
                        restoreClickTarget(view, fm[0]);
                        return true;
                    }
                }
                // v61：发布站/跳转页上的人工点按放行——主页本身就是发布站/防丢url 或 [工具:重定向] 跳转页时，
                // 用户在该页上点按进真实站是正常操作（有些发布站不自动跳，必须人工点）。只放行「当前页就是跳转页」
                // 且带手势的点按；目标是已知广告域名时照样拦。v76：落到真实站即清 mJumpHost，这里不再生效
                //（之前 mJumpHost 会跟到真实站，假分类/假视频也被放行）；防广告劫持的规矩照旧。
                if (request.hasGesture() && !TextUtils.isEmpty(mJumpHost) && jumpPageVerified(currentHost)
                        && !TextUtils.isEmpty(currentHost) && mJumpHost.equalsIgnoreCase(currentHost)
                        && (TextUtils.isEmpty(targetHost) || !isAd(targetHost))) {
                    // v73:放行的点按到达新页后,让 mJumpHost 跟到新页一次(修 v72 mUserGestured 缺陷)。
                    mFollowJumpHost = true;
                    // v76：记下这次跳转（起跳 host），真实站落地时清 mJumpHost。
                    mJumpUsed = true;
                    mJumpOriginHost = currentHost;
                    return false;
                }
                // v74：跳转页上的无手势跳转放行——发布站/中间页自动跳到最新真实域名时，
                // 目标域名根本不含当前页域名（shewo1.cc → shewo49.cc、vip1949.com → zzztool.com），
                // v92（目标含当前 host）永远对不上。当前页就是跳转页（mJumpHost==当前 host）
                // 且目标不是广告域名时，无手势也放行；广告域名照样拦。
                // 这条同时打通两处：中间页 location.href 自动跳转，与 onCreateWindow 放行后
                // loadUrl 的二次拦截（程序调 loadUrl 没有手势）。
                if (!request.hasGesture() && !TextUtils.isEmpty(mJumpHost)
                        && !TextUtils.isEmpty(currentHost) && mJumpHost.equalsIgnoreCase(currentHost)
                        && (TextUtils.isEmpty(targetHost) || !isAd(targetHost))) {
                    // v76：记下这次跳转（起跳 host），真实站落地时清 mJumpHost。
                    mJumpUsed = true;
                    mJumpOriginHost = currentHost;
                    return false;
                }
                if (!TextUtils.isEmpty(targetHost) && !TextUtils.isEmpty(currentHost)
                        && !sameSite(targetHost, currentHost)) {
                    // v92：页面自发的中转跳转放行（Liu 2026-11-14 定）——无手势（页面加载时程序自己点的，
                    // 不是用户点按）且目标地址里带了当前页地址（中转站模式：?u=<当前页>&p=<路径>，拿当前地址去换最新域名）。
                    // 用户点按触发的跨站跳转（广告劫持：透明层盖按钮，touchend 送走）照样拦；广告地址不带当前页地址，
                    // 即使延迟出点按处理丢了手势，第二条也拦着。
                    if (!request.hasGesture() && isJumpServiceUrl(request.getUrl().toString(), currentHost)) {
                        // v93：记下这条跳转链（起跳站 + 中转站），302 跟进时认。
                        mJumpAnchorHost = currentHost;
                        mJumpRelayHost = targetHost;
                        mJumpChainUntil = SystemClock.uptimeMillis() + 10000;
                        // v76：记下这次跳转（起跳 host），真实站落地时清 mJumpHost。
                        mJumpUsed = true;
                        mJumpOriginHost = currentHost;
                        return false;
                    }
                    // v93：已放行跳转的 302 跟进——无手势 + 10 秒内 + 起跳站/中转站仍是当前页
                    //（跳转链里 view.getUrl() 仍是起跳站地址，页面未落地）。点按劫持带手势，第一条就拦；
                    // 没放行过跳转时 mJumpAnchorHost 为空，这里不生效。
                    if (!request.hasGesture() && mJumpAnchorHost != null
                            && SystemClock.uptimeMillis() < mJumpChainUntil
                            && (mJumpAnchorHost.equals(currentHost) || mJumpRelayHost.equals(currentHost))) {
                        mJumpChainUntil = SystemClock.uptimeMillis() + 10000;
                        return false;
                    }
                    // push v49/v33：带手势的外站主框跳转被拦，记广告拦截日志。
                    if (request.hasGesture()) logAdJump("主框", request.getUrl().toString());
                    // v106：只 return true，不 stopLoading()——v101 的 stopLoading() 会把当前片页也杀成空白
                    //（23:34:06 点播后广告跳转被拦，紧随其后 page videos=0 titleLen=0；只拦跳转、页面留着）。
                    return true;
                }
                return false;
            }


            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                super.onPageStarted(view, url, favicon);
                noteBrowserOrigin(url);
                if (url == null || url.equals("about:blank")) return;
                mAdJumpLogN = 0;
                // 批 A R1：记下新主文档主机的名单命中项（服务器重定向落地时主框拦截回调看不到最终主机，这里补记）。
                try {
                    String ph = AdDomains.adHit(Uri.parse(url).getHost());
                    mAdPageHit = ph == null ? "" : ph;
                } catch (Exception ignored) {
                }
                // v72：初始页跳转跟进——防丢url/发布站自动跳到真正的发布页时（如 n.plmmttv7y7m.com → vip1949.com），
                // mJumpHost 还是起跳站 host，与当前页对不上，v61 例外不生效。用户点按前一次性跟进到新 host；
                // 新 host 是广告域名时不跟进；用户一点按就不再跟进。
                // v73:mFollowJumpHost——经放行的点按/新窗口到达新页时也跟一次(修 v72 mUserGestured 缺陷:
                // mUserGestured 一旦置 true 永不复位,点按到达发布页后 mJumpHost 卡在旧 host,v61 永远对不上)。
                boolean followJumpHost = !mUserGestured || mFollowJumpHost;
                mFollowJumpHost = false;
                // push v23 P2'：新页开始导航——清点按记录（新页的点按重新记），记下主框去向供还原判断。
                mClickMark = null;
                mPressMark = null;
                mOwnOpen = null;
                mClickLastStarted = url;
                if (followJumpHost && !TextUtils.isEmpty(mJumpHost)) {
                    try {
                        String newHost = Uri.parse(url).getHost();
                        if (!TextUtils.isEmpty(newHost) && !newHost.equalsIgnoreCase(mJumpHost) && !isAd(newHost)) {
                            mJumpHost = newHost;
                        }
                    } catch (Exception ignored) {
                    }
                }
                // v76：跳转已用且新页 host 与起跳 host 不同 → 跳转完成（落到真实站），清 mJumpHost；
                // 此后真实站上的跨站点击不再走 v61/v74 放行（假分类/假视频点按即拦），CLEAN_JS 的 __museJumpDone 也随之置真。
                // 同 host 新页（shewo 中间页）不清除；用户点按前（mJumpUsed 假，如防丢 url 预跳）不清除。
                if (mJumpUsed && mJumpOriginHost != null) {
                    try {
                        String landHost = Uri.parse(url).getHost();
                        if (!TextUtils.isEmpty(landHost) && !landHost.equalsIgnoreCase(mJumpOriginHost)) {
                            mJumpHost = "";
                            mJumpUsed = false;
                            mJumpOriginHost = null;
                        }
                    } catch (Exception ignored) {
                    }
                }
                // v96：先藏 webview，等 CLEAN_JS 首扫跑完再显示——hsck 首页顶部 58 条赌博横幅在首扫前会闪约 0.25 秒。
                mBlankRecovered = false;
                if (mBlankRecheck != null) view.removeCallbacks(mBlankRecheck);
                hideWebForClean(view);
                if (mForceShowWeb != null) view.removeCallbacks(mForceShowWeb);
                mForceShowWeb = () -> showWebAfterClean(view);
                view.postDelayed(mForceShowWeb, 5000);
                capturePrevPushStreams(mPushPageUrl, url, false);
                // O-34-5：整页导航每次刷新身份来源标记——同身份整页导航 capture 不更新，
                // 旧 SPA 标记会让吃瓜子帖在 6 秒窗口内被误剥。
                mPushIdentitySpa = false;
                // 十二修 O-38-1：整页导航取消推送等待并复位（旧延时轮询凭代次作废）。
                cancelPushPlayWaitForPageChange();
                // push v1：导航开始，清多线探针状态（海报 mPushPagePic 不清，活过详情→播放页一跳）；记当前页地址。
                mPushPageUrl = url;
                mPushProbeLines = "";
                mPushTabsPending = false;
                mPushLinesWebUrl = "";
                mPushPageContent = "";
                mPushPageYear = "";
                mPushPageArea = "";
                mPushPageOgPic = "";
                mPushMetaPageUrl = "";
                mPushMainStream = "";
                mPushKvsUrl = "";
                mPushKvsAll = "";
                mPushKvsDs = "";
                mPushHlsDefs = "";
                mPushDeclMaster = "";
                mPushAdSrcs = java.util.Collections.emptySet();
                mPushAdPlaying = false;
                // push v14：嗅流按页隔离——切页即清旧流/旧头/嗅流页与待续播，旧页的流绝不许占位到新页。
                mPushLastSniff = null;
                mPushSniffAt = 0;
                mPushSniffPageUrl = "";
                mPushHasMainPlayer = false; mPushProbeTabsFound = 0; mPushProbeEpsFound = 0; mPushProbeGenericLines = 0;
                mPushSniffedHeaders = null;
                mPushManifest = "";
                mPushManifestAt = 0;
                mPushManifestPage = "";
                mPushManifestHeaders = null;
                // push v25 (B)：页面兜底待解单的导航已开始（之后的 onPageFinished 才算目标页落地）。
                if (mBrowserResolveCallback != null && mBrowserResolvePageMode
                        && resolvePageMatches(url, mBrowserResolveTargetPage)) {
                    mBrowserResolvePageStarted = true;
                    mBrowserResolvePageDone = false;
                    mBrowserResolveSniff = "";
                }
                mPushPlayPending = false;
                // push v14：导航开始先藏推送钮——旧页嗅流亮起的钮不许带到新页，等新页探针跑完再由 updatePushButton 决定。
                if (mBinding != null && mBinding.pushPlay != null) mBinding.pushPlay.setVisibility(View.GONE);
                cancelPushProbeRetry();
                cancelPushProbePreloadPoll();
            }

            @Override
            public void doUpdateVisitedHistory(WebView view, String url, boolean isReload) {
                super.doUpdateVisitedHistory(view, url, isReload);
                // 七修：SPA pushState 换片/切集不触发 onPageStarted——在此清旧表旧流，否则推上一部。
                handleVisitedHistory(url);
            }

            @Override
            public void onPageCommitVisible(WebView view, String url) {
                super.onPageCommitVisible(view, url);
                if (url == null || url.equals("about:blank")) return;
                evalCleanJs(view);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                if (url == null || url.equals("about:blank")) return;
                // v93：页面落地，跳转链路结束（再有跨站跳转就是新的，不再跟进）。
                mJumpAnchorHost = null;
                mJumpRelayHost = null;
                mJumpChainUntil = 0;
                evaluate(getScript(url), 0);
                // v97：不再立即显示——等 CLEAN_JS 回调再显示，否则分类页加载快会抢在首扫前闪出横幅墙（同 onPageCommitVisible）。
                evalCleanJs(view);
                // v77：直接进站也算“跳转完成”——入口页加载完，若是真实站（含 ≥2 站内正片链接），清 mJumpHost 激活 v76 规则；发布站页无站内正片链接，不触发。
                // push v49/v33：不再只认苹果 CMS 路径——按结构核实入口页（站内深链多 = 真实站 → 清 mJumpHost；少 = 跳转页 → 才享有 v61 放行）。
                checkJumpPage(view, url, false);
                // v56：把 Cookie 落盘——cf_clearance 只留在内存里时进程一死验证就丢；flush 后重进、刷新仍有效。
                CookieManager.getInstance().flush();
                // v100：空白页回滚——被拦的广告跳转有时会把当前页卸成空文档（标题空、无视频、无图），
                // 点什么都没反应。检出空白就回滚到入口地址一次（mAnchorUrl），避免死在空白页。
                // v56：首次检出空白不立即回滚——Nuxt 等 SPA 壳在 onPageFinished 时尚未水合，标题/正文/图
                // 暂时全空是正常现象；延时 1.5 秒复核，仍空白才回滚，避免刷新被误判成空白页。
                String blankJs = "(function(){try{var t=(document.title||'').trim()==='';var b=(document.body?document.body.innerText.trim():'')==='';var n=document.images.length;return (t?'1':'0')+','+(b?'1':'0')+','+n;}catch(e){return '0,0,0';}})()";
                view.evaluateJavascript(blankJs, blankVal -> {
                    String val = blankVal;
                    if (val != null && val.length() >= 2 && val.startsWith("\"") && val.endsWith("\"")) val = val.substring(1, val.length() - 1);
                    if (!"1,1,0".equals(val)) return;
                    if (mBlankRecovered || TextUtils.isEmpty(mAnchorUrl) || mAnchorUrl.equals(url)) return;
                    if (mBlankRecheck != null) view.removeCallbacks(mBlankRecheck);
                    mBlankRecheck = () -> view.evaluateJavascript(blankJs, reVal -> {
                        String re = reVal;
                        if (re != null && re.length() >= 2 && re.startsWith("\"") && re.endsWith("\"")) re = re.substring(1, re.length() - 1);
                        if (!"1,1,0".equals(re)) return;
                        if (mBlankRecovered || TextUtils.isEmpty(mAnchorUrl) || mAnchorUrl.equals(url)) return;
                        mBlankRecovered = true;
                        DebugLogStore.add("WebPlay", "blank page, reload anchor url=" + mAnchorUrl);
                        view.loadUrl(mAnchorUrl);
                    });
                    view.postDelayed(mBlankRecheck, 1500);
                });
                // push v1：页完探一次多线表（MacCMS 播放页才够格亮起播放按钮）。
                mPushPageUrl = url;
                adoptPendingPushSniff();
                if (mBrowserResolveCallback != null) armManifestCapture("pageresolve-landed");
                probePageInfo();
                // push v19 (B)：页面兜底导航落地时再静音一次——新页播放器自动播放时后台不得出声。
                // 只在有待解单时执行；(c) 点按钮路不导航，正常不触发，若触发也是静音，本就该静。
                if (mBrowserResolveCallback != null) {
                    wakeBrowserResolve();
                    try {
                        if (!mActivityResumed) view.evaluateJavascript(MUTE_ALL_VIDEOS_JS, null);
                    } catch (Throwable ignored) {
                    }
                    // push v25 (B)：目标页落地——先跑探针，有主片交主片；无主片且已嗅到流才交嗅流。
                    if (mBrowserResolvePageMode && mBrowserResolvePageStarted
                            && resolvePageMatches(url, mBrowserResolveTargetPage)) {
                        mBrowserResolvePageDone = true;
                        tryDeliverPageResolve(false);
                    }
                }
                // push v3：选集表可能是 JS 后渲染的，页完那一刻还没进 DOM——0.5/1.5/3 秒各补跑一次，探到可用线路就停。
                schedulePushProbeRetry();
                showBars();
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                super.onReceivedError(view, request, error);
                // v92 金牌诊断：主框错误记下来，看页面是不是加载失败变黑。
                // v95：子资源错误也记（去重 + 上限 20 条）——JS 分块加载失败会让页面水合卡住变黑，之前只记主框看不到。
                if (request == null) return;
                String errUrl = String.valueOf(request.getUrl());
                if (request.isForMainFrame()) {
                    DebugLogStore.add(LogCategory.RUN, "WebPlay", "page error url=" + errUrl + " code=" + error.getErrorCode() + " desc=" + error.getDescription(), true);
                } else if (mResErrUrls.size() < 20 && mResErrUrls.add(errUrl)) {
                    DebugLogStore.add(LogCategory.RUN, "WebPlay", "res error url=" + errUrl + " code=" + error.getErrorCode(), true);
                }
            }

            @Override
            @SuppressLint("WebViewClientOnReceivedSslError")
            public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
                handler.proceed();
            }
        };
    }

    private WebChromeClient webChromeClient() {
        return new WebChromeClient() {
            @Override
            public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture, Message resultMsg) {
                // v73:拦截新窗口请求(target="_blank" / window.open),在当前 WebView 打开。
                // 新窗口的 URL 不直接给出:建一个临时 WebView 接住它,在其 shouldOverrideUrlLoading 里
                // 用 isAllowedNewWindowUrl 判断(与 shouldOverrideUrlLoading 同一套规则)。
                // 注意:这里只处理新窗口请求;同标签的自动跨域跳转走 shouldOverrideUrlLoading
                // (v74:跳转页到非广告域名放行,其余照旧拦截)。
                // push v23 P2'：新窗口创建这一刻（站方 window.open 同步触发，必早于异步拿到的广告地址）快照点按记录
                // 与所在页；真实地址到来时按快照判，不受主框之后跳走的影响（无竞态、不计时）。
                final String[] clickSnap = mClickMark;
                final String[] pressSnap = mPressMark;
                final String clickPage = view.getUrl();
                final String[] ownSnap = mOwnOpen;
                mOwnOpen = null;
                WebView tempWebView = new WebView(view.getContext());
                tempWebView.setWebViewClient(new WebViewClient() {
                    private boolean mHandled = false;

                    private void handleNewWindowUrl(String url, boolean redirect) {
                        if (mHandled) return;
                        // v74：空白页不占标记、不销毁——新窗口先报 about:blank 时，等真正的 URL 再判断。
                        if (TextUtils.isEmpty(url) || url.equals("about:blank")) return;
                        mHandled = true;
                        if (isOwnButtonOpen(ownSnap, clickPage, url, isUserGesture)) {
                            // 2026-12-04 x99dh：新窗口是用户点的站方按钮在它自己的点击处理里打开的（不是 document/window 层劫持监听），
                            // 不走点按劫持判定；放不放行照旧按 isAllowedNewWindowUrl（跳转页带手势放行、同站放行，真实站去外站照拦）。
                            boolean ownOk = isAllowedNewWindowUrl(url, true);
                            // 1.10.28/1.8.26：导航页经 301 落地（x99dh.pro → 99dh.art）后 mJumpHost 已被 v76 当「落到真实站」清掉，
                            // isAllowedNewWindowUrl 对外站一律拦。补一条：开窗时页面结构是跳转页（与 JUMP_PAGE_JS 同口径：站内深链少、
                            // 无苹果 CMS 正片路径）+ 站方按钮自己开窗 + 去向非广告名单、非 /pop、非广告点击链 → 按跳转页人工点按放行，
                            // 并把跳转状态记上（v74 放行目标站的 301/302，落地后 v76 照常清）。真实站（站内链接多）不走这条。
                            if (!ownOk && ownSnap.length > 3 && ownSnap[3] != null && ownSnap[3].startsWith("jump:") && ownNavTargetOk(url)) {
                                String ch = clickHostOf(clickPage);
                                if (!ch.isEmpty()) {
                                    ownOk = true;
                                    mJumpHost = ch;
                                    mJumpPageHost = ch;
                                    mJumpUsed = true;
                                    mJumpOriginHost = ch;
                                }
                            }
                            if (ownOk) {
                                DebugLogStore.add(LogCategory.AD, "WebPlay", "站方按钮开窗 放行 目标=" + url, false);
                                mFollowJumpHost = true;
                                view.loadUrl(url);
                            } else {
                                logAdJump("新窗口(站方按钮)", url + " 手势=" + isUserGesture);
                            }
                            tempWebView.post(tempWebView::destroy);
                            return;
                        }
                        if (isClickHijack(clickSnap, clickPage, url, redirect)) {
                            // push v23 P2'：点的是本站链接、弹出的却是外站 → 劫持：丢弃该窗，不装进主页面；
                            // 还原用户本意（打开所点的本站链接，主框已在去的路上则不重复）。
                            DebugLogStore.add(LogCategory.AD, "WebPlay", "push v23 点按劫持拦截(弹窗) 点=" + clickSnap[0] + " 去=" + url, false);
                            restoreClickTarget(view, clickSnap[0]);
                        } else if (isTapHijack(clickSnap, clickPage, url, redirect, isUserGesture)
                                || isTapHijack(pressSnap, clickPage, url, redirect, isUserGesture)) {
                            // push v28 F2a：点/按的是本站任意元素（按钮、菜单等），弹出的却是外站，且外站地址不在
                            // 被点元素及其祖先的 href/onclick/data-* 属性里 → 劫持：丢弃该窗（只在新窗口路径，主框不动）。
                            // push v29 R31-1：判定不变，拦下后还原用户本意——广告脚本在 touchend 吞了 click（点=-），
                            // 按下记录里若是本站链接就由壳子打开它；不是链接（按钮/菜单）则约 0.6 秒后对被按元素补一次点击
                            //（只为避开广告脚本写死的 500ms 事件锁，不拿时长判广告；按下后已收到真实点击则不补）。
                            String restoreHref = sameSiteMarkHref(clickSnap, clickPage);
                            if (TextUtils.isEmpty(restoreHref)) restoreHref = sameSiteMarkHref(pressSnap, clickPage);
                            DebugLogStore.add(LogCategory.AD, "WebPlay", "push v28 点按劫持拦截(弹窗·元素) 去=" + url + " 手势=" + isUserGesture
                                    + " 点=" + (clickSnap == null ? "-" : (clickSnap[0].isEmpty() ? "元素" : clickSnap[0])), false);
                            if (!TextUtils.isEmpty(restoreHref)) {
                                DebugLogStore.add(LogCategory.AD, "WebPlay", "push v29 拦后打开所按链接 " + restoreHref, false);
                                restoreClickTarget(view, restoreHref);
                            } else {
                                view.postDelayed(() -> {
                                    // 审计 P1-3：匿名任务 onDestroy 撤不掉，about:blank 导航未必已提交，
                                    // 不能靠 getUrl 比对兜底；与另两处同口径先查销毁状态。
                                    if (isFinishing() || isDestroyed()) return;
                                    if (!clickNoHash(clickPage).equals(clickNoHash(view.getUrl()))) return;
                                    view.evaluateJavascript("window.__museReplayPress?window.__museReplayPress():'nofn'",
                                            v -> DebugLogStore.add(LogCategory.AD, "WebPlay", "push v29 拦后补点 结果=" + v, false));
                                }, 600);
                            }
                        } else if (isUserGesture && (isForeignClickDetour(clickSnap, clickPage, url, redirect)
                                || isForeignClickDetour(pressSnap, clickPage, url, redirect))) {
                            // push v30 R32-3：点/按的是外站 <a>，弹出的却是第三个站 → 丢弃该窗，打开用户点的那个外站链接。
                            String[] fm = isForeignClickDetour(clickSnap, clickPage, url, redirect) ? clickSnap : pressSnap;
                            DebugLogStore.add(LogCategory.AD, "WebPlay", "push v30 外站点击被改道(弹窗) 点=" + fm[0] + " 去=" + url, false);
                            restoreClickTarget(view, fm[0]);
                        } else if (isAllowedNewWindowUrl(url, isUserGesture)) {
                            // 放行:在当前 WebView 打开;让 mJumpHost 跟到新页(修 v72 mUserGestured 缺陷)。
                            DebugLogStore.add(LogCategory.AD, "WebPlay", "push v28 放行新窗口 目标=" + url + " 手势=" + isUserGesture
                                    + " 点=" + (clickSnap == null ? "-" : (clickSnap[0].isEmpty() ? "元素" : clickSnap[0])), false);
                            mFollowJumpHost = true;
                            view.loadUrl(url);
                        } else {
                            // push v49/v33：拦下的外站新窗口（window.open / target=_blank）记广告拦截日志。
                            logAdJump("新窗口", url + " 手势=" + isUserGesture);
                        }
                        // 拦:什么都不做。销毁临时 WebView。
                        tempWebView.post(tempWebView::destroy);
                    }

                    @Override
                    public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest request) {
                        handleNewWindowUrl(request.getUrl().toString(), request.isRedirect());
                        return true;
                    }

                    @Override
                    public void onPageStarted(WebView v, String url, Bitmap favicon) {
                        // 兜底:若 shouldOverrideUrlLoading 未被调用,在这里拦截。
                        handleNewWindowUrl(url, false);
                    }
                });
                WebView.WebViewTransport transport = (WebView.WebViewTransport) resultMsg.obj;
                transport.setWebView(tempWebView);
                resultMsg.sendToTarget();
                return true;
            }
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                mBinding.progress.setProgress(newProgress);
                mBinding.progress.setVisibility(newProgress >= 100 ? View.GONE : View.VISIBLE);
            }

            @Override
            public boolean onConsoleMessage(ConsoleMessage consoleMessage) {
                // v92 金牌诊断：只记页面报错，看 JS 是不是报错导致页面黑掉。
                // v95：按文案去重（上限 20 条不同报错）——之前按条数截前 10 条，AudioContext 刷 10 次就把真正的报错盖住了。
                if (consoleMessage != null && consoleMessage.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    String msg = consoleMessage.message();
                    if (msg != null && mConsoleErrSeen.size() < 20 && mConsoleErrSeen.add(msg)) {
                        DebugLogStore.add(LogCategory.RUN, "WebPlay", "console error " + msg + " @" + consoleMessage.sourceId() + ":" + consoleMessage.lineNumber(), true);
                    }
                }
                return super.onConsoleMessage(consoleMessage);
            }

            @Override
            public void onShowCustomView(View view, CustomViewCallback callback) {
                if (mCustomView != null) {
                    onHideCustomView();
                    return;
                }
                mCustomView = view;
                mCustomCallback = callback;
                mBinding.fullscreen.addView(view);
                mBinding.fullscreen.setVisibility(View.VISIBLE);
                mBinding.topBar.setVisibility(View.GONE);
                // 网页全屏一律横屏（动作卡除外：二十二修按卡声明/默认跟随，不与站方旋转叠加）
                setRequestedOrientation(mBrowserActionSession ? browserActionOrientation() : ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
                getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
            }

            @Override
            public void onHideCustomView() {
                if (mCustomView == null) return;
                mBinding.fullscreen.removeView(mCustomView);
                mBinding.fullscreen.setVisibility(View.GONE);
                if (mBrowserActionSession) enterBrowserActionFullscreen();
                else {
                    getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
                    setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
                }
                if (mCustomCallback != null) mCustomCallback.onCustomViewHidden();
                mCustomView = null;
                mCustomCallback = null;
                showBars();
            }
        };
    }

    /**
     * 奇优广告脚本（结构化 path 判定，不 gate 站点）：gdw.js 是广告加载器（写 #noiddiv +
     * WebSocket 远程代码注横幅），xs.js / xs2.js 是插卡器（往列表插「小说」推荐卡）。
     * wdbay 教训（2026-12-08）：wdbay.com 详情/播放页导航下横幅由 /static/gdw.js?20230203
     * 注入（槽位在 header 后、面包屑前，静态 HTML 无广告本体）；旧代码把拦截 gate 在
     * isQiyouSite()（key 含 qiyou / title 含奇优 / host 含 qiyou），wdbay 三者皆无，整条漏过，
     * 手机 CLEAN_JS 的 hideNoidDiv 兜底又因已知嵌套断裂不跑，双保险失效。同文件
     * /static/jquery.js 早已因同一原因去 gate 按 path 拦，gdw/xs 当时没跟上——不要再加回站点 gate。
     * 误伤控制靠结构而非站点名单：path 小写后须含 /static/ 段，且 basename 恰为
     * gdw.js / xs.js / xs2.js / js_xs.js / js_xs2.js 之一；query 不参与判定
     * （/static/gdw.js?20230203 照拦），别站 /js/xs.js、/static/jquery.min.js 不拦。
     */
    private static boolean isQiyouAdScript(Uri u) {
        if (u == null) return false;
        String path = u.getPath();
        if (path == null) return false;
        String p = path.toLowerCase(Locale.US);
        if (!p.contains("/static/")) return false;
        String base = p.substring(p.lastIndexOf('/') + 1);
        return base.equals("gdw.js") || base.equals("xs.js") || base.equals("xs2.js")
                || base.equals("js_xs.js") || base.equals("js_xs2.js");
    }

    /** push v39：P站系（MGP 播放器）贴片广告请求——同站 /_xa/ads 带 preroll_type= 的贴片配置，或 evtubescms.phncdn.com/pre_videos/ 广告片。 */
    private static boolean isPrerollAdRequest(Uri u) {
        if (u == null) return false;
        String path = u.getPath();
        if (path == null) return false;
        String p = path.toLowerCase(Locale.US);
        if (p.equals("/_xa/ads")) {
            String q = u.getEncodedQuery();
            return q != null && q.toLowerCase(Locale.US).contains("preroll_type=");
        }
        String h = u.getHost();
        return h != null && h.toLowerCase(Locale.US).equals("evtubescms.phncdn.com") && p.startsWith("/pre_videos/");
    }

    /** 广告加载器（混淆 js 拉的远程广告脚本，域名按日期轮换）：按子串拦，通用、不只麦田。 */
    private boolean isAdLoaderUrl(String url) {
        if (TextUtils.isEmpty(url)) return false;
        String u = url.toLowerCase(Locale.US);
        // 2026-12-03 hsck 底部约炮大横幅/顶部横幅：站内混淆加载器（/nnn2/188.js 这类，window.idia）按「日期+时段」算 sha256 生成随机 .com 域名，
        // 每 6 小时一换，名单永远追不上；但脚本地址的形态是加载器写死的骨架：/<13 位毫秒时间>.<活动 id>.<数字位>.<随机后缀>?rid=<同一个时间>。
        // 按这个形态拦（与尺寸、屏幕、域名都无关）；rid 必须等于路径里的时间，正常站不会长这样。
        if (DGA_AD_LOADER.matcher(url).matches()) return true;
        if (isAdClickUrl(url)) return true;
        if (u.contains("douytmvbf")) return true; // v3 PLMM 底飘：d.douytmvbf.site 是底条广告脚本加载器（见 jump1_reinvest/report.md §2.2）；域名固定、后缀随机，按子串拦。
        // v94 按活动根除：域名/端口/活动编号全在轮换（8265→8210→1244），但路径模板 /cc|/d|/sc/<活动编号> 是活动的骨架——
        // 换了它等于重写加载器和服务器。路径是 /cc|/d|/sc/<数字> 且端口不是 80/443 就拦，下个活动换什么域名、端口、编号都不用再出包；
        // 视频后缀永不拦（金牌播片 host 119.8.55.111:81 的地址是媒体路径，不撞）。
        if (isAdLoaderCampaignPath(u)) return true;
        // v91 根上拦：域名会轮换，但端口 + 路径是广告网的基础设施——8004/8005（脚本/劫持）与 20094/20095（WS 远程代码），
        // v93 再加 902（1244 活动脚本/劫持）与 992（1244 WS 远程代码）；路径固定 /cc|/d|/sc/数字 或 /数字；域名随便换都拦。
        // 正常站不用这些端口拉资源。v94 起退成后备（只补裸 /数字 路径那一档）。
        if (isAdLoaderPortPath(u)) return true;
        // 麦田网（8265）：8265c.4gl3g / 8265t.1x4g6f2（8004 端口）+ aizhantj 统计 + WS 远程代码。
        // 耐看网（8210，同套混淆加载器模板、另一套域名）：8210gc.mehqk5u.com（劫持 /cc/8210 + 远程脚本 /d/8210，8005 端口）、
        // 8210g.smun7ro.com（备用 /sc/8210）、WS 远程代码 gw.67x8epk.com / gw.kvkluj8.com / gw.lw1su4n.com（20095 端口）、广告 id brlvflxk。
        // 麦田网新活动（1244，2026-11-14 实测复现）：<日期>1244c.hcxftcl.com（劫持 /cc/1244 + 远程脚本 /d/1244，902 端口）、
        // <日期>1244g.nf65hwr.com（备用 /sc/1244）、WS 远程代码 z.3dzmgtc.com / z.dkepyys.com / z.hv7hpkk.com（992 端口；wss 不进拦截器，
        // 且只在百度/华为等浏览器 UA 下才开，壳子 WebView 不走这条）、广告 id rjhtcqjm。8265 已停，1244 接替。
        return u.contains("8265c") || u.contains("8265t") || u.contains("4gl3g") || u.contains("1x4g6f2") || u.contains("aizhan") || u.contains("0cy5aps") || u.contains("ax8rylb") || u.contains("7xkpxuw")
                || u.contains("8210gc") || u.contains("mehqk5u") || u.contains("smun7ro") || u.contains("67x8epk") || u.contains("kvkluj8") || u.contains("lw1su4n") || u.contains("brlvflxk")
                || u.contains("1244c") || u.contains("1244g") || u.contains("hcxftcl") || u.contains("nf65hwr") || u.contains("3dzmgtc") || u.contains("dkepyys") || u.contains("hv7hpkk") || u.contains("rjhtcqjm");
    }

    /** v91：广告加载器的端口 + 路径指纹（与域名无关）。端口 8004/8005/20094/20095，路径 /cc|/d|/sc/数字 或 /数字。 */
    private boolean isAdLoaderPortPath(String u) {
        int schemeEnd = u.indexOf("://");
        if (schemeEnd < 0) return false;
        int hostStart = schemeEnd + 3;
        int slash = u.indexOf('/', hostStart);
        if (slash < 0) return false;
        int colon = u.lastIndexOf(':', slash);
        if (colon <= hostStart) return false;
        int port;
        try {
            port = Integer.parseInt(u.substring(colon + 1, slash));
        } catch (NumberFormatException e) {
            return false;
        }
        if (port != 8004 && port != 8005 && port != 902 && port != 20094 && port != 20095 && port != 992) return false;
        String path = u.substring(slash);
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        int h = path.indexOf('#');
        if (h >= 0) path = path.substring(0, h);
        String[] parts = path.split("/");
        // /cc/8210、/d/8210、/sc/8210 -> ["", "cc", "8210"]；/8210（WS） -> ["", "8210"]
        if (parts.length == 3 && ("cc".equals(parts[1]) || "d".equals(parts[1]) || "sc".equals(parts[1])) && isDigits(parts[2])) return true;
        if (parts.length == 2 && isDigits(parts[1])) return true;
        return false;
    }

    /** v94：按活动根除的通用规则——路径 /cc|/d|/sc/<数字> + 显式非常用端口（非 80/443）。域名、端口、活动编号随便换都拦；
     *  裸 /<数字> 路径不进这条（只在已知广告端口下才拦，见 isAdLoaderPortPath），免得误伤正经接口；视频后缀永不拦。 */
    private boolean isAdLoaderCampaignPath(String u) {
        int schemeEnd = u.indexOf("://");
        if (schemeEnd < 0) return false;
        int hostStart = schemeEnd + 3;
        int slash = u.indexOf('/', hostStart);
        if (slash < 0) return false;
        int colon = u.lastIndexOf(':', slash);
        if (colon <= hostStart) return false; // 没写端口 = 默认端口（80/443），不是加载器
        int port;
        try {
            port = Integer.parseInt(u.substring(colon + 1, slash));
        } catch (NumberFormatException e) {
            return false;
        }
        if (port == 80 || port == 443) return false;
        String path = u.substring(slash);
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        int h = path.indexOf('#');
        if (h >= 0) path = path.substring(0, h);
        if (isMediaUrl(path)) return false;
        String[] parts = path.split("/");
        // /cc/1244、/d/1244、/sc/1244 -> ["", "cc", "1244"]
        if (parts.length == 3 && ("cc".equals(parts[1]) || "d".equals(parts[1]) || "sc".equals(parts[1])) && isDigits(parts[2])) return true;
        return false;
    }

    private boolean isDigits(String s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            if (!Character.isDigit(s.charAt(i))) return false;
        }
        return true;
    }

    /** v107：弹窗广告路径——点播/点按触发的 window.open 弹窗，壳子单窗口时会被当成主框导航。
     * 特征：短路径、空白页、立即跳广告域名。只拦这几个通用弹窗路径名，不碰正片/分类地址
     *（片名、分类、选集路径里不会单独叫 pop/popunder/popup）。 */
    private boolean isPopunderPath(String path) {
        if (TextUtils.isEmpty(path)) return false;
        String p = path.toLowerCase(Locale.US);
        if (p.endsWith("/")) p = p.substring(0, p.length() - 1);
        return p.equals("/pop") || p.equals("/popunder") || p.equals("/popup")
                || p.endsWith("/pop") || p.endsWith("/popunder") || p.endsWith("/popup");
    }

    /** 同站：同域名，或互为子域名（如 mtyy2.cc 与 www.mtyy2.cc），
     * 或兄弟子域（如 www.hkybqufgh.com 与 m.hkybqufgh.com——金牌首页 302 到 m 站，
     * 旧判法当跨站拦掉，webview 一片白）。 */
    private boolean sameSite(String a, String b) {
        if (a.equals(b) || a.endsWith("." + b) || b.endsWith("." + a)) return true;
        String ra = registrableDomain(a), rb = registrableDomain(b);
        return ra != null && ra.equals(rb);
    }

    /** v92：中转站跳转——目标地址里带了当前页地址（域名）。hsck 发布页拼的是
     * https://32d233.com:8899/?u=http://hsck.net/&p=/ ，中转站拿 u= 去换最新域名，再 302 跟过去。
     * URL 编码的 u=（u=http%3A%2F%2Fhsck.net%2F）里域名本身不编码，contains 照样命中。 */
    private boolean isJumpServiceUrl(String targetUrl, String currentHost) {
        if (targetUrl == null || targetUrl.isEmpty() || currentHost == null || currentHost.isEmpty()) return false;
        return targetUrl.toLowerCase(Locale.US).contains(currentHost.toLowerCase(Locale.US));
    }

    /** 注册域（eTLD+1 的近似）：多级公共后缀取后三段，其余取后两段。 */
    private static String registrableDomain(String host) {
        if (host == null) return null;
        String[] parts = host.toLowerCase(java.util.Locale.ROOT).split("\\.");
        if (parts.length < 2) return host;
        String last2 = parts[parts.length - 2] + "." + parts[parts.length - 1];
        // 常见多级公共后缀（co.uk / com.cn 等），这些上面再取一段才是注册域。
        if (parts.length >= 3 && ("co.uk,org.uk,ac.uk,com.cn,net.cn,org.cn,gov.cn,edu.cn,co.jp,com.au,net.au,org.au,com.hk,com.tw,co.kr,com.sg".contains(last2))) {
            return parts[parts.length - 3] + "." + last2;
        }
        return last2;
    }

    /** 审计 P2-4：探针/CLEAN_JS 异常限频诊断（同类 60 秒至多一条）——系统性失效（如某站 PROBE_JS 持续报错、
     * CLEAN_JS 首扫回值为空）能在日志里定位，又不刷屏。只记异常类名与短消息，不记回值原文。 */
    private void logScriptErrorThrottled(LogCategory category, String where, Throwable e) {
        long now = System.currentTimeMillis();
        if (category == LogCategory.AD) {
            if (now - mCleanErrLogAt < 60000) return;
            mCleanErrLogAt = now;
        } else {
            if (now - mProbeErrLogAt < 60000) return;
            mProbeErrLogAt = now;
        }
        String msg = e == null ? "null result" : e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage());
        if (msg.length() > 160) msg = msg.substring(0, 160);
        DebugLogStore.add(category, "WebPlay", where + " 异常 " + msg + " 页=" + mPushPageUrl, true);
    }

    /** v73:新窗口请求(target="_blank" / window.open)放行判断,与 shouldOverrideUrlLoading 同一套规则。
     * 只放行合法跳转:发布页人工点按到非广告域名、同站、中转站;其余一律拦(自动跨域跳转、/pop、广告域名)。
     * 注意:自动跨域跳转(无手势、非中转、无线链)在这里也是拦——不要把它改成放行。 */
    /** v76：跑 CLEAN_JS 前先把跳转状态（真实站落地与否）告诉页面，供假链接/广告墙规则用。 */
    private void evalCleanJs(WebView view) {
        // 二十二修：动作卡默认不跑清扫，站方菜单弹层不被当广告层藏掉；卡声明 clean 才跑。
        if (mBrowserActionSession && !mBrowserClean) { showWebAfterClean(view); return; }
        String flag = "window.__museJumpDone=" + (TextUtils.isEmpty(mJumpHost) ? "true" : "false") + ";";
        // 审计 P2-4：首扫回值为空记限频诊断（脚本异常或页面已切走）；正常回值是 "null" 字符串，不记。
        view.evaluateJavascript(flag + CLICK_MARK_JS + CLEAN_JS, value -> {
            if (value == null) logScriptErrorThrottled(LogCategory.AD, "CLEAN_JS 首扫回值为空", null);
            showWebAfterClean(view);
        });
    }

    /** 黑屏修复 F：首扫前藏页面——保持 VISIBLE，只调近透明并吞输入（替代原 INVISIBLE）。 */
    private void hideWebForClean(WebView view) {
        if (mBrowserActionSession && !mBrowserClean) { showWebAfterClean(view); return; }
        mWebHidden = true;
        view.setAlpha(WEB_HIDE_ALPHA);
    }

    /** 黑屏修复 F：首扫回调 / 5 秒兜底——恢复不透明、放开输入（替代原 setVisibility(VISIBLE)）。 */
    private void showWebAfterClean(WebView view) {
        mWebHidden = false;
        view.setAlpha(1f);
    }

    /** push v23 P2'：点按意图记录脚本——window 捕获阶段（早于站方在 document 上的捕获监听、早于广告脚本的 window.open）
     * 记下真实点按（isTrusted）所点的本站 <a> 地址交给 Java；href 为空/# 锚点/javascript:/指向本页的，按「非链接点按」记空。
     * 只读 DOM、不改页面、不阻止事件；每页只装一次。 */
    private static final String CLICK_MARK_JS = "(function(){try{if(window.__museClickMark)return;window.__museClickMark=1;function at(t0){var o='';var t=t0;while(t&&t.nodeType===1&&o.length<4000){var as=t.attributes;if(as){for(var i=0;i<as.length;i++){var n=String(as[i].name||'').toLowerCase();if(n==='href'||n==='onclick'||n==='action'||n==='formaction'||n.indexOf('data-')===0)o+=String(as[i].value||'')+' ';}}t=t.parentNode;}return o.slice(0,4000).toLowerCase();}function rec(e,kind){try{if(!e.isTrusted)return;var b=window.museClickGuard;if(!b||!b.mark)return;var t=e.target,a=null;while(t&&t!==document){if(t.tagName&&String(t.tagName).toUpperCase()==='A'&&t.getAttribute&&t.getAttribute('href')!==null){a=t;break;}t=t.parentNode;}var h='';if(a){var raw=(a.getAttribute('href')||'').trim();if(raw&&raw.charAt(0)!=='#'&&!/^javascript:/i.test(raw)){var abs=a.href;if(typeof abs==='string'&&/^https?:/i.test(abs)&&abs.split('#')[0]!==location.href.split('#')[0])h=abs;}}b.mark(h,location.href,at(e.target),kind);}catch(x){}}function pel(e){try{if(!e.isTrusted)return;window.__musePressEl=e.target;window.__musePressClicked=false;}catch(x){}}window.__museReplayPress=function(){try{var el=window.__musePressEl;if(!el)return 'none';if(window.__musePressClicked)return 'clicked';if(!el.isConnected||el.ownerDocument!==document)return 'gone';window.__musePressClicked=true;el.click();return 'ok:'+String(el.tagName||'').toLowerCase();}catch(x){return 'err';}};function ageRec(e){try{if(!e.isTrusted)return;var t=e.target,d=0;while(t&&t!==document&&d<4){var tx=String(t.innerText||t.textContent||t.value||'').replace(/\\s+/g,' ').trim();if(tx&&tx.length<=60&&!/未满|未成年|under\\s*18|not\\s*(yet\\s*)?18/i.test(tx)&&/(年满\\s*18|已满\\s*18|满\\s*18\\s*岁|18\\s*岁以上|i\\s*(am|'m)\\s*(over\\s*)?18|over\\s*18|18\\s*\\+|成年.*(进入|确认)|确认.*成年)/i.test(tx)){var b=window.museClickGuard;if(b&&b.mark)b.mark('',location.href,tx.slice(0,60),'ageconfirm');return;}t=t.parentElement;d++;}}catch(x){}}window.addEventListener('click',function(e){try{if(e.isTrusted)window.__musePressClicked=true;}catch(x){}ageRec(e);rec(e,'click');},true);window.addEventListener('mousedown',function(e){pel(e);rec(e,'press');},true);window.addEventListener('pointerdown',function(e){pel(e);rec(e,'press');},true);}catch(e){}})();"
            // 2026-12-04 x99dh：站方按钮自己的点击处理里 window.open（事件 currentTarget 就是被点的按钮，不是 document/window 层的劫持监听）→ 记一笔 own，供新窗口路径免于「元素点按劫持」误拦。
            + "(function(){try{if(window.__museOwnOpen)return;window.__museOwnOpen=1;var mo=window.open;if(typeof mo!=='function')return;function own(u){try{var b=window.museClickGuard;if(!b||!b.mark)return;var e=window.event;if(!e||!e.isTrusted||e.type!=='click')return;var ct=e.currentTarget;if(!ct||ct.nodeType!==1||ct===document.body||ct===document.documentElement)return;var tg=String(ct.tagName||'').toUpperCase();var role=String((ct.getAttribute&&ct.getAttribute('role'))||'').toLowerCase();if(tg!=='BUTTON'&&role!=='button'&&!(tg==='INPUT'&&/^(button|submit)$/i.test(ct.type||'')))return;if(!(e.target===ct||ct.contains(e.target)))return;var t=String(ct.innerText||ct.value||'').replace(/\\s+/g,' ').trim();if(!t)return;var de=document.documentElement;var W=(de&&de.clientWidth)||innerWidth,H=(de&&de.clientHeight)||innerHeight;var r=ct.getBoundingClientRect();if(r.width<=0||r.height<=0||(r.width>=W*0.9&&r.height>=H*0.5))return;var cs=getComputedStyle(ct);if(cs.visibility==='hidden'||parseFloat(cs.opacity)<0.1)return;var abs=new URL(String(u),location.href).href;if(!/^https?:/i.test(abs))return;var st='real';try{var hr=String(location.hostname||'').toLowerCase().split('.').slice(-2).join('.');var as=document.querySelectorAll('a[href]');var same=0,fo=0,np=0,cms=0,seen={};for(var i=0;i<as.length;i++){var h=(as[i].getAttribute('href')||'').trim();if(!h||h.charAt(0)==='#'||/^(javascript|mailto|tel):/i.test(h))continue;var x;try{x=new URL(h,location.href);}catch(y){continue;}if(x.protocol!=='http:'&&x.protocol!=='https:')continue;if(x.hostname.toLowerCase().split('.').slice(-2).join('.')!==hr){fo++;continue;}same++;var pp=x.pathname||'/';if(/^\\/vod(type|detail|play)\\//.test(pp))cms++;if(pp!=='/'&&!seen[pp]){seen[pp]=1;np++;}}st=(cms>=2||(np>=8&&same>=fo))?'real':'jump';}catch(y){}b.mark(abs,location.href,st+':'+t.slice(0,40),'own');}catch(x){}}window.open=function(u){own(u);return mo.apply(this,arguments);};}catch(e){}})();"
            // 2026-12-04 push H：无后缀 HLS（如 /api/hls/<id>，302 后回 application/vnd.apple.mpegurl）后缀嗅不到——包一层 fetch/XHR（只看 GET），
            // 响应头是 mpegurl（或 XHR 文本以 #EXTM3U 开头）且地址无 .m3u8/.mp4 后缀时，每页最多报 6 条给 Java 当嗅到的流；不读大响应体、不改请求。
            + "(function(){try{if(window.__museHlsHook)return;window.__museHlsHook=1;var sent={},cnt=0;function rep(u){try{if(!u||cnt>=6)return;var a=new URL(String(u),location.href).href;if(!/^https?:/i.test(a))return;var p=a.split('#')[0].split('?')[0];if(/\\.(m3u8|mp4)$/i.test(p)||/\\.(m3u8|mp4)([&#]|$)/i.test(a))return;if(sent[a])return;sent[a]=1;cnt++;var b=window.museClickGuard;if(b&&b.mark)b.mark(a,location.href,String(navigator.userAgent||''),'hls');}catch(x){}}function isM(ct){return /mpegurl/i.test(String(ct||''));}var of=window.fetch;if(typeof of==='function'){window.fetch=function(i,o){var p=of.apply(window,arguments);try{var m=String((o&&o.method)||(i&&typeof i==='object'&&i.method)||'GET').toUpperCase();if(m==='GET'){var u=typeof i==='string'?i:(i&&i.url)?i.url:String(i);p.then(function(r){try{if(r&&r.headers&&isM(r.headers.get('content-type')))rep(u);}catch(x){}},function(){});}}catch(x){}return p;};}var XP=window.XMLHttpRequest&&XMLHttpRequest.prototype;if(XP){var xo=XP.open,xs=XP.send;XP.open=function(m,u){try{this.__museHm=String(m||'GET').toUpperCase();this.__museHu=u;}catch(x){}return xo.apply(this,arguments);};XP.send=function(){try{var x=this;if(x.__museHm==='GET'&&!x.__museHl){x.__museHl=1;x.addEventListener('readystatechange',function(){try{if(x.readyState===2){var ct=x.getResponseHeader('content-type')||'';if(isM(ct)){rep(x.__museHu);x.__museHd=1;}else if(/json|html|javascript|css|xml|image|video|audio|font/i.test(ct))x.__museHd=1;}else if(x.readyState===4&&!x.__museHd&&x.status>=200&&x.status<300&&(x.responseType===''||x.responseType==='text')){var t=x.responseText||'';if(t.length<2000000&&t.slice(0,7)==='#EXTM3U')rep(x.__museHu);}}catch(y){}});}}catch(y){}return xs.apply(this,arguments);};}}catch(e){}})();";

    /** push v23 P2'：JS 桥——只写点按记录，永不放行（即便广告 iframe 伪造调用，最多让壳子多拦它自己的跳转）。 */
    private final class ClickMarkBridge {
        @android.webkit.JavascriptInterface
        public void mark(String href, String docUrl, String attrs, String kind) {
            // 十三修增补（Liu 2026-12-10）：年龄门不自动点、更不认站名——用户自己点一次确认，
            // 站方把状态写进 cookie 后之后不再弹；这里只在用户手点（trusted click）后延迟把
            // Cookie 落盘（站方 handler 可能异步写 cookie，故 0.8s/2.5s 各 flush 一次），
            // 防 SPA 式确认无整页导航、进程被杀时确认状态丢失又要重弹。不点、不代确认。
            if ("ageconfirm".equals(kind)) {
                android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
                h.postDelayed(() -> CookieManager.getInstance().flush(), 800);
                h.postDelayed(() -> CookieManager.getInstance().flush(), 2500);
                return;
            }
            // push v40 S1：页内无地址广告框（同源 iframe 装外站广告）整框移除——记一行广告拦截日志，不动点按记录。
            if ("adslot".equals(kind)) {
                DebugLogStore.add(LogCategory.AD, "WebPlay", "push v40 页内广告框整框移除 依据=" + attrs + " 指向=" + href + " 页=" + docUrl, false);
                return;
            }
            // push v41 S2：站方自家 SSP 广告位 / 弹框广告整块拿掉——记一行广告拦截日志，不动点按记录。
            if ("sspslot".equals(kind)) {
                DebugLogStore.add(LogCategory.AD, "WebPlay", "push v41 站方广告位整块藏 类型=" + attrs + " 位=" + href + " 页=" + docUrl, false);
                return;
            }
            // push v49/v33：全屏透明点击陷阱移除——记一行广告拦截日志，不动点按记录。
            if ("trap".equals(kind)) {
                DebugLogStore.add(LogCategory.AD, "WebPlay", "push v49 透明点击陷阱移除 依据=" + attrs + " 指向=" + href + " 页=" + docUrl, false);
                return;
            }
            // 2026-11-29 D：贴片视频（跳过按钮可见、在播、非站方声明正片地址）静音并跳到结尾——记一行广告拦截日志，不动点按记录。
            if ("preroll".equals(kind)) {
                DebugLogStore.add(LogCategory.AD, "WebPlay", "贴片广告视频跳到结尾 依据=" + attrs + " 视频=" + href + " 页=" + docUrl, false);
                return;
            }
            // 2026-12-04 push H：页面 fetch/XHR 拿到的无后缀 HLS 清单——按嗅流记（同 shouldInterceptRequest 嗅探分支），不动点按记录。
            if ("manifest".equals(kind)) {
                onManifestCaptured(href, docUrl, attrs);
                return;
            }
            if ("hls".equals(kind)) {
                onJsHlsSniff(href, docUrl, attrs);
                return;
            }
            // 2026-12-04 x99dh：站方按钮自己的点击处理开窗——另存，不动点按记录。
            if ("own".equals(kind)) {
                mOwnOpen = new String[]{href == null ? "" : href, docUrl == null ? "" : docUrl, String.valueOf(SystemClock.uptimeMillis()), attrs == null ? "" : attrs};
                return;
            }
            String[] m = new String[]{href == null ? "" : href, docUrl == null ? "" : docUrl, attrs == null ? "" : attrs};
            // push v28 F2a：按下（mousedown/pointerdown）另存一份，只给新窗口路径用；点按（click）照 v23 写 mClickMark。
            if ("press".equals(kind)) mPressMark = m;
            else mClickMark = m;
        }
    }

    private static String clickNoHash(String url) {
        if (url == null) return "";
        int i = url.indexOf('#');
        return i >= 0 ? url.substring(0, i) : url;
    }

    private static String clickHostOf(String url) {
        try {
            String h = Uri.parse(url).getHost();
            return h == null ? "" : h.toLowerCase(Locale.US);
        } catch (Exception e) {
            return "";
        }
    }

    /** push v23 P2'：点按劫持判定（全满足才算）——①有点按记录且点的是 <a>；②记录属于当前页；③所点链接与该页同站；
     * ④去向与所点链接不同站；⑤不是服务器重定向；⑥不是 v92 中转链接。不看页面是不是发布站、不数链接、不认尺寸/时长。 */
    private boolean isClickHijack(String[] mark, String pageUrl, String target, boolean redirect) {
        if (mark == null || mark.length < 2 || redirect) return false;
        String href = mark[0];
        String doc = mark[1];
        if (TextUtils.isEmpty(href) || TextUtils.isEmpty(doc) || TextUtils.isEmpty(pageUrl) || TextUtils.isEmpty(target)) return false;
        if (!clickNoHash(doc).equals(clickNoHash(pageUrl))) return false;
        String docHost = clickHostOf(doc);
        String hrefHost = clickHostOf(href);
        String targetHost = clickHostOf(target);
        if (docHost.isEmpty() || hrefHost.isEmpty() || targetHost.isEmpty()) return false;
        if (!sameSite(hrefHost, docHost)) return false;
        if (sameSite(targetHost, hrefHost)) return false;
        if (isJumpServiceUrl(target, docHost)) return false;
        return true;
    }

    /** push v28 F2a：新窗口路径的元素点按劫持判定（全满足才算）——①有手势；②有点/按记录且属于当前页；
     * ③记录是本站链接时按 v23 原判；记录不是链接（按钮/菜单/div 等）时：去向与该页不同站，且去向域名
     * 不出现在被点元素及其祖先的 href/onclick/action/data-* 属性里；④不是服务器重定向；⑤不是 v92 中转链接。
     * 只在新窗口（onCreateWindow）路径调用，主框导航不走这里（PLMM 防丢页「无需等待」是主框 JS 跳转，不受影响）。 */
    private boolean isTapHijack(String[] mark, String pageUrl, String target, boolean redirect, boolean gesture) {
        if (!gesture || mark == null || mark.length < 3 || redirect) return false;
        if (!TextUtils.isEmpty(mark[0])) return isClickHijack(mark, pageUrl, target, false);
        String doc = mark[1];
        if (TextUtils.isEmpty(doc) || TextUtils.isEmpty(pageUrl) || TextUtils.isEmpty(target)) return false;
        if (!clickNoHash(doc).equals(clickNoHash(pageUrl))) return false;
        String docHost = clickHostOf(doc);
        String targetHost = clickHostOf(target);
        if (docHost.isEmpty() || targetHost.isEmpty()) return false;
        if (sameSite(targetHost, docHost)) return false;
        if (isJumpServiceUrl(target, docHost)) return false;
        String attrs = mark[2] == null ? "" : mark[2];
        if (!attrs.isEmpty()) {
            if (attrs.contains(targetHost)) return false;
            String root = registrableDomain(targetHost);
            if (root != null && attrs.contains(root)) return false;
            try {
                String uni = java.net.IDN.toUnicode(targetHost).toLowerCase(Locale.US);
                if (!uni.equals(targetHost) && attrs.contains(uni)) return false;
                String uroot = registrableDomain(uni);
                if (uroot != null && !uni.equals(targetHost) && attrs.contains(uroot)) return false;
            } catch (Exception ignored) {
            }
        }
        return true;
    }

    /** push v30 R32-3：外站链接被改道判定（全满足才算）——①点/按记录带链接地址且属于当前页；②所点链接是外站
     * （本站链接归 P2'）；③去向既不是所点链接的站、也不是本站；④不是服务器重定向；⑤去向不是 v92 中转（地址里
     * 不带本站域名），也不带所点链接的域名（中转到所点站的不拦）。不看尺寸/时长、不数链接、不加全局状态。 */
    private boolean isForeignClickDetour(String[] mark, String pageUrl, String target, boolean redirect) {
        if (mark == null || mark.length < 2 || redirect) return false;
        String href = mark[0];
        String doc = mark[1];
        if (TextUtils.isEmpty(href) || TextUtils.isEmpty(doc) || TextUtils.isEmpty(pageUrl) || TextUtils.isEmpty(target)) return false;
        if (!clickNoHash(doc).equals(clickNoHash(pageUrl))) return false;
        String docHost = clickHostOf(doc);
        String hrefHost = clickHostOf(href);
        String targetHost = clickHostOf(target);
        if (docHost.isEmpty() || hrefHost.isEmpty() || targetHost.isEmpty()) return false;
        if (sameSite(hrefHost, docHost)) return false;
        if (sameSite(targetHost, hrefHost)) return false;
        if (sameSite(targetHost, docHost)) return false;
        if (isJumpServiceUrl(target, docHost) || isJumpServiceUrl(target, hrefHost)) return false;
        String hrefRoot = registrableDomain(hrefHost);
        if (hrefRoot != null && target.toLowerCase(Locale.US).contains(hrefRoot)) return false;
        // 所点链接本身就带着去向域名（跟踪/统计链 ?url=去向）→ 是链接自己的去处，不拦。
        String targetRoot = registrableDomain(targetHost);
        if (targetRoot != null && href.toLowerCase(Locale.US).contains(targetRoot)) return false;
        return true;
    }

    /** 2026-12-04 x99dh：站方按钮开窗判定（全满足才算）——①有手势；②有 own 记录（页内 window.open 被调用时，当前点击事件的
     * currentTarget 是用户点中的按钮本身：button / role=button / input 按钮，有文字、可见、不盖满屏；document/window/body 层监听不算）；
     * ③记录属于当前页；④记录在 5 秒内；⑤新窗口去向与 window.open 传入的地址同站。不看域名名单、不看尺寸像素。 */
    private boolean isOwnButtonOpen(String[] own, String pageUrl, String target, boolean gesture) {
        if (!gesture || own == null || own.length < 3 || TextUtils.isEmpty(own[0]) || TextUtils.isEmpty(pageUrl) || TextUtils.isEmpty(target)) return false;
        if (!clickNoHash(own[1]).equals(clickNoHash(pageUrl))) return false;
        try {
            if (SystemClock.uptimeMillis() - Long.parseLong(own[2]) > 5000) return false;
        } catch (Exception e) {
            return false;
        }
        String oh = clickHostOf(own[0]);
        String th = clickHostOf(target);
        if (oh.isEmpty() || th.isEmpty()) return false;
        return oh.equals(th) || sameSite(oh, th);
    }

    /** 1.10.28/1.8.26：站方按钮开窗在跳转页上的去向检查——http(s)、非 /pop、非广告点击链、非广告名单域名。 */
    private boolean ownNavTargetOk(String url) {
        try {
            Uri u = Uri.parse(url);
            String sc = u.getScheme();
            if (!"http".equals(sc) && !"https".equals(sc)) return false;
            if (isPopunderPath(u.getPath()) || isAdClickUrl(url)) return false;
            String h = u.getHost();
            return !TextUtils.isEmpty(h) && !isAd(h);
        } catch (Exception e) {
            return false;
        }
    }

    /** push v29 R31-1：点/按记录里的本站链接（记录属于该页、链接与该页同站）；否则空。 */
    private String sameSiteMarkHref(String[] mark, String pageUrl) {
        if (mark == null || mark.length < 2 || TextUtils.isEmpty(mark[0]) || TextUtils.isEmpty(mark[1]) || TextUtils.isEmpty(pageUrl)) return "";
        if (!clickNoHash(mark[1]).equals(clickNoHash(pageUrl))) return "";
        String dh = clickHostOf(mark[1]);
        String hh = clickHostOf(mark[0]);
        if (dh.isEmpty() || hh.isEmpty() || !sameSite(hh, dh)) return "";
        return mark[0];
    }

    /** push v23 P2'：拦下劫持后还原用户本意——主框打开所点的本站链接；主框已在该页或正去该页则不重复加载。 */
    private void restoreClickTarget(WebView view, String href) {
        if (view == null || TextUtils.isEmpty(href)) return;
        // 2026-11-30 批3-1：拦下劫持后还原用户所点链接时，所点链接本身是名单域名的不打开。
        String b3Host = clickHostOf(href);
        if (!TextUtils.isEmpty(b3Host) && isAd(b3Host)) return;
        String want = clickNoHash(href);
        if (want.equals(clickNoHash(view.getUrl())) || want.equals(clickNoHash(mClickLastStarted))) return;
        view.post(() -> view.loadUrl(href));
    }

    /** push v49/v33：跳转页结构判定脚本——数站内链接（同主域、去重的非根路径）与外站链接；苹果 CMS 正片路径 ≥2，
     * 或站内深链 ≥8 且站内链接不少于外站链接 → 真实站（real）；否则跳转页（jump）。不看尺寸、不看时长。 */
    private static final String JUMP_PAGE_JS = "(function(){try{var host=location.hostname||'';function reg(h){var p=String(h||'').toLowerCase().split('.');return p.length>=2?p.slice(-2).join('.'):String(h||'').toLowerCase();}var hr=reg(host);var as=document.querySelectorAll('a[href]');var same=0,foreign=0,cms=0,np=0,seen={};for(var i=0;i<as.length;i++){var h=(as[i].getAttribute('href')||'').trim();if(!h||h.charAt(0)==='#'||/^(javascript|mailto|tel):/i.test(h))continue;var u;try{u=new URL(h,location.href);}catch(e){continue;}if(u.protocol!=='http:'&&u.protocol!=='https:')continue;if(reg(u.hostname)!==hr){foreign++;continue;}same++;var p=u.pathname||'/';if(p.indexOf('/vodtype/')===0||p.indexOf('/voddetail/')===0||p.indexOf('/vodplay/')===0)cms++;if(p!=='/'&&!seen[p]){seen[p]=1;np++;}}var real=cms>=2||(np>=8&&same>=foreign);return (real?'real':'jump')+':'+same+'/'+foreign+'/'+np+'/'+cms;}catch(e){return 'err';}})()";

    /** push v49/v33：v61 带手势放行的前提——当前页 host 已核实是跳转页。 */
    private boolean jumpPageVerified(String currentHost) {
        return mJumpPageHost != null && !TextUtils.isEmpty(currentHost) && mJumpPageHost.equalsIgnoreCase(currentHost);
    }

    /** push v49/v33：页面加载完核实入口页是不是跳转页（取代 v77 只认苹果 CMS 路径的判定）：真实站 → 清 mJumpHost（v61/v74 不再放行）；
     * 跳转页 → 记 mJumpPageHost，3 秒后再核一次（SPA 页面渲染后链接才出来）。 */
    private void checkJumpPage(WebView view, String url, boolean recheck) {
        // 审计 P1-3：3 秒复核是匿名 postDelayed，onDestroy 撤不掉；销毁后进来会碰已 destroy 的
        // WebView（evaluateJavascript 抛 IllegalStateException），入口先挡。
        if (view == null || isFinishing() || isDestroyed() || TextUtils.isEmpty(url) || TextUtils.isEmpty(mJumpHost)) return;
        String curHost = null;
        try {
            curHost = Uri.parse(url).getHost();
        } catch (Exception ignored) {
        }
        if (TextUtils.isEmpty(curHost) || !curHost.equalsIgnoreCase(mJumpHost)) return;
        final String host = curHost;
        view.evaluateJavascript(JUMP_PAGE_JS, value -> {
            String v = value == null ? "" : value.replace("\"", "");
            if (TextUtils.isEmpty(mJumpHost) || !host.equalsIgnoreCase(mJumpHost)) return;
            if (!clickNoHash(url).equals(clickNoHash(view.getUrl()))) return;
            if (v.startsWith("real")) {
                mJumpHost = "";
                mJumpUsed = false;
                mJumpOriginHost = null;
                mJumpPageHost = null;
                DebugLogStore.add(LogCategory.AD, "WebPlay", "push v49 入口页判为真实站，关闭跳转页放行 统计=" + v + " 页=" + url, false);
            } else if (v.startsWith("jump")) {
                mJumpPageHost = host;
                if (!recheck) view.postDelayed(() -> checkJumpPage(view, url, true), 3000);
            }
        });
    }

    /** push v49/v33：拦下外站跳转记一行「广告拦截」日志（每页上限 20 行）。 */
    private void logAdJump(String where, String target) {
        if (mAdJumpLogN >= 20) return;
        mAdJumpLogN++;
        DebugLogStore.add(LogCategory.AD, "WebPlay", "push v49 拦外站跳转(" + where + ") 去=" + target, false);
    }

    /** push v49/v33（123av Referer 修法 A）：把候选请求头登记给 PushMultiRes，相同的去重；
     * PushMultiRes 取清单时按序试，选中的那套再换给播放器（分片/key 同头）。
     * youzidj 修（2026-12-13，通用不认站名）：①新鲜 Cookie + Referer=当前页放最前——凭证类站点
     * （点播后站方才种 grant cookie、清单地址本身只是凭证标识）靠现取 cookie 才取得到清单，
     * 嗅头 cookie 是嗅探时刻旧值、声明流更无嗅头，旧三套全无新鲜 cookie 必 403。
     * ②原样嗅到的头（同站旧 cookie 原样保留作回落；跨站过 withFreshPushCookie 清洗，
     * 只带流 host 自己的 cookie，页面登录态不外送）③新鲜 Cookie 不带 Referer。
     * 旧「Referer=当前页 + 旧 cookie」一套与①只差 cookie 新旧，已并入①不再单列。 */
    private void offerPushHeaderSets(String stream) { offerPushHeaderSets(stream, false); }

    private void offerPushHeaderSets(String stream, boolean freshOnly) {
        if (TextUtils.isEmpty(stream) || stream.startsWith("data:") || stream.startsWith("musemf:")) return;
        // push v53：试头只认 #EXTM3U，mp4 直链（如 KVS 声明地址）试了也判不出、白取三次——mp4 且不含 m3u8 就不登记，播放器照原头原样播。
        { String sl = stream.toLowerCase(Locale.US); if (sl.contains(".mp4") && !sl.contains(".m3u8")) return; }
        try {
            List<Map<String, String>> sets = new ArrayList<>();
            Map<String, String> raw = mPushSniffedHeaders;
            Map<String, String> base = new LinkedHashMap<>();
            if (raw != null) base.putAll(raw);
            Map<String, String> fresh = new LinkedHashMap<>(base);
            pushHdrRemove(fresh, "Referer");
            if (!mPushPageUrl.isEmpty()) fresh.put("Referer", mPushPageUrl);
            if (TextUtils.isEmpty(pushHdrGet(fresh, "User-Agent"))) {
                String ua = pushBrowserUa();
                if (!TextUtils.isEmpty(ua)) fresh.put("User-Agent", ua);
            }
            fresh = withFreshPushCookie(fresh, stream);
            if (!freshOnly && raw != null && !raw.isEmpty()) {
                Map<String, String> rawSet = new LinkedHashMap<>(raw);
                // 十修：原样嗅头那套也补 UA——候选头全无 UA 时只认 UA 的 CDN 全试 403。
                if (TextUtils.isEmpty(pushHdrGet(rawSet, "User-Agent"))) {
                    String ua2 = pushBrowserUa();
                    if (!TextUtils.isEmpty(ua2)) rawSet.put("User-Agent", ua2);
                }
                // youzidj v2 退回修：②跨站也清洗——①被 403 时②会被试、选中后交播放器分片同头，
                // 原样带旧 cookie 会把页面登录态外送跨站 CDN；同站保留原样回落（旧 cookie 可能是可用回落）。
                String sh2 = null;
                String ph2 = null;
                try { sh2 = Uri.parse(stream).getHost(); } catch (Throwable ignored) {}
                try { ph2 = TextUtils.isEmpty(mPushPageUrl) ? null : Uri.parse(mPushPageUrl).getHost(); } catch (Throwable ignored) {}
                boolean downgrade2 = mPushPageUrl != null && mPushPageUrl.regionMatches(true, 0, "https://", 0, 8)
                        && stream.regionMatches(true, 0, "http://", 0, 7);
                if (downgrade2 || (sh2 != null && ph2 != null && !strictCookieSite(sh2, ph2))) rawSet = withFreshPushCookie(rawSet, stream);
                pushHdrEnsureAcceptLanguage(rawSet); // getav 类站修：raw 同站套不经 withFreshPushCookie，单独补
                // youzidj v3（审计 P1-3）：raw 嗅头优先——既有站选中头语义与基线一致；
                // 声明流 raw 为空/旧 cookie 403 时新鲜套随后试中，修复不靠换序。
                sets.add(rawSet);
            }
            pushHdrAddUnique(sets, fresh);
            Map<String, String> none = new LinkedHashMap<>(fresh);
            pushHdrRemove(none, "Referer");
            pushHdrAddUnique(sets, none);
            PushMultiRes.offerHeaders(stream, sets);
        } catch (Throwable ignored) {
        }
    }

    /**
     * youzidj 修（2026-12-13，通用不认站名）：推送头现取新鲜 Cookie——交付时刻从 CookieManager
     * 按流地址取当前 cookie（同站合并页面 host + 流 host，复用 pushMergedCookie），不带嗅探
     * 时刻的旧值。凭证类站点点播后才种 grant cookie，嗅头旧值/声明流无嗅头时推送必 403；
     * 切集交付同样走这里，目标集 grant 种下后交付即带该集 cookie。
     * 口径：同站时新鲜值按名覆盖旧 cookie 并保留旧有而新鲜无的项；流与页面跨站时只带流 host
     * 自己的 cookie，旧嗅头里的页面登录态不外送（跨站 CDN 不送登录态的既有口径不破）。
     * 无流地址时退 KVS 声明地址、再退当前页地址取 cookie。恒返回拷贝，不改嗅头原件。
     */
    /**
     * getav 类站修（2026-12-21，通用不认站名）：推送头补 Accept-Language——部分
     * CDN/WAF 缺此头直接 403，浏览器请求恒带、推送头此前不带，Exo 分片/key
     * 请求随选中头一并带上。已有不覆盖；值取系统 Locale。
     */
    private static void pushHdrEnsureAcceptLanguage(Map<String, String> h) {
        if (h == null || !TextUtils.isEmpty(pushHdrGet(h, "Accept-Language"))) return;
        pushHdrRemove(h, "Accept-Language"); // 空值旧键（任意大小写）先清，防双键同发
        String tag = Locale.getDefault().toLanguageTag();
        if (TextUtils.isEmpty(tag) || "und".equals(tag)) tag = "en-US,en;q=0.9";
        else if (!tag.toLowerCase(Locale.ROOT).startsWith("en")) tag = tag + ",en;q=0.8";
        h.put("Accept-Language", tag);
    }

    private Map<String, String> withFreshPushCookie(Map<String, String> headers, String stream) {
        Map<String, String> out = withFreshPushCookieInner(headers, stream);
        pushHdrEnsureAcceptLanguage(out);
        return out;
    }

    private Map<String, String> withFreshPushCookieInner(Map<String, String> headers, String stream) {
        Map<String, String> out = new LinkedHashMap<>();
        if (headers != null) out.putAll(headers);
        try {
            String src = !TextUtils.isEmpty(stream) ? stream
                    : (!TextUtils.isEmpty(mPushKvsUrl) ? mPushKvsUrl : mPushPageUrl);
            if (TextUtils.isEmpty(src)) {
                pushHdrRemove(out, "Authorization");
                return out;
            }
            // 加密清单交付（data:/musemf:）：按 musemf 引用读 stash 锚（不读
            // 当前候选镜像，防串集）；cookie 按清单全部接收方 host/scheme 判——
            // 页锚与 primary/key/map 锚 cookie 均须对每接收方严格同站且不
            // 降级才合并，接收方未知则不带；Authorization 仅全部接收方与页
            // 严格同站且不降级才保留，否则剥（终审 G + v5 P1-2）。
            if (stream != null && (stream.startsWith("data:") || stream.startsWith("musemf:"))) {
                String[] mfEntry = stream.startsWith("musemf:")
                        ? VideoActivity.manifestStashAnchors(stream) : null;
                if (mfEntry == null && stream.startsWith("data:")
                        && stream.equals(mMfCapDataUri)) {
                    mfEntry = new String[]{stream, mMfCapFirstUrl, mMfCapKeyUrl,
                            mMfCapMapUrl, mPushPageUrl, "",
                            mMfCapHostsUnknown ? "*" : mMfCapHosts};
                }
                pushHdrRemove(out, "Cookie");
                String mfAuth = pushHdrGet(headers, "Authorization");
                pushHdrRemove(out, "Authorization");
                if (mfEntry == null) return out;
                String primary = "";
                for (int ai = 1; ai <= 3 && ai < mfEntry.length; ai++) {
                    if (mfEntry[ai] != null && mfEntry[ai].startsWith("http")) { primary = mfEntry[ai]; break; }
                }
                if (primary.isEmpty()) return out;
                String hostsStr = mfEntry.length > 6 ? mfEntry[6] : "";
                if (hostsStr == null || hostsStr.isEmpty() || "*".equals(hostsStr)) return out;
                String[] recipients = hostsStr.split(",");
                boolean anyHttp = false;
                for (String rec : recipients) if (rec.startsWith("http://")) anyHttp = true;
                String fresh = null;
                // 页锚：对全部接收方严格同站 + 不降级才合并页 cookie 与旧
                // cookie，并保留 Authorization。
                String pageAnchor = mfEntry.length > 4 ? mfEntry[4] : "";
                boolean pageSafe = false;
                if (!TextUtils.isEmpty(pageAnchor)) {
                    String pageHost = Uri.parse(pageAnchor).getHost();
                    pageSafe = !(pageAnchor.regionMatches(true, 0, "https://", 0, 8) && anyHttp);
                    if (pageSafe) {
                        for (String rec : recipients) {
                            String rh = Uri.parse(rec).getHost();
                            if (!strictCookieSite(pageHost, rh)) { pageSafe = false; break; }
                        }
                    }
                    if (pageSafe) {
                        String pageCk = cookieAncestors(pageAnchor);
                        if (!TextUtils.isEmpty(pageCk)) fresh = mergeCookieStrings(pageCk, fresh);
                        String oldCk = headers == null ? null : pushHdrGet(headers, "Cookie");
                        if (!TextUtils.isEmpty(oldCk)) fresh = mergeCookieStrings(oldCk, fresh);
                    }
                }
                if (pageSafe && !TextUtils.isEmpty(mfAuth))
                    out.put("Authorization", mfAuth);
                // primary/key/map 锚：对每个接收方严格同站 + 不降级才合并。
                for (int ai = 1; ai <= 3 && ai < mfEntry.length; ai++) {
                    String anchor = mfEntry[ai];
                    if (anchor == null || !anchor.startsWith("http")) continue;
                    if (anchor.regionMatches(true, 0, "https://", 0, 8) && anyHttp) continue;
                    String ah = Uri.parse(anchor).getHost();
                    boolean anchorSafe = true;
                    for (String rec : recipients) {
                        if (!strictCookieSite(ah, Uri.parse(rec).getHost())) {
                            anchorSafe = false;
                            break;
                        }
                    }
                    if (!anchorSafe) continue;
                    String ack = cookieAncestors(anchor);
                    if (!TextUtils.isEmpty(ack)) fresh = mergeCookieStrings(fresh, ack);
                }
                if (!TextUtils.isEmpty(fresh)) out.put("Cookie", fresh);
                DebugLogStore.add(LogCategory.PLAY, "WebPlay", "mf cookie 名=" + cookieNames(fresh)
                        + " 接收方=" + recipients.length + " anyHttp=" + anyHttp, false);
                return out;
            }
            String fresh = pushMergedCookie(src);
            String sh = null;
            String ph = null;
            try { sh = Uri.parse(src).getHost(); } catch (Throwable ignored) {}
            try { ph = TextUtils.isEmpty(mPushPageUrl) ? null : Uri.parse(mPushPageUrl).getHost(); } catch (Throwable ignored) {}
            // youzidj v11 P1-8：https 页 → http 流同跨站口径（旧 cookie 剥离、只带流自身）。
            boolean downgrade = mPushPageUrl != null && mPushPageUrl.regionMatches(true, 0, "https://", 0, 8)
                    && src.regionMatches(true, 0, "http://", 0, 7);
            boolean crossSite = downgrade || (sh != null && ph != null && !strictCookieSite(sh, ph));
            // Authorization 仅目标与页严格同站且不降级才保留，否则剥。
            if (downgrade || sh == null || ph == null || !strictCookieSite(sh, ph))
                pushHdrRemove(out, "Authorization");
            if (crossSite) {
                pushHdrRemove(out, "Cookie");
                if (!TextUtils.isEmpty(fresh)) out.put("Cookie", fresh);
            } else if (!TextUtils.isEmpty(fresh)) {
                String old = pushHdrGet(out, "Cookie");
                pushHdrRemove(out, "Cookie");
                out.put("Cookie", TextUtils.isEmpty(old) ? fresh : mergeCookieStrings(old, fresh));
            }
            DebugLogStore.add(LogCategory.PLAY, "WebPlay", "youzidj v3 推送头 cookie 名=" + cookieNames(pushHdrGet(out, "Cookie"))
                    + " 流host=" + sh + " 页host=" + ph + " 跨站=" + crossSite, false);
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static String pushHdrGet(Map<String, String> h, String name) {
        for (Map.Entry<String, String> e : h.entrySet()) if (e.getKey() != null && e.getKey().equalsIgnoreCase(name)) return e.getValue();
        return null;
    }

    private static void pushHdrRemove(Map<String, String> h, String name) {
        java.util.Iterator<Map.Entry<String, String>> it = h.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, String> e = it.next();
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(name)) it.remove();
        }
    }

    private static void pushHdrAddUnique(List<Map<String, String>> sets, Map<String, String> h) {
        for (Map<String, String> s : sets) if (s.equals(h)) return;
        sets.add(h);
    }

    private boolean isAllowedNewWindowUrl(String url, boolean hasGesture) {
        if (TextUtils.isEmpty(url)) return false;
        Uri uri;
        try {
            uri = Uri.parse(url);
        } catch (Exception e) {
            return false;
        }
        String scheme = uri.getScheme();
        if (!"http".equals(scheme) && !"https".equals(scheme) && !"blob".equals(scheme)) return false;
        String targetHost = uri.getHost();
        String currentHost = null;
        try {
            String cur = mBinding.web.getUrl();
            if (!TextUtils.isEmpty(cur)) currentHost = Uri.parse(cur).getHost();
        } catch (Exception ignored) {
        }
        if (TextUtils.isEmpty(currentHost)) {
            try {
                if (!TextUtils.isEmpty(mAnchorUrl)) currentHost = Uri.parse(mAnchorUrl).getHost();
            } catch (Exception ignored) {
            }
        }
        // /pop 弹窗路径一律拦(与 v107 同)。
        if (isPopunderPath(uri.getPath())) return false;
        // 2026-11-30 批3-1：名单域名的新窗口一律不开（同站除外；有无手势、跳转页、站方中转都一样）。无手势外站弹窗原本就不开（跳转页 v74、站方中转 v92 两条既有判定不变）；无手势同站新窗口不改——壳子自己的推送点集/补点是程序点击、不带手势。
        boolean b3SameSite = !TextUtils.isEmpty(targetHost) && !TextUtils.isEmpty(currentHost) && sameSite(targetHost, currentHost);
        if (!b3SameSite && !TextUtils.isEmpty(targetHost) && isAd(targetHost)) return false;
        // v61:当前页是跳转页 + 带手势 + 目标非广告 → 放行(发布页人工点按到真实站)。
        if (hasGesture && !TextUtils.isEmpty(mJumpHost) && jumpPageVerified(currentHost)
                && !TextUtils.isEmpty(currentHost) && mJumpHost.equalsIgnoreCase(currentHost)
                && (TextUtils.isEmpty(targetHost) || !isAd(targetHost))) {
            // v76：记下这次跳转（起跳 host），真实站落地时清 mJumpHost。
            mJumpUsed = true;
            mJumpOriginHost = currentHost;
            return true;
        }
        // v74:当前页是跳转页 + 无手势 + 目标非广告 → 放行(与 shouldOverrideUrlLoading 同口径；
        // 跳转页 window.open 到最新真实域名时，setTimeout 丢了手势也要放行)。
        if (!hasGesture && !TextUtils.isEmpty(mJumpHost)
                && !TextUtils.isEmpty(currentHost) && mJumpHost.equalsIgnoreCase(currentHost)
                && (TextUtils.isEmpty(targetHost) || !isAd(targetHost))) {
            // v76：记下这次跳转（起跳 host），真实站落地时清 mJumpHost。
            mJumpUsed = true;
            mJumpOriginHost = currentHost;
            return true;
        }
        // 同站放行。
        if (!TextUtils.isEmpty(targetHost) && !TextUtils.isEmpty(currentHost) && sameSite(targetHost, currentHost)) {
            return true;
        }
        // v92:无手势的中转跳转(目标地址里带当前页地址)放行,并记跳转链供 302 跟进。
        if (!hasGesture && isJumpServiceUrl(url, currentHost)) {
            mJumpAnchorHost = currentHost;
            mJumpRelayHost = targetHost;
            mJumpChainUntil = SystemClock.uptimeMillis() + 10000;
            // v76：记下这次跳转（起跳 host），真实站落地时清 mJumpHost。
            mJumpUsed = true;
            mJumpOriginHost = currentHost;
            return true;
        }
        return false;
    }

    /** 2026-12-03 hsck：随机域名广告加载器脚本地址形态 https://<9-10 位小写字母数字>.com/<时间>.<id>.<数字>.<后缀>?rid=<同一时间>。 */
    private static final Pattern DGA_AD_LOADER = Pattern.compile("^https?://[a-z0-9]{8,12}\\.com/(\\d{12,14})\\.[A-Za-z0-9]{16,32}\\.\\d{1,6}\\.[a-z]{2,5}\\?rid=\\1$", Pattern.CASE_INSENSITIVE);
    /** 2026-12-03 hsck：同一广告网络的点击链接 /a?akey=…&wkey=…&aid=…&wid=…（域名同样随机轮换），按路径+四个参数同时出现认，不看域名。 */
    private static boolean isAdClickUrl(String url) {
        if (TextUtils.isEmpty(url)) return false;
        try {
            Uri uri = Uri.parse(url);
            if (!"/a".equals(uri.getPath())) return false;
            return uri.getQueryParameter("akey") != null && uri.getQueryParameter("wkey") != null && uri.getQueryParameter("aid") != null && uri.getQueryParameter("wid") != null;
        } catch (Exception e) {
            return false;
        }
    }
    // 骚火（v7 net）：广告加载器域名按日轮换 cdnjs.<数字>.xyz（如 cdnjs.086123.xyz），名单列不进；按形态认。
    private static final Pattern CDNJS_ROTATING_AD = Pattern.compile("^cdnjs\\.\\d+\\.xyz$", Pattern.CASE_INSENSITIVE);

    private boolean isAd(String host) {
        if (AdDomains.isAdDomain(host)) return true;
        if (!TextUtils.isEmpty(host) && CDNJS_ROTATING_AD.matcher(host).matches()) return true;
        for (String ad : RuleConfig.get().getAds()) if (Util.containOrMatch(host, ad)) return true;
        return false;
    }

    /** 批 A R1（2026-12-01）：网络层拦截专用——与 isAd 同口径，只多一条「页面自身」豁免：内置名单命中项与当前主文档的
     * 命中项同站（或本次就是主文档请求且不在放行跳转链中）时，名单这一条不算广告；cdnjs 轮换广告与配置 ads 照旧拦。
     * 导航类判定（主框跳转、新窗口、还原点击）仍用 isAd，不受影响。 */
    private boolean isAdForPage(String host, boolean mainFrame) {
        String hit = AdDomains.adHit(host);
        if (hit != null) {
            boolean jumpChain = mJumpAnchorHost != null && SystemClock.uptimeMillis() < mJumpChainUntil;
            boolean self = AdDomains.samePageHit(hit, mAdPageHit) || (mainFrame && !jumpChain);
            if (!self) return true;
        }
        if (!TextUtils.isEmpty(host) && CDNJS_ROTATING_AD.matcher(host).matches()) return true;
        for (String ad : RuleConfig.get().getAds()) if (Util.containOrMatch(host, ad)) return true;
        return false;
    }

    /** 推送 m3u8 页修法（2026-12-01，Liu 2026-11-30 批）：集地址本身就是直链流（吃瓜类多视频页推送时各集 pageUrl
     * 记的就是 m3u8/mp4）——与 HttpEpisodeResolver.validStream 同款判据。是直链就不让后台浏览器 loadUrl 它
     *（会把清单文本显示在浏览器里），直接交回播放器；真播放页照旧导航解流。 */
    static boolean isDirectPageStream(String pageUrl) {
        return BrowserMeta.isDirectStream(pageUrl) && Sniffer.isVideoFormat(pageUrl);
    }

    private boolean isMediaUrl(String path) {
        if (TextUtils.isEmpty(path)) return false;
        String p = path.toLowerCase(Locale.US);
        // push v53：KVS get_file 路径以 .mp4/ 结尾，去掉末尾一个斜杠再认后缀。
        if (p.length() > 1 && p.endsWith("/")) p = p.substring(0, p.length() - 1);
        return p.endsWith(".m3u8") || p.endsWith(".mp4") || p.endsWith(".ts") || p.endsWith(".m4s") || p.endsWith(".mpd") || p.endsWith(".flv") || p.endsWith(".mov") || p.endsWith(".webm");
    }

    /** 规则脚本口径与嗅探一致：Sniffer 按网址匹配的脚本 + 本站 click 脚本置首。 */
    private List<String> getScript(String url) {
        List<String> script = new ArrayList<>(Sniffer.getScript(Uri.parse(url)));
        if (TextUtils.isEmpty(mClick) || script.contains(mClick)) return script;
        script.add(0, mClick);
        return script;
    }

    private void evaluate(List<String> script, int index) {
        // 审计 P1-3：规则脚本链靠 evaluateJavascript 回调递归推进，退出后回调仍可能到达；
        // 销毁后不再对已 destroy 的 WebView 发下一段脚本。
        if (index >= script.size() || isFinishing() || isDestroyed() || mBinding == null || mBinding.web == null) return;
        String js = script.get(index);
        if (TextUtils.isEmpty(js)) evaluate(script, index + 1);
        else mBinding.web.evaluateJavascript(js, value -> evaluate(script, index + 1));
    }

    private void loadPage(String url, Map<String, String> header) {
        if (!UrlUtil.isWebUrl(url)) {
            Notify.show(R.string.web_load_fail);
            return;
        }
        Map<String, String> extra = new HashMap<>();
        if (header != null) {
            for (Map.Entry<String, String> entry : header.entrySet()) {
                if (HttpHeaders.USER_AGENT.equalsIgnoreCase(entry.getKey())) mBinding.web.getSettings().setUserAgentString(entry.getValue());
                else if (HttpHeaders.COOKIE.equalsIgnoreCase(entry.getKey())) CookieManager.getInstance().setCookie(url, entry.getValue());
                else extra.put(entry.getKey(), entry.getValue());
            }
        }
        mBinding.web.loadUrl(url, extra);
    }

    /** 浏览器式切集：不走壳子解析，直接让浏览器跳到该集的播放页；跳不过去才报错。 */
    private void playEpisode(int position) {
        if (position < 0 || position >= mIds.size() || mIds.isEmpty()) return;
        if (position == mPosition && mBinding.web.getUrl() != null) return;
        String page = episodePageUrl(position);
        if (page != null) {
            mPosition = position;
            loadPage(page, null);
            updateNav();
        } else {
            Notify.show(R.string.web_load_fail);
        }
    }

    /** 该集的网页（播放页）：先用网页当前实际地址（进页后可能重定向到带集号的播放页），再退回初始锚点；两处都没有这段时返回 null。 */
    private String episodePageUrl(int position) {
        if (position < 0 || position >= mNames.size()) return null;
        // 集 id 本身就是播放页路径时（如 CAT 站 /player/xxx.html、P站 /view_video.php），直接用它——
        // 集号/线路都在 id 里，改段会改错（耐看点播是 {vod}-{线路}-{集}，改第一段会改成别的线路）。
        if (position < mIds.size()) {
            String page = resolveEpisodePage(mIds.get(position));
            if (page != null) return page;
        }
        int ep = episodeNumber(position);
        if (ep <= 0) return null;
        String page = rewriteEpisodeSegment(mBinding.web.getUrl(), ep);
        if (page != null) return page;
        return rewriteEpisodeSegment(mAnchorUrl, ep);
    }

    /** 集 id 解析成播放页：绝对 http(s) 地址直接用；/ 开头的页面路径按当前页/锚点域名拼；其余（令牌、直链流）返回 null 走改段。 */
    private String resolveEpisodePage(String id) {
        if (TextUtils.isEmpty(id)) return null;
        if (id.startsWith("http://") || id.startsWith("https://")) {
            return UrlUtil.isWebUrl(id) && isPagePath(id) ? id : null;
        }
        if (id.startsWith("/") && isPagePath(id)) {
            String base = mBinding.web.getUrl();
            if (TextUtils.isEmpty(base)) base = mAnchorUrl;
            if (TextUtils.isEmpty(base)) return null;
            String url = UrlUtil.resolve(base, id);
            return url != null && UrlUtil.isWebUrl(url) ? url : null;
        }
        return null;
    }

    private boolean isPagePath(String url) {
        String path = url.split("[?#]", 2)[0].toLowerCase(Locale.US);
        return path.endsWith(".html") || path.endsWith(".htm") || path.endsWith(".php");
    }

    /** 把地址里的 -{线路}-{集}.html 段换成目标集号（第二段才是集号，第一段是线路）；没有这段时返回 null。 */
    private String rewriteEpisodeSegment(String base, int ep) {
        if (TextUtils.isEmpty(base)) return null;
        Matcher m = Pattern.compile("-(\\d+)-(\\d+)\\.html").matcher(base);
        int start = -1, end = -1;
        while (m.find()) {
            start = m.start(2);
            end = m.end(2);
        }
        if (start < 0) return null;
        String url = base.substring(0, start) + ep + base.substring(end);
        return UrlUtil.isWebUrl(url) ? url : null;
    }

    /** 集号：先从集名里取数字（第05集→5），没有取列表位置+1。 */
    private int episodeNumber(int position) {
        if (position >= 0 && position < mNames.size()) {
            String name = mNames.get(position);
            if (name != null) {
                Matcher m = Pattern.compile("第(\\d+)集").matcher(name);
                if (m.find()) {
                    try {
                        int n = Integer.parseInt(m.group(1));
                        if (n > 0) return n;
                    } catch (Exception ignored) {
                    }
                }
                m = Pattern.compile("(\\d+)").matcher(name);
                int last = -1;
                while (m.find()) {
                    try {
                        last = Integer.parseInt(m.group(1));
                    } catch (Exception ignored) {
                    }
                }
                if (last > 0) return last;
            }
        }
        return position + 1;
    }

    private void showEpisodes() {
        if (mNames.size() < 2) return;
        ArrayList<Episode> episodes = new ArrayList<>();
        for (int i = 0; i < mNames.size(); i++) {
            Episode episode = Episode.create(mNames.get(i), mIds.get(i));
            episode.setSelected(i == mPosition);
            episodes.add(episode);
        }
        EpisodeGridDialog.create().episodes(episodes).show(this);
    }

    @Override
    public void onItemClick(Episode episode) {
        if (episode == null) return;
        int index = mIds.indexOf(episode.getUrl());
        if (index >= 0) playEpisode(index);
    }

    /** 线路选择：只有多线路才亮；切线路后按同集位换该线路的集列表，重新跑一遍本集的播放请求。 */
    private void showFlags() {
        if (mWebFlags.size() < 2) return;
        CharSequence[] items = new CharSequence[mWebFlags.size()];
        int checked = 0;
        for (int i = 0; i < mWebFlags.size(); i++) {
            items[i] = mWebFlags.get(i).flag;
            if (mWebFlags.get(i).flag.equals(mFlag)) checked = i;
        }
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setSingleChoiceItems(items, checked, (d, which) -> {
                    d.dismiss();
                    switchFlag(which);
                })
                .create();
        dialog.setOnDismissListener(d -> showBars());
        dialog.show();
    }

    private void switchFlag(int index) {
        if (index < 0 || index >= mWebFlags.size()) return;
        WebFlag target = mWebFlags.get(index);
        if (target.flag.equals(mFlag)) return;
        mFlag = target.flag;
        mNames = target.names;
        mIds = target.ids;
        int targetPosition = Math.clamp(mPosition, 0, Math.max(0, mNames.size() - 1));
        mPosition = -1;
        updateNav();
        playEpisode(targetPosition);
    }

    private void updateNav() {
        String episode = mPosition >= 0 && mPosition < mNames.size() ? mNames.get(mPosition) : "";
        mBinding.title.setText(episode.isEmpty() ? mTitle : mTitle + " - " + episode);
        mBinding.flag.setText(mFlag);
        mBinding.flag.setVisibility(mWebFlags.size() > 1 ? View.VISIBLE : View.GONE);
        boolean multi = mIds.size() > 1;
        mBinding.episodes.setVisibility(multi ? View.VISIBLE : View.GONE);
    }

    // ===== push v1：MacCMS 浏览器转原生播放（嗅探 + 多线探针）=====
    // 只认 MacCMS 播放页（vodplay/{vid}-{sid}-{ep}.html）；非 MacCMS 站不亮按钮、不转播。

    /** push v1：当前页是否 MacCMS 播放页（-剧号-线路-集数.html），只有这种页才转播放。 */
    private boolean isMacCmsPlayPage(String url) {
        if (url == null) return false;
        int q = url.indexOf('?');
        int h = url.indexOf('#');
        int cut = q >= 0 && h >= 0 ? Math.min(q, h) : Math.max(q, h);
        String path = cut >= 0 ? url.substring(0, cut) : url;
        if (!path.endsWith(".html")) return false;
        int slash = path.lastIndexOf('/');
        String last = slash >= 0 ? path.substring(slash + 1) : path;
        String core = last.substring(0, last.length() - 5);
        String[] parts = core.split("-");
        if (parts.length != 3) return false;
        // kankanya 修：vid 可字母数字（如 Pamhhk），sid/ep 仍纯数字。
        if (!parts[0].matches("[A-Za-z0-9]+")) return false;
        for (int i = 1; i < 3; i++) if (parts[i].isEmpty() || !TextUtils.isDigitsOnly(parts[i])) return false;
        return true;
    }

    /** push v1：多线探针——探当前播放页全部线路与选集表，存 mPushProbeLines；够格才亮播放按钮。后台线程进来时先 post 到主线程（evaluateJavascript 必须在主线程调）。
     * push v20：先跑 PROBE_PRELOAD_JS——tab+按钮式线路（gaze）有未加载面板（data-loaded=false）时逐个点开 tab
     * 让站方自己填集，轮询等面板出选集按钮（300ms 一轮、最多 20 轮=6 秒），再跑 PROBE_JS 收表；
     * 预加载已点回原来选中的 tab。MacCMS 式（面板已在 DOM 里）与枫叶（面板无 data-loaded）不触发、不多余点击。 */

    // 七修修订（Liu 静态核对）：页身份带回修订五修实现——同片切集（query/hash 变、MacCMS nid 变、
    // /vod/play 集记录变）身份不变；换片/换 hash 路由身份变。fragment query（#/play?vid=）与纯
    // /#/play/{id} 路由都进身份，旧七修第三种实现检不出纯 hash 路由换片，此处补回。
    private static final Pattern PUSH_ID_VODPLAY = Pattern.compile("/vod/play/(\\d+)(?:/|$)");
    private static final Pattern PUSH_ID_MACCMS = Pattern.compile("([A-Za-z0-9]+)-(\\d+)-(\\d+)\\.html(?:$|/|[?#])");
    // O-32-5/O-33-3：数字后须终结符，/detail/123abc、/detail/123-456 不提数字前缀；
    // 终结符含 .shtml/.php/.htm、123.4、123.html/（旧式可提），videoDetail 形一并认（O-33-4）。
    private static final Pattern PUSH_ID_DETAIL = Pattern.compile("(?i)/(?:(?:voddetails?|details?|vod/details?|videodetails?|video-details?|video_details?)(?:/id)?(?:/|\\.|-|_)|vod/id/)(\\d+)(?=$|/|\\.(?:html?|shtml|php)(?:$|/|[?#])|\\.\\d+(?:$|/|[?#])|[?#])");
    private static final Pattern PUSH_ID_PLAY = Pattern.compile("/(?:play|vodplay)/(\\d+)(?:/\\d+)+/?$");

    private static String pushPageIdentity(String url) {
        if (url == null || url.isEmpty()) return "";
        try {
            Uri u = Uri.parse(url);
            String host = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.US);
            String path = u.getPath() == null ? "" : u.getPath();
            // hash 路由的剧 id 在 fragment 路径里（/#/play/{id}/{集}）：先对 fragment 路径跑同一套形状，
            // 否则纯 hash 换片检不出、同片切集又误判换片。
            String frag0 = u.getFragment() == null ? "" : u.getFragment();
            if (frag0.startsWith("/")) {
                String fp = frag0.split("\\?", 2)[0];
                Matcher fm = PUSH_ID_VODPLAY.matcher(fp);
                if (fm.find()) return host + "/vodplay/" + fm.group(1);
                fm = PUSH_ID_MACCMS.matcher(fp);
                if (fm.find()) return host + "/maccms/" + fm.group(1);
                fm = PUSH_ID_DETAIL.matcher(fp);
                if (fm.find()) return host + "/detail/" + fm.group(1);
                fm = PUSH_ID_PLAY.matcher(fp);
                if (fm.find()) return host + "/playid/" + fm.group(1);
            }
            Matcher m = PUSH_ID_VODPLAY.matcher(path);
            if (m.find()) return host + "/vodplay/" + m.group(1);
            m = PUSH_ID_MACCMS.matcher(path);
            if (m.find()) return host + "/maccms/" + m.group(1);
            m = PUSH_ID_DETAIL.matcher(path);
            if (m.find()) return host + "/detail/" + m.group(1);
            // 通用 /play/{剧id}/{集…}、/vodplay/{剧id}/{集…}：首段数字是剧 id，后段是线/集，切集身份不变。
            m = PUSH_ID_PLAY.matcher(path);
            if (m.find()) return host + "/playid/" + m.group(1);
            // 视频 id 在 query/hash-query 里的站（viewkey/vid/id/v 型）：id 变=换片，其余 query（追踪/画质）不算。
            // id 若是集记录，切集会误判换片清表藏钮——补跑探针 0.5 秒起恢复，宁可闪一下不推旧表。
            String vk = pushParam(u, "viewkey");
            if (vk == null || vk.isEmpty()) vk = pushParam(u, "vid");
            if (vk == null || vk.isEmpty()) vk = pushParam(u, "videoId");
            if (vk == null || vk.isEmpty()) vk = pushParam(u, "vodId");
            if (vk == null || vk.isEmpty()) vk = pushParam(u, "movieId");
            if (vk == null || vk.isEmpty()) vk = pushParam(u, "id");
            if (vk == null || vk.isEmpty()) vk = pushParam(u, "v");
            if (vk != null && !vk.isEmpty()) {
                String fr = u.getFragment() == null ? "" : u.getFragment();
                if (fr.startsWith("/")) {
                    int q = fr.indexOf('?');
                    if (q >= 0) fr = fr.substring(0, q);
                    return host + path + "#" + fr + "?vid=" + vk;
                }
                return host + path + "?vid=" + vk;
            }
            String frag = u.getFragment() == null ? "" : u.getFragment();
            if (frag.startsWith("/")) {
                int q = frag.indexOf('?');
                if (q >= 0) frag = frag.substring(0, q);
                return host + path + "#" + frag;
            }
            return host + path;
        } catch (Throwable e) {
            return url;
        }
    }

    private static String pushParam(Uri u, String key) {
        String v = u.getQueryParameter(key);
        if (v != null) return v;
        String frag = u.getFragment();
        if (frag == null) return null;
        int q = frag.indexOf('?');
        if (q < 0) return null;
        for (String pair : frag.substring(q + 1).split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(key)) return pair.substring(eq + 1);
        }
        return null;
    }

    // 同身份 URL 变是否真切集——路径变，或 query/hash-query 里集参数变。无关 query（追踪/时间戳/画质）
    // replaceState 不算：什么都不清、地址也不跟（跟了嗅流页锚对不上、清了主片流按钮成死钮）。
    private static boolean pushEpisodeChanged(String oldUrl, String newUrl) {
        try {
            Uri o = Uri.parse(oldUrl), n = Uri.parse(newUrl);
            String op = o.getPath() == null ? "" : o.getPath();
            String np = n.getPath() == null ? "" : n.getPath();
            if (!op.equals(np)) return true;
            String of = o.getFragment() == null ? "" : o.getFragment();
            String nf = n.getFragment() == null ? "" : n.getFragment();
            String ofp = of.startsWith("/") ? of.split("\\?", 2)[0] : "";
            String nfp = nf.startsWith("/") ? nf.split("\\?", 2)[0] : "";
            if (!ofp.equals(nfp)) return true;
            String[] keys = {"episode", "ep", "num", "nid", "sid", "id"};
            for (String k : keys) {
                String ov = pushParam(o, k), nv = pushParam(n, k);
                if (ov == null ? nv != null : !ov.equals(nv)) return true;
            }
            return false;
        } catch (Throwable e) {
            return true;
        }
    }

    /** 七修：SPA 换片/切集清推送状态。换片清表+旧嗅流+旧主片+meta；同片切集只清旧集流、留表。
     * 清完延时重探（路由刚变 DOM 可能还是旧片，立即探会把旧表绑新地址）。 */
    /** 十修：片 key——同一部片的详情/播放页归一（host+剧 id），认不出剧 id 时用页身份。 */
    private static String pushFilmKey(String url) {
        String id = pushFilmId(url);
        if (!id.isEmpty()) {
            String host = "";
            try { host = Uri.parse(url).getHost() == null ? "" : Uri.parse(url).getHost().toLowerCase(Locale.US); } catch (Throwable ignored) {}
            // hash 路由的 host 在主地址里，上面已取到。
            return host + "/film/" + id;
        }
        return pushPageIdentity(url);
    }
    /** 可识别剧 id（vod/play、MacCMS .html、detail、通用 play/{id}/集、query vid/id）；认不出返回空。 */
    private static String pushFilmId(String url) {
        if (url == null || url.isEmpty()) return "";
        try {
            Uri u = Uri.parse(url);
            String path = u.getPath() == null ? "" : u.getPath();
            String frag = u.getFragment() == null ? "" : u.getFragment();
            String[] scopes = frag.startsWith("/") ? new String[]{frag.split("\\?", 2)[0], path} : new String[]{path};
            Pattern[] pats = {PUSH_ID_VODPLAY, PUSH_ID_MACCMS, PUSH_ID_DETAIL, PUSH_ID_PLAY};
            for (String sc : scopes) for (Pattern p : pats) { Matcher m = p.matcher(sc); if (m.find()) return m.group(1); }
            String vk = pushParam(u, "vid");
            if (vk == null || vk.isEmpty()) vk = pushParam(u, "videoId");
            if (vk == null || vk.isEmpty()) vk = pushParam(u, "vodId");
            if (vk == null || vk.isEmpty()) vk = pushParam(u, "movieId");
            if (vk == null || vk.isEmpty()) vk = pushParam(u, "id");
            if (vk != null && vk.matches("\\d+")) return vk;
        } catch (Throwable ignored) {}
        return "";
    }
    /** 流的归一 key（host+路径+非挥发 query）：旧片流换 auth_key/令牌重请求仍认得出；
     * 通用清单名（index/master/playlist 等）且路径浅、无区分 query 时返回空，不靠 key 误拦新片。 */
    private static String pushStreamKey(String url) {
        try {
            Uri u = Uri.parse(url);
            String host = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.US);
            String path = u.getPath() == null ? "" : u.getPath();
            String[] segs = path.split("/");
            String last = segs.length > 0 ? segs[segs.length - 1] : "";
            String stem = last.replaceAll("(?i)\\.(m3u8|mp4)$", "");
            boolean generic = stem.matches("(?i)(index|master|playlist|main|video|stream|live|play|manifest|chunklist.*|media.*)");
            StringBuilder q = new StringBuilder();
            if (u.getQuery() != null) {
                java.util.List<String> keep = new java.util.ArrayList<>();
                for (String pair : u.getQuery().split("&")) {
                    String k = pair.split("=", 2)[0].toLowerCase(Locale.US);
                    if (k.matches(".*(auth|token|sign|expires|timestamp|session).*") || k.matches("(t|ts|key|exp|time|_t|sid2)")) continue;
                    keep.add(pair);
                }
                java.util.Collections.sort(keep);
                for (String p : keep) q.append('&').append(p);
            }
            int depth = 0;
            for (String sg : segs) if (!sg.isEmpty()) depth++;
            if (generic && depth < 3 && q.length() == 0) return "";
            if (stem.length() < 4 && depth < 3 && q.length() == 0) return "";
            return host + path + (q.length() > 0 ? "?" + q.substring(1) : "");
        } catch (Throwable ignored) { return ""; }
    }
    /** 记下本片见过的一条流（嗅流/探针主片/iframe），换片后作旧流黑名单；有界累积。 */
    private void notePushStreamSeen(String url) {
        if (url == null || url.isEmpty() || mPushPageUrl == null || mPushPageUrl.isEmpty()) return;
        synchronized (mPushStreamsByFilm) {
            String key = pushFilmKey(mPushPageUrl);
            java.util.Set<String> set = mPushStreamsByFilm.get(key);
            if (set == null) { set = new java.util.LinkedHashSet<>(); mPushStreamsByFilm.put(key, set); }
            if (set.size() < 300) set.add(url);
            while (mPushStreamsByFilm.size() > 24) {
                java.util.Iterator<String> it = mPushStreamsByFilm.keySet().iterator();
                String eldest = it.next();
                if (eldest.equals(key)) break;
                it.remove();
            }
        }
    }
    /** 嗅流请求 Referer 是可识别的另一部片时为旧播放器迟到请求。iframe 播放器 Referer
     * 认不出剧 id，不介入（MacCMS/奇优 iframe 流照常嗅）。 */

    /** 十一修：嗅流请求 Referer 原文（无则空）。 */
    private String pushSniffReferer(WebResourceRequest request) {
        try {
            Map<String, String> h = request.getRequestHeaders();
            if (h == null) return "";
            for (Map.Entry<String, String> e : h.entrySet())
                if (e.getKey() != null && e.getKey().equalsIgnoreCase("Referer") && e.getValue() != null) return e.getValue();
        } catch (Throwable ignored) {}
        return "";
    }

    /** 十一修：认领暂存嗅流——当前页身份已追上暂存流的 Referer 身份、未过期、非广告、
     * 非旧片流时，把它锚到当前页（与正常嗅流同口径记账）。身份不符不认领、不清暂存
     * （用户可能正导航向该片），过期才清。 */
    private void adoptPendingPushSniff() {
        String url = mPushPendingSniff;
        if (url == null || url.isEmpty()) return;
        if (System.currentTimeMillis() - mPushPendingSniffAt >= 1800000) { mPushPendingSniff = ""; return; }
        if (mPushPageUrl == null || mPushPageUrl.isEmpty()) return;
        if (!pushPageIdentity(mPushPendingSniffPage).equals(pushPageIdentity(mPushPageUrl))) return;
        if (pushEpisodeChanged(mPushPendingSniffPage, mPushPageUrl)) return;
        if (mPushAdSrcs.contains(url) || isPrevPushStream(url)) { mPushPendingSniff = ""; return; }
        mPushPendingSniff = "";
        notePushStreamSeen(url);
        mPushLastSniff = url;
        mPushSniffAt = mPushPendingSniffAt;
        mPushSniffPageUrl = mPushPageUrl;
        if (mPushPendingSniffHeaders != null) mPushSniffedHeaders = mPushPendingSniffHeaders;
        if (url.toLowerCase(Locale.US).contains(".m3u8")) notePushManifest(url);
        DebugLogStore.add(LogCategory.PLAY, "WebPlay", "push 十一修认领暂存嗅流 页=" + mPushPageUrl, false);
        updatePushButton();
    }

    /** 十一修：点推无流时是否值得等——片头广告在播/主播放器在场/表可用，说明正片流
     * 只是还没发请求（广告播完或播放器起播后才取流），等它出现比直接报无地址强；
     * 无任何信号则不等待、照旧报错。等待有界 12 次×1.5 秒，页身份变即弃。 */

    // 十二修：点推无流主动触发——十一修被动等待实机无效（广告未结束正片不发请求，等待再久也等不到）。
    // 只在原本会报「未检测到地址」的失败路径运行，正常站取流路径不动。动作全为通用结构：
    // ①点多语言跳过广告按钮；②广告视频 seek 到尾促其结束；③点播放覆盖层/主视频起播；
    // ④点当前集按钮（aria-current/选中态）让站方自己发正片取流请求。不认站名。
    private static final String PUSH_TRIGGER_JS = "(function(){function vis(e){try{var r=e.getBoundingClientRect();if(r.width<8||r.height<8)return false;var n=e;while(n&&n.nodeType===1){var cs=getComputedStyle(n);if(cs.display==='none'||cs.visibility==='hidden'||cs.opacity==='0'||parseFloat(cs.opacity||'1')===0)return false;if(cs.clipPath&&/inset\\(\\s*(100%|5[0-9]%)/.test(cs.clipPath))return false;n=n.parentElement;}return getComputedStyle(e).pointerEvents!=='none';}catch(x){return false;}}\nfunction camel(s){return String(s||'').replace(/([a-z0-9])([A-Z])/g,'$1 $2').replace(/([A-Z]+)([A-Z][a-z])/g,'$1 $2');}\nfunction nm(e){try{var o=(e.tagName||'')+' '+(e.id||'')+' '+(typeof e.className==='string'?e.className:'');if(e.getAttribute){o+=' '+(e.getAttribute('role')||'')+' '+(e.getAttribute('aria-label')||'')+' '+(e.getAttribute('title')||'');}if(e.attributes){for(var i=0;i<e.attributes.length;i++){var a=e.attributes[i];if(a.name.indexOf('data-')===0)o+=' '+a.name+' '+a.value;}}return camel(o);}catch(x){return '';}}\nvar CTX_HARD=/(^|[\\s_-])(nav|navbar|navigation|footer|pagination|pager|comment|comments|sidebar|menu|ad|ads|advert|advertising|advertisement|adsbygoogle|banner|pop[\\s_-]?up|modal|dialog|promo|promotion|sponsor|sponsored|recommend|recommended|related|hot|rank|ranking|guess|share|download|login|register|vip|pay|payment|charge|qrcode|notice|announcement|age[\\s_-]?gate|agegate|age[\\s_-]?verif[a-z]*|verif[a-z]*[\\s_-]?age|captcha|consent|subscribe)([\\s_-]|$)|广告|推广|弹窗|推荐|热门|排行|下载|分享|登录|注册|充值|二维码|公告|赞助|年龄验证|成年|未成年/i;\nvar CTX_SOFT=/(^|[\\s_-])(header|toolbar|tab|tabs|episode|episodes|playlist|list)([\\s_-]|$)|选集|剧集列表/i;\nvar CTX_CUR_HARD=/(^|[\\s_-])(nav|navbar|navigation|header|footer|pagination|pager|comment|comments|sidebar|menu|ad|ads|advert|advertising|advertisement|adsbygoogle|banner|pop[\\s_-]?up|modal|dialog|promo|promotion|sponsor|sponsored|recommend|recommended|related|share|download|login|register|vip|pay|payment|charge|qrcode|notice|announcement|age[\\s_-]?gate|agegate|age[\\s_-]?verif[a-z]*|verif[a-z]*[\\s_-]?age|captcha|consent|subscribe)([\\s_-]|$)|广告|推广|弹窗|推荐|热门|排行|下载|分享|登录|注册|充值|二维码|公告|赞助|年龄验证|成年|未成年/i;\nvar CTX_SKIP=/(^|[\\s_-])(nav|navbar|navigation|footer|pagination|pager|comment|comments|sidebar|menu|recommend|recommended|related|share|download|login|register|vip|pay|payment|charge|qrcode|modal|dialog|pop[\\s_-]?up|promo|promotion|banner|sponsor|sponsored|age[\\s_-]?gate|agegate|age[\\s_-]?verif[a-z]*|verif[a-z]*[\\s_-]?age|captcha|consent|notice|announcement)([\\s_-]|$)|推荐|热门|排行|下载|分享|登录|注册|充值|二维码|弹窗|赞助|公告|年龄验证|成年|未成年/i;\nfunction softExempt(n){try{if(/(^|[\\s_-])player([\\s_-]|$)/i.test(nm(n)))return true;var vs=n.querySelectorAll?n.querySelectorAll('video,iframe'):[];for(var i=0;i<vs.length;i++){var r=vs[i].getBoundingClientRect();if(r.width>=160&&r.height>=90)return true;}return false;}catch(x){return false;}}\nfunction badCtx(e,mode){var doc=e.ownerDocument||document;try{var root=((doc.body?nm(doc.body):'')+' '+(doc.documentElement?nm(doc.documentElement):''));if(/(modal|popup|dialog)[\\s_-]*open|open[\\s_-]*(modal|popup|dialog)/i.test(root))return true;}catch(x){}var n=e;while(n&&n.nodeType===1&&n!==doc.body&&n!==doc.documentElement){var name=nm(n);if(mode==='skip'){if(CTX_SKIP.test(name))return true;}else if(mode==='cur'){if(CTX_CUR_HARD.test(name))return true;}else{if(CTX_HARD.test(name))return true;if(CTX_SOFT.test(name)&&!softExempt(n))return true;}try{if(n.getAttribute&&n.getAttribute('aria-modal')==='true')return true;var role=n.getAttribute?n.getAttribute('role'):null;if(role){role=role.toLowerCase();if(mode==='skip'){if(role==='navigation'||role==='complementary'||role==='dialog'||role==='alertdialog'||role==='banner')return true;}else if(role==='dialog'||role==='alertdialog'||role==='banner'||role==='navigation'||role==='complementary')return true;}}catch(x){}n=n.parentElement;}return false;}\nfunction handlerBad(e){var n=e;while(n&&n.nodeType===1){try{var oc=n.getAttribute?n.getAttribute('onclick'):null;if(oc&&/(location|window\\.open|open\\s*\\(|href\\s*=|ad|广告|download|下载)/i.test(oc))return true;}catch(x){}n=n.parentElement;}return false;}\nfunction formBad(e){var n=e;while(n&&n.nodeType===1){if(n.tagName==='FORM'||n.tagName==='LABEL'||n.tagName==='SUMMARY')return true;n=n.parentElement;}try{if(e.form)return true;var t=(e.getAttribute&&e.getAttribute('type')||'').toLowerCase();if(t==='submit'||t==='reset'||t==='image')return true;if(e.getAttribute&&(e.getAttribute('form')||e.getAttribute('formaction')))return true;}catch(x){}return handlerBad(e);}\nfunction hrefBad(h,allowSame,loc){if(h==null)return false;h=String(h).trim();if(h===''||h==='#')return false;if(/^javascript:\\s*(void\\s*\\(\\s*0\\s*\\)|;?\\s*)$/i.test(h))return false;if(/^javascript:/i.test(h))return true;if(allowSame){try{var a=new URL(h,loc),b=new URL(loc);if(a.origin!==b.origin||a.pathname!==b.pathname||a.search!==b.search)return true;if(a.hash&&a.hash!==b.hash)return true;return false;}catch(x){return true;}}return true;}\nfunction linkBad(e,allowSame){var loc=location.href;try{loc=(e.ownerDocument&&e.ownerDocument.location.href)||loc;}catch(x){}var n=e;while(n&&n.nodeType===1){if(n.tagName==='A'){if(hrefBad(n.getAttribute?n.getAttribute('href'):null,allowSame,loc))return true;try{var tg=n.getAttribute?n.getAttribute('target'):null;if(tg&&tg.toLowerCase()!=='_self')return true;var rel=(n.getAttribute?n.getAttribute('rel'):'')||'';if(/sponsored/i.test(rel))return true;}catch(x){}}if(n!==e&&n.tagName==='BUTTON')return true;n=n.parentElement;}return false;}\nfunction hitOk(e){try{var doc=e.ownerDocument||document;var win=doc.defaultView||window;var r=e.getBoundingClientRect();var pts=[[0.5,0.5],[0.25,0.5],[0.75,0.5],[0.5,0.25],[0.5,0.75]];for(var i=0;i<pts.length;i++){var cx=r.left+r.width*pts[i][0],cy=r.top+r.height*pts[i][1];if(cx<0||cy<0||cx>win.innerWidth||cy>win.innerHeight)continue;var h=doc.elementFromPoint(cx,cy);if(h&&(h===e||e.contains(h)||h.contains(e)))return true;}return false;}catch(x){return false;}}\nfunction claimFresh(){try{return !!window.__museTrigClaimAt&&Date.now()-window.__museTrigClaimAt<6000;}catch(x){return false;}}\nfunction claim(){try{window.__museTrigClaimAt=Date.now();}catch(x){}}\nvar SKIP_RE=/^(跳过广告|跳过|skip ad|skip|ad skip|広告をスキップ|광고 건너뛰기|跳过片头)$/i;\nvar SKIP_STRONG=/^(跳过广告|skip ad|ad skip|広告をスキップ|광고 건너뛰기)$/i;\nvar BAD_NAME=/download|下载|share|分享|comment|评论|like|点赞|favorite|收藏|follow|关注|login|登录|register|注册|vip|购买|充值|advert|banner|popup|close|关闭|qrcode|二维码|report|报错|sort|排序|fullscreen|全屏|setting|设置|volume|音量|speed|倍速|quality|画质|subtitle|字幕|danmaku|弹幕|pause|暂停|next|下一集|prev|上一集|episode|选集|playlist|play-list|play_source|playsource|player-tab|play-tab/i;\nvar BAD_TOK=/(^|[-_\\s])(ad|ads|pay|ep|list|item|tab|more|hot|rec|recommend)([-_\\s]|$)/i;\nfunction badName(name){return BAD_NAME.test(camel(name))||BAD_TOK.test(camel(name));}\nfunction skipCands(doc){var out=[];var els=doc.querySelectorAll('button,a,div,span');for(var i=0;i<els.length;i++){var e=els[i];var t=(e.textContent||'').trim();if(t.length>12||!SKIP_RE.test(t)||!vis(e)||badCtx(e,'skip')||formBad(e)||linkBad(e,false)||!hitOk(e))continue;try{if(e.__museSkipClickedAt&&Date.now()-e.__museSkipClickedAt<30000)continue;}catch(x){}if(!SKIP_STRONG.test(t)){var anc=e.parentElement,near=false;for(var d=0;anc&&d<5;d++,anc=anc.parentElement){if(anc.querySelector&&anc.querySelector('video')){near=true;break;}}if(!near)continue;}var inner=false;for(var k=0;k<e.children.length;k++){if(SKIP_RE.test((e.children[k].textContent||'').trim())){inner=true;break;}}if(inner)continue;var r=e.getBoundingClientRect();out.push({el:e,area:r.width*r.height,strong:SKIP_STRONG.test(t)?0:1});}out.sort(function(a,b){return (a.strong-b.strong)||(a.area-b.area);});return out;}\nvar acted=[];\ntry{\nif(claimFresh())return '';\nvar sk=skipCands(document);\nvar __skAt=window.__museSkipLastAt||0;try{__skAt=Math.max(__skAt,parseInt(sessionStorage.getItem('__museSkipLastAt')||'0',10)||0);}catch(x){}var skipRecent=!!__skAt&&Date.now()-__skAt<15000;\nif(sk.length&&!skipRecent){claim();try{sk[0].el.__museSkipClickedAt=Date.now();window.__museSkipLastAt=Date.now();try{sessionStorage.setItem('__museSkipLastAt',String(window.__museSkipLastAt));}catch(x){}sk[0].el.click();acted.push('skip');}catch(x){}return acted.join(',');}\nvar vs=document.querySelectorAll('video'),main=null,ma=0;\nfor(var j=0;j<vs.length;j++){try{var vr=vs[j].getBoundingClientRect(),ar=vr.width*vr.height;if(ar>ma&&vr.width>=160&&vr.height>=90&&!badCtx(vs[j],'play')){ma=ar;main=vs[j];}}catch(x){}}\nvar adPlaying=false;\nif(main){try{if(main.duration&&isFinite(main.duration)&&main.duration>3&&main.duration<60&&!main.paused){var anc=main.parentElement;for(var a2=0;anc&&a2<3;a2++,anc=anc.parentElement){var at=(anc.textContent||'');if(at.length<240&&/(广告|Sponsored|Advertisement|広告|광고)/.test(at)){adPlaying=true;break;}}if(adPlaying&&!claimFresh()&&window.__museAdSeekSrc!==(main.currentSrc||main.src)){claim();window.__museAdSeekSrc=(main.currentSrc||main.src);main.currentTime=Math.max(0,main.duration-0.3);acted.push('seek');}}}catch(x){}\n/* v16: play() 由 wake 负责，PUSH 不再重复 play 与 FRAME 叠加 */}\nvar now=Date.now();var mainSrc=main&&(main.currentSrc||main.src);\nif(main&&(!mainSrc||adPlaying)&&(!window.__museTrigCur||now-window.__museTrigCur>30000)){\nvar EP=/^(\\d{1,4}|第\\d{1,4}集)$/;\nvar cands=document.querySelectorAll('[aria-current=\"true\"],[aria-selected=\"true\"],.active,.current,.selected,.on');\nfor(var c=0;c<cands.length;c++){var cur=cands[c],ct=(cur.textContent||'').trim();\nif(!EP.test(ct)||!vis(cur)||badCtx(cur,'cur')||formBad(cur)||linkBad(cur,true)||!hitOk(cur)||cur.querySelector('video'))continue;var __tep=window.__museTrigTargetEp||0;if(__tep>0){var __cm=ct.match(/\\d+/);if(!__cm||parseInt(__cm[0],10)!==__tep)continue;}\nvar cname=((cur.id||'')+' '+(typeof cur.className==='string'?cur.className:'')).toLowerCase();if(BAD_NAME.test(cname))continue;\nvar sib=cur.parentElement?cur.parentElement.children:[],epn=0,nums={};\nfor(var s=0;s<sib.length;s++){var __st=(sib[s].textContent||'').trim();if(EP.test(__st)){epn++;var __sm=__st.match(/\\d+/);if(__sm)nums[parseInt(__sm[0],10)]=1;}}\nif(epn<2)continue;\n// v8：裸数字画质/年份不当当前集；长列不再 blanket 放行（借道）——年份形一律不点（>1900 集裸数字 cur 触发放弃，余触发路还在），\n// 画质形须同级长列（>20）且左右集号连续（bn-1/bn+1 都在）才认真集号；父/祖父容器名是年份/画质/分辨率一律不点。\nif(/^\\d+$/.test(ct)){var __bn=parseInt(ct,10);var __pn=nm(cur.parentElement)+' '+(cur.parentElement&&cur.parentElement.parentElement?nm(cur.parentElement.parentElement):'');if(/(^|[\\s_-])(year|quality|resolution)([\\s_-]|$)|年份|画质|分辨率/i.test(__pn))continue;if(__bn>=1900&&__bn<=2099)continue;if((__bn===240||__bn===360||__bn===480||__bn===720||__bn===1080||__bn===1440||__bn===2160||__bn===4320)&&!(epn>20&&nums[__bn-1]&&nums[__bn+1]))continue;}\nclaim();try{cur.click();window.__museTrigCur=now;acted.push('cur');}catch(x){}break;}}\nif(acted.length===0&&main&&main.paused&&(!window.__museTrigOv||now-window.__museTrigOv>30000)){\nvar mr=main.getBoundingClientRect(),ovs=document.querySelectorAll('[class*=play i],[id*=play i],[class*=start i],[id*=start i]');\nfor(var o=0;o<ovs.length;o++){var ov=ovs[o],oc=((typeof ov.className==='string'?ov.className:'')+' '+(ov.id||'')).toLowerCase();\nif(badName(oc)||badCtx(ov,'play')||formBad(ov)||linkBad(ov,false)||!vis(ov)||!hitOk(ov))continue;\ntry{if(ov.querySelector('a[href],button,input,select,textarea,form'))continue;}catch(x){continue;}\nvar otxt=(ov.textContent||'').trim();if(otxt&&!/^(播放|立即播放|play|▶|►)$/i.test(otxt))continue;\nvar or2=ov.getBoundingClientRect();if(or2.width<40||or2.height<40)continue;\nvar cx=or2.left+or2.width/2,cy=or2.top+or2.height/2;\nif(cx<mr.left||cx>mr.right||cy<mr.top||cy>mr.bottom)continue;\nclaim();try{ov.click();window.__museTrigOv=now;acted.push('overlay');}catch(x){}break;}}\n}catch(e){}\nreturn acted.join(',');\n})()";
    // kankanya v2：同源 iframe 播放器点播放触发——播放器在 iframe 内、点播放才 POST api 换流时，
    // 顶层文档无 video、PUSH_TRIGGER 的覆盖层判定够不着 iframe 内部，后台导航集页永远等不到流。
    // 通用结构：下钻同源 iframe（深 2 层），无流时点 start/play/poster 形覆盖层（或 frame 内大面积背景层），
    // 有流只静音起播不点覆盖层（防暂停切换）；每文档 6 秒节流；导航链接/选集 tab/loading 不点。
    private static final String FRAME_TRIGGER_JS = "(function(){function vis(e){try{var r=e.getBoundingClientRect();if(r.width<8||r.height<8)return false;var n=e;while(n&&n.nodeType===1){var cs=getComputedStyle(n);if(cs.display==='none'||cs.visibility==='hidden'||cs.opacity==='0'||parseFloat(cs.opacity||'1')===0)return false;if(cs.clipPath&&/inset\\(\\s*(100%|5[0-9]%)/.test(cs.clipPath))return false;n=n.parentElement;}return getComputedStyle(e).pointerEvents!=='none';}catch(x){return false;}}\nfunction camel(s){return String(s||'').replace(/([a-z0-9])([A-Z])/g,'$1 $2').replace(/([A-Z]+)([A-Z][a-z])/g,'$1 $2');}\nfunction nm(e){try{var o=(e.tagName||'')+' '+(e.id||'')+' '+(typeof e.className==='string'?e.className:'');if(e.getAttribute){o+=' '+(e.getAttribute('role')||'')+' '+(e.getAttribute('aria-label')||'')+' '+(e.getAttribute('title')||'');}if(e.attributes){for(var i=0;i<e.attributes.length;i++){var a=e.attributes[i];if(a.name.indexOf('data-')===0)o+=' '+a.name+' '+a.value;}}return camel(o);}catch(x){return '';}}\nvar CTX_HARD=/(^|[\\s_-])(nav|navbar|navigation|footer|pagination|pager|comment|comments|sidebar|menu|ad|ads|advert|advertising|advertisement|adsbygoogle|banner|pop[\\s_-]?up|modal|dialog|promo|promotion|sponsor|sponsored|recommend|recommended|related|hot|rank|ranking|guess|share|download|login|register|vip|pay|payment|charge|qrcode|notice|announcement|age[\\s_-]?gate|agegate|age[\\s_-]?verif[a-z]*|verif[a-z]*[\\s_-]?age|captcha|consent|subscribe)([\\s_-]|$)|广告|推广|弹窗|推荐|热门|排行|下载|分享|登录|注册|充值|二维码|公告|赞助|年龄验证|成年|未成年/i;\nvar CTX_SOFT=/(^|[\\s_-])(header|toolbar|tab|tabs|episode|episodes|playlist|list)([\\s_-]|$)|选集|剧集列表/i;\nvar CTX_CUR_HARD=/(^|[\\s_-])(nav|navbar|navigation|header|footer|pagination|pager|comment|comments|sidebar|menu|ad|ads|advert|advertising|advertisement|adsbygoogle|banner|pop[\\s_-]?up|modal|dialog|promo|promotion|sponsor|sponsored|recommend|recommended|related|share|download|login|register|vip|pay|payment|charge|qrcode|notice|announcement|age[\\s_-]?gate|agegate|age[\\s_-]?verif[a-z]*|verif[a-z]*[\\s_-]?age|captcha|consent|subscribe)([\\s_-]|$)|广告|推广|弹窗|推荐|热门|排行|下载|分享|登录|注册|充值|二维码|公告|赞助|年龄验证|成年|未成年/i;\nvar CTX_SKIP=/(^|[\\s_-])(nav|navbar|navigation|footer|pagination|pager|comment|comments|sidebar|menu|recommend|recommended|related|share|download|login|register|vip|pay|payment|charge|qrcode|modal|dialog|pop[\\s_-]?up|promo|promotion|banner|sponsor|sponsored|age[\\s_-]?gate|agegate|age[\\s_-]?verif[a-z]*|verif[a-z]*[\\s_-]?age|captcha|consent|notice|announcement)([\\s_-]|$)|推荐|热门|排行|下载|分享|登录|注册|充值|二维码|弹窗|赞助|公告|年龄验证|成年|未成年/i;\nfunction softExempt(n){try{if(/(^|[\\s_-])player([\\s_-]|$)/i.test(nm(n)))return true;var vs=n.querySelectorAll?n.querySelectorAll('video,iframe'):[];for(var i=0;i<vs.length;i++){var r=vs[i].getBoundingClientRect();if(r.width>=160&&r.height>=90)return true;}return false;}catch(x){return false;}}\nfunction badCtx(e,mode){var doc=e.ownerDocument||document;try{var root=((doc.body?nm(doc.body):'')+' '+(doc.documentElement?nm(doc.documentElement):''));if(/(modal|popup|dialog)[\\s_-]*open|open[\\s_-]*(modal|popup|dialog)/i.test(root))return true;}catch(x){}var n=e;while(n&&n.nodeType===1&&n!==doc.body&&n!==doc.documentElement){var name=nm(n);if(mode==='skip'){if(CTX_SKIP.test(name))return true;}else if(mode==='cur'){if(CTX_CUR_HARD.test(name))return true;}else{if(CTX_HARD.test(name))return true;if(CTX_SOFT.test(name)&&!softExempt(n))return true;}try{if(n.getAttribute&&n.getAttribute('aria-modal')==='true')return true;var role=n.getAttribute?n.getAttribute('role'):null;if(role){role=role.toLowerCase();if(mode==='skip'){if(role==='navigation'||role==='complementary'||role==='dialog'||role==='alertdialog'||role==='banner')return true;}else if(role==='dialog'||role==='alertdialog'||role==='banner'||role==='navigation'||role==='complementary')return true;}}catch(x){}n=n.parentElement;}return false;}\nfunction handlerBad(e){var n=e;while(n&&n.nodeType===1){try{var oc=n.getAttribute?n.getAttribute('onclick'):null;if(oc&&/(location|window\\.open|open\\s*\\(|href\\s*=|ad|广告|download|下载)/i.test(oc))return true;}catch(x){}n=n.parentElement;}return false;}\nfunction formBad(e){var n=e;while(n&&n.nodeType===1){if(n.tagName==='FORM'||n.tagName==='LABEL'||n.tagName==='SUMMARY')return true;n=n.parentElement;}try{if(e.form)return true;var t=(e.getAttribute&&e.getAttribute('type')||'').toLowerCase();if(t==='submit'||t==='reset'||t==='image')return true;if(e.getAttribute&&(e.getAttribute('form')||e.getAttribute('formaction')))return true;}catch(x){}return handlerBad(e);}\nfunction hrefBad(h,allowSame,loc){if(h==null)return false;h=String(h).trim();if(h===''||h==='#')return false;if(/^javascript:\\s*(void\\s*\\(\\s*0\\s*\\)|;?\\s*)$/i.test(h))return false;if(/^javascript:/i.test(h))return true;if(allowSame){try{var a=new URL(h,loc),b=new URL(loc);if(a.origin!==b.origin||a.pathname!==b.pathname||a.search!==b.search)return true;if(a.hash&&a.hash!==b.hash)return true;return false;}catch(x){return true;}}return true;}\nfunction linkBad(e,allowSame){var loc=location.href;try{loc=(e.ownerDocument&&e.ownerDocument.location.href)||loc;}catch(x){}var n=e;while(n&&n.nodeType===1){if(n.tagName==='A'){if(hrefBad(n.getAttribute?n.getAttribute('href'):null,allowSame,loc))return true;try{var tg=n.getAttribute?n.getAttribute('target'):null;if(tg&&tg.toLowerCase()!=='_self')return true;var rel=(n.getAttribute?n.getAttribute('rel'):'')||'';if(/sponsored/i.test(rel))return true;}catch(x){}}if(n!==e&&n.tagName==='BUTTON')return true;n=n.parentElement;}return false;}\nfunction hitOk(e){try{var doc=e.ownerDocument||document;var win=doc.defaultView||window;var r=e.getBoundingClientRect();var pts=[[0.5,0.5],[0.25,0.5],[0.75,0.5],[0.5,0.25],[0.5,0.75]];for(var i=0;i<pts.length;i++){var cx=r.left+r.width*pts[i][0],cy=r.top+r.height*pts[i][1];if(cx<0||cy<0||cx>win.innerWidth||cy>win.innerHeight)continue;var h=doc.elementFromPoint(cx,cy);if(h&&(h===e||e.contains(h)||h.contains(e)))return true;}return false;}catch(x){return false;}}\nfunction claimFresh(){try{return !!window.__museTrigClaimAt&&Date.now()-window.__museTrigClaimAt<6000;}catch(x){return false;}}\nfunction claim(){try{window.__museTrigClaimAt=Date.now();}catch(x){}}\nvar SKIP_RE=/^(跳过广告|跳过|skip ad|skip|ad skip|広告をスキップ|광고 건너뛰기|跳过片头)$/i;\nvar SKIP_STRONG=/^(跳过广告|skip ad|ad skip|広告をスキップ|광고 건너뛰기)$/i;\nvar BAD_NAME=/download|下载|share|分享|comment|评论|like|点赞|favorite|收藏|follow|关注|login|登录|register|注册|vip|购买|充值|advert|banner|popup|close|关闭|qrcode|二维码|report|报错|sort|排序|fullscreen|全屏|setting|设置|volume|音量|speed|倍速|quality|画质|subtitle|字幕|danmaku|弹幕|pause|暂停|next|下一集|prev|上一集|episode|选集|playlist|play-list|play_source|playsource|player-tab|play-tab/i;\nvar BAD_TOK=/(^|[-_\\s])(ad|ads|pay|ep|list|item|tab|more|hot|rec|recommend)([-_\\s]|$)/i;\nfunction badName(name){return BAD_NAME.test(camel(name))||BAD_TOK.test(camel(name));}\nfunction skipCands(doc){var out=[];var els=doc.querySelectorAll('button,a,div,span');for(var i=0;i<els.length;i++){var e=els[i];var t=(e.textContent||'').trim();if(t.length>12||!SKIP_RE.test(t)||!vis(e)||badCtx(e,'skip')||formBad(e)||linkBad(e,false)||!hitOk(e))continue;try{if(e.__museSkipClickedAt&&Date.now()-e.__museSkipClickedAt<30000)continue;}catch(x){}if(!SKIP_STRONG.test(t)){var anc=e.parentElement,near=false;for(var d=0;anc&&d<5;d++,anc=anc.parentElement){if(anc.querySelector&&anc.querySelector('video')){near=true;break;}}if(!near)continue;}var inner=false;for(var k=0;k<e.children.length;k++){if(SKIP_RE.test((e.children[k].textContent||'').trim())){inner=true;break;}}if(inner)continue;var r=e.getBoundingClientRect();out.push({el:e,area:r.width*r.height,strong:SKIP_STRONG.test(t)?0:1});}out.sort(function(a,b){return (a.strong-b.strong)||(a.area-b.area);});return out;}\nfunction muteVid(win,v){try{if(!win.__museMuteOrig)win.__museMuteOrig=new WeakMap();if(!win.__museMuteOrig.has(v))win.__museMuteOrig.set(v,{m:v.muted,v:v.volume});v.muted=true;v.volume=0;}catch(e){}}\nfunction restoreVid(win,v){try{var o=win.__museMuteOrig&&win.__museMuteOrig.get(v);if(o){v.muted=o.m;v.volume=o.v;win.__museMuteOrig.delete(v);}}catch(e){}}\nfunction restoreAll(doc,win){try{var vs=doc.querySelectorAll('video');for(var i=0;i<vs.length;i++)restoreVid(win,vs[i]);}catch(e){}}\nfunction clearGuard(doc,win){try{win.__museMuteUntil=0;if(win.__museMuteGuard){clearInterval(win.__museMuteGuard);win.__museMuteGuard=0;}restoreAll(doc,win);}catch(e){}}\nfunction guard(doc,win){try{win.__museMuteUntil=Date.now()+25000;var vs=doc.querySelectorAll('video');for(var i=0;i<vs.length;i++)muteVid(win,vs[i]);if(!win.__museMuteGuard){win.__museMuteGuard=setInterval(function(){try{if(Date.now()>win.__museMuteUntil){clearInterval(win.__museMuteGuard);win.__museMuteGuard=0;restoreAll(win.document,win);return;}var vv=win.document.querySelectorAll('video');for(var k=0;k<vv.length;k++)muteVid(win,vv[k]);}catch(e){}},200);doc.addEventListener('play',function(e){try{if(Date.now()<win.__museMuteUntil&&e.target&&e.target.tagName==='VIDEO')muteVid(win,e.target);}catch(x){}},true);}}catch(e){}}\nvar acted=[];var RM=!!window.__museResolveMute;var skipAll=[];var playAll=[];\nfunction walk(doc,depth,frameSrc,ctxBad){\ntry{\nvar win=doc.defaultView;if(!win)return;\nif(RM)guard(doc,win);else clearGuard(doc,win);\nif(!ctxBad){var sk=skipCands(doc);for(var si=0;si<sk.length;si++)skipAll.push(sk[si]);}\nvar vs=doc.querySelectorAll('video'),mainV=null,ma=0;\nfor(var j=0;j<vs.length;j++){try{if(RM)muteVid(win,vs[j]);var vr=vs[j].getBoundingClientRect(),ar=vr.width*vr.height;if(ar>ma&&vr.width>=160&&vr.height>=90&&!badCtx(vs[j],'play')){ma=ar;mainV=vs[j];}}catch(x){}}\nvar hasMainSrc=!!(mainV&&(mainV.currentSrc||mainV.src));\nif(!ctxBad&&!claimFresh()&&mainV&&mainV.paused&&(mainV.currentSrc||mainV.src)){try{var p=mainV.play();if(p&&p.catch)p.catch(function(){});}catch(x){}}\nif(!ctxBad&&!hasMainSrc&&(!win.__museFrameTrigAt||Date.now()-win.__museFrameTrigAt>6000)){\nvar vw=win.innerWidth||0,vh=win.innerHeight||0;\nvar playerSrc=/(^|[\\/._-])(player|embed|video|play)([\\/._?-]|$)/i.test(frameSrc||'');\n{\nvar cands=[];var namedEls=doc.querySelectorAll('[id*=start i],[id*=play i],[id*=poster i],[id*=cover i],[class*=start i],[class*=play i],[class*=poster i],[class*=cover i]');for(var ni=0;ni<namedEls.length;ni++)cands.push(namedEls[ni]);if(depth>0){var rest=doc.querySelectorAll('div,button');for(var ri=0;ri<rest.length;ri++)cands.push(rest[ri]);}\nfor(var c=0;c<cands.length&&c<800;c++){var el=cands[c];\ntry{if(el.querySelector('video,iframe,a[href],button,input,select,textarea,form'))continue;}catch(x){continue;}\nvar name=((el.id||'')+' '+(typeof el.className==='string'?el.className:'')).toLowerCase();\nif(badName(name)||badCtx(el,'play')||formBad(el)||linkBad(el,false))continue;\nvar r=el.getBoundingClientRect();if(r.width<48||r.height<40||!vis(el)||!hitOk(el))continue;\nvar txt=(el.textContent||'').trim();if(txt.length>12)continue;\nif(txt&&!/^(播放|立即播放|play|▶|►)$/i.test(txt))continue;\nvar named=/(^|[-_\\s])(start|poster|cover|thumb)([-_\\s]|$)/.test(name);\nvar playNamed=/(^|[-_\\s])play([-_\\s]|$)/.test(name);\nvar score=named?3:(playNamed?2:0);\nvar bg='';try{bg=getComputedStyle(el).backgroundImage||'';}catch(x){}\nvar large=vw>0&&vh>0&&r.width>=vw*0.45&&r.height>=vh*0.35;\nif(large)score+=1;if(bg&&bg!=='none'&&large)score+=1;\nif(!named&&!playNamed&&depth>0&&!playerSrc&&vs.length===0)continue;\nif(depth===0&&!named&&!playNamed)continue;\nif(score<2)continue;\nif(!named&&!large&&(r.width<72||r.height<48))continue;\nif(score===2&&!large){var cx=r.left+r.width/2,cy=r.top+r.height/2;if(vw>0&&(cx<vw*0.12||cx>vw*0.88))continue;}\nplayAll.push({el:el,win:win,depth:depth,score:score,area:r.width*r.height});}}}\nif(depth<2){var fs=doc.querySelectorAll('iframe');\nfor(var f=0;f<fs.length;f++){try{var fr=fs[f].getBoundingClientRect();if(fr.width<240||fr.height<120)continue;\nvar fBad=ctxBad||badCtx(fs[f],'play')||formBad(fs[f])||linkBad(fs[f],false)||/(^|[\\/._-])(ad|ads|advert|sponsor|sponsored|promo|creative|creatives|age[\\s_-]?gate|agegate|age[\\s_-]?verif[a-z]*|verif[a-z]*[\\s_-]?age|login|register|download|share|vip|pay|modal|popup|dialog|captcha|consent|recommend|related|comment|banner|notice)([\\/._?-]|$)|[?&](ad|ads|advert|sponsored|promo|creative)=/i.test(fs[f].src||'');\nif(fs[f].contentDocument)walk(fs[f].contentDocument,depth+1,fs[f].src||'',fBad);}catch(x){}}}\n}catch(e){}}\nwalk(document,0,'',false);\nif(!claimFresh()){\nvar __skAt=window.__museSkipLastAt||0;try{__skAt=Math.max(__skAt,parseInt(sessionStorage.getItem('__museSkipLastAt')||'0',10)||0);}catch(x){}var skipRecent=!!__skAt&&Date.now()-__skAt<15000;\nif(skipAll.length&&!skipRecent){skipAll.sort(function(a,b){return ((a.strong||0)-(b.strong||0))||(a.area-b.area);});claim();try{skipAll[0].el.__museSkipClickedAt=Date.now();window.__museSkipLastAt=Date.now();try{sessionStorage.setItem('__museSkipLastAt',String(window.__museSkipLastAt));}catch(x){}skipAll[0].el.click();acted.push('skip');}catch(x){}}\nelse if(playAll.length){playAll.sort(function(a,b){return (b.score-a.score)||(a.area-b.area);});var best=playAll[0];claim();best.win.__museFrameTrigAt=Date.now();try{best.el.click();acted.push(best.depth>0?'frame-play':'play');}catch(x){}}}\nreturn acted.join(',');\n})()";
    // kankanya v3：解流结束停后台视频（含 iframe）+撤静音守卫——此前只 web.onPause，
    // iframe 内视频继续播（出声/抢音频焦点，播放器被暂停须手动点播放）。
    private static final String RESOLVE_STOP_JS = "(function(){function muteVid(win,v){try{if(!win.__museMuteOrig)win.__museMuteOrig=new WeakMap();if(!win.__museMuteOrig.has(v))win.__museMuteOrig.set(v,{m:v.muted,v:v.volume});v.muted=true;v.volume=0;}catch(e){}}\nfunction restoreVid(win,v){try{var o=win.__museMuteOrig&&win.__museMuteOrig.get(v);if(o){v.muted=o.m;v.volume=o.v;win.__museMuteOrig.delete(v);}}catch(e){}}\nfunction restoreAll(doc,win){try{var vs=doc.querySelectorAll('video');for(var i=0;i<vs.length;i++)restoreVid(win,vs[i]);}catch(e){}}\nfunction clearGuard(doc,win){try{win.__museMuteUntil=0;if(win.__museMuteGuard){clearInterval(win.__museMuteGuard);win.__museMuteGuard=0;}restoreAll(doc,win);}catch(e){}}\nfunction guard(doc,win){try{win.__museMuteUntil=Date.now()+25000;var vs=doc.querySelectorAll('video');for(var i=0;i<vs.length;i++)muteVid(win,vs[i]);if(!win.__museMuteGuard){win.__museMuteGuard=setInterval(function(){try{if(Date.now()>win.__museMuteUntil){clearInterval(win.__museMuteGuard);win.__museMuteGuard=0;restoreAll(win.document,win);return;}var vv=win.document.querySelectorAll('video');for(var k=0;k<vv.length;k++)muteVid(win,vv[k]);}catch(e){}},200);doc.addEventListener('play',function(e){try{if(Date.now()<win.__museMuteUntil&&e.target&&e.target.tagName==='VIDEO')muteVid(win,e.target);}catch(x){}},true);}}catch(e){}}\nwindow.__museResolveMute=0;\nfunction stopVid(win,v){try{v.pause();}catch(e){}muteVid(win,v);}\nfunction walk(doc,d){try{var win=doc.defaultView;if(win){win.__museStopUntil=Date.now()+35000;guard(doc,win);if(!win.__museStopGuard){win.__museStopGuard=setInterval(function(){try{if(Date.now()>win.__museStopUntil){clearInterval(win.__museStopGuard);win.__museStopGuard=0;return;}var vv=win.document.querySelectorAll('video,audio');for(var k=0;k<vv.length;k++)stopVid(win,vv[k]);}catch(e){}},250);doc.addEventListener('play',function(e){try{if(Date.now()<win.__museStopUntil&&e.target&&(e.target.tagName==='VIDEO'||e.target.tagName==='AUDIO'))stopVid(win,e.target);}catch(x){}},true);}}var vs=doc.querySelectorAll('video,audio');for(var i=0;i<vs.length;i++)stopVid(win,vs[i]);if(d<2){var fs=doc.querySelectorAll('iframe');for(var f=0;f<fs.length;f++){try{if(fs[f].contentDocument)walk(fs[f].contentDocument,d+1);}catch(e){}}}}catch(e){}}\ntry{if(window.__museRafShim){window.__museRafShim=0;if(window.__museRafOrig)window.requestAnimationFrame=window.__museRafOrig;if(window.__museCafOrig)window.cancelAnimationFrame=window.__museCafOrig;}}catch(e){}\nwalk(document,0);return 'stopped';\n})()";
    private static final String RESOLVE_GUARD_CLEAR_JS = "(function(){function muteVid(win,v){try{if(!win.__museMuteOrig)win.__museMuteOrig=new WeakMap();if(!win.__museMuteOrig.has(v))win.__museMuteOrig.set(v,{m:v.muted,v:v.volume});v.muted=true;v.volume=0;}catch(e){}}\nfunction restoreVid(win,v){try{var o=win.__museMuteOrig&&win.__museMuteOrig.get(v);if(o){v.muted=o.m;v.volume=o.v;win.__museMuteOrig.delete(v);}}catch(e){}}\nfunction restoreAll(doc,win){try{var vs=doc.querySelectorAll('video');for(var i=0;i<vs.length;i++)restoreVid(win,vs[i]);}catch(e){}}\nfunction clearGuard(doc,win){try{win.__museMuteUntil=0;if(win.__museMuteGuard){clearInterval(win.__museMuteGuard);win.__museMuteGuard=0;}restoreAll(doc,win);}catch(e){}}\nfunction guard(doc,win){try{win.__museMuteUntil=Date.now()+25000;var vs=doc.querySelectorAll('video');for(var i=0;i<vs.length;i++)muteVid(win,vs[i]);if(!win.__museMuteGuard){win.__museMuteGuard=setInterval(function(){try{if(Date.now()>win.__museMuteUntil){clearInterval(win.__museMuteGuard);win.__museMuteGuard=0;restoreAll(win.document,win);return;}var vv=win.document.querySelectorAll('video');for(var k=0;k<vv.length;k++)muteVid(win,vv[k]);}catch(e){}},200);doc.addEventListener('play',function(e){try{if(Date.now()<win.__museMuteUntil&&e.target&&e.target.tagName==='VIDEO')muteVid(win,e.target);}catch(x){}},true);}}catch(e){}}\nwindow.__museResolveMute=0;\nfunction walk(doc,d){try{var win=doc.defaultView;if(win){win.__museStopUntil=0;if(win.__museStopGuard){clearInterval(win.__museStopGuard);win.__museStopGuard=0;}clearGuard(doc,win);}if(d<2){var fs=doc.querySelectorAll('iframe');for(var f=0;f<fs.length;f++){try{if(fs[f].contentDocument)walk(fs[f].contentDocument,d+1);}catch(e){}}}}catch(e){}}\ntry{if(window.__museRafShim){window.__museRafShim=0;if(window.__museRafOrig)window.requestAnimationFrame=window.__museRafOrig;if(window.__museCafOrig)window.cancelAnimationFrame=window.__museCafOrig;}}catch(e){}\nwalk(document,0);return 'cleared';\n})()";

    /** 十二修 O-38-1：等待状态统一复位——此前 continuePushPlay 两处早返与切页都不复位，
     * 等待中 SPA 换片且新页首探无信号时 mPushPlayWaiting 永久为真，推送钮对本
     * Activity 余生失效（死锁）。所有出口（成功/超时/早返/切页）都走这里；
     * 代次递增使已排队的旧延时轮询作废。返回此前是否在等待。 */
    private boolean resetPushPlayWait() {
        boolean was = mPushPlayWaiting;
        if (was && "pushwait".equals(mMfCapReason)) disarmManifestCapture();
        mPushPlayWaiting = false;
        mPushPlayWaitCount = 0;
        mPushPlayWaitPage = "";
        mPushPlayWaitGen++;
        mPageStateGen++;
        return was;
    }

    /** 十二修 O-38-1：切页（整页导航/SPA 换片切集）取消进行中的推送等待并提示，
     * 不静默死锁；用户在新页可重新点推。 */
    private void cancelPushPlayWaitForPageChange() {
        if (resetPushPlayWait()) Notify.show("页面已切换，推送等待已取消，请重新推送");
    }

    private boolean pushPlayWaitEligible() {
        return mPushAdPlaying || hasMainPlayer() || probeLinesUsable();
    }

    private boolean pushSniffRefererStale(WebResourceRequest request) {
        try {
            Map<String, String> h = request.getRequestHeaders();
            if (h == null) return false;
            String ref = null;
            for (Map.Entry<String, String> e : h.entrySet())
                if (e.getKey() != null && e.getKey().equalsIgnoreCase("Referer")) ref = e.getValue();
            if (ref == null || ref.isEmpty() || mPushPageUrl == null || mPushPageUrl.isEmpty()) return false;
            if (pushFilmId(ref).isEmpty() || pushFilmId(mPushPageUrl).isEmpty()) return false;
            String rh = Uri.parse(ref).getHost(), ph = Uri.parse(mPushPageUrl).getHost();
            if (rh == null || ph == null || !rh.equalsIgnoreCase(ph)) return false;
            return !pushFilmKey(ref).equals(pushFilmKey(mPushPageUrl));
        } catch (Throwable ignored) { return false; }
    }
    /** 浏览器真实 UA：缓存的 WebView UA 优先，其次用户自设 UA。推送头永不缺 UA。 */
    private String pushBrowserUa() {
        if (!TextUtils.isEmpty(mPushWebUa)) return mPushWebUa;
        String ua = Setting.getUa();
        return ua == null ? "" : ua;
    }
    /** 探针集表是否旧片表：当前页剧 id 可识别、表内集地址剧 id 多数与当前不符且无一相符。 */
    private boolean pushProbeTableStale(JSONArray lines) {
        try {
            String curId = pushFilmId(mPushPageUrl);
            if (curId.isEmpty() || lines == null) return false;
            int match = 0, mismatch = 0;
            for (int i = 0; i < lines.length(); i++) {
                JSONArray eps = lines.optJSONObject(i) == null ? null : lines.optJSONObject(i).optJSONArray("episodes");
                if (eps == null) continue;
                for (int j = 0; j < eps.length(); j++) {
                    String id = pushFilmId(eps.optJSONObject(j) == null ? "" : eps.optJSONObject(j).optString("url"));
                    if (id.isEmpty()) continue;
                    if (id.equals(curId)) match++; else mismatch++;
                }
            }
            return mismatch >= 2 && match == 0;
        } catch (Throwable ignored) { return false; }
    }
    private void capturePrevPushStreams(String oldUrl, String newUrl, boolean spa) {
        try {
            if (pushPageIdentity(oldUrl).equals(pushPageIdentity(newUrl))) {
                // youzidj v8 P2-2：同片切集时旧集 decl 记入旧集集，SPA 静态旧 decl 不得冒充当前集。
                if (pushEpisodeChanged(oldUrl, newUrl) && mPushDeclMaster != null && !mPushDeclMaster.isEmpty())
                    mPushPrevEpDecls.add(mPushDeclMaster);
                return;
            }
            mPushIdentityChangedAt = System.currentTimeMillis();
            mPushIdentitySpa = spa;
            // 单例流补记到旧片名下（嗅流已逐条记，这里兜探针主片/manifest/iframe）。
            String oldKey = pushFilmKey(oldUrl);
            synchronized (mPushStreamsByFilm) {
                java.util.Set<String> set = mPushStreamsByFilm.get(oldKey);
                if (set == null) { set = new java.util.LinkedHashSet<>(); mPushStreamsByFilm.put(oldKey, set); }
                if (mPushLastSniff != null && !mPushLastSniff.isEmpty()) set.add(mPushLastSniff);
                if (mPushMainStream != null && !mPushMainStream.isEmpty()) set.add(mPushMainStream);
                if (mPushManifest != null && !mPushManifest.isEmpty()) set.add(mPushManifest);
                if (mPushDeclMaster != null && !mPushDeclMaster.isEmpty()) set.add(mPushDeclMaster); // youzidj v6：旧片 decl 记入旧集，兜底/现解不播旧集
            }
            mPushPrevIdentity = pushPageIdentity(newUrl);
        } catch (Throwable ignored) {}
    }
    private boolean isPrevPushStream(String url) {
        if (url == null || url.isEmpty() || mPushPageUrl == null || mPushPageUrl.isEmpty()) return false;
        String curKey = pushFilmKey(mPushPageUrl);
        String key = pushStreamKey(url);
        synchronized (mPushStreamsByFilm) {
            java.util.Set<String> cur = mPushStreamsByFilm.get(curKey);
            if (cur != null && cur.contains(url)) return false;
            for (Map.Entry<String, java.util.Set<String>> e : mPushStreamsByFilm.entrySet()) {
                if (e.getKey().equals(curKey)) continue;
                if (e.getValue().contains(url)) return true;
                if (!key.isEmpty()) {
                    boolean curHasKey = false;
                    if (cur != null) for (String c : cur) if (key.equals(pushStreamKey(c))) { curHasKey = true; break; }
                    if (!curHasKey) for (String o : e.getValue()) if (key.equals(pushStreamKey(o))) return true;
                }
            }
        }
        return false;
    }
    private String pushEpPageUrl(String epId) {
        try {
            JSONArray lines = new JSONObject(mPushProbeLines).optJSONArray("lines");
            if (lines == null) return "";
            for (int i = 0; i < lines.length(); i++) {
                JSONArray eps = lines.getJSONObject(i).optJSONArray("episodes");
                if (eps == null) continue;
                for (int j = 0; j < eps.length(); j++) {
                    JSONObject ep = eps.getJSONObject(j);
                    if (epId.equals(ep.optString("id"))) return ep.optString("url");
                }
            }
        } catch (Throwable ignored) {}
        return "";
    }

    private void handleVisitedHistory(String url) {
        if (url == null || url.isEmpty() || url.equals("about:blank")) return;
        if (mPushPageUrl == null || mPushPageUrl.isEmpty()) { mPushPageUrl = url; return; }
        boolean sameFilm = pushPageIdentity(url).equals(pushPageIdentity(mPushPageUrl));
        // 纯锚点 hash 变（非 hash 路由、身份未变）只跟地址不清状态；同身份无关 query 变什么都不动。
        String noFragNew = url.split("#", 2)[0];
        String noFragOld = mPushPageUrl.split("#", 2)[0];
        if (sameFilm && noFragNew.equals(noFragOld) && !url.contains("#/")) { mPushPageUrl = url; return; }
        if (sameFilm && !pushEpisodeChanged(mPushPageUrl, url)) return;
        // 十二修 O-38-1：SPA 换片/切集取消推送等待并复位提示（同片同集早返不取消）。
        cancelPushPlayWaitForPageChange();
        capturePrevPushStreams(mPushPageUrl, url, true);
        mPushPageUrl = url;
        // youzidj v16：SPA/history 切到目标集不触发 onPageFinished——落地标记
        // 在此补置并立即触发交付判定，seeding 后不等轮询/重点。
        if (mBrowserResolveCallback != null && mBrowserResolvePageMode
                && resolvePageMatches(url, mBrowserResolveTargetPage)) {
            mBrowserResolvePageStarted = true;
            mBrowserResolvePageDone = true;
            mBrowserResolveHandler.post(() -> tryDeliverPageResolve(true));
        }
        if (!sameFilm) {
            mPushProbeLines = "";
            mPushLinesWebUrl = "";
            mPushTabsPending = false;
            mPushPagePic = "";
            mPushPageContent = "";
            mPushPageYear = "";
            mPushPageArea = "";
            mPushPageOgPic = "";
            mPushMetaPageUrl = "";
        }
        mPushMainStream = "";
        mPushKvsUrl = "";
        mPushKvsAll = "";
        mPushKvsDs = "";
        mPushHlsDefs = "";
        mPushDeclMaster = "";
        mPushAdSrcs = java.util.Collections.emptySet();
        mPushAdPlaying = false;
        mPushLastSniff = null;
        mPushSniffAt = 0;
        mPushSniffPageUrl = "";
        mPushHasMainPlayer = false; mPushProbeTabsFound = 0; mPushProbeEpsFound = 0; mPushProbeGenericLines = 0;
        mPushSniffedHeaders = null;
        mPushManifest = "";
        mPushManifestAt = 0;
        mPushManifestPage = "";
        mPushManifestHeaders = null;
        if (mBinding != null && mBinding.pushPlay != null) mBinding.pushPlay.setVisibility(View.GONE);
        cancelPushProbeRetry();
        cancelPushProbePreloadPoll();
        adoptPendingPushSniff();
        if (mBinding != null && mBinding.web != null) {
            mBinding.web.postDelayed(this::probePageInfo, sameFilm ? 600 : 800);
            schedulePushProbeRetry();
        }
        DebugLogStore.add(LogCategory.PLAY, "WebPlay", "push SPA " + (sameFilm ? "切集清旧流" : "换片清旧表旧流") + " url=" + url, false);
    }

    /** 七修：点推前页身份守卫——WebView 当前地址已换片而状态还锚旧页时，清旧状态重探续推，绝不推旧片。返回 true 表示已接管。 */
    private boolean guardPushPageIdentity() {
        String cur = curWebUrl();
        if (cur.isEmpty() || mPushPageUrl == null || mPushPageUrl.isEmpty()) return false;
        if (pushPageIdentity(cur).equals(pushPageIdentity(mPushPageUrl))) return false;
        handleVisitedHistory(cur);
        mPushPlayPending = true;
        return true;
    }

    private void probePageInfo() {
        if (mBrowserActionSession || mBinding.web == null) return;
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            mBinding.web.post(this::probePageInfo);
            return;
        }
        try { String wua = mBinding.web.getSettings().getUserAgentString(); if (!TextUtils.isEmpty(wua)) mPushWebUa = wua; } catch (Throwable ignored) {}
        mPushLastProbeAt = System.currentTimeMillis();
        // push v2：记下本次探针跑在哪一页——回调时页面可能已切走，回调里再记就锚错页。
        final String probeAnchor = mPushPageUrl;
        mPushProbePageUrl = probeAnchor;
        cancelPushProbePreloadPoll();
        mBinding.web.evaluateJavascript(PROBE_PRELOAD_JS, value -> {
            if (mBinding == null || mBinding.web == null) return;
            if (!probeAnchor.equals(mPushPageUrl)) return;
            if (parsePreloadClicked(value) <= 0) {
                probePageInfoCollect();
                return;
            }
            schedulePushProbePreloadPoll();
        });
    }

    /** push v20：预加载轮询——每 300ms 问一次还有几块已点面板未出集，齐了或 6 秒到顶就收表；页切走即停。 */
    private void schedulePushProbePreloadPoll() {
        if (mBinding == null || mBinding.web == null) return;
        mPushProbePreloadTries = 0;
        mPushProbePreloadPageUrl = mPushPageUrl;
        mPushProbePreloadPoll = () -> {
            if (mBinding == null || mBinding.web == null) return;
            if (!mPushProbePreloadPageUrl.equals(mPushPageUrl)) return;
            mBinding.web.evaluateJavascript(PROBE_PRELOAD_POLL_JS, value -> {
                if (mBinding == null || mBinding.web == null) return;
                if (!mPushProbePreloadPageUrl.equals(mPushPageUrl)) return;
                if (parsePreloadPending(value) <= 0 || ++mPushProbePreloadTries >= PROBE_PRELOAD_MAX_TRIES) {
                    mPushProbePreloadPoll = null;
                    probePageInfoCollect();
                    return;
                }
                if (mPushProbePreloadPoll != null) mBinding.web.postDelayed(mPushProbePreloadPoll, PROBE_PRELOAD_POLL_MS);
            });
        };
        mBinding.web.postDelayed(mPushProbePreloadPoll, PROBE_PRELOAD_POLL_MS);
    }

    /** push v20：撤掉预加载轮询（新探针进场/切页/销毁时）。 */
    private void cancelPushProbePreloadPoll() {
        if (mPushProbePreloadPoll != null && mBinding != null && mBinding.web != null) {
            mBinding.web.removeCallbacks(mPushProbePreloadPoll);
        }
        mPushProbePreloadPoll = null;
    }

    /** push v20：PROBE_PRELOAD_JS 回值里的 clicked（点开的未加载面板数）；解析失败按 0（直接收表，与 v19 一致）。 */
    private int parsePreloadClicked(String value) {
        try {
            JSONObject obj = parseProbeJson(value);
            if (obj == null) return 0;
            return obj.optInt("clicked", 0);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /** push v20：PROBE_PRELOAD_POLL_JS 回值（还未出集的已点面板数）；解析失败按 0（直接收表）。 */
    private int parsePreloadPending(String value) {
        if (value == null) return 0;
        try {
            String s = new JSONTokener(value).nextValue().toString().trim();
            return Integer.parseInt(s);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /** push v20：跑 PROBE_JS 收表（v19 原 probePageInfo 的收表回调，原样移入；预加载走完或无需预加载时调）。 */
    /** push v33 M1：读当前页简介/年份/地区/og:image（只读脚本，按页锚定，迟到的旧页回调丢弃）。 */
    private void collectPushPageMeta() {
        if (mBinding == null || mBinding.web == null) return;
        final String page = mPushPageUrl;
        try {
            mBinding.web.evaluateJavascript(PUSH_META_JS, value -> {
                if (!page.equals(mPushPageUrl) || value == null) return;
                try {
                    Object o = new JSONTokener(value).nextValue();
                    if (!(o instanceof String) || ((String) o).isEmpty()) return;
                    JSONObject m = new JSONObject((String) o);
                    mPushPageContent = m.optString("c");
                    mPushPageYear = m.optString("y");
                    mPushPageArea = m.optString("a");
                    mPushPageOgPic = m.optString("p");
                    mPushMetaPageUrl = page;
                } catch (Throwable ignored) {
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private void probePageInfoCollect() {
        if (mBinding == null || mBinding.web == null) return;
        collectPushPageMeta();
        final String probeAnchor = mPushPageUrl; mPushProbePageUrl = probeAnchor; final int probeSeq = ++mPushProbeSeq; mBinding.web.evaluateJavascript(PROBE_JS, value -> {
            if (probeSeq < mPushProbeSeq) return;
            // push v14：迟到的旧页探针回调直接丢弃——不许把旧页的表/主片流写回已切走的新页。
            if (!probeAnchor.equals(mPushPageUrl)) {
                mPushPlayPending = false;
                return;
            }
            if (value == null) {
                // 审计 P2-4：探针回值为空记限频诊断（脚本异常或页面已切走）。
                logScriptErrorThrottled(LogCategory.PLAY, "push 探针回值为空", null);
                if (mPushPlayPending) {
                    mPushPlayPending = false;
                    continuePushPlay();
                }
                return;
            }
            try {
                String json = new JSONTokener(value).nextValue().toString();
                JSONObject obj = new JSONObject(json);
                String pic = obj.optString("pic");
                storePushStreamFields(obj, probeAnchor);
                if (!pic.isEmpty()) mPushPagePic = pic;
                if (!storePushProbeLines(obj, json) && mPushPlayPending) {
                    // 重探回来是空表：旧表是上一页的，不能留给续跑用。
                    mPushProbeLines = "";
                    mPushLinesWebUrl = "";
                }
                updatePushButton();
            } catch (Throwable e) {
                // 审计 P2-4：探针回值解析失败记限频诊断（按钮不亮时有据可查），续跑逻辑照旧。
                logScriptErrorThrottled(LogCategory.PLAY, "push 探针收表", e);
            }
            if (mPushPlayPending) {
                mPushPlayPending = false;
                continuePushPlay();
            }
        });
    }

    /** push v17 F2：把一次 PROBE_JS 结果里的线路/子帖表写回 mPushProbeLines（probePageInfo 与点推现跑共用）。
     * lines.length()>0 才存（去重改名后重序列化，否则存原文）；有子帖无分集表时也存；空表不覆盖旧表。返回是否存了表。 */
    private boolean storePushProbeLines(JSONObject obj, String json) {
        try {
            JSONArray lines = obj.optJSONArray("lines");
            JSONArray subEps = obj.optJSONArray("subEps");
            boolean hasSub = subEps != null && subEps.length() > 0;
            // 审计 P2-5：tab 已现形、选集未渲染时置待定标志，补跑据此续跑 5 秒档（见 schedulePushProbeRetry）。
            mPushTabsPending = (lines == null || lines.length() == 0) && !hasSub && obj.optInt("tabsFound", 0) > 0;
            boolean staleTable = lines != null && lines.length() > 0 && pushProbeTableStale(lines);
            // O-31-4：lines 空也校验 subEps，滞后旧片子帖不直存。
            hasSub = sanitizeProbeSubEps(obj, false, staleTable);
            json = obj.toString();
            mPushTabsPending = (lines == null || lines.length() == 0) && !hasSub && obj.optInt("tabsFound", 0) > 0;
            if (lines != null && lines.length() > 0 && (staleTable || pushDetailRejectTable(lines))) {
                // 十修-R3/R7b/O-30-2：旧片表/详情页表不存，整份 json 剥净
                // （lines/curEpName/vid/sid/ep，旧片 subEps 过 film 校验不过也剥）；
                // 有子帖时只存剥净后的子帖 json，绝不让旧片数据随整份 json 落地错播。
                DebugLogStore.add(LogCategory.PLAY, "WebPlay", "push 探针旧片/详情表拒绝 页=" + mPushPageUrl, false);
                lines = null;
                hasSub = stripRejectedProbe(obj, staleTable);
                json = obj.toString();
                if (!hasSub) return false;
            }
            if (lines != null && lines.length() > 0) {
                boolean renamed = dedupePushLineNames(lines, curWebUrl());
                mPushProbeLines = renamed ? obj.toString() : json;
                mPushLinesWebUrl = curWebUrl();
                DebugLogStore.add(LogCategory.PLAY, "WebPlay", "push 多线探针 线路=" + lines.length(), false);
                String diag = obj.optString("diag");
                if (!diag.isEmpty()) DebugLogStore.add(LogCategory.PLAY, "WebPlay", "push 探针诊断 " + diag, false);
                return true;
            } else if (hasSub) {
                // push v12：无分集表但有子帖表时也存下来，供点推时走子页解析层。
                mPushProbeLines = json;
                DebugLogStore.add(LogCategory.PLAY, "WebPlay", "push 子页探针 子帖=" + subEps.length(), false);
                return true;
            }
        } catch (Throwable e) {
            mPushTabsPending = false;
            // 审计 P2-4：线路表存储异常记限频诊断。
            logScriptErrorThrottled(LogCategory.PLAY, "push 探针线路表存储", e);
        }
        return false;
    }

    // push v3：探针补跑——选集表可能是 JS 后渲染的，页完那一刻还没进 DOM，探针跑空表按钮就不亮。
    // 页完后 0.5/1.5/3 秒各补跑一次，只在还没探到可用线路时跑，探到就停，最多 3 次；页切走或 Activity 销毁时不跑。
    // push v17 F3：补跑停条件只看表（probeLinesUsable/hasSubEps）——嗅流只决定按钮亮不亮，不决定表补不补跑。
    // 审计 P2-5（照电视口径）：快补跑后仍无表、且是 MacCMS 播放页或 tab 待定时，每 5 秒再补跑，
    // 最多到第 14 次（约 60 秒）——hsck 类播放器 iframe 约页完 6 秒才挂载，无嗅流触发时按钮也能亮；
    // 探到表/切页（onPageStarted 撤+页址守卫）/销毁（onDestroy 撤）即停，有界不无界跑。
    /** 十一修：本页已有推送相关信号（主播放器/主片流/新鲜嗅流/表/tab/集按钮任一）——
     * 补跑长档据此续跑，不再只认 MacCMS/tab 待定/身份变化 20 秒：刷新同身份不更新
     * mPushIdentityChangedAt，窗口过期后只剩 3 次快补跑，播放器/选集稍晚渲染就永不亮钮，
     * 只能多次刷新碰时机。无信号页（列表/文章）仍只跑快档，不无界探。 */
    private boolean pushProbeSignal() {
        return hasMainPlayer() || hasPushMainStream() || hasPushDeclMaster() || hasFreshPushSniff() || probeLinesUsable() || hasSubEps()
                || mPushTabsPending || mPushProbeTabsFound > 0 || mPushProbeEpsFound > 0 || mPushProbeGenericLines > 0;
    }

    private void schedulePushProbeRetry() {
        cancelPushProbeRetry();
        if (mBrowserActionSession) return;
        // 十一修：停条件看钮是否真能亮，不只看表可用——表可用但亮钮条件不齐（非 MacCMS/
        // 非通用线表、无主片流/嗅流）时此前补跑停、钮永不亮，只能刷新。
        if (pushButtonShouldShow() && System.currentTimeMillis() - mPushIdentityChangedAt > 6000) return;
        if (mBinding == null || mBinding.web == null) return;
        mPushProbeRetryCount = 0;
        mPushProbeRetryPageUrl = mPushPageUrl;
        mPushProbeRetry = () -> {
            if (mBinding == null || mBinding.web == null) return;
            if (!mPushProbeRetryPageUrl.equals(mPushPageUrl)) return;
            if (pushButtonShouldShow() && System.currentTimeMillis() - mPushIdentityChangedAt > 6000) return;
            probePageInfo();
            mPushProbeRetryCount++;
            boolean longEligible = isMacCmsPlayPage(mPushProbeRetryPageUrl) || mPushTabsPending
                    || System.currentTimeMillis() - mPushIdentityChangedAt < 20000 || pushProbeSignal();
            if (mPushProbeRetryCount < 3) {
                mBinding.web.postDelayed(mPushProbeRetry, mPushProbeRetryCount == 1 ? 1000 : 1500);
            } else if (mPushProbeRetryCount < 14 && longEligible) {
                // 十一修：第 4/5 次用 2.5/4 秒中档（播放器/选集常见渲染延迟），其后 5 秒长档，上限 14 次有界。
                mBinding.web.postDelayed(mPushProbeRetry, mPushProbeRetryCount == 3 ? 2500 : mPushProbeRetryCount == 4 ? 4000 : 5000);
            }
        };
        mBinding.web.postDelayed(mPushProbeRetry, 500);
    }

    private void cancelPushProbeRetry() {
        if (mPushProbeRetry != null && mBinding != null && mBinding.web != null) {
            mBinding.web.removeCallbacks(mPushProbeRetry);
        }
        mPushProbeRetry = null;
    }

    /** 十修-O-31/O-32：subEps film 强校验（lines 空路径同口径，不再弱模式）。
     * 当前片 id 已知时：子帖全异片（含单条）整剥，有同片只过滤异片条目，
     * 窗口内外一致（O-32-1）；顶层 vid 与当前片不符但子帖同片时保留同片子帖，
     * 不整剥（O-32-2），无同片证据才整剥。
     * 当前页无片 id 时：换片 6 秒窗口内无法验证的子帖先不存、靠补跑重探；
     * 窗口外按探针顶层 vid 过滤矛盾子帖（lines 空也执行，O-32-1）。返回是否仍有 subEps。 */
    private boolean sanitizeProbeSubEps(JSONObject obj, boolean rejected, boolean stale) {
        try {
            JSONArray sub = obj.optJSONArray("subEps");
            if (sub == null || sub.length() == 0) return false;
            String curId = pushFilmId(mPushPageUrl);
            String probeVid = obj.optString("vid", "").trim();
            boolean vidMismatch = !curId.isEmpty() && !probeVid.isEmpty() && !probeVid.equals(curId);
            boolean recent = mPushIdentityChangedAt > 0 && System.currentTimeMillis() - mPushIdentityChangedAt < 6000;
            if (curId.isEmpty()) {
                // 吃瓜系多子页：整页导航（非 SPA）落地 DOM 必是新页，/archives 子帖不剥；
                // 只有 SPA 路由 DOM 滞后窗口内无法验证才先不存、靠补跑重探恢复。
                if (recent && mPushIdentitySpa) { obj.remove("subEps"); return false; }
                if (!probeVid.isEmpty()) {
                    JSONArray keep = new JSONArray();
                    for (int i = 0; i < sub.length(); i++) {
                        JSONObject e = sub.optJSONObject(i);
                        String id = pushFilmId(e == null ? "" : e.optString("url"));
                        if (id.isEmpty() || id.equals(probeVid)) keep.put(sub.get(i));
                    }
                    if (keep.length() == 0) { obj.remove("subEps"); return false; }
                    if (keep.length() != sub.length()) obj.put("subEps", keep);
                }
                return true;
            }
            int match = 0, mismatch = 0;
            for (int i = 0; i < sub.length(); i++) {
                JSONObject e = sub.optJSONObject(i);
                String id = pushFilmId(e == null ? "" : e.optString("url"));
                if (id.isEmpty()) continue;
                if (id.equals(curId)) match++; else mismatch++;
            }
            if (match == 0 && (mismatch > 0 || vidMismatch)) { obj.remove("subEps"); return false; }
            if (mismatch > 0) {
                JSONArray keep = new JSONArray();
                for (int i = 0; i < sub.length(); i++) {
                    JSONObject e = sub.optJSONObject(i);
                    String id = pushFilmId(e == null ? "" : e.optString("url"));
                    if (id.isEmpty() || id.equals(curId)) keep.put(sub.get(i));
                }
                if (keep.length() == 0) { obj.remove("subEps"); return false; }
                obj.put("subEps", keep);
            }
            return true;
        } catch (Throwable ignored) {
            try { obj.remove("subEps"); } catch (Throwable ignored2) {}
            return false;
        }
    }

    /** 十修-O-30-2/O-32：旧片/详情表拒绝后剥净整份探针 json。
     * 先在顶层 vid 尚在时跑 sanitizeProbeSubEps（O-32-7：先剥 vid 会让其
     * vidMismatch 规则在 strip 路上永不触发），再决定 ids 去留：
     * ids 只在非 stale 且探针 vid 与当前页片 id 确证相符时保留（O-32-3：
     * 当前页无片 id、窗口外也不信任）；详情页正确 ids 因此保留，
     * startProbedPlay 的 HttpEpisodeResolver 回落不失 ids。返回剥净后是否仍有 subEps。 */
    private boolean stripRejectedProbe(JSONObject obj, boolean stale) {
        try {
            String curId = pushFilmId(mPushPageUrl);
            String probeVid = obj.optString("vid", "").trim();
            obj.remove("lines");
            obj.remove("curEpName");
            boolean hasSub = sanitizeProbeSubEps(obj, true, stale);
            boolean idsTrusted = !stale && !curId.isEmpty() && probeVid.equals(curId);
            if (!idsTrusted) {
                obj.remove("vid");
                obj.remove("sid");
                obj.remove("ep");
            }
            return hasSub;
        } catch (Throwable ignored) {
            try { obj.remove("subEps"); } catch (Throwable ignored2) {}
            return false;
        }
    }

    /** R7b：详情页不存集表（与探针 __museIsDetailPage 同口径并补连字符形 voddetail-123/detail-123）；
     * 播放页形状优先判非详情。详情页单推走流路径，不受影响。 */
    private static boolean pushIsDetailPage(String url) {
        if (url == null || url.isEmpty()) return false;
        String p = url;
        try { Uri u = Uri.parse(url); p = (u.getPath() == null ? "" : u.getPath()) + "#" + (u.getFragment() == null ? "" : u.getFragment()); } catch (Throwable ignored) {}
        if (Pattern.compile("/(?:vod/play|vodplay|play)/").matcher(p).find()) return false;
        // O-34-1 播放页优先：videoDetail 形带集号 query（?episode=N 等）是详情即播放页
        // （选集只改 query），不判详情；纯 videoDetail 详情页（无集号 query）仍判详情。
        if (Pattern.compile("(?i)/(?:videodetails?|video-details?|video_details?)(?:/|\\.|-|_|$|#)").matcher(p).find()
                && Pattern.compile("(?i)[?&#](?:episode|ep|nid|num)=\\d+").matcher(url).find()) return false;
        return Pattern.compile("(?i)/(?:voddetails?|details?|vod/details?|videodetails?|video-details?|video_details?)(?:/|\\.|-|_|$|#)").matcher(p).find();
    }

    /** O-34-1：详情存表门（播放页优先）。详情即播放页的选集表来自 DivEps 分段/按钮路
     * （探针只在有主播放器/主片流时才建该表，集地址同页改集号 query 或带直链），
     * 不得被详情门拒存——否则多集表路断（详情即播放页实证倒退）。纯详情页的表
     * （内嵌/裸按钮/语言集，集 id 带 muse* 前缀；或集地址指向播放页）仍拒存。
     * 通用结构判据，不认站名：单线 sid=1/选集、集 id 全空、恰一集 cur、
     * 集名第N集连续或集地址全同页、集地址同页或直链。 */
    private boolean pushDetailRejectTable(JSONArray lines) {
        if (!pushIsDetailPage(mPushPageUrl)) return false;
        return !pushIsDivEpsTable(lines);
    }

    private boolean pushIsDivEpsTable(JSONArray lines) {
        try {
            if (lines == null || lines.length() != 1) return false;
            JSONObject line = lines.optJSONObject(0);
            if (line == null) return false;
            if (!"1".equals(line.optString("sid")) || !"选集".equals(line.optString("name"))) return false;
            JSONArray eps = line.optJSONArray("episodes");
            if (eps == null || eps.length() < 2) return false;
            String pageHost = "", pagePath = "";
            try {
                Uri u = Uri.parse(mPushPageUrl);
                pageHost = u.getHost() == null ? "" : u.getHost();
                pagePath = u.getPath() == null ? "" : u.getPath();
            } catch (Throwable ignored) {}
            int cur = 0, prev = -1, numericCount = 0;
            boolean numericSeq = true, allSamePage = true, specialTail = false;
            Pattern nameRe = Pattern.compile("^第(\\d{1,4})集$");
            Pattern directRe = Pattern.compile("(?i)\\.(?:m3u8|mp4)(?:[?#]|$)");
            for (int i = 0; i < eps.length(); i++) {
                JSONObject e = eps.optJSONObject(i);
                if (e == null) return false;
                // 内嵌/裸按钮/语言集表集 id 带 muse* 前缀，DivEps 表集 id 为空。
                if (!e.optString("id").isEmpty()) return false;
                Matcher nm = nameRe.matcher(e.optString("name").trim());
                if (nm.matches()) {
                    int n = Integer.parseInt(nm.group(1));
                    // 十五修：数字集后只许尾部特别篇，特别篇后再出现数字集不算连续表。
                    if (specialTail || (prev >= 0 && n != prev + 1)) numericSeq = false;
                    prev = n;
                    numericCount++;
                } else if (numericCount >= 2) specialTail = true;
                else numericSeq = false;
                if (e.optInt("cur", 0) == 1) cur++;
                String url = e.optString("url");
                boolean samePage = false;
                try {
                    Uri u = Uri.parse(url);
                    samePage = !pageHost.isEmpty() && pageHost.equalsIgnoreCase(u.getHost() == null ? "" : u.getHost())
                            && pagePath.equals(u.getPath() == null ? "" : u.getPath());
                } catch (Throwable ignored) {}
                if (!samePage) allSamePage = false;
                boolean direct = directRe.matcher(url).find() || !e.optString("stream").isEmpty();
                if (!samePage && !direct) return false;
            }
            return cur == 1 && ((numericSeq && numericCount >= 2) || allSamePage);
        } catch (Throwable ignored) { return false; }
    }

    /** push v1：线路名去重——重名续号（极速蓝光→极速蓝光2）；同线集名去重（奇优类电影页
     * 同一线探出两个「高清」）：画质/语言集名同名只留一集，同名且同址/同 id 也只留一集，
     * 保留 cur 集、其次地址为当前页的集、再其次首个。集名各异（麦田/gz360 分集）与
     * 同名不同址的普通集名不碰，他线同名集保留（多源每线一集）。改动返回 true。 */

    /** jddzx 类站：线路选择层（底部弹层）懒挂载后，探针可能把装着全部线路钮的容器
     * 当成一条线路的 tab，取到「FF15 YZ15 LZ15」式聚合名（各线名+集数徽标拼串），
     * 落到其中一条线（实测第二条）上，其他线名正常、集表正常、能播，只是名错。
     * 间歇出现与弹层是否已挂载有关。通用恢复：某线名按空格拆词后，词数与线路数
     * 相等、其余每条线名各出现一次（词可带与该线集数相等的尾数），只剩一个
     * 残词——该残词（剥掉与本线集数相等的尾数）即本线真名。无空格拼串同理：
     * 其余线名+集数在串中各出现一次，剥净后残段为真名。条件不齐不碰，
     * 合法多词线路名（如「极速 蓝光」）不会误伤。返回是否改名。 */
    private static boolean fixAggregateLineNames(JSONArray lines) {
        boolean changed = false;
        try {
            int n = lines.length();
            if (n < 2) return false;
            String[] names = new String[n];
            int[] counts = new int[n];
            for (int i = 0; i < n; i++) {
                JSONObject line = lines.getJSONObject(i);
                names[i] = line.optString("name").trim();
                JSONArray eps = line.optJSONArray("episodes");
                counts[i] = eps == null ? 0 : eps.length();
            }
            for (int i = 0; i < n; i++) {
                String name = names[i];
                if (name.isEmpty()) continue;
                String fixed = aggregateResidual(name, names, counts, i);
                if (fixed != null && !fixed.isEmpty() && !fixed.equals(name)) {
                    lines.getJSONObject(i).put("name", fixed);
                    names[i] = fixed;
                    changed = true;
                }
            }
        } catch (Throwable ignored) {
        }
        return changed;
    }

    /** 见 fixAggregateLineNames：name 是聚合拼串时返回残词真名，否则 null。 */
    private static String aggregateResidual(String name, String[] names, int[] counts, int self) {
        int n = names.length;
        // 空格分词形：「FF15 YZ15 LZ15」/「FF 15 YZ 15 LZ 15」
        String[] raw = name.split("\\s+");
        java.util.List<String> toks = new ArrayList<>();
        for (String t : raw) {
            if (t.matches("\\d+") && !toks.isEmpty()) {
                toks.set(toks.size() - 1, toks.get(toks.size() - 1) + t);
            } else {
                toks.add(t);
            }
        }
        if (toks.size() == n) {
            boolean[] usedTok = new boolean[n];
            boolean ok = true;
            int matchedWithCount = 0;
            for (int j = 0; j < n && ok; j++) {
                if (j == self) continue;
                String other = names[j];
                if (other.isEmpty()) { ok = false; break; }
                int hit = -1;
                for (int k = 0; k < n; k++) {
                    if (usedTok[k]) continue;
                    if (tokMatchesLine(toks.get(k), other, counts[j])) { hit = k; break; }
                }
                if (hit < 0) ok = false;
                else {
                    usedTok[hit] = true;
                    if (counts[j] > 0 && toks.get(hit).equals(other + counts[j])) matchedWithCount++;
                }
            }
            if (ok) {
                for (int k = 0; k < n; k++) {
                    if (!usedTok[k]) {
                        // 须有集数徽标证据（残词带本线集数，或至少两词带对应集数），
                        // 否则「FF YZ 联合」式合法多词名不碰；无徽标聚合名靠探针容器跳过防源头。
                        boolean residualCount = counts[self] > 0
                                && toks.get(k).length() > String.valueOf(counts[self]).length()
                                && toks.get(k).endsWith(String.valueOf(counts[self]));
                        if ((residualCount || matchedWithCount >= 2)
                                && validResidual(toks.get(k), counts[self])) {
                            String fixed = stripCountSuffix(toks.get(k), counts[self]);
                            // 残词与他线同名（如 FF15 FF15 LZ15 残 FF）是聚合串
                            // 重复词而非本线真名，恢复即捏造（下游去重还会改成
                            // FF2 冒充真名）；不恢复，聚合名原样保留。真名恰与
                            // 他线重名的聚合串同此口径不恢复。
                            return residualIsOtherLine(fixed, names, self) ? null : fixed;
                        }
                        return null;
                    }
                }
            }
        }
        // 无空格拼串形：「FF15YZ15LZ15」
        if (raw.length == 1 && n >= 3) {
            String rest = name;
            boolean ok = true;
            int countHits = 0;
            for (int j = 0; j < n && ok; j++) {
                if (j == self) continue;
                String other = names[j];
                if (other.isEmpty()) { ok = false; break; }
                String withCount = other + counts[j];
                int at = rest.indexOf(withCount);
                if (at >= 0 && counts[j] > 0) {
                    countHits++;
                    rest = rest.substring(0, at) + rest.substring(at + withCount.length());
                } else {
                    at = rest.indexOf(other);
                    if (at < 0) ok = false;
                    else rest = rest.substring(0, at) + rest.substring(at + other.length());
                }
            }
            if (ok && countHits > 0 && validResidual(rest.trim(), counts[self])) {
                String fixed = stripCountSuffix(rest.trim(), counts[self]);
                if (!fixed.isEmpty() && fixed.length() < name.length()
                        && !residualIsOtherLine(fixed, names, self)) return fixed;
            }
        }
        return null;
    }

    /**
     * 残词校验（L-B3/N-B3）：无尾数可恢复；带尾数时按后缀口径——
     * 以本线集数字符串结尾、剥后非空且非纯数字即通过，使数字结尾
     * 真名（「线路2」+15 集拼成「线路215」）可恢复为「线路2」。
     * 残词带错集数（YZ16）、捏造带数（XX99）、纯数字（15/215）
     * 均不恢复，原样保留聚合串也不捏造真名。
     */
    private static boolean validResidual(String tok, int count) {
        if (tok == null || tok.isEmpty()) return false;
        // 分隔符残段不恢复：无空格形剥其余线名后残段带 / 等分隔符
        // （「FF15/YZ15/LZ15」残「/YZ15/」），或首尾、剥尾数后尾为
        // 非词字符（「-YZ15-」「YZ-15」），是分隔拼串未剥净而非真名。
        if (tok.indexOf('/') >= 0 || tok.indexOf('\\') >= 0 || tok.indexOf('|') >= 0) return false;
        if (!Character.isLetterOrDigit(tok.charAt(0))
                || !Character.isLetterOrDigit(tok.charAt(tok.length() - 1))) return false;
        int end = tok.length();
        while (end > 0 && Character.isDigit(tok.charAt(end - 1))) end--;
        String base = tok.substring(0, end);
        if (base.isEmpty()) return false;
        if (!Character.isLetterOrDigit(base.charAt(base.length() - 1))) return false;
        if (end == tok.length()) return true;
        if (count <= 0) return false;
        String cs = String.valueOf(count);
        if (!tok.endsWith(cs)) return false;
        String stripped = tok.substring(0, tok.length() - cs.length());
        return !stripped.isEmpty() && !stripped.matches("\\d+");
    }

    /** 恢复出的残词是否与另一条线路同名（聚合串重复词的捏造名）。 */
    private static boolean residualIsOtherLine(String fixed, String[] names, int self) {
        for (int j = 0; j < names.length; j++) {
            if (j != self && fixed.equals(names[j])) return true;
        }
        return false;
    }

    /** 词是否等于某线名或线名+该线集数尾数。 */
    private static boolean tokMatchesLine(String tok, String lineName, int count) {
        if (tok.equals(lineName)) return true;
        return count > 0 && tok.equals(lineName + count);
    }

    /** 剥掉与本线集数相等的尾数（徽标集数）；不等则原样返回。 */
    private static String stripCountSuffix(String tok, int count) {
        if (count > 0 && tok.endsWith(String.valueOf(count)) && tok.length() > String.valueOf(count).length()) {
            return tok.substring(0, tok.length() - String.valueOf(count).length());
        }
        return tok;
    }

    private static boolean dedupePushLineNames(JSONArray lines, String pageUrl) {
        boolean aggFixed = fixAggregateLineNames(lines);
        HashMap<String, Integer> seen = new HashMap<>();
        HashSet<String> used = new HashSet<>();
        boolean changed = aggFixed;
        try {
            for (int i = 0; i < lines.length(); i++) {
                JSONObject line = lines.getJSONObject(i);
                if (dedupePushEpisodeNames(line, pageUrl)) changed = true;
                String name = line.optString("name");
                if (name.isEmpty()) continue;
                if (used.add(name)) {
                    seen.put(name, 1);
                    continue;
                }
                int n = seen.containsKey(name) ? seen.get(name) + 1 : 2;
                String candidate = name + n;
                while (!used.add(candidate)) {
                    n++;
                    candidate = name + n;
                }
                seen.put(name, n);
                line.put("name", candidate);
                changed = true;
            }
        } catch (Throwable ignored) {
        }
        return changed;
    }

    private static final Pattern PUSH_QUALITY_EP_NAME = Pattern.compile(
            "^(高清|超清|标清|蓝光|原画|流畅|极速|普通话|国语|粤语|英语|英文|日语|韩语|泰语|"
                    + "中字|中文|双语|无字幕|有字幕|1080p?|720p?|480p?|360p?|240p?|4k|2k|hd|fhd|uhd)"
                    + "(版|源|字幕)?$", Pattern.CASE_INSENSITIVE);

    private static String pushEpNameKey(String name) {
        return name == null ? "" : name.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    private static int pushEpKeepScore(JSONObject ep, String pageUrl) {
        int score = ep.optInt("cur", 0) == 1 ? 2 : 0;
        String url = ep.optString("url").split("#")[0];
        if (!url.isEmpty() && pageUrl != null && url.equals(pageUrl.split("#")[0])) score += 1;
        return score;
    }

    /** 同线集名去重，见 dedupePushLineNames 注释。返回是否删了集。 */
    private static boolean dedupePushEpisodeNames(JSONObject line, String pageUrl) {
        try {
            JSONArray eps = line.optJSONArray("episodes");
            if (eps == null || eps.length() < 2) return false;
            Map<String, List<Integer>> groups = new LinkedHashMap<>();
            for (int i = 0; i < eps.length(); i++) {
                String key = pushEpNameKey(eps.getJSONObject(i).optString("name"));
                if (key.isEmpty()) continue;
                List<Integer> g = groups.get(key);
                if (g == null) {
                    g = new ArrayList<>();
                    groups.put(key, g);
                }
                g.add(i);
            }
            boolean[] drop = new boolean[eps.length()];
            boolean changed = false;
            for (Map.Entry<String, List<Integer>> e : groups.entrySet()) {
                List<Integer> g = e.getValue();
                if (g.size() < 2) continue;
                if (PUSH_QUALITY_EP_NAME.matcher(e.getKey()).matches()) {
                    int keep = g.get(0);
                    for (int idx : g) {
                        if (pushEpKeepScore(eps.getJSONObject(idx), pageUrl)
                                > pushEpKeepScore(eps.getJSONObject(keep), pageUrl)) keep = idx;
                    }
                    for (int idx : g) if (idx != keep) { drop[idx] = true; changed = true; }
                } else {
                    // 普通集名：只删同名且同址（或同 id+path）的重复拷贝，不同址不碰。
                    Map<String, Integer> seenAddr = new HashMap<>();
                    for (int idx : g) {
                        JSONObject ep = eps.getJSONObject(idx);
                        String addr = ep.optString("url").split("#")[0];
                        String idPath = ep.optString("id") + "|" + ep.optString("path");
                        if (addr.isEmpty() && idPath.equals("|")) continue;
                        String addrKey = addr + "\n" + idPath;
                        Integer prev = seenAddr.get(addrKey);
                        if (prev == null) {
                            seenAddr.put(addrKey, idx);
                        } else if (pushEpKeepScore(ep, pageUrl)
                                > pushEpKeepScore(eps.getJSONObject(prev), pageUrl)) {
                            drop[prev] = true;
                            seenAddr.put(addrKey, idx);
                            changed = true;
                        } else {
                            drop[idx] = true;
                            changed = true;
                        }
                    }
                }
            }
            if (!changed) return false;
            JSONArray kept = new JSONArray();
            for (int i = 0; i < eps.length(); i++) if (!drop[i]) kept.put(eps.getJSONObject(i));
            line.put("episodes", kept);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** bika v3：嵌入直链表（探针 streamTable=1）是否成立——≥2 集、恰有一个 cur 集、每集 url 都是直链流。
     * 这类表 curKnown=0 时 cur 是默认第1集（推送规则：浏览器无选择落第1集），不是猜集：
     * 每集都有可直接播放的直链，落地不依赖页面当前集信号。Java 侧复验每集直链，不只信探针标记；
     * 裸按钮/语言集表无 streamTable 标记，仍按六修 cur 未知不计可用。 */
    private static boolean probeLineStreamTable(JSONObject line) {
        try {
            if (line == null || line.optInt("streamTable", 0) != 1) return false;
            JSONArray eps = line.optJSONArray("episodes");
            if (eps == null || eps.length() < 2) return false;
            int cur = 0;
            for (int i = 0; i < eps.length(); i++) {
                JSONObject e = eps.optJSONObject(i);
                if (e == null || !isPushStreamUrl(e.optString("url"))) return false;
                if (e.optInt("cur", 0) == 1) cur++;
            }
            return cur == 1;
        } catch (Throwable e) {
            return false;
        }
    }


    /** bika v3：部分直链表（普通表嫁接了较短流表的直链，cur 集有直链、至少半数集有直链）。
     * 这类表 curKnown 必为 1（嫁接只发生在 cur 已知时），只用于亮钮与 cur 集起播兜底；
     * curKnown=0 的可用例外仍只认全直链表 probeLineStreamTable。 */
    private static boolean probeLineStreamTableCur(JSONObject line) {
        try {
            if (line == null || line.optInt("streamTable", 0) != 1) return false;
            JSONArray eps = line.optJSONArray("episodes");
            if (eps == null || eps.length() < 2) return false;
            int cur = 0, streamCnt = 0;
            boolean curStream = false;
            for (int i = 0; i < eps.length(); i++) {
                JSONObject e = eps.optJSONObject(i);
                if (e == null) return false;
                boolean st = isPushStreamUrl(e.optString("url"));
                if (st) streamCnt++;
                if (e.optInt("cur", 0) == 1) { cur++; curStream = st; }
            }
            return cur == 1 && curStream && streamCnt * 2 >= eps.length();
        } catch (Throwable e) {
            return false;
        }
    }

    /** bika v3：探针表里有成立的嵌入直链表（无主播放器也可亮钮/落地，理由见 probeLineStreamTable）。 */
    private boolean hasProbeStreamTable() {
        try {
            if (TextUtils.isEmpty(mPushProbeLines)) return false;
            JSONArray lines = new JSONObject(mPushProbeLines).optJSONArray("lines");
            if (lines == null) return false;
            for (int i = 0; i < lines.length(); i++) {
                if (probeLineStreamTableCur(lines.optJSONObject(i))) return true;
            }
            return false;
        } catch (Throwable e) {
            return false;
        }
    }

    /** bika v3：嵌入直链表 cur 集的直链——页面无主片流/嗅流时（海报层未点播）作起播流兜底；
     * 有实际在播流时不走这里，实际流优先。无成立直链表返回空串。 */
    private String probeStreamTableCurUrl() {
        try {
            if (TextUtils.isEmpty(mPushProbeLines)) return "";
            JSONArray lines = new JSONObject(mPushProbeLines).optJSONArray("lines");
            if (lines == null) return "";
            for (int i = 0; i < lines.length(); i++) {
                JSONObject line = lines.optJSONObject(i);
                if (!probeLineStreamTableCur(line)) continue;
                JSONArray eps = line.optJSONArray("episodes");
                for (int j = 0; j < eps.length(); j++) {
                    JSONObject e = eps.optJSONObject(j);
                    if (e != null && e.optInt("cur", 0) == 1) return e.optString("url");
                }
            }
            return "";
        } catch (Throwable e) {
            return "";
        }
    }

    /** push v1：mPushProbeLines 是否够格走多线落地（≥2 条线，或单线 ≥2 集）。 */
    private boolean probeLinesUsable() {
        try {
            if (TextUtils.isEmpty(mPushProbeLines)) return false;
            JSONArray lines = new JSONObject(mPushProbeLines).optJSONArray("lines");
            if (lines == null || lines.length() == 0) return false;
            // 六修：cur 未知的裸按钮/语言集表不计可用（无信号不猜集，单推走基线路径）；
            // bika v3 例外：成立的嵌入直链表（streamTable）cur 是默认第1集、每集直链，计可用。
            int known = 0; JSONObject knownLine = null;
            for (int i = 0; i < lines.length(); i++) {
                JSONObject line = lines.optJSONObject(i);
                if (line == null || (line.optInt("curKnown", 1) == 0 && !probeLineStreamTable(line))) continue;
                known++; if (knownLine == null) knownLine = line;
            }
            if (known >= 2) return true;
            if (known == 1) {
                JSONArray eps = knownLine.optJSONArray("episodes");
                return eps != null && eps.length() >= 2;
            }
            return false;
        } catch (Throwable e) {
            return false;
        }
    }

    /** push v9/v6：探针带回的当前集真集名（curEpName），单片模式的集名首选。 */
    private String probeCurEpName() {
        try {
            if (TextUtils.isEmpty(mPushProbeLines)) return "";
            return new JSONObject(mPushProbeLines).optString("curEpName", "");
        } catch (Throwable e) {
            return "";
        }
    }

    /** push v16：探针是否认出通用线路表（genericLines>0，即至少一条线来自 tab+按钮认法）。 */
    private boolean probeGenericLines() {
        try {
            if (TextUtils.isEmpty(mPushProbeLines)) return false;
            return new JSONObject(mPushProbeLines).optInt("genericLines", 0) > 0;
        } catch (Throwable e) {
            return false;
        }
    }

    /** push v16：探针是否认出线路 tab 或选集按钮（tabsFound/episodesFound>0），即使还没拼成可用线路表。 */
    private boolean probeHasGenericTable() {
        // 十一修：lines 空时 json 不存表，信号看单独存的字段；genericLines>0（裸按钮/语言集/
        // 内嵌表已拼线）也算认出表——此前只看 tabsFound/episodesFound，这类表 cur 未知时
        // 钮不亮、点推单片路也不放行，只能等嗅流/主片流碰运气。
        if (mPushProbeTabsFound > 0 || mPushProbeEpsFound > 0 || mPushProbeGenericLines > 0) return true;
        try {
            if (TextUtils.isEmpty(mPushProbeLines)) return false;
            JSONObject probe = new JSONObject(mPushProbeLines);
            return probe.optInt("tabsFound", 0) > 0 || probe.optInt("episodesFound", 0) > 0 || probe.optInt("genericLines", 0) > 0;
        } catch (Throwable e) {
            return false;
        }
    }

    /** 十一修：探针表里有 cur 已知的一条线（与电视 hasProbeTable 同口径，单集表也算）。 */
    private boolean hasProbeTable() {
        try {
            if (TextUtils.isEmpty(mPushProbeLines)) return false;
            JSONArray lines = new JSONObject(mPushProbeLines).optJSONArray("lines");
            if (lines == null) return false;
            for (int i = 0; i < lines.length(); i++) {
                JSONObject line = lines.optJSONObject(i);
                if (line != null && (line.optInt("curKnown", 1) != 0 || probeLineStreamTableCur(line))) return true;
            }
            return false;
        } catch (Throwable e) {
            return false;
        }
    }

    /** push v12：探针带回的子帖表（subEps）是否可用（无 .dplayer 的文章页才有）。 */
    private boolean hasSubEps() {
        try {
            if (TextUtils.isEmpty(mPushProbeLines)) return false;
            JSONArray sub = new JSONObject(mPushProbeLines).optJSONArray("subEps");
            return sub != null && sub.length() > 0;
        } catch (Throwable e) {
            return false;
        }
    }

    /** push v12：探针带回的主片流（多视频单集 / 单片声明地址）是否可用。 */
    private boolean hasPushMainStream() {
        return !TextUtils.isEmpty(mPushMainStream);
    }

    // ===== youzidj v11：decl 身份绑定/上限 + grant 就绪试取（双端同口径）=====
    private void bindDeclEp(String decl, String curNorm) {
        if (decl == null || decl.isEmpty() || curNorm == null || curNorm.isEmpty()) return;
        synchronized (mPushDeclEpByUrl) {
            java.util.Set<String> eps = mPushDeclEpByUrl.get(decl);
            if (eps == null) {
                eps = java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());
                mPushDeclEpByUrl.put(decl, eps);
            }
            eps.add(curNorm);
            while (eps.size() > 64) {
                java.util.Iterator<String> it = eps.iterator();
                if (!it.hasNext()) break;
                it.next(); it.remove();
            }
        }
    }

    private void trimDeclMaps() {
        synchronized (mPushDeclEpByUrl) {
            while (mPushDeclEpByUrl.size() > 64) {
                java.util.Iterator<String> it = mPushDeclEpByUrl.keySet().iterator();
                if (!it.hasNext()) break;
                it.next(); it.remove();
            }
        }
        synchronized (mPushPrevEpDecls) {
            while (mPushPrevEpDecls.size() > 64) {
                java.util.Iterator<String> it = mPushPrevEpDecls.iterator();
                if (!it.hasNext()) break;
                it.next(); it.remove();
            }
        }
    }

    /** 页 URL 集段（nid/episode-N/episode/N 等，resolvePageParts 口径）与 curEp 集号相符才算绑集佐证。 */
    private static boolean declPageEpMatches(String page, String curNorm) {
        try {
            if (page == null || page.isEmpty() || curNorm == null) return false;
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("^第(\\d+)集$").matcher(curNorm);
            if (!m.matches()) return false;
            String[] parts = resolvePageParts(page);
            return parts != null && m.group(1).equals(parts[3]);
        } catch (Throwable e) {
            return false;
        }
    }

    // grant 就绪试取状态：签名=decl+当前 cookie 头哈希（cookie 名/值变化即重测，
    // 不记值）；同签名 2 秒内不重复试取，401/403 等 seeding 种下后由轮询重试。
    private volatile int mPushProbeSeq = 0;
    private volatile boolean mDeclTrialInFlight = false;
    private volatile long mDeclTrialLastAt = 0;
    private volatile String mDeclTrialSig = "";
    private volatile String mDeclTrialOkSig = "";
    private final java.util.Set<String> mDeclTrialOkSigs = java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());
    private String mDeclTrialPendingDecl = "";
    private Map<String, String> mDeclTrialPendingHeaders;
    private Runnable mDeclTrialPendingReady;
    private volatile int mDeclTrialCode = 0;
    // youzidj v14 P1-4/P1-7：试通缓存带时刻（TTL 内才算就绪）、试取起始时刻（reload 抑制有上限）。
    private final java.util.Map<String, Long> mDeclTrialOkAt = java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<>());
    private volatile long mDeclTrialStartedAt = 0;
    private volatile int mPushPlayProbeSeq = 0;
    private volatile long mResolveProbeInFlightAt = 0;

    /**
     * youzidj v11 P1-3/切集路由：decl 交付前 grant 就绪门——以交付头试取 master，
     * 200/206 且正文含 #EXTM3U 才算就绪（缓存同签名结果，立即返回 true）；
     * 未就绪异步试取、就绪后在主线程跑 onReady（调用方复核回调/集身份后交付，
     * 不等用户重点）。401/403 不交付、继续 seeding；试取不结论（超时/5xx/非
     * 清单 2xx）由调用方在 PageDone+triggered 且临近超时时兜底交付，不死等。
     * v12 P1-2：重定向手动逐跳跟随（关自动重定向，不依赖底座转发行为）——
     * 跨站（strictCookieSite 注册域不同）或 https→http 降级跳剥
     * Cookie/Referer/Referrer/Authorization 且剥后不复活（后续跳回同站/
     * https 也不再带）；同站同协议/升级跳原样带 grant 头。最多跟 6 跳，
     * 非 http(s) Location/超跳/无 Location 以 3xx 不结论收尾。
     */
    // youzidj v14 P1-4：签名用 SHA-256（32 位 hashCode 可撞）；试通只在 TTL 内算就绪，
    // grant 服务端过期/轮换后必须重测，不假就绪。TTL 180 秒 < grant 900 秒。
    private static final long DECL_TRIAL_OK_TTL_MS = 180000;
    private String declTrialSig(String decl, String ck) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256")
                    .digest((decl + "|" + ck).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return decl + "|" + sb + "|" + cookieNames(ck);
        } catch (Throwable e) {
            return decl + "|" + ck.length() + "|" + cookieNames(ck);
        }
    }
    private boolean declTrialSigFresh(String sig) {
        Long at = mDeclTrialOkAt.get(sig);
        if (at == null) return false;
        if (System.currentTimeMillis() - at > DECL_TRIAL_OK_TTL_MS) {
            mDeclTrialOkAt.remove(sig);
            mDeclTrialOkSigs.remove(sig);
            return false;
        }
        return true;
    }
    private boolean declTrialSuppressesReload() {
        return mDeclTrialInFlight && System.currentTimeMillis() - mDeclTrialStartedAt < 12000;
    }

    // youzidj v15：decl/凭证形实例判定（同 hasDeclCredentialForm 口径，通用结构不认站名）。
    // 此形切集 grant 种下可慢于 15 秒（实机约 16 秒才见 grant cookie 名），交付窗延到
    // 45 秒；只延长不缩短既有触发/reload 延期，非 decl 形仍 15 秒不变。
    private static final long DECL_RESOLVE_TIMEOUT_MS = 45000;
    private boolean declCredentialFormKnown() {
        // youzidj v16 P1-2：decl 形绑定当前片/站——map 残留不单独构成 decl 形，
        // 换片/换站后非 decl 站不再吃 45 秒窗+主动点播。当前页 decl 在场，
        // 或形键与当前页 host+片身份一致（同片切集 decl 暂清时）才算。
        if (mPushDeclMaster != null && !mPushDeclMaster.isEmpty()) return true;
        if (mPushDeclFormKey == null || mPushDeclFormKey.isEmpty()) return false;
        String[] ck = resolvePageParts(mPushPageUrl == null ? "" : mPushPageUrl);
        return ck != null && !ck[1].isEmpty() && mPushDeclFormKey.equals(ck[0] + "|" + ck[1]);
    }
    // youzidj v16：目标集号（PUSH_TRIGGER cur 点击绑集用），认不出返回 0。
    private int declTargetEpNum(String targetPage, String epName) {
        try {
            String[] tp = resolvePageParts(targetPage == null ? "" : targetPage);
            if (tp != null && tp[3] != null && tp[3].matches("\\d{1,5}"))
                return Integer.parseInt(tp[3]);
        } catch (Throwable ignored) {}
        String n = resolveEpNameNorm(epName == null ? "" : epName);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("第(\\d{1,5})集").matcher(n);
        return m.find() ? Integer.parseInt(m.group(1)) : 0;
    }
    private long resolveTimeoutMs() {
        return declCredentialFormKnown() ? DECL_RESOLVE_TIMEOUT_MS : 15000;
    }
    // youzidj v15 诊断：decl 分支跳过原因限频一行（同因 10 秒内只记一次），
    // 只记 epSt/decl 有无/adPlaying/PageDone/同址/身份路，不记 cookie 值/query/地址。
    // youzidj v16 P1-1：身份路 decl 新鲜度——异址新 decl/接单后首见/接单时
    // 浏览器已在目标集/同址 decl 的 grant cookie 签名已变（seeding 种下新
    // grant）才算新鲜；静态旧 decl（同址、签名未变、接单时不在目标集）
    // 身份路不交付，宁等强/弱匹配。
    private boolean declIdentityFresh(String decl, String baselineDecl, long resolveAt,
                                      boolean startOnTarget, String baselineSig,
                                      Map<String, String> headers) {
        if (decl == null || decl.isEmpty()) return false;
        if (!decl.equals(baselineDecl)) return true;
        if (decl.equals(mPushDeclSeenValue) && mPushDeclFirstSeenAt >= resolveAt) return true;
        if (startOnTarget) return true;
        if (baselineSig == null || baselineSig.isEmpty()) return false;
        String ck = "";
        if (headers != null) for (Map.Entry<String, String> e : headers.entrySet())
            if (e.getKey() != null && e.getKey().equalsIgnoreCase("Cookie") && e.getValue() != null) ck = e.getValue();
        return !declTrialSig(decl, ck).equals(baselineSig);
    }
    private String declBaselineSig(String decl, Map<String, String> headers) {
        if (decl == null || decl.isEmpty()) return "";
        String ck = "";
        if (headers != null) for (Map.Entry<String, String> e : headers.entrySet())
            if (e.getKey() != null && e.getKey().equalsIgnoreCase("Cookie") && e.getValue() != null) ck = e.getValue();
        return declTrialSig(decl, ck);
    }
    private volatile long mDeclSkipLoggedAt = 0;
    private volatile String mDeclSkipLoggedKey = "";
    private void logDeclSkip(int epSt, boolean declPresent, boolean pageDone,
                             boolean sameDecl, boolean identity) {
        if (!declPresent && !declCredentialFormKnown()) return;
        String key = epSt + "|" + declPresent + "|" + mPushAdPlaying + "|" + pageDone
                + "|" + sameDecl + "|" + identity;
        long now = System.currentTimeMillis();
        if (key.equals(mDeclSkipLoggedKey) && now - mDeclSkipLoggedAt < 10000) return;
        mDeclSkipLoggedKey = key;
        mDeclSkipLoggedAt = now;
        DebugLogStore.add(LogCategory.PLAY, "WebPlay",
                "push decl 跳过 epSt=" + epSt + " decl=" + (declPresent ? 1 : 0)
                        + " ad=" + (mPushAdPlaying ? 1 : 0) + " done=" + (pageDone ? 1 : 0)
                        + " same=" + (sameDecl ? 1 : 0) + " ident=" + (identity ? 1 : 0), false);
    }

    private boolean declGrantReady(String decl, Map<String, String> headers, Runnable onReady) {
        String ck = "";
        if (headers != null) for (Map.Entry<String, String> e : headers.entrySet())
            if (e.getKey() != null && e.getKey().equalsIgnoreCase("Cookie") && e.getValue() != null) ck = e.getValue();
        final String sig = declTrialSig(decl, ck);
        if (declTrialSigFresh(sig)) return true;
        long now = System.currentTimeMillis();
        if (mDeclTrialInFlight) { mDeclTrialPendingDecl = decl; mDeclTrialPendingHeaders = headers; mDeclTrialPendingReady = onReady; return false; }
        if (sig.equals(mDeclTrialSig) && now - mDeclTrialLastAt < 2000) return false;
        mDeclTrialInFlight = true;
        mDeclTrialStartedAt = now;
        mDeclTrialSig = sig;
        mDeclTrialLastAt = now;
        final Map<String, String> trialHeaders = headers == null ? null : new LinkedHashMap<>(headers);
        new Thread(() -> {
            int code = -1;
            boolean ok = false;
            int hops = 0;
            try {
                java.net.URL cur = new java.net.URL(decl);
                Map<String, String> hopHeaders = trialHeaders == null
                        ? new LinkedHashMap<>() : new LinkedHashMap<>(trialHeaders);
                if (!hopHeaders.containsKey("Range")) hopHeaders.put("Range", "bytes=0-2047");
                // youzidj v14 P1-5/P1-7：Range 被拒时同签名补一次无 Range 试取；整试取 12 秒封顶。
                boolean rangeRetried = false;
                long trialDeadline = System.currentTimeMillis() + 12000;
                for (int hop = 0; hop <= 6; hop++) {
                    java.net.HttpURLConnection conn = null;
                    boolean follow = false;
                    try {
                        conn = (java.net.HttpURLConnection) cur.openConnection();
                        int remainMs = (int) Math.max(500, Math.min(3000, trialDeadline - System.currentTimeMillis()));
                        conn.setConnectTimeout(remainMs);
                        conn.setReadTimeout(remainMs);
                        conn.setInstanceFollowRedirects(false);
                        for (Map.Entry<String, String> e : hopHeaders.entrySet()) {
                            String k = e.getKey();
                            if (k == null || e.getValue() == null || e.getValue().isEmpty()) continue;
                            if (k.equalsIgnoreCase("Host") || k.equalsIgnoreCase("Content-Length")
                                    || k.equalsIgnoreCase("Connection")) continue;
                            conn.setRequestProperty(k, e.getValue());
                        }
                        code = conn.getResponseCode();
                        if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                            String loc = conn.getHeaderField("Location");
                            if (loc == null || loc.trim().isEmpty() || hop == 6) break;
                            java.net.URL next = new java.net.URL(cur, loc.trim());
                            String nextScheme = next.getProtocol();
                            if (!"http".equalsIgnoreCase(nextScheme)
                                    && !"https".equalsIgnoreCase(nextScheme)) break;
                            boolean downgrade = "https".equalsIgnoreCase(cur.getProtocol())
                                    && "http".equalsIgnoreCase(nextScheme);
                            boolean crossSite = !strictCookieSite(cur.getHost(), next.getHost());
                            if (downgrade || crossSite) {
                                java.util.Iterator<String> kit = hopHeaders.keySet().iterator();
                                while (kit.hasNext()) {
                                    String k = kit.next();
                                    if (k != null && (k.equalsIgnoreCase("Cookie")
                                            || k.equalsIgnoreCase("Referer")
                                            || k.equalsIgnoreCase("Referrer")
                                            || k.equalsIgnoreCase("Authorization"))) kit.remove();
                                }
                            }
                            cur = new java.net.URL(next.getProtocol(), next.getHost(),
                                    next.getPort(), next.getFile());
                            hops++;
                            follow = true;
                        } else if ((code == 403 || code == 416) && !rangeRetried
                                && hopHeaders.containsKey("Range")
                                && System.currentTimeMillis() < trialDeadline) {
                            hopHeaders.remove("Range");
                            rangeRetried = true;
                            follow = true;
                        } else {
                            if (code == 200 || code == 206) {
                                java.io.InputStream in = conn.getInputStream();
                                byte[] buf = new byte[8192];
                                int total = 0;
                                int n;
                                while (total < buf.length
                                        && (n = in.read(buf, total, buf.length - total)) > 0) total += n;
                                String body = total > 0
                                        ? new String(buf, 0, total, java.nio.charset.StandardCharsets.UTF_8) : "";
                                ok = body.contains("#EXTM3U");
                                in.close();
                            }
                            break;
                        }
                    } finally {
                        if (conn != null) conn.disconnect();
                    }
                    if (!follow) break;
                }
            } catch (Throwable ignored) {
            }
            final int fCode = code;
            final boolean fOk = ok;
            final int fHops = hops;
            new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                mDeclTrialInFlight = false;
                mDeclTrialCode = fCode;
                DebugLogStore.add(LogCategory.PLAY, "WebPlay",
                        "push decl grant 试取 code=" + fCode + " ok=" + fOk + " hops=" + fHops, false);
                if (fOk) {
                    mDeclTrialOkSig = sig;
                    mDeclTrialOkSigs.add(sig);
                    mDeclTrialOkAt.put(sig, System.currentTimeMillis());
                    synchronized (mDeclTrialOkSigs) {
                        while (mDeclTrialOkSigs.size() > 8) {
                            java.util.Iterator<String> it = mDeclTrialOkSigs.iterator();
                            if (!it.hasNext()) break;
                            mDeclTrialOkAt.remove(it.next()); it.remove();
                        }
                    }
                    if (onReady != null) onReady.run();
                }
                if (mDeclTrialPendingReady != null) {
                    String pDecl = mDeclTrialPendingDecl;
                    Map<String, String> pHeaders = mDeclTrialPendingHeaders;
                    Runnable pReady = mDeclTrialPendingReady;
                    mDeclTrialPendingDecl = "";
                    mDeclTrialPendingHeaders = null;
                    mDeclTrialPendingReady = null;
                    if (declGrantReady(pDecl, pHeaders, pReady)) pReady.run();
                }
            });
        }).start();
        return false;
    }
    private boolean declTrialOkCached(String decl, Map<String, String> headers) {
        if (decl == null || decl.isEmpty()) return false;
        String ck = "";
        if (headers != null) for (Map.Entry<String, String> e : headers.entrySet())
            if (e.getKey() != null && e.getKey().equalsIgnoreCase("Cookie") && e.getValue() != null) ck = e.getValue();
        return declTrialSigFresh(declTrialSig(decl, ck));
    }

    private boolean declTrialInconclusive() {
        int c = mDeclTrialCode;
        return c != 0 && c != 401 && c != 403;
    }

    /** youzidj v6：声明 master 有效信号（scheme/分片门同兜底起播 isPushStreamUrl，旧片/广告 decl 不算）。 */
    private boolean hasPushDeclMaster() {
        // youzidj v11 P1-4：decl ad 路径（/ads/…/master.m3u8 等）不亮钮不交付，双端同口径。
        return isPushStreamUrl(mPushDeclMaster) && !isPrevPushStream(mPushDeclMaster)
                && !mPushAdSrcs.contains(mPushDeclMaster) && !isPushAdPath(mPushDeclMaster);
    }

    /** push v15：探针判定的本页主播放器是否存在（见 PROBE_JS hasMainPlayer）。 */
    private boolean hasMainPlayer() {
        return mPushHasMainPlayer;
    }

    /** push v12：探针带回的子帖表 JSON（供子页解析层用）。 */
    private String probeSubEpsJson() {
        try {
            if (TextUtils.isEmpty(mPushProbeLines)) return "";
            JSONArray sub = new JSONObject(mPushProbeLines).optJSONArray("subEps");
            return sub == null ? "" : sub.toString();
        } catch (Throwable e) {
            return "";
        }
    }

    /** push v8：120 秒内嗅到过流（单片模式的判定口径，与 continuePushPlay 取流窗口一致）。 */
    private boolean hasFreshPushSniff() {
        // push v14：只认本页嗅到的流。十一修：锚定改页身份+集不变（query/hash 漂移不再误杀
        // 本集嗅流），窗口 120 秒放宽到 30 分钟——片头广告+停留常超 120 秒，流本身同集未变，
        // 此前过期即报无地址、只能刷新重嗅；换片/切集时嗅流已清，身份/集双门防错播。
        return !TextUtils.isEmpty(mPushLastSniff) && !TextUtils.isEmpty(mPushSniffPageUrl)
                && pushPageIdentity(mPushSniffPageUrl).equals(pushPageIdentity(mPushPageUrl))
                && !pushEpisodeChanged(mPushSniffPageUrl, mPushPageUrl)
                && System.currentTimeMillis() - mPushSniffAt < 1800000;
    }

    /**
     * push v8：嗅探放宽——流地址的 .m3u8/.mp4 后缀可能在问号后的参数里
     * （麦田 NB 真流 getM3u8?name=…&url=NBY-xxx.m3u8，路径是 /nby/m3u8/getM3u8）。
     * 口径：① 路径末尾是 .m3u8/.mp4（原口径）；② 参数里带 .m3u8/.mp4 文件名，
     * 后跟串尾、& 或 #（通用，不认域名/站点）。只记录、不拦截；真假由播放前
     * 探活 / 解析兜底（解析失败不放死链，见 v5 报错重取）。
     */

    /** bika v8：假直链——流后缀只在 query 的 URL 编码路径里（如签名接口
     * /api/cdn/sign?path=%2Fcdn%2Fvideo%2F…%2Fxxx.m3u8，取回是 JSON 不是清单）。
     * 路径段本身带流后缀的真直链、query 里未编码文件名的（麦田 NB
     * getM3u8?url=NBY-xxx.m3u8）、disposition 的 .mp4%22 形都不算假直链。 */
    private static boolean isEncodedPathMediaQuery(String low) {
        int q = low.indexOf('?');
        if (q < 0) return false;
        String path = low.substring(0, q);
        if (path.endsWith(".m3u8") || path.endsWith(".mp4") || path.endsWith(".mkv") || path.endsWith(".ts")
                || path.endsWith(".flv") || path.endsWith(".mov") || path.endsWith(".webm")
                || path.endsWith(".m4s") || path.endsWith(".mpd")) return false;
        // bika v9 P1-2：%2f 与流后缀须在同一 query 参数内（跨参的 referer=%2F..&url=x.m3u8
        // 是麦田形真直链，不误杀）；后缀须在该参末尾（可带 %22/%27 收尾）。
        String query = low.substring(q + 1);
        int hash = query.indexOf('#');
        if (hash >= 0) query = query.substring(0, hash);
        for (String param : query.split("&")) {
            if (!param.contains("%2f")) continue;
            String v = param;
            if (v.endsWith("%22") || v.endsWith("%27")) v = v.substring(0, v.length() - 3);
            for (String sfx : new String[]{".m3u8", ".mp4", ".mkv", ".ts", ".flv", ".mov", ".webm", ".m4s", ".mpd"})
                if (v.endsWith(sfx)) return true;
        }
        return false;
    }
    private static boolean isPushStreamUrl(String url) {
        if (TextUtils.isEmpty(url)) return false;
        // bika v7 scheme 门收紧（最终复验，只认绝对 http(s)://host）：拒相对/协议相对
        // （探针 isStreamUrl 侧严格相对址须先 absUrl/new URL 转绝对才到这里）、http:foo、
        // javascript:/file:/data:/blob: 及内部空白/控制符/反斜杠混淆（java script: 等）。
        // 嵌入流表带 streamTable 标记可亮钮起播，Java 复验须查 scheme，不能只查后缀。
        String trimmed = url.trim();
        String low = trimmed.toLowerCase(Locale.US);
        if (!low.startsWith("http://") && !low.startsWith("https://")) return false;
        int hostStart = low.indexOf("://") + 3;
        if (hostStart >= low.length()) return false;
        char hostFirst = low.charAt(hostStart);
        if (hostFirst == '/' || hostFirst == '?' || hostFirst == '#') return false;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c <= 0x20 || c == 0x7f || c == '\\') return false;
        }
        // youzidj v9 P1-2：path 同切 ? 与 #（init.mp4#frag 四处同拒，真形 movie/initial/01/KVS 不误伤）。
        int q = low.indexOf('?');
        int fh = low.indexOf('#');
        if (fh > 0 && (q < 0 || fh < q)) q = fh;
        String path = q > 0 ? low.substring(0, q) : low;
        // youzidj v5（设备日志实证）：fMP4 init/媒体分片不是可播流——MSE 站浏览器只请求
        // init.mp4+分片、从不请求 master，嗅探把 init.mp4 当流交付，播放器只有初始化段播不了。
        // 通用结构拒：init 段、编号分片、.m4s 段（真渐进 mp4 文件名不长这样）。
        String segPath = path.replaceAll("/+$", "");
        String baseName = segPath.substring(segPath.lastIndexOf('/') + 1).replaceAll("%(22|27)$", "");
        try { baseName = java.net.URLDecoder.decode(baseName, "UTF-8"); } catch (Throwable ignored) {}
        if (baseName.matches("((.*[-_])?init([0-9]+p?|[._-].*)?|(seg|segment|chunk|frag|fragment|part)[._-]?[0-9]+([._-].*)?)\\.(mp4|m4s|m4v|ts|webm|mkv|mov|flv)")
                || baseName.endsWith(".m4s")) return false;
        if (path.endsWith(".m3u8") || path.endsWith(".mp4")) return true;
        if (isEncodedPathMediaQuery(low)) return false;
        return hasMediaSuffix(low, ".m3u8") || hasMediaSuffix(low, ".mp4") || hasSlashSuffix(low, ".m3u8/") || hasSlashSuffix(low, ".mp4/");
    }

    /** push v53：后缀后紧跟一个斜杠、再到串尾或 ? & # 也算文件名（KVS get_file 形如 …/10970.mp4/?v-acctoken=…）。 */
    private static boolean hasSlashSuffix(String low, String suffix) {
        int i = low.indexOf(suffix);
        while (i >= 0) {
            int after = i + suffix.length();
            if (after >= low.length()) return true;
            char c = low.charAt(after);
            if (c == '?' || c == '&' || c == '#') return true;
            i = low.indexOf(suffix, after);
        }
        return false;
    }

    /** 后缀后跟串尾、& 或 # 才算文件名（避免 art.php?url=<令牌> 这类无后缀地址误判）。 */
    private static boolean hasMediaSuffix(String low, String suffix) {
        int i = low.indexOf(suffix);
        while (i >= 0) {
            int after = i + suffix.length();
            // kankanya 修：.mp4%22&（disposition filename 编码引号）等终止符也算文件名；仍不认 .mp4xxx 连写。
            if (after >= low.length() || low.charAt(after) == '&' || low.charAt(after) == '#'
                    || low.startsWith("%22", after) || low.startsWith("%27", after)
                    || low.charAt(after) == '"' || low.charAt(after) == '\'' || low.charAt(after) == ')') return true;
            i = low.indexOf(suffix, after);
        }
        return false;
    }

    /** 十一修：亮钮判定单列（updatePushButton 与补跑停条件共用同一口径）。
     * 新增 (e) 可用表/已知 cur 表 + 主播放器：DivEps 分段表、dplayer 表不计 genericLines、
     * tabsFound/episodesFound 也为 0，此前这类表存下了钮却不亮（gz360 形），补跑又因表可用停，
     * 只能多次刷新等嗅流/主片流出现。表已过旧片/详情/剥净门，主播放器在场才亮，列表页不误亮。 */
    private boolean pushButtonShouldShow() {
        if (mBrowserActionSession) return false;
        return (isMacCmsPlayPage(mPushPageUrl) && probeLinesUsable()) || (probeGenericLines() && probeLinesUsable())
                || (hasFreshPushSniff() && hasMainPlayer()) || hasPushMainStream() || hasPushDeclMaster() || hasSubEps()
                || (probeHasGenericTable() && hasMainPlayer()) || (hasProbeTable() && hasMainPlayer())
                || hasProbeStreamTable();
    }

    /** push v1：MacCMS 播放页且探到可用线路表时亮起「播放视频」悬浮钮，否则隐藏。 */
    private void updatePushButton() {
        if (mBinding.pushPlay == null) return;
        // push v8：按钮亮的条件放宽——(a) MacCMS 播放页且探针有多线表（原行为），或
        // (b) 120 秒内嗅到过流（单片模式：hsck/MissAV 类单片，无线路表也推当前一部）。
        // URL 门（isMacCmsPlayPage）不拦 (b)——MissAV 播放页 /cn/mxgs-1453 无 .html、无 3 段数字。
        // push v12：(c) 探针主片流可用（多视频单集/单片声明地址）或 (d) 有子帖表可解析时也亮起——
        // 51吃瓜类文章页不是 MacCMS 播放页、也不会嗅到流，旧条件永远不亮。
        // push v15：嗅流单亮须有本页主播放器——列表页卡片预告/广告窗的嗅流再新鲜也不亮钮。
        // push v16：通用线路表（gaze 类非 MacCMS 播放页）也亮钮；认出 tab/集按钮且有主播放器时也亮钮
        // （单集真标签页在播起来之前还没有嗅流，但表与播放器都已认出）。
        mBinding.pushPlay.setVisibility(pushButtonShouldShow() ? View.VISIBLE : View.GONE);
    }

    /** push v1：悬浮钮点击——多线探针够格时取当前集直达流（页面 video src 优先，120 秒内嗅探次之），转原生播放器；无流则留在网页。 */
    private void playNative() {
        if (mBrowserActionSession) return;
        if (mPushPlayWaiting) {
            Notify.show("正片流未就绪，等待中…");
            return;
        }
        mPushPlayWaitCount = 0;
        mPushPlayWaitGen++;
        if (guardPushPageIdentity()) {
            // 十二修 O-38-1：守卫已把状态锚到新页，等待页同步新页，续跑才许等待。
            mPushPlayWaitPage = mPushPageUrl;
            return;
        }
        mPushPlayWaitPage = mPushPageUrl;
        // push v8：单片模式（无线路表但 120 秒内嗅到过流）也放行，推当前一部；单片跳过重探针（无表可探）。
        boolean multi = probeLinesUsable();
        boolean single = !multi && ((hasFreshPushSniff() && hasMainPlayer()) || hasPushMainStream() || hasPushDeclMaster() || (probeHasGenericTable() && hasMainPlayer()) || (hasProbeTable() && hasMainPlayer()));
        boolean sub = !multi && !single && hasSubEps();
        if (!multi && !single && !sub) {
            Notify.show("当前页面未识别到线路/集数");
            return;
        }
        if (sub) {
            resolveSubPagesAndPlay();
            return;
        }
        if (single) {
            continuePushPlay();
            return;
        }
        // 六修：裸按钮/语言集表（SPA 站）点推前必以当前 DOM 重探——换片可能 URL 不变，
        // 旧表绝不绑新片；重探空表时 pending 续跑清旧表走单推（审计三批单推路径不动）。其他站表不重探。
        if (mPushProbeLines != null && (mPushProbeLines.contains("musebare") || mPushProbeLines.contains("musebtn") || mPushProbeLines.contains("musenid") || mPushProbeLines.contains("musepnl"))) {
            mPushPlayPending = true;
            probePageInfo();
            return;
        }
        // push v2：探针是旧页的（用户已切集/切页但重探还没跑），强制重探、探完再续跑。
        if (!mPushProbePageUrl.equals(mPushPageUrl)) {
            mPushPlayPending = true;
            probePageInfo();
            return;
        }
        continuePushPlay();
    }

    /** push v12：子页解析后推——探针只有 subEps（无 lines/mainStream）时，并行取子页拼完整分集，
     * 再按正常分集流程推（首集直达流 + 全部集进原生播放器）。子页全取不到就留在网页，不假装成功。 */
    private void resolveSubPagesAndPlay() {
        String subJson = probeSubEpsJson();
        if (subJson.isEmpty()) {
            Notify.show("当前页面未识别到线路/集数");
            return;
        }
        Notify.show("正在解析子页视频…");
        // push v14：记下解析起点的页——解析回来时页已切走就丢弃，不把旧页子集写进新页。
        final String subPageUrl = mPushPageUrl;
        HttpEpisodeResolver.resolveSubPages(mPushPageUrl, subJson, new HttpEpisodeResolver.SubPagesCallback() {
            @Override
            public void onResolved(String episodesJson) {
                if (mBinding == null || mBinding.web == null || !subPageUrl.equals(mPushPageUrl)) return;
                try {
                    JSONArray eps = new JSONArray(episodesJson);
                    if (eps.length() == 0) {
                        Notify.show("未检测到可提取的视频地址");
                        return;
                    }
                    String rawTitle = mBinding.web.getTitle();
                    if (rawTitle == null) rawTitle = "";
                    String lineName = BrowserMeta.cleanTitle(rawTitle);
                    if (lineName.isEmpty()) lineName = mTitle;
                    if (lineName.isEmpty()) lineName = "视频";
                    JSONArray lineEps = new JSONArray();
                    String firstUrl = "";
                    String firstName = "";
                    for (int i = 0; i < eps.length(); i++) {
                        JSONObject ep = eps.getJSONObject(i);
                        JSONObject item = new JSONObject();
                        item.put("name", ep.optString("name"));
                        item.put("url", ep.optString("url"));
                        item.put("cur", i == 0 ? 1 : 0);
                        lineEps.put(item);
                        if (i == 0) {
                            firstUrl = ep.optString("url");
                            firstName = ep.optString("name");
                        }
                    }
                    JSONObject line = new JSONObject();
                    line.put("sid", "dp");
                    line.put("name", lineName);
                    line.put("cur", 1);
                    line.put("episodes", lineEps);
                    JSONArray lines = new JSONArray();
                    lines.put(line);
                    JSONObject probe = new JSONObject(mPushProbeLines);
                    probe.put("lines", lines);
                    probe.put("curEpName", firstName);
                    probe.put("mainStream", firstUrl);
                    probe.put("subEps", new JSONArray());
                    mPushProbeLines = probe.toString();
                    mPushMainStream = firstUrl;
                    startProbedPlay(firstUrl);
                } catch (Throwable ignored) {
                    Notify.show("未检测到可提取的视频地址");
                }
            }

            @Override
            public void onFailed() {
                Notify.show("未检测到可提取的视频地址");
            }
        });
    }

    /** push v11：把 PROBE_JS 带回的主片流/广告黑名单/片头广告标志存下来（probePageInfo 与点推时现跑共用）。 */
    private void storePushStreamFields(JSONObject obj, String probeAnchor) {
        if (obj == null) return;
        try {
            String ms = obj.optString("mainStream", "");
            mPushMainStream = ms == null ? "" : ms;
            if (isPrevPushStream(mPushMainStream)) mPushMainStream = "";
            if (!mPushMainStream.isEmpty()) notePushStreamSeen(mPushMainStream);
            JSONArray hd = obj.optJSONArray("hlsDefs");
            mPushHlsDefs = hd == null ? "" : hd.toString();
            mPushDeclMaster = obj.optString("declMaster", "");
            if (isPrevPushStream(mPushDeclMaster)) mPushDeclMaster = ""; // youzidj v6：旧片 decl 清洗同主片
            // youzidj v8 P2-2：迟到探针页锚校验——探针跑时页与当前页换片/切集，decl 不回写交付；
            // SPA 静态旧 decl：同片切集后 decl 仍是旧集那条且当前集名不同，清掉宁等不播错集。
            // youzidj v9 P1-1：锚只认本次探针 final local（共享字段多处覆写时旧回调不回写旧 decl）。
            String declAnchor = probeAnchor == null ? "" : probeAnchor;
            if (!mPushDeclMaster.isEmpty() && !declAnchor.isEmpty() && mPushPageUrl != null && !mPushPageUrl.isEmpty()
                    && (!pushPageIdentity(declAnchor).equals(pushPageIdentity(mPushPageUrl))
                        || pushEpisodeChanged(declAnchor, mPushPageUrl))) mPushDeclMaster = "";
            String declCurEp = obj.optString("curEpName", "");
            // youzidj v11 P1-2 身份守卫重做（集名先归一再比，映射多值、上限清理）：
            // ① curEp 空不绑集；已知属别集的 decl 在 cur 空时不清映射、只清当前候选，
            //    prev 旧 decl 不因 cur 空被洗掉/复活。首见未绑集只亮钮（trust=0），
            //    切集交付须 grant 试取 200 后才绑集，首见毒化（深链 ep2 静态 ep1
            //    decl 记成 ep2）不再发生。
            // ② 同址 decl（已知属别集、当前集又见同一 URL）不误杀入 prev：记
            //    trust=2 候选，靠 seeding 后 grant 试取 200 与页锚判真伪，试通才
            //    把当前集加入该址集名集合（同址多集并存）；静态旧 decl 试取
            //    403 不交付，宁等不播错集。
            // ③ 绑集须有佐证：decl 与主片/嗅流/清单同址，或页 URL 集段与 curEp
            //    集号相符，或无集表且 curEp 为非集号名（电影语言线）。无佐证的
            //    首见不绑（trust=0），不靠重复探针自证。
            mPushDeclTrust = 0;
            if (!mPushDeclMaster.isEmpty()) {
                String curNorm = resolveEpNameNorm(declCurEp);
                java.util.Set<String> knownEps = mPushDeclEpByUrl.get(mPushDeclMaster);
                boolean knownCur = knownEps != null && !curNorm.isEmpty() && knownEps.contains(curNorm);
                boolean knownOther = knownEps != null && !knownEps.isEmpty() && !knownCur;
                if (curNorm.isEmpty()) {
                    if (knownOther || mPushPrevEpDecls.contains(mPushDeclMaster)) mPushDeclMaster = "";
                } else if (knownCur) {
                    mPushDeclTrust = 1;
                    mPushPrevEpDecls.remove(mPushDeclMaster);
                } else if (knownOther) {
                    mPushDeclTrust = 2;
                    mPushPrevEpDecls.remove(mPushDeclMaster);
                } else if (mPushPrevEpDecls.contains(mPushDeclMaster)) {
                    // prev 里的 decl 未绑过集又在当前集出现：身份不明，宁等不交付。
                    mPushDeclMaster = "";
                } else {
                    boolean corroborated = mPushDeclMaster.equals(mPushMainStream)
                            || mPushDeclMaster.equals(mPushLastSniff)
                            || mPushDeclMaster.equals(mPushManifest)
                            || declPageEpMatches(declAnchor, curNorm)
                            || (obj.optJSONArray("lines") == null && !curNorm.matches("第\\d+集"));
                    if (corroborated) {
                        bindDeclEp(mPushDeclMaster, curNorm);
                        mPushDeclTrust = 1;
                    }
                }
            }
            trimDeclMaps();
            // youzidj v8 诊断：decl 是否存下只记 host/有无，变化时记一行（不记 query/cookie）。
            String declLogKey = mPushDeclMaster.isEmpty() ? "(空)" : String.valueOf(Uri.parse(mPushDeclMaster).getHost());
            if (!declLogKey.equals(mPushDeclLogged)) {
                mPushDeclLogged = declLogKey;
                DebugLogStore.add(LogCategory.PLAY, "WebPlay", "push declMaster=" + declLogKey + " curEp=" + declCurEp, false);
            }
            // youzidj v16：decl 首见/形键记录（同值重复探针不刷新首见）。
            if (!mPushDeclMaster.isEmpty()) {
                if (!mPushDeclMaster.equals(mPushDeclSeenValue)) {
                    mPushDeclSeenValue = mPushDeclMaster;
                    mPushDeclFirstSeenAt = System.currentTimeMillis();
                }
                String[] dk = resolvePageParts(mPushPageUrl == null ? "" : mPushPageUrl);
                if (dk != null && !dk[1].isEmpty()) mPushDeclFormKey = dk[0] + "|" + dk[1];
            }
            java.util.Set<String> ads = new java.util.HashSet<>();
            JSONArray arr = obj.optJSONArray("adSrcs");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    String u = arr.optString(i);
                    if (u != null && !u.isEmpty()) ads.add(u);
                }
            }
            // 2026-12-04 push rou：广告黑名单本页内累积（切页时清）——广告位轮换后旧广告 mp4 不在 DOM 里，单次快照会漏掉它；主片流永不入黑名单。
            ads.addAll(mPushAdSrcs);
            if (!TextUtils.isEmpty(mPushMainStream)) ads.remove(mPushMainStream);
            mPushAdSrcs = java.util.Collections.unmodifiableSet(ads);
            mPushAdPlaying = obj.optInt("adPlaying", 0) == 1;
            mPushHasMainPlayer = obj.optInt("hasMainPlayer", 0) == 1;
            // 十一修：表信号单独存字段（lines 空不存 json 时也不丢），供补跑长档/亮钮判定。
            mPushProbeTabsFound = obj.optInt("tabsFound", 0);
            mPushProbeEpsFound = Math.max(obj.optInt("episodesFound", 0), obj.optInt("epsFound", 0));
            mPushProbeGenericLines = obj.optInt("genericLines", 0);
            // push v53：KVS 站方声明地址（flashvars video_url/video_alt_url*，按档名取最高档）当主片流时记下并记一行「播放」日志。
            String kvsU = obj.optString("kvsU", "");
            String kvsQ = obj.optString("kvsQ", "");
            if (!TextUtils.isEmpty(kvsU) && kvsU.equals(mPushMainStream)) {
                mPushKvsUrl = kvsU;
                JSONArray kvsAll = obj.optJSONArray("kvsAll");
                mPushKvsAll = kvsAll == null ? "" : kvsAll.toString();
                mPushKvsDs = obj.optString("kvsDs", "");
                String key = mPushPageUrl + "|" + kvsU;
                if (!key.equals(mPushKvsLogged)) {
                    mPushKvsLogged = key;
                    String site = "";
                    try {
                        site = Uri.parse(mPushPageUrl).getHost();
                    } catch (Exception ignored) {
                    }
                    DebugLogStore.add(LogCategory.PLAY, "WebPlay", "push KVS 站方声明地址 档=" + kvsQ + " 站=" + site, false);
                }
            } else {
                mPushKvsUrl = "";
                mPushKvsAll = "";
                mPushKvsDs = "";
            }
        } catch (Throwable ignored) {
        }
    }

    /** push v11：解析 PROBE_JS 的 evaluateJavascript 回值（JSON 字符串外面包一层引号）。 */
    private JSONObject parseProbeJson(String value) {
        if (value == null) return null;
        try {
            String json = new JSONTokener(value).nextValue().toString();
            return new JSONObject(json);
        } catch (Throwable e) {
            // 审计 P2-4：探针回值解析失败记限频诊断，不再静默吞掉。
            logScriptErrorThrottled(LogCategory.PLAY, "push 探针回值解析", e);
            return null;
        }
    }

    /** 1.10.40：WebView 当前地址（含页内 pushState 改的地址）；取不到时空串。 */
    private String curWebUrl() {
        if (mBinding == null || mBinding.web == null) return "";
        String u = mBinding.web.getUrl();
        return u == null ? "" : u;
    }

    /** push v2：探针就绪后的续跑——取流顺位见方法内注释（探针 mainStream 优先），转原生播放器；无流则留在网页。 */
    private void continuePushPlay() {
        // 十二修 O-38-1：等待中页身份已变（切页复位若被漏掉的兜底）——复位提示，不死锁、不推旧片。
        boolean wasWaiting = mPushPlayWaiting;
        if (wasWaiting && !pushPageIdentity(mPushPageUrl).equals(pushPageIdentity(mPushPlayWaitPage))) {
            cancelPushPlayWaitForPageChange();
            return;
        }
        if (guardPushPageIdentity()) {
            // 等待中守卫接管=已换片：handleVisitedHistory 已复位提示，这里只兜底复位；
            // 非等待（点推续跑）则等待页同步新页，探针回来仍可进入等待。
            if (wasWaiting) resetPushPlayWait();
            else mPushPlayWaitPage = mPushPageUrl;
            return;
        }
        // push v8：单片模式（无线路表但 120 秒内嗅到过流）也放行。
        // push v14：探针已带回本页主片流时也放行——playNative 单片模式本就认 hasPushMainStream，
        // 入口门必须一致，否则 v14 按页隔离后、无本页嗅流的单 .dplayer 页会被误拒（jsdom 两推复现实锤）。
        if (!probeLinesUsable() && !(hasFreshPushSniff() && hasMainPlayer()) && !hasPushMainStream() && !hasPushDeclMaster() && !(probeHasGenericTable() && hasMainPlayer())) {
            // 十二修 O-38-1：新页首探无信号正是死锁触发点——早返前必须复位。
            resetPushPlayWait();
            Notify.show("当前页面未识别到线路/集数");
            return;
        }
        if (mBinding == null || mBinding.web == null) {
            resetPushPlayWait();
            return;
        }
        // push v11：点推那一刻现跑 PROBE_JS（主片声明地址 + 广告黑名单 + 片头广告标志现取现用，
        // 不吃页完那次探针的旧值——片头广告是按秒变的），再取 VIDEO_PROBE 的主元素直链。
        // 取流顺位（不用时长）：① 探针 mainStream → ② 主元素 http 直链（非 blob、非广告播放中、
        // 不在黑名单、过 isPushStreamUrl 门）→ ③ 已过滤的 mPushLastSniff（本页 120 秒内，v14 跨页不认）。
        // push v22/v18（hohoj）：探针 mainStream 末尾加 frameStream()——顶层取不到主片时，下钻播放器位置上、无广告标记、
        // 同源可读的 iframe，取其主 video 直链或该帧唯一 .m3u8 作主片（跨域广告小窗读不到，天然排除），压过 ③ 嗅流。
        // 十二修审计 F-WaitPerf：等待轮先轻检嗅流，命中直接推，不再每 1.5 秒全量跑 PROBE
        // （1000+ 集表全量探针 ×20 轮是其他站的性能瑕疵）；首轮仍全量探针建表。
        if (mPushPlayWaiting && mPushPlayWaitCount > 0 && hasFreshPushSniff()
                && !mPushAdSrcs.contains(mPushLastSniff) && !(mPushAdPlaying && isPushAdPath(mPushLastSniff))
                && !isPrevPushStream(mPushLastSniff)
                && pushPageIdentity(mPushPageUrl).equals(pushPageIdentity(mPushPlayWaitPage))) {
            resetPushPlayWait();
            startProbedPlay(pushPreferManifest(mPushLastSniff, "blob:", 0));
            return;
        }
        final String probeAnchor = mPushPageUrl; mPushProbePageUrl = probeAnchor; final int probeSeq = ++mPushPlayProbeSeq; ++mPushProbeSeq; mBinding.web.evaluateJavascript(PROBE_JS, pvalue -> {
            // youzidj v14 P1-2：点推只认最新一轮+页锚，旧探针迟到不写表不起播。
            if (probeSeq != mPushPlayProbeSeq || !probeAnchor.equals(mPushPageUrl)) return;
            JSONObject pobj = parseProbeJson(pvalue);
            if (pobj != null) {
                storePushStreamFields(pobj, probeAnchor);
                // push v17 F2：点推现跑同时把本次线路表写回 mPushProbeLines——表与流一起现取现用，
                // 晚渲染站的表在点推时仍能赶上。页锚定：只在探针跑的仍是当前页时写，旧页表不写回新页。
                if (probeAnchor.equals(mPushPageUrl) && !storePushProbeLines(pobj, pobj.toString())
                        && !mPushLinesWebUrl.isEmpty() && !mPushLinesWebUrl.equals(curWebUrl())) {
                    // 1.10.40 旧表小修：页内已切走（地址变了）而重探是空表——旧表不是当前页的，清掉按无线路走（流/提示），不推旧表。
                    mPushProbeLines = "";
                    mPushLinesWebUrl = "";
                    DebugLogStore.add(LogCategory.PLAY, "WebPlay", "push 点推重探 空表且地址已变，旧表作废", false);
                }
            } else {
                mPushMainStream = "";
                mPushKvsUrl = "";
                mPushKvsAll = "";
                mPushKvsDs = "";
                mPushHlsDefs = "";
                mPushDeclMaster = "";
                mPushAdSrcs = java.util.Collections.emptySet();
                mPushAdPlaying = false;
            }
            mBinding.web.evaluateJavascript(VIDEO_PROBE, value -> {
                if (probeSeq != mPushPlayProbeSeq || !probeAnchor.equals(mPushPageUrl)) return;
                String src = value == null ? "" : value.replace("\"", "").trim();
                String stream = "";
                if (!TextUtils.isEmpty(mPushMainStream) && isPushStreamUrl(mPushMainStream)) stream = mPushMainStream;
                else if (!TextUtils.isEmpty(src) && !"null".equals(src) && src.startsWith("http") && isPushStreamUrl(src) && !mPushAdPlaying && !mPushAdSrcs.contains(src)) stream = src;
                else if (hasFreshPushSniff() && !mPushAdSrcs.contains(mPushLastSniff) && !(mPushAdPlaying && isPushAdPath(mPushLastSniff))) stream = pushPreferManifest(mPushLastSniff, src, 0);
                else stream = pushPreferManifest("", src, 0);
                if (isPrevPushStream(stream)) {
                    // 十修：首选流是旧片流时改用本页新鲜嗅流，不直接报无地址（换片后主片滞后、嗅流已新）。
                    stream = (hasFreshPushSniff() && !mPushAdSrcs.contains(mPushLastSniff) && !(mPushAdPlaying && isPushAdPath(mPushLastSniff)) && !isPrevPushStream(mPushLastSniff))
                            ? pushPreferManifest(mPushLastSniff, src, 0) : "";
                    if (isPrevPushStream(stream)) stream = "";
                }
                // bika v3：无主片流/嗅流（海报层未点播）时用嵌入直链表 cur 集直链起播，全表随 browserLines 进播放器。
                if (stream.isEmpty()) stream = probeStreamTableCurUrl();
                // youzidj v5：嗅流是 init 分片被拒、主片空时，声明 master 兜底起播（带 grant cookie 试头）。
                // youzidj v11 P1-2：已知属别集的 decl（trust=2）不直接推，宁等不播错集；
                // 切集路 seeding+试取绑集后 trust=1 再推。首见 trust=0 本页 decl 照推。
                if (stream.isEmpty() && hasPushDeclMaster() && mPushDeclTrust != 2) stream = mPushDeclMaster;
                if (stream.isEmpty()) {
                    int mfEpSt = pobj == null ? 0 : browserResolveProbeEpState(pobj, probeCurPnlId(), mPushPageUrl);
                    if (manifestDeliverable("pushwait", mfEpSt, false)) stream = manifestDeliveryRef();
                    else if (manifestReady() && manifestReasonOk("pushwait")) logResolveDiag("mf-pushwait-hold", mfEpSt);
                }
                if (!stream.isEmpty()) {
                    resetPushPlayWait();
                    startProbedPlay(stream);
                    return;
                }
                // 十一修：正片流未就绪（截图实证：片头广告在播时点推）不直接报错——
                // 有界等待轮询，广告播完/播放器取流后嗅流或主片流出现即自动推送；
                // 此前只能多次刷新等广告跳过/流缓存。页身份变即弃，不推旧片。
                if (pushPlayWaitEligible() && mPushPlayWaitCount < 20
                        && pushPageIdentity(mPushPageUrl).equals(pushPageIdentity(mPushPlayWaitPage))) {
                    mPushPlayWaitCount++;
                    mPushPlayWaiting = true;
                    // 十二修 O-38-1：恢复等待提示（十二修初版删成静默，死锁时用户无感知）。
                    if (mPushPlayWaitCount == 1) { Notify.show("正片流未就绪，等待中…"); mPushWaitStartedAt = System.currentTimeMillis(); mPageStateGen++; mPageStateDiag = ""; }
                    readPageState(() -> {
                        if (System.currentTimeMillis() - mPushWaitStartedAt < 90000)
                            mPushPlayWaitCount = Math.max(1, mPushPlayWaitCount - 2);
                    });
                    if (!mPageStateDiag.contains("verify=1")) { // 验证门在时不点集/不触发，免冲掉验证会话
                        try { mBinding.web.evaluateJavascript(PUSH_TRIGGER_JS, null); } catch (Throwable ignored) {}
                        if (mPushPlayWaitCount == 1 || mPushPlayWaitCount % 4 == 1) seedPushPnl(mPushPlayWaitCount == 1);
                        try { mBinding.web.evaluateJavascript("window.__museResolveMute=0;" + FRAME_TRIGGER_JS, null); } catch (Throwable ignored) {}
                    }
                    if (mBinding != null && mBinding.web != null) {
                        final int waitGen = mPushPlayWaitGen;
                        if (mPushWaitDelayed != null) mBinding.web.removeCallbacks(mPushWaitDelayed);
                        mPushWaitDelayed = () -> {
                            if (waitGen == mPushPlayWaitGen && mPushPlayWaiting) continuePushPlay();
                        };
                        mBinding.web.postDelayed(mPushWaitDelayed, 1500);
                    }
                    return;
                }
                resetPushPlayWait();
                if (browserOnlyFinal()) { logResolveDiag("pushwait-browser-only", -9); Notify.show("此线路为加密清单，只能在浏览器内播放，请换其他线路推送"); }
                else Notify.show("未检测到可提取的视频地址");
            });
        });
    }

    /** push v1：MacCMS 播放页转播放——当前集直达流 + 全部线路表进原生播放器。 */
    /** push v18 (c)：浏览器内点集解流的回交回调（主线程回调）。 */
    public interface BrowserResolveCallback {
        void onStream(String url, Map<String, String> headers);
        void onFailed();
    }

    /** push v18 (c)：浏览器内点集解流的超时——15 秒（report16 建议值）。 */
    private static final long BROWSER_RESOLVE_TIMEOUT_MS = 15000;

    /** push v19 (B)：静音当前页全部 video 元素（页面兜底导航前后用；不点按钮、不返回值）。 */

    // 九修：后台解流唤醒——活动 onPause/onStop 后 WebView 计时器停、媒体被暂停、document.hidden=true，
    // 只 web.onResume 不够：SPA 站（Next/Nuxt 类）点集后靠可见性/播放器起播才发取流请求，后台点集/导航
    // 都不触发，手动回浏览器刷新（前台整页）才行。解流期间伪装可见+派发 focus/pageshow+静音起播主视频，
    // 解完恢复真实可见性。通用结构，不认站名。
    private static final String BROWSER_RESOLVE_WAKE_JS = "(function(){function muteVid(win,v){try{if(!win.__museMuteOrig)win.__museMuteOrig=new WeakMap();if(!win.__museMuteOrig.has(v))win.__museMuteOrig.set(v,{m:v.muted,v:v.volume});v.muted=true;v.volume=0;}catch(e){}}\nfunction restoreVid(win,v){try{var o=win.__museMuteOrig&&win.__museMuteOrig.get(v);if(o){v.muted=o.m;v.volume=o.v;win.__museMuteOrig.delete(v);}}catch(e){}}\nfunction restoreAll(doc,win){try{var vs=doc.querySelectorAll('video');for(var i=0;i<vs.length;i++)restoreVid(win,vs[i]);}catch(e){}}\nfunction clearGuard(doc,win){try{win.__museMuteUntil=0;if(win.__museMuteGuard){clearInterval(win.__museMuteGuard);win.__museMuteGuard=0;}restoreAll(doc,win);}catch(e){}}\nfunction guard(doc,win){try{win.__museMuteUntil=Date.now()+25000;var vs=doc.querySelectorAll('video');for(var i=0;i<vs.length;i++)muteVid(win,vs[i]);if(!win.__museMuteGuard){win.__museMuteGuard=setInterval(function(){try{if(Date.now()>win.__museMuteUntil){clearInterval(win.__museMuteGuard);win.__museMuteGuard=0;restoreAll(win.document,win);return;}var vv=win.document.querySelectorAll('video');for(var k=0;k<vv.length;k++)muteVid(win,vv[k]);}catch(e){}},200);doc.addEventListener('play',function(e){try{if(Date.now()<win.__museMuteUntil&&e.target&&e.target.tagName==='VIDEO')muteVid(win,e.target);}catch(x){}},true);}}catch(e){}}\nfunction camel(s){return String(s||'').replace(/([a-z0-9])([A-Z])/g,'$1 $2').replace(/([A-Z]+)([A-Z][a-z])/g,'$1 $2');}\nfunction nm(e){try{var o=(e.tagName||'')+' '+(e.id||'')+' '+(typeof e.className==='string'?e.className:'');if(e.getAttribute){o+=' '+(e.getAttribute('role')||'')+' '+(e.getAttribute('aria-label')||'')+' '+(e.getAttribute('title')||'');}if(e.attributes){for(var i=0;i<e.attributes.length;i++){var a=e.attributes[i];if(a.name.indexOf('data-')===0)o+=' '+a.name+' '+a.value;}}return camel(o);}catch(x){return '';}}\nvar CTX_HARD=/(^|[\\s_-])(nav|navbar|navigation|footer|pagination|pager|comment|comments|sidebar|menu|ad|ads|advert|advertising|advertisement|adsbygoogle|banner|pop[\\s_-]?up|modal|dialog|promo|promotion|sponsor|sponsored|recommend|recommended|related|hot|rank|ranking|guess|share|download|login|register|vip|pay|payment|charge|qrcode|notice|announcement|age[\\s_-]?gate|agegate|age[\\s_-]?verif[a-z]*|verif[a-z]*[\\s_-]?age|captcha|consent|subscribe)([\\s_-]|$)|广告|推广|弹窗|推荐|热门|排行|下载|分享|登录|注册|充值|二维码|公告|赞助|年龄验证|成年|未成年/i;\nvar CTX_SOFT=/(^|[\\s_-])(header|toolbar|tab|tabs|episode|episodes|playlist|list)([\\s_-]|$)|选集|剧集列表/i;\nfunction softExempt(n){try{if(/(^|[\\s_-])player([\\s_-]|$)/i.test(nm(n)))return true;var vs=n.querySelectorAll?n.querySelectorAll('video,iframe'):[];for(var i=0;i<vs.length;i++){var r=vs[i].getBoundingClientRect();if(r.width>=160&&r.height>=90)return true;}return false;}catch(x){return false;}}\nfunction badCtx(e){var doc=e.ownerDocument||document;try{var root=((doc.body?nm(doc.body):'')+' '+(doc.documentElement?nm(doc.documentElement):''));if(/(modal|popup|dialog)[\\s_-]*open|open[\\s_-]*(modal|popup|dialog)/i.test(root))return true;}catch(x){}var n=e;while(n&&n.nodeType===1&&n!==doc.body&&n!==doc.documentElement){var name=nm(n);if(CTX_HARD.test(name))return true;if(CTX_SOFT.test(name)&&!softExempt(n))return true;try{if(n.getAttribute&&n.getAttribute('aria-modal')==='true')return true;var role=n.getAttribute?n.getAttribute('role'):null;if(role){role=role.toLowerCase();if(role==='dialog'||role==='alertdialog'||role==='banner'||role==='navigation'||role==='complementary')return true;}}catch(x){}n=n.parentElement;}return false;}\ntry{Object.defineProperty(document,'hidden',{configurable:true,get:function(){return false;}});Object.defineProperty(document,'visibilityState',{configurable:true,get:function(){return 'visible';}});}catch(e){}\ntry{if(window.__museResolveMute)guard(document,window);}catch(e){}\ntry{document.dispatchEvent(new Event('visibilitychange'));}catch(e){}\ntry{window.dispatchEvent(new Event('focus'));}catch(e){}\ntry{window.dispatchEvent(new Event('pageshow'));}catch(e){}\ntry{var vs=document.querySelectorAll('video'),main=null,ma=0;for(var i=0;i<vs.length;i++){try{muteVid(window,vs[i]);var r=vs[i].getBoundingClientRect(),ar=r.width*r.height;if(ar>ma&&r.width>=160&&r.height>=90&&!badCtx(vs[i])){ma=ar;main=vs[i];}}catch(e){}}if(main&&main.paused&&(main.currentSrc||main.src||main.readyState>0)){var p=main.play();if(p&&p.catch)p.catch(function(){});}}catch(e){}\ntry{if(!window.__museRafShim){window.__museRafShim=1;window.__museRafOrig=window.requestAnimationFrame;window.__museCafOrig=window.cancelAnimationFrame;window.requestAnimationFrame=function(cb){return setTimeout(function(){cb(performance.now());},16);};window.cancelAnimationFrame=function(id){clearTimeout(id);};}}catch(e){}\nreturn document.visibilityState;\n})()";
    private static final String BROWSER_RESOLVE_RESTORE_JS = "(function(){try{delete document.hidden;}catch(e){}try{delete document.visibilityState;}catch(e){}try{document.dispatchEvent(new Event('visibilitychange'));}catch(e){}try{if(window.__museRafShim){window.__museRafShim=0;if(window.__museRafOrig)window.requestAnimationFrame=window.__museRafOrig;if(window.__museCafOrig)window.cancelAnimationFrame=window.__museCafOrig;}}catch(e){}\nreturn 'restored';})()";
    // gaze 切集轮：页状态诊断（通用结构）——验证弹窗/aria-busy 集钮/video 状态，
    // 切集无流时区分「站方等验证」「resolve 在途」「点击被吞」，不认站名。
    private static final String PAGE_STATE_JS = "(function(){try{var verify=0;function vis(e){try{var cs=getComputedStyle(e);if(cs.display==='none'||cs.visibility==='hidden'||parseFloat(cs.opacity||'1')===0)return false;var r=e.getBoundingClientRect();return r.width>40&&r.height>40&&r.bottom>0&&r.right>0&&r.top<innerHeight&&r.left<innerWidth;}catch(x){return false;}}var ws=document.querySelectorAll('cap-widget,[class*=captcha],[id*=captcha],[class*=turnstile],[class*=geetest],[data-cap-api-endpoint]');for(var i=0;i<ws.length;i++){if(ws[i].tagName==='CAP-WIDGET'&&vis(ws[i])){verify=1;break;}var p=ws[i].parentElement;for(var d=0;d<5&&p;d++){if(p.getAttribute&&(p.getAttribute('role')==='dialog'||p.getAttribute('aria-modal')==='true')&&vis(p)){verify=1;break;}p=p.parentElement;}if(verify)break;}if(!verify){var fs=document.querySelectorAll('iframe');for(var q=0;q<fs.length;q++){var fsrc=(fs[q].src||'')+'';if(/hcaptcha|recaptcha[^']*bframe|turnstile|challenges\\.cloudflare/i.test(fsrc)&&vis(fs[q])){verify=1;break;}}}if(!verify){var ds=document.querySelectorAll('[role=dialog],[aria-modal=true]');for(var j=0;j<ds.length;j++){if(vis(ds[j])&&/人机验证|完成验证|播放验证|滑动验证|安全验证|verify you are human|human verification/i.test((ds[j].textContent||'').slice(0,600))){verify=1;break;}}}var busy='';var bs=document.querySelectorAll('[aria-busy=true]');for(var k=0;k<bs.length&&k<3;k++){busy+=(bs[k].textContent||'').replace(/\\s+/g,'').slice(0,16)+',';}var vid='none';var vs=document.querySelectorAll('video');var main=null,ma=0;for(var m=0;m<vs.length;m++){try{var r2=vs[m].getBoundingClientRect();if(r2.width*r2.height>ma){ma=r2.width*r2.height;main=vs[m];}}catch(x){}}if(main){var src=main.currentSrc||main.src||'';var kind=!src?'nosrc':src.indexOf('blob:')===0?'blob':src.indexOf('data:')===0?'data':'http';vid=(main.paused?'paused':'playing')+':'+main.readyState+':'+kind;}return 'verify='+verify+'|busy='+busy+'|vid='+vid+'|vis='+document.visibilityState;}catch(e){return 'verify=0|busy=|vid=err|vis=';}})()";
    // 孤儿 backdrop 自愈：全屏暗遮罩且无可见 dialog/form/video 时藏掉并恢复 body 滚动，
    // 治验证弹窗被误藏后只剩黑遮罩；有可见弹窗/表单/视频一律不动。
    private static final String ORPHAN_BACKDROP_JS = "(function(){try{var ds=document.querySelectorAll('[role=dialog],[aria-modal=true]');for(var i=0;i<ds.length;i++){try{var cs0=getComputedStyle(ds[i]);var r0=ds[i].getBoundingClientRect();if(cs0.display!=='none'&&cs0.visibility!=='hidden'&&r0.width>60&&r0.height>60)return 'keep-dialog';}catch(x){}}var n=0;var els=document.querySelectorAll('div,section,aside');for(var j=0;j<els.length;j++){var e=els[j];try{var cs=getComputedStyle(e);if(cs.position!=='fixed')continue;var r=e.getBoundingClientRect();if(r.width<innerWidth*0.9||r.height<innerHeight*0.9)continue;if((e.textContent||'').replace(/\\s+/g,'').length>0)continue;if(e.querySelector('video,iframe,input,button,a,img,form,canvas,svg,select,textarea,picture'))continue;var bg=cs.backgroundColor||'';var mm=bg.match(/rgba?\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*,\\s*(\\d+)\\s*(?:,\\s*([\\d.]+)\\s*)?\\)/);if(!mm)continue;var lum=+mm[1]*0.3+ +mm[2]*0.59+ +mm[3]*0.11;var al=mm[4]===undefined?1:parseFloat(mm[4]);if(lum>60||al<0.3)continue;e.style.display='none';n++;}catch(x){}}if(n){try{document.body.style.overflow='';document.documentElement.style.overflow='';document.body.classList.remove('modal-open');}catch(x){}}return 'orphan='+n;}catch(e){return 'orphan=err';}})()";
    private static final String MUTE_ALL_VIDEOS_JS = "(function(){function muteVid(win,v){try{if(!win.__museMuteOrig)win.__museMuteOrig=new WeakMap();if(!win.__museMuteOrig.has(v))win.__museMuteOrig.set(v,{m:v.muted,v:v.volume});v.muted=true;v.volume=0;}catch(e){}}\nfunction restoreVid(win,v){try{var o=win.__museMuteOrig&&win.__museMuteOrig.get(v);if(o){v.muted=o.m;v.volume=o.v;win.__museMuteOrig.delete(v);}}catch(e){}}\nfunction restoreAll(doc,win){try{var vs=doc.querySelectorAll('video');for(var i=0;i<vs.length;i++)restoreVid(win,vs[i]);}catch(e){}}\nfunction clearGuard(doc,win){try{win.__museMuteUntil=0;if(win.__museMuteGuard){clearInterval(win.__museMuteGuard);win.__museMuteGuard=0;}restoreAll(doc,win);}catch(e){}}\nfunction guard(doc,win){try{win.__museMuteUntil=Date.now()+25000;var vs=doc.querySelectorAll('video');for(var i=0;i<vs.length;i++)muteVid(win,vs[i]);if(!win.__museMuteGuard){win.__museMuteGuard=setInterval(function(){try{if(Date.now()>win.__museMuteUntil){clearInterval(win.__museMuteGuard);win.__museMuteGuard=0;restoreAll(win.document,win);return;}var vv=win.document.querySelectorAll('video');for(var k=0;k<vv.length;k++)muteVid(win,vv[k]);}catch(e){}},200);doc.addEventListener('play',function(e){try{if(Date.now()<win.__museMuteUntil&&e.target&&e.target.tagName==='VIDEO')muteVid(win,e.target);}catch(x){}},true);}}catch(e){}}\ntry{guard(document,window);var vs=document.querySelectorAll('video');for(var i=0;i<vs.length;i++)muteVid(window,vs[i]);return 'muted';}catch(e){return 'error';}\n})()";

    /**
     * push v18 (c)：请后台栈里的现有浏览器点 data-id 按钮解流。返回 false 表示浏览器已关
     * （无实例/已销毁），调用方直接回落现有 toast；返回 true 表示已接单，结果经回调回交
     * （按钮找不到/15 秒超时走 onFailed）。不新建 WebView，只用用户自己打开的可见浏览器。
     * epId 只放行 [A-Za-z0-9_-]（站方 row.id 形），拼进 JS 选择器前不再转义。
     */
    /**
     * youzidj v11 切集路由：本会话已知 decl/凭证形（探到过声明 master 或绑过集）
     * ——切集时后台浏览器 seeding 与 HttpResolver 并行/seeding 先行，不等 HTTP
     * 抽 master 403 失败后才导航种 grant。通用结构判定，不认站名。
     */
    public static boolean hasDeclCredentialForm() {
        WebPlayActivity host = sBrowserInstance == null ? null : sBrowserInstance.get();
        if (host == null || host.isFinishing() || host.isDestroyed()) return false;
        return (host.mPushDeclMaster != null && !host.mPushDeclMaster.isEmpty())
                || !host.mPushDeclEpByUrl.isEmpty() || !host.mPushPrevEpDecls.isEmpty();
    }

    public static boolean requestBrowserResolve(String epId, BrowserResolveCallback callback) {
        if (callback == null || TextUtils.isEmpty(epId) || !epId.matches("[A-Za-z0-9_\\-]+")) return false;
        WebPlayActivity host = sBrowserInstance == null ? null : sBrowserInstance.get();
        if (host == null || host.isFinishing() || host.isDestroyed() || host.mBinding == null || host.mBinding.web == null) return false;
        host.runOnUiThread(() -> host.startBrowserResolve(epId, callback));
        return true;
    }

    /**
     * push v19 (B)：解析失败兜底——请后台栈里的现有浏览器导航到指定播放页解流。
     * 复用 (c) 的接单/超时/嗅流回交机器，区别只有一步：不点按钮，改为导航到 pageUrl。
     * 返回 false 表示浏览器已关（无实例/已销毁），调用方直接回落现有 toast；返回 true
     * 表示已接单，结果经回调回交（15 秒超时走 onFailed）。不新建 WebView，只用用户自己打开的可见浏览器。
     * pageUrl 只放行 http:// / https:// 开头（不套 (c) 的 epId 正则，那是给 data-id 的）。
     */
    public static boolean requestBrowserPageResolve(String pageUrl, BrowserResolveCallback callback) {
        if (callback == null || TextUtils.isEmpty(pageUrl) || (!pageUrl.startsWith("http://") && !pageUrl.startsWith("https://"))) return false;
        WebPlayActivity host = sBrowserInstance == null ? null : sBrowserInstance.get();
        if (host == null || host.isFinishing() || host.isDestroyed() || host.mBinding == null || host.mBinding.web == null) return false;
        if (isDirectPageStream(pageUrl)) {
            // 推送 m3u8 页修法：直链不导航浏览器（当前页不动），原 onStream 路回交，头与嗅流回交同款（pushPlayHeaders）。
            host.mBrowserResolveHandler.post(() -> host.deliverDirectPageStream(pageUrl, callback));
            return true;
        }
        host.runOnUiThread(() -> host.startBrowserPageResolve(pageUrl, callback));
        return true;
    }

    /** push v18 (c)：取消一单待解请求（播放器销毁时调用；identity 比对，只取消自己那单，不回调）。 */
    public static void cancelBrowserResolve(BrowserResolveCallback callback) {
        if (callback == null) return;
        WebPlayActivity host = sBrowserInstance == null ? null : sBrowserInstance.get();
        if (host == null) return;
        host.runOnUiThread(() -> {
            if (host.mBrowserResolveCallback == callback) host.clearBrowserResolveState();
        });
    }

    /** push v18 (c)：在后台浏览器里点 data-id 按钮解流（主线程）。只点当前面板已渲染的按钮；跨线未加载面板的集点不到、直接失败（原型口径）。 */
    /** o3auwo 三修：无 href 裸数字选集按钮点按 JS——探针给这类集 id=musebare{集号}，
     * 切集时回后台浏览器按集号找同父容器裸数字按钮组（剥角标、跳过带 href 链接）点原按钮，
     * 站方自己切集解流、嗅探抓回；不走 HTTP 解析器（它对这类站拿错流，Decoding Failed）。 */
    private static String escapeBrowserClickId(String id) {
        if (id == null) return "";
        return id.replace("\\", "\\\\").replace("\"", "\\\"").replace("'", "\\'").replace("\n", "\\n").replace("\r", "\\r");
    }

    private static String museBareClickJs(int target) {
        // 包裹形（div.ep-btn>span、button>span）：文本在内层 span，须上溯到文本仍只等于
        // 本集号的包裹层作按钮单元再按同父容器分组，否则每组只剩 1 个、恒 not-found。
        // 点击点内层元素，事件冒泡到包裹层/按钮本体，两种挂法都触发。
        // 分组认不出（重复集号/单集等）时回落：取目标集候选中同父组最大者直接点，不直接失败。
        // 同集数多组（gz360 PC 隐藏浮层直接形 div.episode 与可见包裹形 span.episode>span.episode-label）可见组优先。
        return "(function(){try{var vs=document.querySelectorAll('video');for(var i=0;i<vs.length;i++){try{if(!window.__museMuteOrig)window.__museMuteOrig=new WeakMap();if(!window.__museMuteOrig.has(vs[i]))window.__museMuteOrig.set(vs[i],{m:vs[i].muted,v:vs[i].volume});vs[i].muted=true;vs[i].volume=0;}catch(e){}}"
                + "var target=" + target + ";function strip(t){var s=(t||'').trim();var re=/\\s*(?:最新|新|NEW|HOT|预告|VIP)\\s*$/i;var p=s;while(p&&re.test(p)){p=p.replace(re,'').trim();}return p;}"
                + "function norm(t){return strip((t||'').replace(/\\s+/g,''));}function epNum(t){try{var s=strip(String(t||'').replace(/\\s+/g,''));var m=s.match(/^第?(\\d{1,4})[集话回期]?$/);if(m)return parseInt(m[1],10);m=s.match(/^第?([零〇一二三四五六七八九十百千两]+)[集话回期]?$/);if(!m)return -1;var cn=m[1];var dig={'零':0,'〇':0,'一':1,'二':2,'两':2,'三':3,'四':4,'五':5,'六':6,'七':7,'八':8,'九':9};if(/^[一二三四五六七八九]{2,}$/.test(cn)){var ds='';for(var i=0;i<cn.length;i++)ds+=dig[cn.charAt(i)];return parseInt(ds,10);}var unit={'十':10,'百':100,'千':1000};var sec=0,num=-1,last=10000;for(var j=0;j<cn.length;j++){var ch=cn.charAt(j);if(dig[ch]!==undefined){if(num>0)return -1;num=dig[ch];}else{var u=unit[ch];if(!u||u>=last)return -1;last=u;sec+=(num<0?1:num)*u;num=-1;}}var total=sec+(num>0?num:0);return total<=9999?total:-1;}catch(e){return -1;}}function vis(el){try{return !!(el.getClientRects&&el.getClientRects().length);}catch(e){return false;}}"
                + "var tw=document.createTreeWalker(document.body,NodeFilter.SHOW_TEXT,null,false);var cands=[];var tn;"
                + "while((tn=tw.nextNode())){var tv=(tn.nodeValue||'').trim();if(!tv||tv.length>80)continue;var s=strip(tv);var en=epNum(s);if(en<0)continue;"
                + "var el=tn.parentElement,lv=0;while(el&&lv<3){var tg=el.tagName;if(tg==='A')break;"
                + "if(tg==='BUTTON'||tg==='DIV'||tg==='SPAN'||el.getAttribute('role')==='button')break;el=el.parentElement;lv++;}"
                + "if(!el)continue;var unit=el;for(var up=0;up<4;up++){var par=unit.parentElement;if(!par||par===document.body)break;"
                + "if(unit.tagName==='A')break;"
                + "if(epNum(par.textContent)!==en)break;unit=par;}"
                + "if(!unit)continue;var dupU=false;for(var dc=0;dc<cands.length;dc++)if(cands[dc].el===unit&&cands[dc].n===en){dupU=true;break;}"
                + "if(!dupU)cands.push({el:unit,click:el,n:en,vis:vis(unit)||vis(el)});}"
                + "var groups=[];for(var i2=0;i2<cands.length;i2++){var pp=cands[i2].el.parentElement;if(!pp)continue;var g=null;"
                + "for(var j=0;j<groups.length;j++)if(groups[j].p===pp){g=groups[j];break;}if(!g){g={p:pp,items:[]};groups.push(g);}g.items.push(cands[i2]);}"
                + "function doClick(c){var pc=window.__museMfClickAt;try{window.__museMfClickAt=Date.now();}catch(e){}try{c.click.click();return true;}catch(e){}try{c.el.click();return true;}catch(e){try{window.__museMfClickAt=pc;}catch(e2){}return false;}}"
                + "var best=null,bestVis=-1,bestTv=-1;for(var gi=0;gi<groups.length;gi++){var it=groups[gi].items;if(it.length<2)continue;var seen={},dup=false,has=false,vc=0,tv=0;"
                + "for(var k=0;k<it.length;k++){if(seen[it[k].n]){dup=true;break;}seen[it[k].n]=1;if(it[k].n===target){has=true;if(it[k].vis)tv=1;}if(it[k].vis)vc++;}"
                + "if(dup||!has)continue;if(seen[0]&&(it.length<3||!seen[1]||!seen[2]))continue;if(it.length===2&&!((it[0].n===1&&it[1].n===2)||(it[0].n===2&&it[1].n===1)))continue;if(!best||tv>bestTv||(tv===bestTv&&(it.length>best.items.length||(it.length===best.items.length&&vc>bestVis)))){best=groups[gi];bestVis=vc;bestTv=tv;}}"
                + "if(best){for(var e2=0;e2<best.items.length;e2++)if(best.items[e2].n===target&&doClick(best.items[e2]))return 'clicked';}"
                + "var fb=null,fbScore=-1;for(var fi=0;fi<cands.length;fi++){if(cands[fi].n!==target)continue;var sc=0;"
                + "for(var fj=0;fj<groups.length;fj++)if(groups[fj].items.indexOf(cands[fi])>=0){var git=groups[fj].items;var gseen={};for(var gk=0;gk<git.length;gk++)gseen[git[gk].n]=1;"
                + "if(git.length===2&&!(gseen[1]&&gseen[2]))sc=-1;else if(gseen[0]&&(git.length<3||!gseen[1]||!gseen[2]))sc=-1;else sc=git.length;break;}"
                + "if(sc<0)continue;"
                + "if(sc>fbScore||(sc===fbScore&&cands[fi].vis&&fb&&!fb.vis)){fbScore=sc;fb=cands[fi];}}"
                + "if(fb&&doClick(fb))return 'clicked';return 'not-found';}catch(e){return 'error';}})()";
    }

    private static int museBareEp(String epId) {
        if (epId == null || !epId.startsWith("musebare")) return -1;
        try {
            int n = Integer.parseInt(epId.substring(8));
            return n >= 0 ? n : -1;
        } catch (Throwable e) {
            return -1;
        }
    }


    /** 六修：电影语言/画质集名（普通话/国语/粤语/英语/蓝光…）集 id=musebtn+集名UTF-16十六进制（纯字母数字，过解流入口白名单），切集按集名点原按钮。 */
    private static String museBtnName(String epId) {
        if (epId == null || !epId.startsWith("musebtn") || epId.length() <= 7 || ((epId.length() - 7) % 4) != 0) return null;
        try {
            StringBuilder sb = new StringBuilder();
            for (int i = 7; i < epId.length(); i += 4) sb.append((char) Integer.parseInt(epId.substring(i, i + 4), 16));
            String n = sb.toString();
            return n.isEmpty() || n.length() > 20 ? null : n;
        } catch (Throwable e) {
            return null;
        }
    }


    /** 通用内嵌集表：集 id=musenid+hex(nid)+'x'+hex(集名)，切集先按 nid 找按钮（href/data 属性含 nid），找不到按集名点。 */
    private static String[] museNidParts(String epId) {
        if (epId == null || !epId.startsWith("musenid")) return null;
        int x = epId.indexOf('x', 7);
        if (x <= 7 || x >= epId.length() - 1) return null;
        try {
            String[] r = new String[2];
            for (int part = 0; part < 2; part++) {
                String h = part == 0 ? epId.substring(7, x) : epId.substring(x + 1);
                if (h.length() % 4 != 0) return null;
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < h.length(); i += 4) sb.append((char) Integer.parseInt(h.substring(i, i + 4), 16));
                r[part] = sb.toString();
            }
            return r[0].isEmpty() || r[0].length() > 64 || r[1].isEmpty() || r[1].length() > 30 ? null : r;
        } catch (Throwable e) {
            return null;
        }
    }

    private static String museNidClickJs(String nid, String name) {
        String escNid = nid.replace("\\", "\\\\").replace("'", "\\'");
        String escName = name.replace("\\", "\\\\").replace("'", "\\'");
        return "(function(){try{var vs=document.querySelectorAll('video');for(var i=0;i<vs.length;i++){try{if(!window.__museMuteOrig)window.__museMuteOrig=new WeakMap();if(!window.__museMuteOrig.has(vs[i]))window.__museMuteOrig.set(vs[i],{m:vs[i].muted,v:vs[i].volume});vs[i].muted=true;vs[i].volume=0;}catch(e){}}"
                + "var nid='" + escNid + "',target='" + escName + "';function strip(t){var s=(t||'').trim();var re=/\\s*(?:最新|新|NEW|HOT|预告|VIP)\\s*$/i;var p=s;while(p&&re.test(p)){p=p.replace(re,'').trim();}return p;}function epNum(t){try{var s=strip(String(t||'').replace(/\\s+/g,''));var m=s.match(/^第?(\\d{1,4})[集话回期]?$/);if(m)return parseInt(m[1],10);m=s.match(/^第?([零〇一二三四五六七八九十百千两]+)[集话回期]?$/);if(!m)return -1;var cn=m[1];var dig={'零':0,'〇':0,'一':1,'二':2,'两':2,'三':3,'四':4,'五':5,'六':6,'七':7,'八':8,'九':9};if(/^[一二三四五六七八九]{2,}$/.test(cn)){var ds='';for(var i=0;i<cn.length;i++)ds+=dig[cn.charAt(i)];return parseInt(ds,10);}var unit={'十':10,'百':100,'千':1000};var sec=0,num=-1,last=10000;for(var j=0;j<cn.length;j++){var ch=cn.charAt(j);if(dig[ch]!==undefined){if(num>0)return -1;num=dig[ch];}else{var u=unit[ch];if(!u||u>=last)return -1;last=u;sec+=(num<0?1:num)*u;num=-1;}}var total=sec+(num>0?num:0);return total<=9999?total:-1;}catch(e){return -1;}}"
                + "function vis(el){try{return !!(el.getClientRects&&el.getClientRects().length);}catch(e){return false;}}"
                + "function tok(v){if(!v)return false;var parts=String(v).split(/[^A-Za-z0-9_-]+/);for(var q=0;q<parts.length;q++)if(parts[q]===nid)return true;return false;}"
                + "var els=document.querySelectorAll('a,button,[data-id],[data-nid],[data-episode-id],[role=button]');var cands=[];"
                + "for(var i2=0;i2<els.length;i2++){var el=els[i2];var hit=false;try{hit=tok(el.getAttribute('href'))||tok(el.getAttribute('data-id'))||tok(el.getAttribute('data-nid'))||tok(el.getAttribute('data-episode-id'))||tok(el.getAttribute('data-ep-id'));}catch(e){}"
                + "if(hit)cands.push({el:el,vis:vis(el),len:(el.textContent||'').trim().length});}"
                + "cands.sort(function(a,b){return ((b.vis?1:0)-(a.vis?1:0))||(a.len-b.len);});"
                + "for(var c=0;c<cands.length;c++){var pc=window.__museMfClickAt;try{window.__museMfClickAt=Date.now();cands[c].el.click();return 'clicked';}catch(e){try{window.__museMfClickAt=pc;}catch(e2){}}}"
                + "var tw=document.createTreeWalker(document.body,NodeFilter.SHOW_TEXT,null,false);var tn;var tc=[];"
                + "while((tn=tw.nextNode())){var tv=(tn.nodeValue||'').trim();if(!tv||tv.length>30||(strip(tv)!==target&&epNum(tv)!==epNum(target)))continue;var e2=tn.parentElement,lv=0;"
                + "while(e2&&lv<3){var tg=e2.tagName;if(tg==='A'||tg==='BUTTON'||tg==='DIV'||tg==='SPAN'||e2.getAttribute('role')==='button')break;e2=e2.parentElement;lv++;}"
                + "if(e2)tc.push({el:e2,vis:vis(e2)});}"
                + "tc.sort(function(a,b){return (b.vis?1:0)-(a.vis?1:0);});"
                + "for(var t2=0;t2<tc.length;t2++){var pc=window.__museMfClickAt;try{window.__museMfClickAt=Date.now();tc[t2].el.click();return 'clicked';}catch(e){try{window.__museMfClickAt=pc;}catch(e2){}}}"
                + "return 'not-found';}catch(e){return 'error';}})()";
    }


    /** gaze 类修：面板身份 id（musepnl{hex面板id或线名}x{hex集名}）——无 href 集钮
     * （站方把集数据放 WeakMap/DOM 无 data-id）按面板+集名定位，先点对应 tab 激活
     * （懒加载面板等站方填集），只在该面板内点集钮，避免多线同集名点错线。 */
    // ===== 加密清单类通用捕获（2026-12-21，终审 P1-A~G 修订）：站方在浏览器内
    // 解密出 HLS 清单文本、只喂 MSE 自定义 loader、网络层无 m3u8 时，嗅探恒空。
    // 通用结构捕获：仅在 resolve 点集 / 点推等待 / 导航落地窗口内武装轻量 hook
    // （TextDecoder/Blob/createObjectURL/btoa/fetch/XHR 响应/media src 的 data
    // URI），只认以 #EXTM3U 开头的清单文本，不认站名/后缀/站方函数名；交付/超时/
    // 取消主动 disarm 恢复原生引用，窗口过期/8 份满亦恢复。不 hook style getter、
    // 不挂全文档 observer（吃瓜卡顿教训）。hook wrapper 动态读当前窗口 cap，
    // 重武装不被旧闭包 cap 误杀。
    // 身份门：debounce 按清单头+首分片行哈希分键（异头分别上报、点后条目优先
    // 于点前条目）、条目绑窗口 id；异步捕获（fetch/XHR send/createObjectURL）
    // 在发起时刻快照 {wid,clickAt}、TextDecoder 在 buf 建时快照 click，rep 带
    // 快照用 wid 判窗、click 判点前/点后：有快照且快照时未点集编码 click=-1
    // （响应/续接再晚也只记基线），同步形（Blob/btoa/data URI）无快照 click=0
    // 以捕获时刻判；导航落地窗口武装种 clickAt=武装时刻，落地捕获可交付。
    // 发起于旧窗/点前的响应不冒充新窗/点后捕获。TextDecoder 续接 buf 按
    // decoder 实例 WeakMap 分键并绑 cap id，多 decoder 交错/跨窗不串拼。
    // 重武装复查各 hook 引用，站方替换/恢复过的只重装失效项。
    // 点击戳只认面板点集 doBtn（无任意 click 监听），读回状态 ts 须 >= 武装时刻；
    // 点集前捕获只记基线指纹（全分片 scheme://host[:port]+路径+key/map 哈希），
    // 点前 cur 即目标
    // （pushwait seeding 点当前集）不扣基线。多候选裁决：removeIf 只认 trial3
    // 硬失败，adForm 仅自身 trial!=2 时让位于非广告，ENDLIST supersede 仅同
    // lineage（分片序列前缀超集）/旧广告/硬失败，评分不单独换集；两份分不清
    // 时 ambiguous 扣交付、宁等降级。
    // 试取硬证据：AES 声明 key 验通（恰 16 字节、ct 不作证据）且分片总长
    // 16 倍数认过；密文字节/ct/形状不合默认不结论（trial4），硬失败（trial3）
    // 须 2xx HTML/JSON 错误体正证据；master 逐变体试。
    // 交付须过集校验（epSt 3/1 强弱、2 须点后新捕获、0 须目标页含区分集段的
    // 落地身份或点集+同 host 分片正证据、-1 拒）+ 广告期短清单门 + 试取。
    // browserOnly 只认硬证据；403/404/超时/analyze 拒/形状不合为不结论，不抑制
    // fallback/reload。交付走 stash 引用（musemf:，存首分片+key+map 锚+
    // pageUrl+清单全部接收方 host/scheme），data URI 本体不进 Intent/集表；
    // cookie 按全部接收方判：页锚与 primary/key/map 锚 cookie 均须对每
    // 接收方严格同站且不降级才合并；Authorization 仅目标（清单为全部
    // 接收方）与页严格同站且不降级才保留，否则剥。
    private static final class MfCand {
        String dataUri = "", firstUrl = "", form = "", segHost = "", keyUrl = "", mapUrl = "";
        String fp = "", lineage = "", hosts = "", keyList = "", mapList = "", uriList = "";
        boolean baselineExempt = false, hostsUnknown = false;
        long at = 0, capTs = 0, clickTs = 0;
        int trial = 0; // 0未试 1试取中 2可播 3硬不可播 4不结论失败
        int score = 0, textLen = 0;
        double duration = 0;
        boolean master = false, live = false, endList = false, adForm = false, hasMap = false;
    }

    private volatile String mMfCapWindowId = "";
    private volatile String mMfCapReason = "";
    private volatile long mMfCapUntil = 0;
    private volatile long mMfArmAt = 0;
    private volatile String mMfCapDataUri = "";
    private volatile String mMfCapFirstUrl = "";
    private volatile String mMfCapForm = "";
    private volatile String mMfCapSegHost = "";
    private volatile long mMfCapAt = 0;
    private volatile int mMfCapTrial = 0;
    private volatile boolean mMfCapIsMaster = false;
    private volatile String mMfCapKeyUrl = "";
    private volatile String mMfCapMapUrl = "";
    private volatile String mMfCapFp = "";
    private volatile String mMfCapHosts = "";
    private volatile boolean mMfCapHostsUnknown = false;
    private volatile boolean mMfCurTargetAtArm = false;
    private volatile int mMfCapScore = 0;
    private volatile int mMfCapTextLen = 0;
    private volatile double mMfCapDuration = 0;
    private volatile boolean mMfCapLive = false;
    private volatile long mMfClickAt = 0;
    private volatile int mMfCapTrialGen = 0;
    private volatile boolean mMfAmbiguous = false;
    private final java.util.List<MfCand> mMfCands = new java.util.ArrayList<>();
    private volatile MfCand mMfCur = null;
    private final java.util.Set<String> mMfBaselineFps =
            java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    private volatile String mResolveClickDiag = "";
    private volatile String mPageStateDiag = "";
    private long mPageStateAt;
    private int mPageStateGen;
    private long mVerifyNotifyAt;
    private long mPushWaitStartedAt;
    private boolean mResolveRetried;
    /** 读页状态（2 秒节流）：验证弹窗出现时提示用户回浏览器完成（不自动过验证），
     * 并回调延长等待——站方验证通过后会自行重试原请求，流随后嗅到/捕获。 */
    private void readPageState(Runnable onVerify) {
        long now = System.currentTimeMillis();
        if (now - mPageStateAt < 2000 || mBinding == null || mBinding.web == null) return;
        mPageStateAt = now;
        final int gen = mPageStateGen;
        try {
            mBinding.web.evaluateJavascript(PAGE_STATE_JS, v -> {
                if (v == null || gen != mPageStateGen) return;
                String st = v.replace("\"", "");
                if (!st.isEmpty() && !"null".equals(st)) mPageStateDiag = st;
                if (st.contains("verify=1")) {
                    if (mMfCapUntil > 0) {
                        mMfCapUntil = Math.max(mMfCapUntil, now + 60000);
                        try { mBinding.web.evaluateJavascript(
                                "try{if(window.__museMfCap)window.__museMfCap.until=Math.max(window.__museMfCap.until,Date.now()+60000);if(window.__museMfCap.armRestore)window.__museMfCap.armRestore();}catch(e){}", null);
                        } catch (Throwable ignored) {}
                    }
                    logResolveDiag("verify-gate", -9);
                    if (now - mVerifyNotifyAt > 30000) {
                        mVerifyNotifyAt = now;
                        Notify.show("站点需要完成验证，请回浏览器完成，完成后自动继续");
                    }
                    if (onVerify != null) onVerify.run();
                }
            });
        } catch (Throwable ignored) {}
    }
    private volatile int mResolveSegReqs = 0;
    private volatile int mResolveSegBase = 0;
    private volatile String mResolveSegHost = "";
    private volatile String mResolveDiagLastKey = "";
    private volatile String mPushPnlSeedState = "";
    private volatile String mPushPnlSeedTarget = "";
    private volatile long mMfReadyContinueAt = 0;
    private volatile Runnable mPushWaitDelayed = null;
    private static volatile long sBrowserOnlyAt = 0;
    private static volatile String sBrowserOnlyPage = "";
    private static volatile String sBrowserOnlyEpId = "";
    private static volatile int sBrowserOnlySeq = 0;

    /** 加密清单类失败标记：VideoActivity 消费后给明确提示。绑集页全址/集 id +
     * 序号（新一轮 resolve 武装即作废旧标记）+ 20 秒过期，别的集普通失败不误消费。 */
    public static boolean consumeBrowserOnly(String pageUrl, String epId) {
        long at = sBrowserOnlyAt;
        if (at == 0 || System.currentTimeMillis() - at > 20000) return false;
        String markedPage = sBrowserOnlyPage;
        String markedEp = sBrowserOnlyEpId;
        boolean epOk = !TextUtils.isEmpty(markedEp) && markedEp.equals(epId);
        boolean pageOk = !TextUtils.isEmpty(markedPage) && !TextUtils.isEmpty(pageUrl)
                && normFullPage(markedPage).equals(normFullPage(pageUrl));
        boolean bound = !TextUtils.isEmpty(markedEp) && !TextUtils.isEmpty(markedPage)
                ? (epOk && pageOk) : (epOk || pageOk);
        if (!bound) return false;
        sBrowserOnlyAt = 0;
        sBrowserOnlyPage = "";
        sBrowserOnlyEpId = "";
        return true;
    }

    private static String normFullPage(String url) {
        if (url == null) return "";
        int h = url.indexOf('#');
        String s = h >= 0 ? url.substring(0, h) : url;
        return s.replaceAll("/+$", "");
    }

    private void markBrowserOnly(String where, String targetPage, String epId) {
        sBrowserOnlySeq++;
        sBrowserOnlyAt = System.currentTimeMillis();
        sBrowserOnlyPage = targetPage == null ? "" : targetPage;
        sBrowserOnlyEpId = epId == null ? "" : epId;
        logResolveDiag(where + "-browser-only", -9);
    }

    /** 一行脱敏诊断：click/epSt/嗅流 host/清单形态+试取+评分+指纹/候选数/歧义/
     * 分片数/cap 与 click 时间戳，不记完整 URL/token/cookie。 */
    private void logResolveDiag(String where, int epSt) {
        try {
            String sniffHost = mPushLastSniff == null || mPushLastSniff.isEmpty() ? "-" : clickHostOf(mPushLastSniff);
            int candN;
            synchronized (mMfCands) { candN = mMfCands.size(); }
            String key = where + "|" + mResolveClickDiag + "|" + epSt + "|" + sniffHost + "|"
                    + mMfCapForm + "|" + mMfCapTrial + "|" + mResolveSegReqs + "|" + mMfCapScore
                    + "|" + mMfCapFp + "|" + candN + "|" + mMfAmbiguous + "|" + mMfCapAt + "|" + mMfClickAt + "|" + mPageStateDiag;
            if (key.equals(mResolveDiagLastKey)) return;
            mResolveDiagLastKey = key;
            DebugLogStore.add(LogCategory.PLAY, "WebPlay",
                    "push resolve-diag where=" + where + " click=" + (mResolveClickDiag.isEmpty() ? "-" : mResolveClickDiag)
                            + " epSt=" + epSt + " sniffHost=" + sniffHost
                            + " mf=" + (mMfCapForm.isEmpty() ? "-" : mMfCapForm) + "/" + mMfCapTrial
                            + " segHost=" + (mMfCapSegHost.isEmpty() ? mResolveSegHost : mMfCapSegHost)
                            + " segReqs=" + mResolveSegReqs + " segBase=" + mResolveSegBase
                            + " mfScore=" + mMfCapScore + " fp=" + (mMfCapFp.isEmpty() ? "-" : mMfCapFp)
                            + " cands=" + candN + " amb=" + (mMfAmbiguous ? 1 : 0)
                            + " capAt=" + mMfCapAt + " clickAt=" + mMfClickAt
                            + " page=" + (mPageStateDiag.isEmpty() ? "-" : mPageStateDiag), false);
        } catch (Throwable ignored) {}
    }

    private static String museManifestCaptureJs(String windowId, long seedClickAt) {
        String id = windowId.replace("\\", "\\\\").replace("'", "\\'");
        return "(function(){try{var W=window;var ID='" + id
            + "';var SEED=" + seedClickAt + ";\n"
            + "var old=W.__museMfCap;\n"
            + "if(old){old.dead=1;try{for(var k in old.timers)if(old.timers[k])clearTimeout(old.timers[k]);}catch(e){}\n"
            + "try{if(old.restoreTimer)clearTimeout(old.restoreTimer);}catch(e){}old.best={};old.timers={};old.tdMap=null;}\n"
            + "W.__museMfClickAt=SEED;\n"
            + "var cap={id:ID,until:Date.now()+50000,n:0,seen:{},best:{},timers:{},\n"
            + "tdMap:(typeof WeakMap==='function'?new WeakMap():null),restoreTimer:0,dead:0};\n"
            + "W.__museMfCap=cap;\n"
            + "function cur(){return W.__museMfCap;}\n"
            + "function act(){var c=cur();return !!c&&!c.dead&&Date.now()<c.until&&c.n<8;}\n"
            + "function snapClick(){return W.__museMfClickAt||-1;}\n"
            + "function snap(){try{if(!act())return null;var c=cur();\n"
            + "return {wid:c.id,click:snapClick()};}catch(e){return null;}}\n"
            + "function isMf(t){if(typeof t!=='string'||t.length<8||t.length>600000)return false;var i=0;\n"
            + "while(i<16&&i<t.length&&t.charCodeAt(i)<=32)i++;return t.slice(i,i+7)==='#EXTM3U';}\n"
            + "function h32(s){var h=5381;for(var i=0;i<s.length;i++)h=((h<<5)+h+s.charCodeAt(i))|0;return (h>>>0).toString(16);}\n"
            + "function mfKey(t){var ls=t.split(/\\r?\\n/),head=[];\n"
            + "for(var i=0;i<ls.length&&head.length<8;i++){var s=ls[i].trim();if(!s)continue;head.push(s);\n"
            + "if(s.charAt(0)!=='#')break;}return h32(head.join('\\n'));}\n"
            + "function lineOk(s,partial){if(!s)return true;\n"
            + "if(s.charAt(0)==='#')return /^#EXT[A-Z0-9-]*(:.*)?$/.test(s)||(partial&&/^#E(X(T[A-Z0-9-]*)?)?$/.test(s));\n"
            + "return !/[\\s<>{}\\[\\]\"']/.test(s);}\n"
            + "function isMfChunk(t,buf){if(typeof t!=='string'||!t||t.length>600000)return false;\n"
            + "var unclosed=!!buf&&buf.charAt(buf.length-1)!=='\\n';\n"
            + "var c0=t.charAt(0);\n"
            + "if(!unclosed&&(c0==='<'||c0==='{'||c0==='['))return false;\n"
            + "if(!unclosed&&t.slice(0,4)!=='#EXT'&&t.indexOf('\\n#EXT')<0)return false;\n"
            + "var ls=t.split('\\n'),hasTag=false;\n"
            + "for(var i=0;i<ls.length;i++){var s=ls[i].replace(/\\r$/,'').trim();\n"
            + "var partial=(i===ls.length-1&&t.charAt(t.length-1)!=='\\n');\n"
            + "if(i===0&&unclosed){var bl=buf.slice(buf.lastIndexOf('\\n')+1);var comb=(bl+s).trim();\n"
            + "if(!lineOk(comb,partial&&ls.length===1))return false;\n"
            + "if(comb.slice(0,4)==='#EXT')hasTag=true;continue;}\n"
            + "if(!s)continue;\n"
            + "if(!lineOk(s,partial))return false;\n"
            + "if(s.slice(0,4)==='#EXT')hasTag=true;}\n"
            + "return hasTag||unclosed;}\n"
            + "function restore(){try{var o=W.__museMfOrig;if(!o)return;\n"
            + "if(W.Blob===o.wrapBlob)W.Blob=o.Blob;\n"
            + "if(W.fetch===o.wrapFetch)W.fetch=o.fetch;\n"
            + "if(W.btoa===o.wrapBtoa)W.btoa=o.btoa;\n"
            + "if(W.URL&&W.URL.createObjectURL===o.wrapCreate)W.URL.createObjectURL=o.createObjectURL;\n"
            + "if(o.TD&&o.TD.prototype.decode===o.wrapDecode)o.TD.prototype.decode=o.decode;\n"
            + "if(o.XP&&o.XP.send===o.wrapSend)o.XP.send=o.send;\n"
            + "if(o.MP&&o.srcDesc){var curD=Object.getOwnPropertyDescriptor(o.MP,'src');\n"
            + "if(curD&&curD.set===o.wrapSrcSet)Object.defineProperty(o.MP,'src',o.srcDesc);}\n"
            + "W.__museMfHook=0;W.__museMfOrig=null;}catch(e){}}\n"
            + "function disarmCap(c){try{if(!c)return;c.dead=1;\n"
            + "for(var k in c.timers)if(c.timers[k])clearTimeout(c.timers[k]);\n"
            + "c.timers={};c.best={};c.tdMap=null;\n"
            + "if(c.restoreTimer){clearTimeout(c.restoreTimer);c.restoreTimer=0;}\n"
            + "if(cur()===c)restore();}catch(e){}}\n"
            + "cap.disarm=function(){disarmCap(cap);};\n"
            + "cap.armRestore=function(){try{if(cap.restoreTimer)clearTimeout(cap.restoreTimer);}catch(e){}cap.restoreTimer=setTimeout(function(){if(cur()!==cap)return;if(Date.now()>=cap.until)disarmCap(cap);else cap.armRestore();},50100);};cap.armRestore();\n"
            + "function send(e,form){try{var c=cur();if(!c||c.dead||e.wid!==c.id||c.n>=8)return;var t=e.t;\n"
            + "var dk=mfKey(t)+'|'+t.length+'|'+h32(t)+'|'+(e.click>0?e.click:0);\n"
            + "if(c.seen[dk])return;c.seen[dk]=1;c.n++;var b=W.museClickGuard;\n"
            + "if(b&&b.mark)b.mark(t,location.href,form+'|'+c.id+'|'+e.ts+'|'+e.click+'|'+(e.base||location.href),'manifest');\n"
            + "if(c.n>=8)disarmCap(c);}catch(e){}}\n"
            + "function rep(t,form,base,imm,sn){try{if(sn===null||!act()||!isMf(t))return;var c=cur();\n"
            + "if(sn&&sn.wid!==c.id)return;\n"
            + "var ent={t:t,ts:Date.now(),click:sn?sn.click:(W.__museMfClickAt||0),\n"
            + "base:base||location.href,wid:c.id};\n"
            + "var dk=form+'|'+mfKey(t);var oldE=c.best[dk];\n"
            + "if(imm){if(oldE&&oldE.click>ent.click){send(ent,form);return;}\n"
            + "if(c.timers[dk])clearTimeout(c.timers[dk]);c.timers[dk]=0;c.best[dk]=null;send(ent,form);return;}\n"
            + "if(!oldE||ent.click>oldE.click||(ent.click===oldE.click&&t.length>=oldE.t.length))c.best[dk]=ent;\n"
            + "if(c.timers[dk])clearTimeout(c.timers[dk]);\n"
            + "c.timers[dk]=setTimeout(function(){c.timers[dk]=0;var b=c.best[dk];c.best[dk]=null;\n"
            + "if(b&&cur()===c&&!c.dead&&b.wid===c.id)send(b,form);},450);}catch(e){}}\n"
            + "function repData(v){try{if(typeof v!=='string'||v.length>820000||v.slice(0,5)!=='data:')return;\n"
            + "var c=v.indexOf(',');if(c<0)return;var meta=v.slice(5,c),body=v.slice(c+1);\n"
            + "if(!/mpegurl/i.test(meta)&&body.slice(0,10)!=='I0VYVE0zVU'&&body.slice(0,9)!=='%23EXTM3U')return;\n"
            + "var t='';if(/;base64/i.test(meta))t=decodeURIComponent(escape(atob(body)));else t=decodeURIComponent(body);\n"
            + "rep(t,'datauri',location.href,t.indexOf('#EXT-X-ENDLIST')>=0);}catch(e){}}\n"
            + "function hookTD(o){try{var TD=W.TextDecoder;o.TD=TD;\n"
            + "if(TD&&TD.prototype&&TD.prototype.decode){var od=TD.prototype.decode;o.decode=od;\n"
            + "var wrapDecode=function(){var r=od.apply(this,arguments);\n"
            + "try{if(act()&&typeof r==='string'&&r.length>0&&r.length<=600000){var c=cur();var now=Date.now();\n"
            + "var key=(this&&(typeof this==='object'||typeof this==='function'))?this:null;\n"
            + "var st=key&&c.tdMap?c.tdMap.get(key):null;\n"
            + "if(!st||st.wid!==c.id){st={wid:c.id,buf:'',chunks:0,at:0,click:-1};\n"
            + "if(key&&c.tdMap)c.tdMap.set(key,st);}\n"
            + "if(st.buf&&now-st.at>15000){st.buf='';st.chunks=0;st.click=-1;}\n"
            + "if(isMf(r)){if(r.indexOf('#EXT-X-ENDLIST')>=0){st.buf='';st.chunks=0;st.click=-1;\n"
            + "rep(r,'textdecoder',location.href,true,{wid:c.id,click:snapClick()});}\n"
            + "else{st.buf=r;st.chunks=1;st.at=now;st.click=snapClick();\n"
            + "rep(r,'textdecoder',location.href,false,{wid:c.id,click:st.click});}}\n"
            + "else if(st.buf&&isMfChunk(r,st.buf)){\n"
            + "if(st.chunks>=256||st.buf.length+r.length>600000){st.buf='';st.chunks=0;st.click=-1;}\n"
            + "else{st.buf+=r;st.chunks++;st.at=now;\n"
            + "if(st.buf.indexOf('#EXT-X-ENDLIST')>=0){var full=st.buf;var sn={wid:c.id,click:st.click};\n"
            + "st.buf='';st.chunks=0;st.click=-1;rep(full,'textdecoder',location.href,true,sn);}\n"
            + "else rep(st.buf,'textdecoder',location.href,false,{wid:c.id,click:st.click});}}\n"
            + "else if(!st.buf&&r.length<8&&'#EXTM3U'.indexOf(r.replace(/^\\s+/,''))===0){st.buf=r;st.chunks=1;st.at=now;st.click=snapClick();}\n"
            + "}}catch(e){}return r;};\n"
            + "o.wrapDecode=wrapDecode;TD.prototype.decode=wrapDecode;}}catch(e){}}\n"
            + "function hookBlob(o){try{var OB=W.Blob;o.Blob=OB;\n"
            + "if(typeof OB==='function'){var NB=function(parts,opts){\n"
            + "try{if(act()&&parts&&parts.length&&parts.length<=64){var joined='',allOk=true,total=0;\n"
            + "for(var i=0;i<parts.length;i++){var p=parts[i];\n"
            + "if(typeof p==='string'){total+=p.length;if(total>600000){allOk=false;break;}joined+=p;}\n"
            + "else if(p&&(p instanceof ArrayBuffer||(typeof ArrayBuffer!=='undefined'&&ArrayBuffer.isView&&ArrayBuffer.isView(p)))){\n"
            + "var bytes=p instanceof ArrayBuffer?new Uint8Array(p):new Uint8Array(p.buffer,p.byteOffset,p.byteLength);\n"
            + "total+=bytes.length;if(total>600000){allOk=false;break;}\n"
            + "var dec=new TextDecoder();joined+=o.decode?o.decode.call(dec,bytes):dec.decode(bytes);}\n"
            + "else{allOk=false;break;}}\n"
            + "if(allOk)rep(joined,'blob',location.href,joined.indexOf('#EXT-X-ENDLIST')>=0);}}catch(e){}return new OB(parts,opts);};\n"
            + "NB.prototype=OB.prototype;try{Object.setPrototypeOf(NB,OB);}catch(e){}o.wrapBlob=NB;W.Blob=NB;}}catch(e){}}\n"
            + "function hookCreate(o){try{if(W.URL&&W.URL.createObjectURL){var oc=W.URL.createObjectURL;o.createObjectURL=oc;\n"
            + "var wrapCreate=function(obj){var sn=snap();var u=oc.apply(W.URL,arguments);\n"
            + "try{if(sn&&obj&&typeof obj.text==='function'&&obj.size>7&&obj.size<=600000\n"
            + "&&(!obj.type||/mpegurl|text/i.test(obj.type)))obj.text().then(function(t){\n"
            + "rep(t,'bloburl',location.href,t.indexOf('#EXT-X-ENDLIST')>=0,sn);},function(){});}catch(e){}return u;};\n"
            + "o.wrapCreate=wrapCreate;W.URL.createObjectURL=wrapCreate;}}catch(e){}}\n"
            + "function hookBtoa(o){try{var ob=W.btoa;o.btoa=ob;\n"
            + "if(typeof ob==='function'){var wrapBtoa=function(s){try{if(act()&&isMf(s))rep(s,'btoa',location.href,s.indexOf('#EXT-X-ENDLIST')>=0);}catch(e){}\n"
            + "return ob.apply(W,arguments);};o.wrapBtoa=wrapBtoa;W.btoa=wrapBtoa;}}catch(e){}}\n"
            + "function hookFetch(o){try{var of=W.fetch;o.fetch=of;\n"
            + "if(typeof of==='function'){var wrapFetch=function(){var sn=snap();var p=of.apply(W,arguments);\n"
            + "try{if(sn)p.then(function(r){try{var c0=cur();\n"
            + "if(!c0||c0.dead||c0.id!==sn.wid||!r||!r.clone)return;var ct='';\n"
            + "try{ct=(r.headers&&r.headers.get('content-type'))||'';}catch(e){}\n"
            + "if(ct&&!/mpegurl|text\\/plain|octet-stream/i.test(ct))return;var cl=-1;\n"
            + "try{var clh=r.headers.get('content-length');if(clh!=null&&clh!=='')cl=parseInt(clh,10);}catch(e){}\n"
            + "if(cl>600000)return;var base=r.url||location.href;\n"
            + "var body=null;try{body=r.clone().body;}catch(e){}\n"
            + "if(!body||!body.getReader){\n"
            + "if(cl>=0&&cl<=600000&&(!/octet-stream/i.test(ct)||cl<=131072))\n"
            + "r.clone().text().then(function(t){rep(t,'fetch',base,t.indexOf('#EXT-X-ENDLIST')>=0,sn);},function(){});\n"
            + "return;}\n"
            + "var reader=body.getReader();var dec=null;try{dec=new TextDecoder();}catch(e){}\n"
            + "var text='',total=0,dead=false;\n"
            + "function step(){reader.read().then(function(res){try{\n"
            + "if(dead)return;\n"
            + "if(res.done){if(dec)text+=(o.decode?o.decode.call(dec):dec.decode());\n"
            + "rep(text,'fetch',base,text.indexOf('#EXT-X-ENDLIST')>=0,sn);return;}\n"
            + "total+=res.value?res.value.length:0;\n"
            + "if(total>600000){dead=true;try{reader.cancel();}catch(e){}return;}\n"
            + "text+=dec?(o.decode?o.decode.call(dec,res.value,{stream:true}):dec.decode(res.value,{stream:true})):'';\n"
            + "var head=text.replace(/^\\s+/,'');\n"
            + "if(head.length>0&&head.charAt(0)!=='#'){dead=true;try{reader.cancel();}catch(e){}return;}\n"
            + "if(head.length>=7&&head.slice(0,7)!=='#EXTM3U'){dead=true;try{reader.cancel();}catch(e){}return;}\n"
            + "var c1=cur();if(!c1||c1.dead||c1.id!==sn.wid){dead=true;try{reader.cancel();}catch(e){}return;}\n"
            + "step();}catch(e){}},function(){});}\n"
            + "step();}catch(e){}},function(){});}catch(e){}return p;};\n"
            + "o.wrapFetch=wrapFetch;W.fetch=wrapFetch;}}catch(e){}}\n"
            + "function hookXHR(o){try{var XP=W.XMLHttpRequest&&W.XMLHttpRequest.prototype;o.XP=XP;\n"
            + "if(XP&&XP.send){var xs=XP.send;o.send=xs;\n"
            + "var wrapSend=function(){var prevSnap=this.__museMfSnap;\n"
            + "try{this.__museMfSnap=snap();\n"
            + "if(!this.__museMfL){this.__museMfL=1;var x=this;\n"
            + "x.addEventListener('load',function(){try{var sn=x.__museMfSnap;\n"
            + "if(!sn||!(x.responseType===''||x.responseType==='text'))return;\n"
            + "var ct='';try{ct=x.getResponseHeader('content-type')||'';}catch(e){}\n"
            + "if(ct&&!/mpegurl|text\\/plain|octet-stream/i.test(ct))return;\n"
            + "var cl=-1;try{var clh=x.getResponseHeader('content-length');if(clh)cl=parseInt(clh,10);}catch(e){}\n"
            + "if(cl>600000)return;var t=x.responseText||'';\n"
            + "rep(t,'xhr',x.responseURL||location.href,t.indexOf('#EXT-X-ENDLIST')>=0,sn);}catch(e){}});}}catch(e){}\n"
            + "try{return xs.apply(this,arguments);}catch(e){this.__museMfSnap=prevSnap;throw e;}};\n"
            + "o.wrapSend=wrapSend;XP.send=wrapSend;}}catch(e){}}\n"
            + "function hookSrc(o){try{var MP=W.HTMLMediaElement&&W.HTMLMediaElement.prototype;o.MP=MP;\n"
            + "var pd=MP&&Object.getOwnPropertyDescriptor(MP,'src');o.srcDesc=pd;\n"
            + "if(pd&&pd.set&&pd.configurable){var wrapSrcSet=function(v){try{if(act())repData(v);}catch(e){}return pd.set.call(this,v);};\n"
            + "o.wrapSrcSet=wrapSrcSet;\n"
            + "Object.defineProperty(MP,'src',{configurable:true,enumerable:pd.enumerable,get:pd.get,set:wrapSrcSet});}}catch(e){}}\n"
            + "function staleTD(o){try{return !o.wrapDecode||!W.TextDecoder\n"
            + "||!W.TextDecoder.prototype||W.TextDecoder.prototype.decode!==o.wrapDecode;}catch(e){return true;}}\n"
            + "function staleSrc(o){try{if(!o.wrapSrcSet)return true;\n"
            + "var MP=W.HTMLMediaElement&&W.HTMLMediaElement.prototype;\n"
            + "if(!MP)return true;\n"
            + "var d=Object.getOwnPropertyDescriptor(MP,'src');\n"
            + "return !d||d.set!==o.wrapSrcSet;}catch(e){return true;}}\n"
            + "if(W.__museMfHook&&W.__museMfOrig){var o0=W.__museMfOrig;\n"
            + "if(staleTD(o0))hookTD(o0);\n"
            + "if(W.Blob!==o0.wrapBlob)hookBlob(o0);\n"
            + "if(!W.URL||W.URL.createObjectURL!==o0.wrapCreate)hookCreate(o0);\n"
            + "if(W.btoa!==o0.wrapBtoa)hookBtoa(o0);\n"
            + "if(W.fetch!==o0.wrapFetch)hookFetch(o0);\n"
            + "try{var XP0=W.XMLHttpRequest&&W.XMLHttpRequest.prototype;\n"
            + "if(!XP0||XP0.send!==o0.wrapSend)hookXHR(o0);}catch(e){}\n"
            + "if(staleSrc(o0))hookSrc(o0);\n"
            + "return 'armed';}\n"
            + "W.__museMfHook=1;var orig={};W.__museMfOrig=orig;\n"
            + "hookTD(orig);hookBlob(orig);hookCreate(orig);hookBtoa(orig);\n"
            + "hookFetch(orig);hookXHR(orig);hookSrc(orig);\n"
            + "return 'armed';}catch(e){return 'err';}})()";
    }
    /** 武装清单捕获窗口；新窗口作废旧捕获/候选/基线/旧 browserOnly 标记。
     * 导航落地（pageresolve-landed）无条件重武装清旧，落地时刻即身份确认时刻：
     * Java mMfClickAt 与页内 __museMfClickAt（SEED）同种武装时刻，落地窗口内
     * 发起的 fetch/TD 快照 click=武装时刻而非 -1，落地捕获可交付。 */
    private void armManifestCapture(String reason) {
        String id = reason + "-" + System.currentTimeMillis() + "-" + (int) (Math.random() * 100000);
        mMfCapWindowId = id;
        mMfCapReason = reason;
        mMfArmAt = System.currentTimeMillis();
        mMfCapUntil = mMfArmAt + 50000;
        synchronized (mMfCands) { mMfCands.clear(); }
        mMfCur = null;
        mMfAmbiguous = false;
        syncMfMirror();
        mMfCapTrialGen++;
        mMfBaselineFps.clear();
        mMfCurTargetAtArm = false;
        mResolveClickDiag = "";
        mMfClickAt = "pageresolve-landed".equals(reason) ? mMfArmAt : 0;
        mResolveSegReqs = 0;
        mResolveSegBase = 0;
        mResolveSegHost = "";
        sBrowserOnlyAt = 0;
        sBrowserOnlyPage = "";
        sBrowserOnlyEpId = "";
        try {
            if (mBinding != null && mBinding.web != null)
                mBinding.web.evaluateJavascript(museManifestCaptureJs(id,
                        "pageresolve-landed".equals(reason) ? mMfArmAt : 0), null);
        } catch (Throwable ignored) {}
    }

    /** 主动 disarm（交付/超时/取消）：恢复原生 hook 引用、清 debounce/tdBuf，
     * 窗口截止清零使迟到捕获不入列；候选/镜像保留供诊断与 browserOnly 判定。 */
    private void disarmManifestCapture() {
        String wid = mMfCapWindowId;
        mMfCapUntil = 0;
        try {
            if (mBinding != null && mBinding.web != null && wid != null && !wid.isEmpty()) {
                String id = wid.replace("\\", "\\\\").replace("'", "\\'");
                mBinding.web.evaluateJavascript(
                        "(function(){try{var c=window.__museMfCap;"
                                + "if(c&&c.id==='" + id + "'&&c.disarm)c.disarm();}catch(e){}})()", null);
            }
        } catch (Throwable ignored) {}
    }

    private void syncMfMirror() {
        MfCand c = mMfCur;
        if (c == null) {
            mMfCapDataUri = ""; mMfCapFirstUrl = ""; mMfCapForm = ""; mMfCapSegHost = "";
            mMfCapAt = 0; mMfCapTrial = 0; mMfCapIsMaster = false; mMfCapKeyUrl = "";
            mMfCapMapUrl = ""; mMfCapFp = ""; mMfCapScore = 0; mMfCapTextLen = 0;
            mMfCapDuration = 0; mMfCapLive = false; mMfCapHosts = "";
            mMfCapHostsUnknown = false;
            return;
        }
        mMfCapDataUri = c.dataUri; mMfCapFirstUrl = c.firstUrl; mMfCapForm = c.form;
        mMfCapSegHost = c.segHost; mMfCapAt = c.at; mMfCapTrial = c.trial;
        mMfCapIsMaster = c.master; mMfCapKeyUrl = c.keyUrl; mMfCapMapUrl = c.mapUrl;
        mMfCapFp = c.fp; mMfCapScore = c.score; mMfCapTextLen = c.textLen;
        mMfCapDuration = c.duration; mMfCapLive = c.live; mMfCapHosts = c.hosts;
        mMfCapHostsUnknown = c.hostsUnknown;
    }

    /** 有效点集确认（点集 JS 回 clicked / seeding clicked / 轮询读回 clicked 时调用）。 */
    private void noteManifestClick() {
        if (mMfClickAt == 0) mMfClickAt = System.currentTimeMillis();
    }

    private void noteManifestClick(long ts) {
        long now = System.currentTimeMillis();
        if (ts <= 0 || ts < mMfArmAt || ts > now + 1000) return;
        if (mMfClickAt == 0 || ts < mMfClickAt) mMfClickAt = ts;
    }

    /** 轮询读回页内点集状态（lazy 定时器点集后 Java 侧不再死等/重复点）：
     * 更新 diag，clicked 时按页内时间戳记点集时刻。旧窗口状态（ts 早于武装）不认。 */
    private void readPnlClickState(boolean seed) {
        try {
            if (mBinding == null || mBinding.web == null) return;
            final String wid = mMfCapWindowId;
            mBinding.web.evaluateJavascript(
                    "(window.__musePnlClickState||'')+'|mfclick='+(window.__museMfClickAt||0)", v -> {
                if (!wid.equals(mMfCapWindowId) || v == null) return;
                String r = v.replace("\"", "").trim();
                if (r.isEmpty() || r.startsWith("|mfclick=")) return;
                long ts = 0;
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\|ts=(\\d+)").matcher(r);
                if (m.find()) ts = parseLongSafe(m.group(1));
                if (ts < mMfArmAt) return; // 旧状态（ts 早于武装/无 ts）不认（终审 D）
                String state = r.replaceAll("\\|mfclick=\\d+$", "");
                mResolveClickDiag = state;
                if (seed || "pushwait".equals(mMfCapReason)) mPushPnlSeedState = state;
                if (state.startsWith("clicked")) {
                    long mfClick = 0;
                    java.util.regex.Matcher mm = java.util.regex.Pattern.compile("mfclick=(\\d+)").matcher(r);
                    if (mm.find()) mfClick = parseLongSafe(mm.group(1));
                    noteManifestClick(ts > 0 ? ts : mfClick);
                    if (mMfClickAt == 0) noteManifestClick();
                }
            });
        } catch (Throwable ignored) {}
    }

    /** 点推等待 seeding：同目标 pending 不重 seeding/不重武装；重 seeding 前先读
     * clickState，lazy 已 clicked 只更新状态不重复点。 */
    private void seedPushPnl(boolean first) {
        try {
            String target = probeCurPnlId();
            if (target == null || target.isEmpty()) return;
            String[] pp = musePnlParts(target);
            if (pp == null) return;
            if (first) {
                armManifestCapture("pushwait");
                // seeding 点的是当前集：点前 cur 即目标，基线不扣（终审 B）。
                mMfCurTargetAtArm = true;
                mPushPnlSeedState = "";
                mPushPnlSeedTarget = target;
                clickSeedPnl(pp, target);
                return;
            }
            if (mPushPnlSeedState.startsWith("clicked")) return;
            if (mBinding == null || mBinding.web == null) return;
            final String wid = mMfCapWindowId;
            mBinding.web.evaluateJavascript(
                    "(window.__musePnlClickState||'')+'|mfclick='+(window.__museMfClickAt||0)", v -> {
                if (!wid.equals(mMfCapWindowId)) return;
                if (!target.equals(mPushPnlSeedTarget)) {
                    // seeding 目标已变（等待中 cur 换集）：重武装清旧候选/基线再点。
                    armManifestCapture("pushwait");
                    mMfCurTargetAtArm = true;
                    mPushPnlSeedState = "";
                    mPushPnlSeedTarget = target;
                    String[] pp3 = musePnlParts(target);
                    if (pp3 != null) clickSeedPnl(pp3, target);
                    return;
                }
                String r = v == null ? "" : v.replace("\"", "").trim();
                String state = r.replaceAll("\\|mfclick=\\d+$", "");
                long ts = 0;
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\|ts=(\\d+)").matcher(state);
                if (m.find()) ts = parseLongSafe(m.group(1));
                boolean fresh = ts >= mMfArmAt && target.equals(mPushPnlSeedTarget);
                if (fresh && !state.isEmpty()) {
                    mResolveClickDiag = state;
                    mPushPnlSeedState = state;
                }
                if (fresh && state.startsWith("clicked")) {
                    noteManifestClick(ts);
                    if (mMfClickAt == 0) noteManifestClick();
                    logResolveDiag("pushwait-seed", -9);
                    return;
                }
                if (fresh && state.startsWith("pending") && target.equals(mPushPnlSeedTarget)) {
                    logResolveDiag("pushwait-seed-pending", -9);
                    return;
                }
                if (System.currentTimeMillis() > mMfCapUntil) {
                    armManifestCapture("pushwait");
                    mMfCurTargetAtArm = true;
                }
                mPushPnlSeedTarget = target;
                String[] pp2 = musePnlParts(target);
                if (pp2 != null) clickSeedPnl(pp2, target);
            });
        } catch (Throwable ignored) {}
    }

    private void clickSeedPnl(String[] pp, String target) {
        try {
            final String wid = mMfCapWindowId;
            mBinding.web.evaluateJavascript(musePnlClickJs(pp[0], pp[1]), v -> {
                // 回调绑窗口 id + 目标集，旧窗口/旧目标回调不写状态（终审 D）。
                if (!wid.equals(mMfCapWindowId) || !target.equals(mPushPnlSeedTarget)) return;
                String r = v == null ? "" : v.replace("\"", "");
                long ts = 0;
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\|ts=(\\d+)").matcher(r);
                if (m.find()) ts = parseLongSafe(m.group(1));
                if (ts > 0 && ts < mMfArmAt) return;
                mPushPnlSeedState = r;
                mResolveClickDiag = r;
                if (r.startsWith("clicked")) {
                    noteManifestClick(ts);
                    if (mMfClickAt == 0) noteManifestClick();
                }
                logResolveDiag("pushwait-seed", -9);
            });
        } catch (Throwable ignored) {}
    }

    /** JS 桥报回清单文本：窗口/页身份/点后校验、完整性门、多候选裁决后试取。 */
    private void onManifestCaptured(String text, String docUrl, String attrs) {
        try {
            if (text == null || attrs == null) return;
            String[] ap = attrs.split("\\|", 5);
            if (ap.length < 2) return;
            String form = ap[0];
            String id = ap[1];
            long capTs = ap.length > 2 ? parseLongSafe(ap[2]) : 0;
            long clickTs = ap.length > 3 ? parseLongSafe(ap[3]) : 0;
            String respBase = ap.length > 4 ? ap[4] : "";
            if (!id.equals(mMfCapWindowId) || System.currentTimeMillis() > mMfCapUntil + 5000) return;
            if (!TextUtils.isEmpty(docUrl) && !TextUtils.isEmpty(mPushPageUrl)
                    && !pushPageIdentity(docUrl).equals(pushPageIdentity(mPushPageUrl))
                    && !sameSite(clickHostOf(docUrl), clickHostOf(mPushPageUrl))) return;
            String t = text.replaceFirst("^\\uFEFF", "").replaceFirst("^\\s+", "");
            if (!t.startsWith("#EXTM3U") || t.length() > 600000) return;
            if (!manifestComplete(t, form)) {
                logResolveDiag("mf-incomplete", -9);
                return;
            }
            String base = respBase.startsWith("http://") || respBase.startsWith("https://")
                    ? respBase : (!TextUtils.isEmpty(docUrl) ? docUrl : mPushPageUrl);
            String[] analyzed = analyzeManifest(t, base);
            long now = System.currentTimeMillis();
            long capAt = capTs > 0 ? capTs : now;
            boolean afterClick;
            if (clickTs < 0) {
                // 有快照且发起/建 buf 时未点集（编码 -1）：响应/续接时刻 capAt
                // 再晚也不回落与当前点集时刻比较，只记基线（v6 终审 P1-1）；
                // baselineExempt（点前 cur 即目标）下方保留。
                afterClick = false;
            } else if (clickTs >= mMfArmAt && clickTs > 0) {
                afterClick = capAt >= clickTs - 50;
                if (afterClick) noteManifestClick(clickTs);
            } else {
                // 同步形 clickTs=0（无快照）：捕获时刻即产生时刻，可与 Java
                // 已知点集/落地时刻比较。
                afterClick = mMfClickAt > 0 && capAt >= mMfClickAt - 50;
            }
            // 点前 cur 即目标（pushwait seeding）：点前捕获就是目标集，不扣基线。
            boolean baselineExempt = mMfCurTargetAtArm && !afterClick;
            if (baselineExempt) afterClick = true;
            if (!afterClick) {
                // 点集前捕获（旧集/广告预载）只记基线指纹，永不交付（复审 P1-1）。
                if (analyzed != null) mMfBaselineFps.add(analyzed[6]);
                logResolveDiag("mf-baseline", -9);
                return;
            }
            if (analyzed == null) {
                // analyze 拒为不结论（复审 P1-4）：不抑制 fallback，不冒充硬证据。
                synchronized (mMfCands) {
                    if (mMfCands.isEmpty()) {
                        mMfCapForm = form;
                        mMfCapAt = now;
                        mMfCapTrial = 4;
                    }
                }
                logResolveDiag("mf-analyze-fail", -9);
                return;
            }
            if (!baselineExempt && mMfBaselineFps.contains(analyzed[6])) {
                logResolveDiag("mf-baseline-hit", -9);
                return;
            }
            MfCand cand = new MfCand();
            cand.dataUri = analyzed[0];
            cand.firstUrl = analyzed[1];
            cand.form = form;
            cand.segHost = clickHostOf(analyzed[1]);
            cand.master = "1".equals(analyzed[2]);
            cand.keyUrl = analyzed[3];
            cand.mapUrl = analyzed[4];
            cand.score = parseIntSafe(analyzed[5]);
            cand.fp = analyzed[6];
            cand.live = "1".equals(analyzed[7]);
            cand.duration = parseDoubleSafe(analyzed[8]);
            cand.lineage = analyzed[9];
            cand.endList = "1".equals(analyzed[10]);
            cand.adForm = "1".equals(analyzed[11]);
            cand.hasMap = "1".equals(analyzed[12]);
            cand.hosts = analyzed.length > 13 ? analyzed[13] : "";
            cand.hostsUnknown = "*".equals(cand.hosts);
            cand.keyList = analyzed.length > 15 ? analyzed[15] : cand.keyUrl;
            cand.mapList = analyzed.length > 16 ? analyzed[16] : cand.mapUrl;
            cand.uriList = analyzed.length > 17 ? analyzed[17] : "";
            cand.baselineExempt = baselineExempt;
            cand.textLen = t.length();
            cand.at = now;
            cand.capTs = capAt;
            // 候选 clickTs 记有效点集/落地时刻（同步形 0 以 Java 已知时刻归一），
            // 交付门只认 cand.clickTs，不再以 capTs 回落全局点集时刻。
            cand.clickTs = baselineExempt ? clickTs
                    : (clickTs >= mMfArmAt && clickTs > 0 ? clickTs : mMfClickAt);
            boolean added;
            synchronized (mMfCands) {
                added = addMfCandidateLocked(cand);
                pruneMfCandidatesLocked();
                syncMfMirror();
            }
            logResolveDiag(added ? "mf-captured" : "mf-cand-held", -9);
            if (added) trialManifest(cand);
            if (mBinding != null && mBinding.web != null) mBinding.web.post(this::onManifestReady);
        } catch (Throwable ignored) {}
    }

    /** lineage 前缀超集证明：a 的分片序列是 b 的真前缀（b 更完整）。 */
    private static boolean seqStrictPrefix(String a, String b) {
        return a != null && b != null && !a.isEmpty() && b.length() > a.length()
                && b.startsWith(a + ",");
    }

    private static boolean seqPrefixOrEqual(String a, String b) {
        return a != null && b != null && !a.isEmpty()
                && (a.equals(b) || seqStrictPrefix(a, b));
    }

    /** 多候选裁决（终审 A）：评分不单独换集。removeIf 只认 trial3 硬失败；
     * lineage 替换须分片序列前缀超集证明（旧候选已 trial2 可播时不先删，
     * 等新候选试通后 prune 再剪）；同 fp 取更完整版（旧已可播且新非 ENDLIST
     * 增益时保留旧）。返回新候选是否入列（需试取）。 */
    private boolean addMfCandidateLocked(MfCand cand) {
        for (MfCand old : mMfCands) {
            if (old.fp.equals(cand.fp)) {
                if (old.trial == 2 && !(cand.endList && !old.endList)) return false;
                if (cand.textLen <= old.textLen && old.trial != 3) return false;
                mMfCands.remove(old);
                mMfCands.add(cand);
                return true;
            }
        }
        for (MfCand old : new java.util.ArrayList<>(mMfCands)) {
            if (seqStrictPrefix(cand.lineage, old.lineage) && old.trial != 3) {
                // 新候选是旧候选的真子集（更不完整）：不入列，旧硬失败除外。
                return false;
            }
            if (seqStrictPrefix(old.lineage, cand.lineage)
                    && !(cand.adForm && !old.adForm) && old.trial != 2) {
                mMfCands.remove(old);
            }
        }
        // 只剪硬失败旧候选；广告形新候选不靠此路清场。
        if (!cand.adForm) mMfCands.removeIf(old -> old.trial == 3);
        mMfCands.add(cand);
        return true;
    }

    /** 支配剪枝（终审 A）：硬失败让位于非硬；adForm 仅自身 trial!=2 时
     * 让位于非广告（已试通的短清单不被未证/同证的长清单静默剪掉，两份
     * trial2 并存判歧义宁等）；ENDLIST supersede 仅同 lineage 前缀超集/
     * 旧广告/硬失败；lineage 超集剪子集（超集未试通且子集已试通时暂留）。
     * 剪后 >1 份即歧义。 */
    private void pruneMfCandidatesLocked() {
        if (mMfCands.size() > 1) {
            boolean hasNonHard = false;
            for (MfCand c : mMfCands) if (c.trial != 3) hasNonHard = true;
            if (hasNonHard) mMfCands.removeIf(c -> c.trial == 3);
        }
        if (mMfCands.size() > 1) {
            boolean hasNonAd = false;
            for (MfCand c : mMfCands) if (!c.adForm) hasNonAd = true;
            if (hasNonAd) mMfCands.removeIf(c -> c.adForm && c.trial != 2);
        }
        if (mMfCands.size() > 1) {
            mMfCands.removeIf(old -> {
                if (old.endList) return false;
                for (MfCand c : mMfCands) {
                    if (c == old || !c.endList) continue;
                    // 广告形 ENDLIST 不 supersede 非广告直播（旧已硬失败除外）。
                    if (c.adForm && !old.adForm && old.trial != 3) continue;
                    if (old.adForm || old.trial == 3) return true;
                    if (seqPrefixOrEqual(old.lineage, c.lineage)
                            && !(old.trial == 2 && c.trial != 2)) return true;
                }
                return false;
            });
        }
        if (mMfCands.size() > 1) {
            mMfCands.removeIf(old -> {
                for (MfCand c : mMfCands) {
                    if (c == old) continue;
                    if (seqStrictPrefix(old.lineage, c.lineage)
                            && !(c.adForm && !old.adForm)
                            && !(old.trial == 2 && c.trial != 2)) return true;
                }
                return false;
            });
        }
        MfCand pick = null;
        for (MfCand c : mMfCands) if (c.trial == 2 && !c.adForm) { pick = c; break; }
        if (pick == null) for (MfCand c : mMfCands) if (!c.adForm) { pick = c; break; }
        mMfCur = pick != null ? pick : (mMfCands.isEmpty() ? null : mMfCands.get(0));
        mMfAmbiguous = mMfCands.size() > 1;
    }

    private static long parseLongSafe(String s) {
        try { return Long.parseLong(s.trim()); } catch (Throwable e) { return 0; }
    }

    private static int parseIntSafe(String s) {
        try { return Integer.parseInt(s.trim()); } catch (Throwable e) { return 0; }
    }

    private static double parseDoubleSafe(String s) {
        try { return Double.parseDouble(s.trim()); } catch (Throwable e) { return 0; }
    }

    /** 完整性门：分片 TextDecoder 部分清单不冒充完整清单。master 须有变体 URI；
     * 媒体须 EXTINF+分片成对，VOD 须 ENDLIST；直播整文本来源接受无尾换行，
     * TextDecoder 续接直播须 ≥2 分片且换行收尾；TARGETDURATION+MEDIA-SEQUENCE
     * 单分片直播放行。 */
    private static boolean manifestComplete(String text, String form) {
        try {
            String up = text.toUpperCase(Locale.US);
            boolean master = up.contains("#EXT-X-STREAM-INF");
            boolean endList = up.contains("#EXT-X-ENDLIST");
            int extinf = 0;
            int segs = 0;
            boolean lastWasExtinf = false;
            for (String raw : text.split("\\r?\\n")) {
                String line = raw.trim();
                if (line.isEmpty()) continue;
                if (line.toUpperCase(Locale.US).startsWith("#EXTINF")) { extinf++; lastWasExtinf = true; }
                else if (!line.startsWith("#")) { segs++; lastWasExtinf = false; }
            }
            if (master) return segs >= 1;
            if (extinf == 0 || segs == 0 || lastWasExtinf) return false;
            if (endList) return segs >= 1;
            if (up.contains("#EXT-X-TARGETDURATION") && up.contains("#EXT-X-MEDIA-SEQUENCE")
                    && segs >= 1) return true;
            if ("textdecoder".equals(form))
                return segs >= 2 && (text.endsWith("\n") || text.endsWith("\r"));
            return segs >= 2;
        } catch (Throwable e) {
            return false;
        }
    }

    /** 清单 URI 绝对化：URI 行与 URI= 属性（双/单/无引号、空格形）对响应/页地址
     * 解析，只认 http/https（key 的 data: 保留）；任一 URI 非 URL 形/异 scheme、
     * 或 key 方法非 NONE/AES-128 整份拒。METHOD 带空格按解析值记 keyUrl。
     * 返回 {dataUri,首URI,master,keyUrl,mapUrl,score,fp,live,duration,lineage,
     * endList,adForm,hasMap,hosts,segSeq,keyList,mapList,uriList}。
     * fp = 全分片 scheme://host[:port]+路径（只剥 query，默认端口归一）+
     * key/map 锚哈希；lineage = 分片 scheme://host[:port]+路径哈希
     * 序列（前缀超集证明用）；hosts = 清单全部接收方 scheme://host[:port]
     * （分片/变体/key/map/其它 URI 属性，>64 个记 "*" 未知）；keyList/mapList
     * 为全部 distinct 锚（换行分隔），uriList 仅 master 变体清单（<=32）。 */
    private static String[] analyzeManifest(String text, String base) {
        try {
            java.net.URI baseUri = new java.net.URI(base);
            String[] lines = text.split("\\r?\\n");
            if (lines.length > 20000) return null;
            StringBuilder out = new StringBuilder(text.length() + 4096);
            String first = "";
            String keyUrl = "";
            String mapUrl = "";
            boolean master = false;
            boolean endList = false;
            boolean nestedPlaylist = false;
            int uriCount = 0;
            double duration = 0;
            java.util.List<String> segPaths = new java.util.ArrayList<>();
            java.util.List<String> keyUrls = new java.util.ArrayList<>();
            java.util.List<String> mapUrls = new java.util.ArrayList<>();
            java.util.List<String> uriUrls = new java.util.ArrayList<>();
            java.util.LinkedHashSet<String> hosts = new java.util.LinkedHashSet<>();
            java.util.regex.Pattern uriAttr = java.util.regex.Pattern.compile(
                    "URI\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^,\\s]+))",
                    java.util.regex.Pattern.CASE_INSENSITIVE);
            for (String raw : lines) {
                String line = raw.trim();
                if (line.isEmpty()) continue;
                if (line.startsWith("#")) {
                    String up = line.toUpperCase(Locale.US);
                    if (up.startsWith("#EXT-X-STREAM-INF") || up.startsWith("#EXT-X-I-FRAME-STREAM-INF")) master = true;
                    // 嵌套清单（音频 rendition/I-frame）的分片接收方不在本清单内，记未知。
                    if ((up.startsWith("#EXT-X-MEDIA") && up.contains("URI="))
                            || up.startsWith("#EXT-X-I-FRAME-STREAM-INF"))
                        nestedPlaylist = true;
                    if (up.startsWith("#EXT-X-ENDLIST")) endList = true;
                    if (up.startsWith("#EXTINF")) {
                        try {
                            String d = line.substring(7).replaceFirst("^:", "").split(",", 2)[0].trim();
                            duration += Double.parseDouble(d);
                        } catch (Throwable ignored) {}
                    }
                    boolean isKey = up.startsWith("#EXT-X-KEY") || up.startsWith("#EXT-X-SESSION-KEY");
                    boolean aesKey = false;
                    if (isKey) {
                        java.util.regex.Matcher mm = java.util.regex.Pattern.compile(
                                "METHOD\\s*=\\s*\"?([^,\"\\s]+)").matcher(up);
                        String method = mm.find() ? mm.group(1) : "";
                        if (!method.equals("NONE") && !method.equals("AES-128")) return null;
                        aesKey = method.equals("AES-128");
                    }
                    boolean isMap = up.startsWith("#EXT-X-MAP");
                    java.util.regex.Matcher m = uriAttr.matcher(line);
                    StringBuffer sb = new StringBuffer();
                    while (m.find()) {
                        String u = m.group(1) != null ? m.group(1)
                                : m.group(2) != null ? m.group(2) : m.group(3);
                        u = u == null ? "" : u.trim();
                        if (u.startsWith("data:")) {
                            if (!isKey) return null;
                            if (aesKey) {
                                if (keyUrl.isEmpty()) keyUrl = u;
                                if (!keyUrls.contains(u)) keyUrls.add(u);
                            }
                        } else {
                            String abs = resolveManifestUri(baseUri, u);
                            if (abs == null) return null;
                            addManifestHost(hosts, abs);
                            if (isKey && aesKey) {
                                if (keyUrl.isEmpty()) keyUrl = abs;
                                if (!keyUrls.contains(abs)) keyUrls.add(abs);
                            }
                            if (isMap) {
                                if (mapUrl.isEmpty()) mapUrl = abs;
                                if (!mapUrls.contains(abs)) mapUrls.add(abs);
                            }
                            u = abs;
                        }
                        m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement("URI=\"" + u + "\""));
                    }
                    m.appendTail(sb);
                    out.append(sb).append('\n');
                } else {
                    String abs = resolveManifestUri(baseUri, line);
                    if (abs == null) return null;
                    uriCount++;
                    if (first.isEmpty()) first = abs;
                    addManifestHost(hosts, abs);
                    segPaths.add(manifestSegId(abs));
                    if (uriUrls.size() < 64) uriUrls.add(abs);
                    out.append(abs).append('\n');
                }
            }
            if (uriCount == 0 || first.isEmpty()) return null;
            boolean live = !master && !endList;
            int score = master ? 1200 + Math.min(uriCount, 50) * 2
                    : live ? 900 + Math.min(uriCount, 100) * 2
                    : 1500 + (int) Math.min(duration, 7200) + Math.min(uriCount, 500) * 2;
            StringBuilder seq = new StringBuilder();
            StringBuilder fpIn = new StringBuilder();
            for (String sp : segPaths) {
                if (seq.length() > 0) seq.append(',');
                seq.append(sha256Hex(sp).substring(0, 12));
                fpIn.append(sp).append('\n');
            }
            fpIn.append("|key\n");
            for (String k : keyUrls) fpIn.append(anchorHashInput(k)).append('\n');
            fpIn.append("|map\n");
            for (String mp : mapUrls) fpIn.append(anchorHashInput(mp)).append('\n');
            String fp = sha256Hex(fpIn.toString()).substring(0, 32);
            boolean adForm = !master && endList && duration > 0 && duration < 90;
            String dataUri = "data:application/vnd.apple.mpegurl;base64,"
                    + android.util.Base64.encodeToString(out.toString().getBytes("UTF-8"), android.util.Base64.NO_WRAP);
            if (dataUri.length() > 900000) return null;
            String hostsStr = hosts.size() > 64 || nestedPlaylist ? "*" : String.join(",", hosts);
            String uriList = "";
            if (master) {
                java.util.List<String> variants = uriUrls.size() > 32
                        ? uriUrls.subList(0, 32) : uriUrls;
                uriList = String.join("\n", variants);
                if (uriCount > 32) hostsStr = "*";
            }
            return new String[]{dataUri, first, master ? "1" : "0", keyUrl, mapUrl,
                    String.valueOf(score), fp, live ? "1" : "0", String.valueOf(duration),
                    seq.toString(), endList ? "1" : "0", adForm ? "1" : "0",
                    mapUrl.isEmpty() ? "0" : "1", hostsStr, seq.toString(),
                    String.join("\n", keyUrls), String.join("\n", mapUrls), uriList};
        } catch (Throwable e) {
            return null;
        }
    }

    private static String rawPathOf(String url) {
        try {
            String p = new java.net.URI(url).getRawPath();
            return p == null ? "" : p;
        } catch (Throwable e) {
            return url == null ? "" : url;
        }
    }

    /** 分片/锚身份串：scheme://host[:port]+路径（剥 query，默认端口归一；
     * http 与 https 同 host 同路径不再同指纹/同 lineage）。 */
    private static String manifestSegId(String url) {
        try {
            java.net.URI u = new java.net.URI(url);
            String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.US);
            String host = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.US);
            int port = u.getPort();
            boolean defaultPort = ("https".equals(scheme) && port == 443)
                    || ("http".equals(scheme) && port == 80);
            return scheme + "://" + host
                    + (port > 0 && !defaultPort ? ":" + port : "") + rawPathOf(url);
        } catch (Throwable e) {
            return clickHostOf(url) + rawPathOf(url);
        }
    }

    /** key/map 锚哈希输入：http 锚取 scheme://host[:port]+路径（剥 query，
     * token 轮换不换指纹），data: key 取本体哈希（key 字节身份）。 */
    private static String anchorHashInput(String url) {
        if (url == null) return "";
        if (url.startsWith("data:")) return "data:" + sha256Hex(url).substring(0, 16);
        return manifestSegId(url);
    }

    private static void addManifestHost(java.util.Set<String> hosts, String url) {
        try {
            java.net.URI u = new java.net.URI(url);
            if (u.getScheme() == null || u.getHost() == null) return;
            String h = u.getScheme().toLowerCase(Locale.US) + "://"
                    + u.getHost().toLowerCase(Locale.US)
                    + (u.getPort() > 0 ? ":" + u.getPort() : "");
            if (hosts.size() <= 64) hosts.add(h);
        } catch (Throwable ignored) {}
    }

    private static String sha256Hex(String s) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format(Locale.US, "%02x", b));
            return sb.toString();
        } catch (Throwable e) {
            return Integer.toHexString(s.hashCode());
        }
    }

    private static String resolveManifestUri(java.net.URI base, String u) {
        try {
            if (u == null) return null;
            u = u.trim().replace(" ", "%20");
            if (u.isEmpty() || u.length() > 4096) return null;
            for (int i = 0; i < u.length(); i++) {
                char c = u.charAt(i);
                if (c <= 0x20 || c == 0x7f || c == '"' || c == '<' || c == '>' || c == '\\') return null;
            }
            java.net.URI abs = base.resolve(u);
            String scheme = abs.getScheme() == null ? "" : abs.getScheme().toLowerCase(Locale.US);
            if (!scheme.equals("http") && !scheme.equals("https")) return null;
            if (abs.getHost() == null || abs.getHost().isEmpty()) return null;
            return abs.toString();
        } catch (Throwable e) {
            return null;
        }
    }

    /** 试取（终审 C）：master 逐变体试（任一变体可播即过，全部变体硬失败才硬，
     * 混合不结论）；媒体试全部 distinct key（<=8）+ map init（<=4）+ 首分片。
     * 硬失败（3）须 2xx HTML/JSON 错误体正证据；形状不合/403/404/超时/key
     * 未验通一律不结论（4）。master 试通时把变体媒体的 lineage/hosts/锚并回
     * 候选（同 lineage 裁决与 cookie 接收方判定用）。 */
    private void trialManifest(MfCand cand) {
        if (cand == null || cand.dataUri.isEmpty() || cand.firstUrl.isEmpty()) return;
        if (cand.trial == 1 || cand.trial == 2) return;
        cand.trial = 1;
        if (cand == mMfCur) syncMfMirror();
        final String windowId = mMfCapWindowId;
        final int gen = mMfCapTrialGen;
        new Thread(() -> {
            int result = 4;
            String[] resolved = new String[6];
            try {
                result = trialManifestLevel(cand, cand.firstUrl, cand.master,
                        cand.keyList, cand.mapList, cand.hasMap, cand.uriList, 0, resolved);
            } catch (Throwable ignored) {}
            final int resultFinal = result;
            if (mBinding != null && mBinding.web != null) mBinding.web.post(() -> {
                if (!windowId.equals(mMfCapWindowId) || gen != mMfCapTrialGen) return;
                cand.trial = resultFinal;
                if (resolved[0] != null && !resolved[0].isEmpty()) {
                    cand.lineage = resolved[0];
                    if (resolved[1] != null && !resolved[1].isEmpty()) {
                        java.util.LinkedHashSet<String> hs = new java.util.LinkedHashSet<>();
                        if (!cand.hosts.isEmpty() && !cand.hostsUnknown)
                            for (String h : cand.hosts.split(",")) hs.add(h);
                        for (String h : resolved[1].split(",")) hs.add(h);
                        cand.hosts = hs.size() > 64 ? "*" : String.join(",", hs);
                        // 变体截断/嵌套清单等已记未知不被试取合并清掉。
                        cand.hostsUnknown = cand.hostsUnknown
                                || "*".equals(cand.hosts)
                                || "1".equals(resolved[5]);
                    } else if ("1".equals(resolved[5])) {
                        cand.hostsUnknown = true;
                    }
                    if (resolved[2] != null && !resolved[2].isEmpty()) cand.keyUrl = resolved[2];
                    if (resolved[3] != null && !resolved[3].isEmpty()) cand.mapUrl = resolved[3];
                    if (resolved[4] != null && !resolved[4].isEmpty()) {
                        cand.firstUrl = resolved[4];
                        cand.segHost = clickHostOf(resolved[4]);
                    }
                }
                synchronized (mMfCands) {
                    pruneMfCandidatesLocked();
                    syncMfMirror();
                }
                logResolveDiag(resultFinal == 2 ? "mf-trial-ok"
                        : resultFinal == 3 ? "mf-trial-hard" : "mf-trial-inconclusive", -9);
                if (resultFinal == 2 && !mMfAmbiguous) onManifestReady();
                else if (resultFinal == 3 && !mMfAmbiguous && mMfCur != null
                        && mMfCur.trial == 2) onManifestReady();
            });
        }).start();
    }

    /** resolved: {lineage, hosts, keyUrl, mapUrl, firstUrl, hostsUnknownFlag}，
     * master 试通/试遍时回填变体媒体信息。 */
    private int trialManifestLevel(MfCand cand, String first, boolean master,
                                   String keyList, String mapList, boolean hasMap,
                                   String uriList, int depth, String[] resolved) {
        if (depth > 2 || first == null || first.isEmpty()) return 4;
        if (master) {
            java.util.List<String> variants = new java.util.ArrayList<>();
            if (uriList != null && !uriList.isEmpty())
                for (String v : uriList.split("\n")) if (!v.isEmpty()) variants.add(v);
            if (variants.isEmpty()) variants.add(first);
            boolean anyHard = false;
            boolean allHard = true;
            boolean hostsIncomplete = variants.size() > 16;
            java.util.LinkedHashSet<String> allHosts = new java.util.LinkedHashSet<>();
            int tried = 0;
            for (String variantUrl : variants) {
                if (tried >= 16) break;
                tried++;
                Object[] r = fetchTrial(variantUrl, 600000, false);
                int code = r == null ? 0 : (Integer) r[0];
                if (code != 200 && code != 206) { allHard = false; hostsIncomplete = true; continue; }
                byte[] buf = (byte[]) r[1];
                int n = (Integer) r[2];
                long vcl = r.length > 6 && r[6] instanceof Long ? (Long) r[6] : -1;
                if (vcl > 600000) { allHard = false; hostsIncomplete = true; continue; }
                if (isErrorBody(buf, n, (String) r[3])) { anyHard = true; continue; }
                String variant = new String(buf, 0, n, java.nio.charset.StandardCharsets.UTF_8);
                if (!variant.contains("#EXTM3U") || !manifestComplete(variant, "fetch")) {
                    allHard = false; hostsIncomplete = true; continue;
                }
                String[] a = analyzeManifest(variant, (String) r[4]);
                if (a == null) { allHard = false; hostsIncomplete = true; continue; }
                if (!"*".equals(a[13]))
                    for (String h : a[13].split(",")) allHosts.add(h);
                else hostsIncomplete = true;
                String[] sub = new String[6];
                int vr = trialManifestLevel(cand, a[1], "1".equals(a[2]), a[15], a[16],
                        "1".equals(a[12]), a[17], depth + 1, sub);
                if (vr == 2) {
                    resolved[0] = sub[0] != null && !sub[0].isEmpty() ? sub[0] : a[9];
                    resolved[2] = sub[2] != null && !sub[2].isEmpty() ? sub[2] : a[3];
                    resolved[3] = sub[3] != null && !sub[3].isEmpty() ? sub[3] : a[4];
                    resolved[4] = sub[4] != null && !sub[4].isEmpty() ? sub[4] : a[1];
                    // 其余变体清单继续取 hosts（cookie 接收方须全），不再试分片。
                    for (String rest : variants) {
                        if (rest.equals(variantUrl)) continue;
                        Object[] rr = fetchTrial(rest, 600000, false);
                        int rc = rr == null ? 0 : (Integer) rr[0];
                        if (rc != 200 && rc != 206) { hostsIncomplete = true; continue; }
                        long rcl = rr.length > 6 && rr[6] instanceof Long ? (Long) rr[6] : -1;
                        if (rcl > 600000) { hostsIncomplete = true; continue; }
                        String rv = new String((byte[]) rr[1], 0, (Integer) rr[2],
                                java.nio.charset.StandardCharsets.UTF_8);
                        String[] ra = rv.contains("#EXTM3U")
                                ? analyzeManifest(rv, (String) rr[4]) : null;
                        if (ra == null || "*".equals(ra[13])) { hostsIncomplete = true; continue; }
                        for (String h : ra[13].split(",")) allHosts.add(h);
                    }
                    resolved[1] = String.join(",", allHosts);
                    resolved[5] = hostsIncomplete ? "1" : "0";
                    return 2;
                }
                if (vr == 3) anyHard = true;
                else allHard = false;
            }
            resolved[1] = String.join(",", allHosts);
            resolved[5] = hostsIncomplete ? "1" : "0";
            if (!allHosts.isEmpty() && resolved[0] == null) resolved[0] = cand.lineage;
            return anyHard && allHard ? 3 : 4;
        }
        boolean aes = keyList != null && !keyList.trim().isEmpty();
        if (aes) {
            int keyN = 0;
            java.util.Set<String> seenKeys = new java.util.HashSet<>();
            for (String keyUrl : keyList.split("\n")) {
                if (keyUrl.isEmpty() || !seenKeys.add(anchorHashInput(keyUrl))) continue;
                if (++keyN > 8) return 4; // distinct key 超上限未全验，不结论
                int kr = trialKey(keyUrl);
                if (kr == 3) return 3;
                if (kr != 2) return 4;
            }
            if (keyN == 0) return 4;
        }
        if (mapList != null && !mapList.trim().isEmpty()) {
            int mapN = 0;
            java.util.Set<String> seenMaps = new java.util.HashSet<>();
            for (String mapUrl : mapList.split("\n")) {
                if (mapUrl.isEmpty() || !seenMaps.add(anchorHashInput(mapUrl))) continue;
                if (++mapN > 4) return 4;
                Object[] r = fetchTrial(mapUrl, 65536, true);
                int code = r == null ? 0 : (Integer) r[0];
                if (code != 200 && code != 206) return 4;
                if (isErrorBody((byte[]) r[1], (Integer) r[2], (String) r[3])) return 3;
                if (!isInitBox((byte[]) r[1], (Integer) r[2])) return 4;
            }
        }
        Object[] r = fetchTrial(first, 65536, true);
        int code = r == null ? 0 : (Integer) r[0];
        if (code != 200 && code != 206) return 4;
        long total = trialTotalLength(r);
        return classifySegBytes((byte[]) r[1], (Integer) r[2], (String) r[3], aes,
                code, hasMap, total);
    }

    /** 试取总长：Content-Range total 优先，其次 Content-Length；206 无 total
     * 且读不满上限时按读到长度；200 读不满上限按读到长度。未知 -1。 */
    private static long trialTotalLength(Object[] r) {
        String range = (String) r[5];
        if (range != null && range.contains("/")) {
            String total = range.substring(range.lastIndexOf('/') + 1).trim();
            if (!total.equals("*")) {
                long v = parseLongSafe(total);
                if (v > 0) return v;
            }
        }
        long cl = r.length > 6 && r[6] instanceof Long ? (Long) r[6] : -1;
        int code = (Integer) r[0];
        int n = (Integer) r[2];
        if (code == 200 && cl > 0) return cl;
        if (n < 65536) return n;
        if (cl > 0 && code == 206) return cl;
        return -1;
    }

    /** key 试取：2 可播（恰 16 字节，ct 不作证据）/ 3 硬（2xx HTML/JSON
     * 错误体）/ 4 不结论（非 2xx、长度不合、网络失败）。 */
    private int trialKey(String keyUrl) {
        try {
            if (keyUrl.startsWith("data:")) {
                int c = keyUrl.indexOf(',');
                if (c < 0) return 4;
                String meta = keyUrl.substring(5, c);
                String body = keyUrl.substring(c + 1);
                byte[] kb = meta.toLowerCase(Locale.US).contains("base64")
                        ? android.util.Base64.decode(body, android.util.Base64.DEFAULT)
                        : java.net.URLDecoder.decode(body, "UTF-8").getBytes("UTF-8");
                return kb.length == 16 ? 2 : 4;
            }
            Object[] r = fetchTrial(keyUrl, 1024, false);
            int code = r == null ? 0 : (Integer) r[0];
            if (code != 200 && code != 206) return 4;
            int n = (Integer) r[2];
            if (isErrorBody((byte[]) r[1], n, (String) r[3])) return 3;
            long cl = r.length > 6 && r[6] instanceof Long ? (Long) r[6] : -1;
            if (cl > 0 && cl != 16) return 4;
            return n == 16 ? 2 : 4;
        } catch (Throwable e) {
            return 4;
        }
    }

    /** 试取请求：手动重定向（跨 host/降级剥 Authorization，Cookie 按目标
     * URL 现取不剥）、Range 416 回落无 Range 重取、头按目标 URL 现取。
     * 返回 {code,buf,n,contentType,finalUrl,contentRange,contentLength}。 */
    private Object[] fetchTrial(String url, int maxBytes, boolean useRange) {
        String cur = url;
        Map<String, String> headers = pushPlayHeaders(cur);
        for (int hop = 0; hop <= 5; hop++) {
            java.net.HttpURLConnection conn = null;
            try {
                if (!cur.startsWith("http://") && !cur.startsWith("https://"))
                    return new Object[]{0, new byte[0], 0, "", cur, null, -1L};
                conn = (java.net.HttpURLConnection) new java.net.URL(cur).openConnection();
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(5000);
                conn.setInstanceFollowRedirects(false);
                if (headers != null) {
                    for (Map.Entry<String, String> e : headers.entrySet()) {
                        if (e.getKey() != null && e.getValue() != null
                                && !e.getKey().equalsIgnoreCase("Range"))
                            conn.setRequestProperty(e.getKey(), e.getValue());
                    }
                }
                if (useRange) conn.setRequestProperty("Range", "bytes=0-" + (maxBytes - 1));
                int code = conn.getResponseCode();
                if (code == 416 && useRange) {
                    conn.disconnect();
                    return fetchTrial(url, maxBytes, false);
                }
                if (code >= 300 && code < 400) {
                    String loc = conn.getHeaderField("Location");
                    if (loc == null || loc.isEmpty() || hop == 5)
                        return new Object[]{code, new byte[0], 0, "", cur, null, -1L};
                    String next = new java.net.URI(cur).resolve(loc).toString();
                    boolean downgrade = cur.regionMatches(true, 0, "https://", 0, 8)
                            && next.regionMatches(true, 0, "http://", 0, 7);
                    boolean crossHost = !clickHostOf(cur).equalsIgnoreCase(clickHostOf(next));
                    headers = pushPlayHeaders(next);
                    if ((downgrade || crossHost) && headers != null) {
                        headers = new LinkedHashMap<>(headers);
                        headers.keySet().removeIf(k -> k != null
                                && k.equalsIgnoreCase("Authorization"));
                    }
                    cur = next;
                    continue;
                }
                if (code != 200 && code != 206)
                    return new Object[]{code, new byte[0], 0,
                            conn.getContentType() == null ? "" : conn.getContentType(), cur,
                            conn.getHeaderField("Content-Range"), (long) conn.getContentLength()};
                java.io.InputStream in = conn.getInputStream();
                byte[] buf = new byte[maxBytes];
                int n = 0;
                int r;
                while (n < buf.length && (r = in.read(buf, n, buf.length - n)) > 0) n += r;
                in.close();
                String ct = conn.getContentType();
                String cr = conn.getHeaderField("Content-Range");
                return new Object[]{code, buf, n, ct == null ? "" : ct, cur, cr,
                        (long) conn.getContentLength()};
            } catch (Throwable e) {
                return new Object[]{0, new byte[0], 0, "", cur, null, -1L};
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        return new Object[]{0, new byte[0], 0, "", cur, null, -1L};
    }

    private static boolean isInitBox(byte[] buf, int n) {
        if (n < 8 || looksLikeText(buf, n)) return false;
        int off = 0;
        for (int i = 0; i < 4 && off + 8 <= n; i++) {
            String type = new String(buf, off + 4, 4, java.nio.charset.StandardCharsets.US_ASCII);
            if (type.equals("ftyp") || type.equals("styp") || type.equals("moov")) return true;
            long size = ((buf[off] & 0xffL) << 24) | ((buf[off + 1] & 0xffL) << 16)
                    | ((buf[off + 2] & 0xffL) << 8) | (buf[off + 3] & 0xffL);
            if (size < 8 || size > n) break;
            off += (int) size;
        }
        return false;
    }

    private static boolean looksLikeText(byte[] buf, int n) {
        int i = 0;
        while (i < n && i < 16 && (buf[i] == ' ' || buf[i] == '\n' || buf[i] == '\r' || buf[i] == '\t')) i++;
        if (i >= n) return true;
        byte c = buf[i];
        return c == '<' || c == '{' || c == '[';
    }

    /** HTML/JSON 错误体正证据：首字节形 + 主体可打印 + 结构字符齐备，
     * 密文字节偶然以 < { [ 开头不误判。ct 只作字节不明时的参考，不单独定硬。 */
    private static boolean isErrorBody(byte[] buf, int n, String contentType) {
        if (buf == null || n <= 0) return false;
        int i = 0;
        if (n >= 3 && (buf[0] & 0xff) == 0xef && (buf[1] & 0xff) == 0xbb
                && (buf[2] & 0xff) == 0xbf) i = 3;
        while (i < n && i < 64 && (buf[i] == ' ' || buf[i] == '\n' || buf[i] == '\r' || buf[i] == '\t')) i++;
        if (i >= n) return false;
        byte c = buf[i];
        if (c != '<' && c != '{' && c != '[') return false;
        int lim = Math.min(n, i + 512);
        int printable = 0;
        boolean hasGt = false;
        boolean hasQuote = false;
        for (int k = i; k < lim; k++) {
            int b = buf[k] & 0xff;
            if (b == 0x09 || b == 0x0a || b == 0x0d || (b >= 0x20 && b < 0x7f) || b >= 0x80)
                printable++;
            if (buf[k] == '>') hasGt = true;
            if (buf[k] == '"') hasQuote = true;
        }
        if (lim - i < 8 || printable * 10 < (lim - i) * 9) return false;
        String ct = contentType == null ? "" : contentType.toLowerCase(Locale.US);
        if (c == '<') return hasGt && (ct.contains("text/html") || i + 1 < n
                && (Character.isLetter((char) buf[i + 1]) || buf[i + 1] == '!' || buf[i + 1] == '?'));
        return hasQuote || ct.contains("application/json");
    }

    private static boolean hasMoofOrMdat(byte[] buf, int n) {
        int off = 0;
        for (int i = 0; i < 8 && off + 8 <= n; i++) {
            String type = new String(buf, off + 4, 4, java.nio.charset.StandardCharsets.US_ASCII);
            if (type.equals("moof") || type.equals("mdat")) return true;
            long size = ((buf[off] & 0xffL) << 24) | ((buf[off + 1] & 0xffL) << 16)
                    | ((buf[off + 2] & 0xffL) << 8) | (buf[off + 3] & 0xffL);
            if (size < 8 || size > n - off) break;
            off += (int) size;
        }
        return false;
    }

    /** 分片分类（终审 C）：2 认过 / 3 硬（HTML/JSON 错误体）/ 4 不结论。
     * AES：key 已验通前提下总长 16 倍数且 >=32 认过，ct/密文字节不作硬证据，
     * 长度不合/不明不结论。非 AES：认得的媒体形认过，其余形状不合不结论。 */
    private static int classifySegBytes(byte[] buf, int n, String contentType, boolean aes,
                                        int code, boolean hasMap, long total) {
        if (isErrorBody(buf, n, contentType)) return 3;
        if (aes) {
            long len = total > 0 ? total : (n >= 65536 ? n : -1);
            if (len >= 32 && len % 16 == 0) return 2;
            return 4;
        }
        if (n >= 32 && n < 188) {
            String type0 = new String(buf, 4, 4, java.nio.charset.StandardCharsets.US_ASCII);
            if (type0.equals("moof")) return 2;
            if (type0.equals("styp") || type0.equals("ftyp"))
                return hasMap || hasMoofOrMdat(buf, n) ? 2 : 4;
            if ((buf[0] & 0xff) == 0xff && (buf[1] & 0xf6) == 0xf0) return 2;
            if (buf[0] == 'I' && buf[1] == 'D' && buf[2] == '3') return 2;
            return 4;
        }
        if (n < 188) return 4;
        if (buf[0] == 0x47 && n > 188 && buf[188] == 0x47 && (n <= 376 || buf[376] == 0x47)) return 2;
        if (n > 196 && buf[4] == 0x47 && buf[196] == 0x47) return 2;
        if (n > 204 && buf[0] == 0x47 && buf[204] == 0x47) return 2;
        if (n >= 8) {
            String type = new String(buf, 4, 4, java.nio.charset.StandardCharsets.US_ASCII);
            if (type.equals("moof")) return n >= 32 ? 2 : 4;
            // ftyp/styp 单独出现多为 init 段：同段有 moof/mdat 或清单有 EXT-X-MAP 才认。
            if (type.equals("styp") || type.equals("ftyp"))
                return n >= 32 && (hasMap || hasMoofOrMdat(buf, n)) ? 2 : 4;
        }
        if (n >= 3 && (buf[0] & 0xff) == 0xff && (buf[1] & 0xf6) == 0xf0) return 2;
        if (n >= 3 && buf[0] == 'I' && buf[1] == 'D' && buf[2] == '3') return 2;
        return 4;
    }

    private boolean manifestReady() {
        if (mMfCur == null || mMfCapDataUri.isEmpty() || mMfCapTrial != 2) return false;
        if (mMfCapDataUri.length() > 900000) return false;
        long age = System.currentTimeMillis() - mMfCapAt;
        return age < (mMfCapLive ? 30000 : 120000);
    }

    private boolean manifestReasonOk(String want) {
        if ("pushwait".equals(want)) return "pushwait".equals(mMfCapReason);
        if ("pageresolve".equals(want)) return mMfCapReason.startsWith("pageresolve");
        return "resolve".equals(mMfCapReason) || mMfCapReason.startsWith("pageresolve");
    }

    /** 落地身份正证据：目标页须含区分集段（nid）且与当前页绑片+线+集一致；
     * 无集段目标页（同页多集面板/详情页）不作身份背书。 */
    private static boolean manifestIdentityOk(String cur, String target) {
        if (cur == null || target == null || cur.isEmpty() || target.isEmpty()) return false;
        String[] t = resolvePageParts(target);
        if (t == null || t[3].isEmpty()) return false;
        return resolvePageMatches(cur, target);
    }

    /** 交付身份门：歧义扣交付、基线扣交付（点前 cur 即目标的 baselineExempt
     * 候选除外）、广告期短清单门、防抖、集校验。identityOk 须经
     * manifestIdentityOk 背书。 */
    private boolean manifestDeliverable(String want, int epSt, boolean identityOk) {
        if (!manifestReady() || !manifestReasonOk(want)) return false;
        if (mMfAmbiguous) return false;
        MfCand curCand = mMfCur;
        if (mMfBaselineFps.contains(mMfCapFp)
                && !(curCand != null && curCand.baselineExempt)) return false;
        if (System.currentTimeMillis() - mMfCapAt < 700) return false;
        if (mPushAdPlaying && !mMfCapIsMaster && !mMfCapLive
                && mMfCapDuration > 0 && mMfCapDuration < 90) return false;
        if (epSt == 3 || epSt == 1) return true;
        if (epSt == -1) return false;
        MfCand c = mMfCur;
        // 只认候选自身 clickTs（快照 -1 的候选仅 baselineExempt 可过），
        // 删 capTs 与全局 mMfClickAt 的回落比较（v6 终审 P1-1）。
        boolean afterClick = c != null && (c.baselineExempt
                || (c.clickTs > 0 && c.capTs >= c.clickTs - 50));
        if (epSt == 2) return afterClick;
        if (epSt == 0) {
            if (identityOk && afterClick) return true;
            return afterClick && mResolveClickDiag.startsWith("clicked")
                    && mResolveSegReqs >= 2
                    && !mMfCapSegHost.isEmpty() && mMfCapSegHost.equalsIgnoreCase(mResolveSegHost);
        }
        return false;
    }

    /** 交付引用：data URI 本体进进程内 stash（存首分片+key+map 锚+pageUrl+
     * 全部接收方 host/scheme），Intent/集表只带 musemf: 引用；体积超限不交付。
     * 交付成功即主动 disarm hook（终审 F），头 cookie 按 stash 锚现取。 */
    private String manifestDeliveryRef() {
        if (!manifestReady() || mMfAmbiguous) return "";
        String hosts = mMfCapHostsUnknown ? "*" : mMfCapHosts;
        String ref = VideoActivity.stashManifest(mMfCapDataUri, mMfCapFirstUrl,
                mMfCapKeyUrl, mMfCapMapUrl, mPushPageUrl, hosts);
        if (!ref.isEmpty()) disarmManifestCapture();
        return ref;
    }

    /** 硬证据降级：捕获清单试取硬不可播（2xx HTML/JSON 错误体正证据），
     * 只有它抑制 fallback/reload；不结论与分片计数不抑制。 */
    private boolean browserOnlyForm() {
        return mMfCur != null && mMfCapTrial == 3 && !mMfCapForm.isEmpty() && !mMfAmbiguous;
    }

    /** 终局文案（fallback 耗尽后）：硬证据，或已点集且点后分片请求 ≥6 仍无流
     * （捕获盲区）。seg≥6 只决定文案，不抑制 fallback。 */
    private boolean browserOnlyFinal() {
        if (browserOnlyForm()) return true;
        return mResolveClickDiag.startsWith("clicked") && mResolveSegReqs >= 6;
    }

    /** 分片请求计数：只数有效点集/落地之后、只认分片扩展名；点前计数记基线。 */
    private void noteResolveSegRequest(String reqUrl, WebResourceRequest request) {
        try {
            if (System.currentTimeMillis() > mMfCapUntil) return;
            String path = request.getUrl().getPath();
            if (path == null) return;
            String low = path.toLowerCase(Locale.US);
            boolean seg = low.endsWith(".ts") || low.endsWith(".m4s") || low.endsWith(".m4v")
                    || low.endsWith(".aac") || low.endsWith(".mp3")
                    || low.endsWith(".cmfv") || low.endsWith(".cmfa");
            if (!seg || isPushStreamUrl(reqUrl)) return;
            if (mMfClickAt == 0 || System.currentTimeMillis() < mMfClickAt) {
                mResolveSegBase++;
                return;
            }
            mResolveSegReqs++;
            if (mResolveSegHost.isEmpty()) mResolveSegHost = clickHostOf(reqUrl);
        } catch (Throwable ignored) {}
    }

    private void onManifestReady() {
        if (mBrowserResolveCallback != null && mBrowserResolvePoll != null) {
            // 轮询链防倍增：撤掉待执行的轮询再立即跑一轮，恒单链。
            mBrowserResolveHandler.removeCallbacks(mBrowserResolvePoll);
            mBrowserResolveHandler.post(mBrowserResolvePoll);
        } else if (mPushPlayWaiting
                && System.currentTimeMillis() - mMfReadyContinueAt > 800) {
            mMfReadyContinueAt = System.currentTimeMillis();
            // 提前续跑作废延时链，恒单链。
            if (mPushWaitDelayed != null && mBinding != null && mBinding.web != null)
                mBinding.web.removeCallbacks(mPushWaitDelayed);
            continuePushPlay();
        }
    }

    private static String[] musePnlParts(String epId) {
        if (epId == null || !epId.startsWith("musepnl")) return null;
        String body = epId.substring(7);
        int x = body.indexOf('x');
        if (x <= 0 || x >= body.length() - 1) return null;
        try {
            return new String[]{unhex(body.substring(0, x)), unhex(body.substring(x + 1))};
        } catch (Throwable e) { return null; }
    }
    private static String unhex(String h) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i + 3 < h.length(); i += 4) sb.append((char) Integer.parseInt(h.substring(i, i + 4), 16));
        return sb.toString();
    }
    private static String musePnlClickJs(String panelKey, String epName) {
        return musePnlClickJs(panelKey, epName, false);
    }

    private static String musePnlClickJs(String panelKey, String epName, boolean preserveClickAt) {
        String pk = panelKey.replace("\\", "\\\\").replace("'", "\\'");
        String en = epName.replace("\\", "\\\\").replace("'", "\\'");
        return "(function(){try{var gen=(window.__musePnlGen=(window.__musePnlGen||0)+1);try{window.__musePnlClickState='';window.__museMfClickAt=" + (preserveClickAt ? "window.__museMfClickAt||0" : "0") + ";}catch(e){}var vs=document.querySelectorAll('video');for(var i=0;i<vs.length;i++){try{if(!window.__museMuteOrig)window.__museMuteOrig=new WeakMap();if(!window.__museMuteOrig.has(vs[i]))window.__museMuteOrig.set(vs[i],{m:vs[i].muted,v:vs[i].volume});vs[i].muted=true;vs[i].volume=0;}catch(e){}}"
            + "var pk='" + pk + "',en='" + en + "';"
            + "function clean(t){return String(t||'').replace(/\\s+/g,'').trim();}"
            + "function epNum(t){var s=clean(t);var m=s.match(/第(\\d{1,4})(?:集|话|回|期)/)||s.match(/^(\\d{1,4})(?:集|话|回|期)?$/);if(m)return parseInt(m[1],10);var cm=s.match(/第([零〇一二三四五六七八九十百千两]+)(?:集|话|回|期)/);if(!cm)return -1;var dg={'零':0,'〇':0,'一':1,'二':2,'两':2,'三':3,'四':4,'五':5,'六':6,'七':7,'八':8,'九':9};var n=0,sec=0,num=0;for(var i=0;i<cm[1].length;i++){var ch=cm[1].charAt(i);if(dg[ch]!==undefined)num=dg[ch];else if(ch==='十'){sec+=(num||1)*10;num=0;}else if(ch==='百'){sec+=(num||1)*100;num=0;}else if(ch==='千'){sec+=(num||1)*1000;num=0;}}return sec+num;}"
            + "var panel=document.getElementById(pk);var tab=null;"
            + "var tabs=document.querySelectorAll('[role=\\\"tab\\\"],[data-toggle=\\\"tab\\\"]');"
            + "for(var ti=0;ti<tabs.length;ti++){var ac=tabs[ti].getAttribute('aria-controls')||'';var dt=tabs[ti].getAttribute('data-target')||'';if(dt.charAt(0)==='#')dt=dt.slice(1);if(panel&&(ac===panel.id||dt===panel.id)){tab=tabs[ti];break;}if(!panel&&clean(tabs[ti].textContent).replace(/(?:第?(?:\\d+|[零〇一二三四五六七八九十百千两]+)集|广告|共|更新至)+$/,'')===clean(pk).replace(/(?:第?(?:\\d+|[零〇一二三四五六七八九十百千两]+)集|广告|共|更新至)+$/,'')){tab=tabs[ti];if(ac)panel=document.getElementById(ac);else if(dt)panel=document.getElementById(dt);break;}}"
            + "if(!panel){var pnls=document.querySelectorAll('[role=\\\"tabpanel\\\"]');for(var pi=0;pi<pnls.length;pi++){if(pnls[pi].id===pk){panel=pnls[pi];break;}}}"
            + "if(!tab&&panel){try{var ppar=panel.parentElement;var psibs=ppar?ppar.querySelectorAll('[role=\\\"tabpanel\\\"]'):[];var pidx=-1;for(var pj=0;pj<psibs.length;pj++)if(psibs[pj]===panel)pidx=pj;var panc=ppar;for(var pd=0;pd<4&&panc&&pidx>=0;pd++){var tgrps=panc.querySelectorAll('[role=\\\"tab\\\"],[data-toggle=\\\"tab\\\"]');var byPar=[];var found=null;for(var tg=0;tg<tgrps.length;tg++){var tp=tgrps[tg].parentElement;var grp=null;for(var bg=0;bg<byPar.length;bg++)if(byPar[bg].par===tp)grp=byPar[bg];if(!grp){grp={par:tp,tabs:[]};byPar.push(grp);}grp.tabs.push(tgrps[tg]);}var cand=[];for(var bk=0;bk<byPar.length;bk++)if(byPar[bk].tabs.length===psibs.length)cand.push(byPar[bk].tabs);if(cand.length===1)found=cand[0];if(found){tab=found[pidx];break;}panc=panc.parentElement;}}catch(e){}}"
            + "if(tab&&!panel){try{var par=tab.parentElement;var sibs=par?par.querySelectorAll('[role=\\\"tab\\\"],[data-toggle=\\\"tab\\\"]'):[];var idx=-1;for(var pk2=0;pk2<sibs.length;pk2++)if(sibs[pk2]===tab)idx=pk2;var anc=par;for(var dd=0;dd<4&&anc&&idx>=0;dd++){var pnls3=anc.querySelectorAll('[role=\\\"tabpanel\\\"]');if(pnls3.length===sibs.length){panel=pnls3[idx];break;}anc=anc.parentElement;}}catch(e){}}"
            + "if(!panel){try{window.__musePnlClickState='not-found|ts='+Date.now();}catch(e){}return 'not-found';}"
            + "function skipEl(el){try{var r=el.getAttribute('role')||'';if(r==='tab')return true;"
            + "if(el.disabled||el.getAttribute('aria-disabled')==='true')return true;"
            + "if(/(^|\\s)disabled(\\s|$)/.test(typeof el.className==='string'?el.className:''))return true;"
            + "var p=el;while(p&&p!==panel){if(p.tagName==='THEAD')return true;"
            + "try{if(typeof getComputedStyle==='function'){var cs=getComputedStyle(p);"
            + "if(cs&&(cs.display==='none'||cs.visibility==='hidden'||cs.visibility==='collapse'))return true;}}catch(e){}"
            + "p=p.parentElement;}"
            + "return false;}catch(e){return false;}}"
            + "function headerLike(bt){return /更新至|共\\d+集|全\\d+集/.test(bt);}"
            + "function uniqCands(list){var out=[];for(var i=0;i<list.length;i++){var dup=false;"
            + "for(var j=0;j<out.length;j++){try{if(out[j].contains&&out[j].contains(list[i])){dup=true;break;}"
            + "if(list[i].contains&&list[i].contains(out[j])){out[j]=list[i];dup=true;break;}}catch(e){}}"
            + "if(!dup)out.push(list[i]);}return out;}"
            + "function findBtn(){if(!panel)return null;"
            + "try{if(typeof getComputedStyle==='function'){var pcs=getComputedStyle(panel);"
            + "if(pcs&&(pcs.display==='none'||pcs.visibility==='hidden'||pcs.visibility==='collapse'))return null;}}catch(e){}"
            + "var bs=panel.querySelectorAll('button,a');var want=epNum(en);var ce=clean(en);"
            + "var exact=[];for(var bi=0;bi<bs.length;bi++){if(!skipEl(bs[bi])&&clean(bs[bi].textContent)===ce)exact.push(bs[bi]);}"
            + "exact=uniqCands(exact);if(exact.length===1)return exact[0];if(exact.length>1)return null;"
            + "if(want>=0){var byNum=[];for(var bj=0;bj<bs.length;bj++){var bt2=clean(bs[bj].textContent);"
            + "if(!skipEl(bs[bj])&&!headerLike(bt2)&&epNum(bt2)===want&&bt2.length<=ce.length+6)byNum.push(bs[bj]);}"
            + "byNum=uniqCands(byNum);if(byNum.length===1)return byNum[0];if(byNum.length>1)return null;}"
            + "var pref=null,prefN=0;for(var bk=0;bk<bs.length;bk++){var bt3=clean(bs[bk].textContent);"
            + "if(!skipEl(bs[bk])&&!headerLike(bt3)&&bt3.indexOf(ce)===0&&bt3.length>ce.length&&!/[0-9]/.test(bt3.charAt(ce.length))){pref=bs[bk];prefN++;}}"
            + "return prefN===1?pref:null;}"
            + "function diag(st){var ta=0;try{ta=tab&&((tab.getAttribute('class')||'').match(/(^|\\s)(active|current|cur|selected|on)(\\s|$)/)||tab.getAttribute('aria-selected')==='true')?1:0;}catch(e){}"
            + "var d=st+'|hidden='+(panel&&panel.hidden?1:0)+'|tab='+(tab?1:0)+'|active='+ta+'|ts='+Date.now();"
            + "try{window.__musePnlClickState=d;}catch(e){}return d;}"
            + "var done=false;"
            + "function vis(el){try{return !!(el.getClientRects&&el.getClientRects().length);}catch(e){return false;}}"
            + "function doBtn(b){if(done||!b)return false;done=true;var cts=Date.now();try{window.__museMfClickAt=cts;}catch(e){}"
            + "try{b.click();try{window.__musePnlClickState='clicked|ts='+cts+'|hidden='+(panel&&panel.hidden?1:0);}catch(e){}return true;}catch(e){done=false;return false;}}"
            + "function btnReady(b){return !!b&&(!panel.hidden||vis(b));}"
            + "var btn=findBtn();var needTab=!btnReady(btn);"
            + "if(needTab&&tab){try{tab.click();}catch(e){}btn=findBtn();}"
            + "if(btnReady(btn)){return doBtn(btn)?diag('clicked'):diag('error');}"
            + "var tries=0;var iv=setInterval(function(){if(gen!==window.__musePnlGen){clearInterval(iv);return;}tries++;"
            + "try{if(panel&&panel.id){var np=document.getElementById(panel.id);if(np)panel=np;}}catch(e){}"
            + "var b2=findBtn();if(btnReady(b2)){clearInterval(iv);"
            + "if(doBtn(b2)){try{window.__musePnlClickState='clicked|lazy=1|ts='+(window.__museMfClickAt||Date.now())+'|hidden='+(panel&&panel.hidden?1:0);}catch(e){}}}"
            + "else if(tries===10&&tab){try{tab.click();}catch(e){}}"
            + "else if(tries>40){clearInterval(iv);try{window.__musePnlClickState='timeout|ts='+Date.now()+'|hidden='+(panel&&panel.hidden?1:0);}catch(e){}}},300);"
            + "return diag('pending');}catch(e){try{window.__musePnlClickState='error|ts='+Date.now();}catch(e2){}return 'error';}})()";
    }
    /** gaze 类修：表里当前集的 musepnl id（无流等待时点当前集 seeding 用）。 */
    private String probeCurPnlId() {
        try {
            if (mPushProbeLines == null || mPushProbeLines.isEmpty()) return "";
            JSONArray lines = new JSONObject(mPushProbeLines).optJSONArray("lines");
            for (int i = 0; i < lines.length(); i++) {
                JSONObject line = lines.optJSONObject(i);
                if (line == null || line.optInt("cur") != 1) continue;
                JSONArray eps = line.optJSONArray("episodes");
                if (eps == null) continue;
                for (int j = 0; j < eps.length(); j++) {
                    JSONObject ep = eps.optJSONObject(j);
                    if (ep != null && ep.optInt("cur") == 1 && ep.optString("id").startsWith("musepnl"))
                        return ep.optString("id");
                }
            }
        } catch (Throwable ignored) {}
        return "";
    }

    private static String museBtnClickJs(String name) {
        String esc = name.replace("\\", "\\\\").replace("'", "\\'");
        return "(function(){try{var vs=document.querySelectorAll('video');for(var i=0;i<vs.length;i++){try{if(!window.__museMuteOrig)window.__museMuteOrig=new WeakMap();if(!window.__museMuteOrig.has(vs[i]))window.__museMuteOrig.set(vs[i],{m:vs[i].muted,v:vs[i].volume});vs[i].muted=true;vs[i].volume=0;}catch(e){}}"
                + "var target='" + esc + "';function strip(t){var s=(t||'').trim();var re=/\\s*(?:最新|新|NEW|HOT|预告|VIP)\\s*$/i;var p=s;while(p&&re.test(p)){p=p.replace(re,'').trim();}return p;}"
                + "function norm(t){return strip((t||'').replace(/\\s+/g,''));}function vis(el){try{return !!(el.getClientRects&&el.getClientRects().length);}catch(e){return false;}}"
                + "var tw=document.createTreeWalker(document.body,NodeFilter.SHOW_TEXT,null,false);var cands=[];var tn;"
                + "while((tn=tw.nextNode())){var tv=(tn.nodeValue||'').trim();if(!tv||tv.length>20)continue;if(strip(tv)!==target)continue;"
                + "var el=tn.parentElement,lv=0;while(el&&lv<3){var tg=el.tagName;if(tg==='A'&&el.getAttribute('href')){el=null;break;}"
                + "if(tg==='BUTTON'||tg==='DIV'||tg==='SPAN'||el.getAttribute('role')==='button')break;el=el.parentElement;lv++;}"
                + "if(!el)continue;var unit=el;for(var up=0;up<4;up++){var par=unit.parentElement;if(!par||par===document.body)break;"
                + "if(par.tagName==='A'&&par.getAttribute('href')){unit=null;break;}if(norm(par.textContent)!==target)break;unit=par;}"
                + "if(!unit)continue;var dup=false;for(var dc=0;dc<cands.length;dc++)if(cands[dc].el===unit){dup=true;break;}"
                + "if(!dup)cands.push({el:unit,click:el,vis:vis(unit)||vis(el)});}"
                + "cands.sort(function(a,b){return (b.vis?1:0)-(a.vis?1:0);});"
                + "for(var i2=0;i2<cands.length;i2++){var pc=window.__museMfClickAt;try{window.__museMfClickAt=Date.now();}catch(e){}try{cands[i2].click.click();return 'clicked';}catch(e){}try{cands[i2].el.click();return 'clicked';}catch(e){try{window.__museMfClickAt=pc;}catch(e2){}}}"
                + "return 'not-found';}catch(e){return 'error';}})()";
    }

    // 八修R1（Liu 阻塞项）：点集失败回落导航集页前守卫——集地址退化为当前页（MacCMS .html 形、
    // hash-only nid、标题回落定 cur 时 ep url=here）时导航只会重载当前页、把当前集流当目标集
    // 静默播错集；表跨片滞后时还会导航到另一部片同 id 集页播错片。两道门并用：同片才导航
    // （集页身份同当前页，或集表页锚同当前页且同 host——slug 形集页路径逐集不同、身份含全路径，
    // 靠表锚认同片），且地址须异于当前页（只差 fragment 锚点不算异，hash 路由路径差算异）。
    // 不满足返回 false，调用方走原 onFailed，宁 toast 失败不静默播错。
    private boolean pushFallbackPageOk(String page) {
        if (page == null || page.isEmpty() || !(page.startsWith("http://") || page.startsWith("https://"))) return false;
        String cur = curWebUrl();
        if (cur == null || cur.isEmpty()) cur = mPushPageUrl;
        if (cur == null || cur.isEmpty()) return false;
        boolean sameFilm = pushPageIdentity(page).equals(pushPageIdentity(cur));
        if (!sameFilm) {
            // 集页自带可识别剧 id（vodplay/maccms/detail/play 数字形、query id 形）且与当前页不同
            // = 另一部片，表锚不许放行（hash 路由跨片即此形）；只有无剧 id 的 slug 形集页才靠表锚认同片。
            try {
                Uri pu = Uri.parse(page);
                String pp = pu.getPath() == null ? "" : pu.getPath();
                String pf0 = pu.getFragment() == null ? "" : pu.getFragment();
                String fp = pf0.startsWith("/") ? pf0.split("\\?", 2)[0] : "";
                if (PUSH_ID_VODPLAY.matcher(pp).find() || PUSH_ID_MACCMS.matcher(pp).find()
                        || PUSH_ID_DETAIL.matcher(pp).find() || PUSH_ID_PLAY.matcher(pp).find()
                        || PUSH_ID_VODPLAY.matcher(fp).find() || PUSH_ID_MACCMS.matcher(fp).find()
                        || PUSH_ID_DETAIL.matcher(fp).find() || PUSH_ID_PLAY.matcher(fp).find()
                        || pushParam(pu, "viewkey") != null || pushParam(pu, "vid") != null
                        || pushParam(pu, "videoId") != null || pushParam(pu, "vodId") != null
                        || pushParam(pu, "movieId") != null
                        || pushParam(pu, "id") != null || pushParam(pu, "v") != null) return false;
            } catch (Throwable ignored) {}
        }
        if (!sameFilm && mPushLinesWebUrl != null && !mPushLinesWebUrl.isEmpty()
                && pushPageIdentity(mPushLinesWebUrl).equals(pushPageIdentity(cur))) {
            try {
                String ph = Uri.parse(page).getHost();
                String ch = Uri.parse(cur).getHost();
                sameFilm = ph != null && ch != null && ph.equalsIgnoreCase(ch);
            } catch (Throwable ignored) {}
        }
        if (!sameFilm) return false;
        if (page.equals(cur) || page.equals(mPushPageUrl)) return false;
        String pNoFrag = page.split("#", 2)[0];
        String cNoFrag = cur.split("#", 2)[0];
        if (pNoFrag.equals(cNoFrag)) {
            String pf = page.contains("#") ? page.substring(page.indexOf('#') + 1) : "";
            String cf = cur.contains("#") ? cur.substring(cur.indexOf('#') + 1) : "";
            // 只差普通锚点/fragment 参数：导航不换集，拒绝；hash 路由路径不同才放行。
            if (!(pf.startsWith("/") && !pf.equals(cf))) return false;
        }
        return true;
    }



    // 九修R1（Liu）：轮询探针主片交付前集页校验——DOM 滞后窗口内路由已变、播放器仍是旧集时，
    // 旧集主片只要不等于点按前已知嗅流且不在黑名单就会被当新集交付（合成 N7 实测放行），静默播错集。
    // 校验口径：探针集表 cur 集 / curEpName 必须与目标集（id、集页 url、nid、集名任一）相符；
    // 探针给了当前集信息却不相符、或目标可识别而探针无当前集信息时都不交付，继续等下一轮重探
    // （嗅流路与回落导航路不受此门影响，不会死等）。目标完全不可识别时无从校验，放行旧谓词
    // （仍有基线主片/已知嗅流/黑名单门）。通用结构，不认站名。
    private static String resolveEpNameNorm(String name) {
        if (name == null) return "";
        String s = name.replaceAll("\\s+", "");
        // youzidj v11 P1-2：集名归一扩形——1/01/第1集/第01话/EP1/episode1/第一集/
        // 第十二集/一集 同归「第N集」再比，格式漂移不误判别集；语言/画质名原样。
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                "^(?:第)?(\\d{1,4})(?:[集话回期])?$").matcher(s);
        if (m.matches()) return "第" + Integer.parseInt(m.group(1)) + "集";
        m = java.util.regex.Pattern.compile("^(?:ep|e|episode)(\\d{1,4})$",
                java.util.regex.Pattern.CASE_INSENSITIVE).matcher(s);
        if (m.matches()) return "第" + Integer.parseInt(m.group(1)) + "集";
        m = java.util.regex.Pattern.compile("^(?:第)?([零〇一二三四五六七八九十百千两]+)(?:[集话回期])?$").matcher(s);
        if (m.matches()) {
            int n = cnEpNumber(m.group(1));
            if (n > 0) return "第" + n + "集";
        }
        return s;
    }

    private static int cnEpNumber(String cn) {
        java.util.Map<Character, Integer> dig = new java.util.HashMap<>();
        dig.put('零', 0); dig.put('〇', 0); dig.put('一', 1); dig.put('二', 2);
        dig.put('两', 2); dig.put('三', 3); dig.put('四', 4); dig.put('五', 5);
        dig.put('六', 6); dig.put('七', 7); dig.put('八', 8); dig.put('九', 9);
        if (cn.matches("[一二三四五六七八九]{2,}")) {
            StringBuilder ds = new StringBuilder();
            for (int i = 0; i < cn.length(); i++) ds.append(dig.get(cn.charAt(i)));
            try { return Integer.parseInt(ds.toString()); } catch (Throwable e) { return -1; }
        }
        int sec = 0, num = -1, last = 10000;
        for (int i = 0; i < cn.length(); i++) {
            char ch = cn.charAt(i);
            if (dig.containsKey(ch)) {
                if (num > 0) return -1;
                num = dig.get(ch);
            } else {
                int u = ch == '十' ? 10 : ch == '百' ? 100 : ch == '千' ? 1000 : 0;
                if (u == 0 || u >= last) return -1;
                last = u;
                sec += (num < 0 ? 1 : num) * u;
                num = -1;
            }
        }
        int total = sec + (num > 0 ? num : 0);
        return total > 0 && total <= 9999 ? total : -1;
    }

    // kankanya v5：集校验分级——3=id/url/nid 强匹配，1=同线集名弱匹配，2=目标不可识别，
    // 0=探针无当前集信息/弱匹配多线同名不可分辨，-1=探针明说当前集不符。
    // 弱匹配按目标所在线判定（旧集表反查线名/线序），五线同名「第5集」时别线 cur 不冒充目标线；
    // 强匹配全线扫描优先于弱匹配，不先到先得。nid 短数字 token 不作强匹配（/vod/1/5 误强）。
    private int browserResolveProbeEpState(JSONObject probe, String epId, String targetPage) {
        try {
            String targetUrl = targetPage == null ? "" : targetPage;
            if (targetUrl.isEmpty() && epId != null && !epId.isEmpty()) targetUrl = pushEpPageUrl(epId);
            String targetName = "";
            String targetNid = "";
            String[] nidParts = museNidParts(epId);
            if (nidParts != null) { targetNid = nidParts[0]; targetName = nidParts[1]; }
            int bareEp = museBareEp(epId);
            if (bareEp >= 0) targetName = "第" + bareEp + "集";
            String btnName = museBtnName(epId);
            if (btnName != null) targetName = btnName;
            String[] pnlParts = musePnlParts(epId);
            if (pnlParts != null) { targetName = pnlParts[1]; targetUrl = ""; }
            String targetLineName = "";
            int targetLineIdx = -1;
            if (mPushProbeLines != null && !mPushProbeLines.isEmpty()) {
                JSONArray lines = new JSONObject(mPushProbeLines).optJSONArray("lines");
                if (lines != null) {
                    for (int i = 0; i < lines.length(); i++) {
                        JSONObject lineObj = lines.optJSONObject(i);
                        JSONArray eps = lineObj == null ? null : lineObj.optJSONArray("episodes");
                        if (eps == null) continue;
                        for (int j = 0; j < eps.length(); j++) {
                            JSONObject ep = eps.optJSONObject(j);
                            if (ep == null) continue;
                            boolean byId = epId != null && !epId.isEmpty() && epId.equals(ep.optString("id"));
                            boolean byUrl = pnlParts == null && !targetUrl.isEmpty() && targetUrl.equals(ep.optString("url"));
                            if (byId || byUrl) {
                                if (targetName.isEmpty()) targetName = ep.optString("name");
                                if (targetUrl.isEmpty()) targetUrl = ep.optString("url");
                                targetLineIdx = i;
                                targetLineName = lineObj.optString("name", "");
                            }
                        }
                    }
                }
            }
            boolean identifiable = !targetUrl.isEmpty() || !targetName.isEmpty() || !targetNid.isEmpty();
            if (!identifiable) return 2;
            if (probe == null) return 0;
            String normTarget = resolveEpNameNorm(targetName);
            JSONArray lines = probe.optJSONArray("lines");
            boolean sawCur = false;
            int relWeak = 0, relMismatch = 0, relCur = 0;
            if (lines != null) {
                for (int i = 0; i < lines.length(); i++) {
                    JSONObject line = lines.optJSONObject(i);
                    JSONArray eps = line == null ? null : line.optJSONArray("episodes");
                    if (eps == null) continue;
                    boolean lineKnown = targetLineIdx >= 0 || !targetLineName.isEmpty();
                    boolean relevant = !lineKnown
                            || (!targetLineName.isEmpty() && targetLineName.equals(line.optString("name", "")))
                            || (targetLineName.isEmpty() && i == targetLineIdx);
                    for (int j = 0; j < eps.length(); j++) {
                        JSONObject ep = eps.optJSONObject(j);
                        if (ep == null || ep.optInt("cur", 0) != 1) continue;
                        sawCur = true;
                        boolean strong = (epId != null && !epId.isEmpty() && epId.equals(ep.optString("id")))
                                || (pnlParts == null && !targetUrl.isEmpty() && targetUrl.equals(ep.optString("url")));
                        if (!strong && targetNid.length() >= 3) {
                            String hay = ep.optString("id") + "/" + ep.optString("url");
                            for (String tok : hay.split("[^A-Za-z0-9_-]+")) if (tok.equals(targetNid)) { strong = true; break; }
                        }
                        if (strong) return 3;
                        if (!relevant) continue;
                        relCur++;
                        if (!normTarget.isEmpty() && normTarget.equals(resolveEpNameNorm(ep.optString("name")))) relWeak++;
                        else relMismatch++;
                    }
                }
            }
            if (relWeak > 0 && relMismatch == 0) {
                // 目标线已知时弱匹配可信；线未知且多条 cur 同名不可分辨，不冒充。
                if (targetLineIdx >= 0 || !targetLineName.isEmpty() || relCur == 1) return 1;
                return 0;
            }
            if (relMismatch > 0) return -1;
            // v7：探针只有别线 cur（相关线无 cur）明说不符返回 -1，不再 0 放行 force 交别线流。
            if (sawCur && relCur == 0 && (targetLineIdx >= 0 || !targetLineName.isEmpty())) return -1;
            if (sawCur && (targetLineIdx >= 0 || !targetLineName.isEmpty())) return 0;
            String curName = probe.optString("curEpName", "");
            if (!curName.isEmpty() && !normTarget.isEmpty()) return normTarget.equals(resolveEpNameNorm(curName)) ? 1 : -1;
            return 0;
        } catch (Throwable e) {
            return 0;
        }
    }

    // kankanya v6：落地判定绑片+线+集身份，不绑 URL 全等——重定向多尾斜杠/query 不死等，
    // 但 sid/nid 任一不符（或目标有 sid/nid 而落地页解析不出）不背书，防重定向到别线别集冒充播错集。
    private static boolean resolvePageMatches(String url, String target) {
        if (url == null || target == null || url.isEmpty() || target.isEmpty()) return false;
        if (url.equals(target)) return true;
        String[] u = resolvePageParts(url);
        String[] t = resolvePageParts(target);
        if (u == null || t == null) return false;
        if (!u[0].isEmpty() && !t[0].isEmpty() && !u[0].equals(t[0])) return false;
        if (u[1].isEmpty() || t[1].isEmpty() || !u[1].equals(t[1])) return false;
        // 目标带 sid：落地 sid 必须解析得出且相等（nid-only 重定向不背书弱匹配，强匹配另走探针门）。
        // v7：sid 对称绑定——目标无线而落地有线（别线）同样不背书。
        if (!t[2].equals(u[2])) return false;
        // 目标带 nid/集：落地 nid 必须相等；唯一例外 detail 形第1集落地无集段（gz360 ?episode=1 落地无 query）。
        // v7：nid 对称绑定——目标无集段而落地 ?episode=6 不背书；唯一例外 detail 第1集无集段。
        if (!t[3].equals(u[3])) {
            return "1".equals(t[3]) && u[3].isEmpty() && t[1].startsWith("detail/");
        }
        return true;
    }

    // 解析 {host, 片身份, sid, nid}：MacCMS vid-sid-nid.html、/vod/play/{vid}/{sid}/{nid}、
    // /vod/play/{vid}/sid/{nid}（sid 字面段时末段数字仍是 nid）、/play/{vid}/{sid}/{nid}、
    // detail/{id}?episode=N、query sid/nid、hash 路由同形。数字去前导零归一。
    private static String[] resolvePageParts(String url) {
        try {
            Uri u = Uri.parse(url);
            String host = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.US);
            String path = u.getPath() == null ? "" : u.getPath();
            String frag = u.getFragment() == null ? "" : u.getFragment();
            String fragPath = frag.startsWith("/") ? frag.split("\\?", 2)[0] : "";
            String query = u.getQuery() == null ? "" : u.getQuery();
            if (frag.contains("?")) query = query + "&" + frag.substring(frag.indexOf('?') + 1);
            else if (frag.contains("=")) query = query + "&" + frag; // v7：hash #episode=6 同样解析集段
            String film = "", sid = "", nid = "";
            String[] paths = {path, fragPath};
            for (String p : paths) {
                if (p == null || p.isEmpty() || !film.isEmpty()) continue;
                Matcher m = Pattern.compile("([A-Za-z0-9]+)-(\\d+)-(\\d+)\\.html(?:$|/)").matcher(p);
                if (m.find()) { film = "maccms/" + m.group(1); sid = normNum(m.group(2)); nid = normNum(m.group(3)); continue; }
                m = Pattern.compile("/(?:vod/play|vodplay|play)/(\\d+)((?:/[^/]+)*)/?$").matcher(p);
                if (m.find()) {
                    film = "play/" + m.group(1);
                    String[] segs = m.group(2).split("/");
                    java.util.List<String> nums = new java.util.ArrayList<>();
                    // v7：字面 sid/source/line 段后的数字是 sid（不是 nid），其后数字才是 nid；
                    // /vod/play/100/sid/1111111 目标 sid=1111111，落地 /2/1111111 或 /1111111 都不背书。
                    for (int si = 0; si < segs.length; si++) {
                        String sg = segs[si].replaceAll("\\.(?:html?|shtml|php)$", "");
                        if ((sg.equalsIgnoreCase("sid") || sg.equalsIgnoreCase("source") || sg.equalsIgnoreCase("line"))
                                && si + 1 < segs.length && segs[si + 1].replaceAll("\\.(?:html?|shtml|php)$", "").matches("\\d+")) {
                            sid = normNum(segs[si + 1].replaceAll("\\.(?:html?|shtml|php)$", ""));
                            if (si + 2 < segs.length && segs[si + 2].replaceAll("\\.(?:html?|shtml|php)$", "").matches("\\d+"))
                                nid = normNum(segs[si + 2].replaceAll("\\.(?:html?|shtml|php)$", ""));
                            nums.clear();
                            break;
                        }
                        if (sg.matches("\\d+")) nums.add(normNum(sg));
                    }
                    if (sid.isEmpty() && nid.isEmpty()) {
                        if (nums.size() >= 2) { sid = nums.get(nums.size() - 2); nid = nums.get(nums.size() - 1); }
                        else if (nums.size() == 1) { nid = nums.get(0); }
                    }
                    continue;
                }
                m = PUSH_ID_DETAIL.matcher(p);
                if (m.find()) { film = "detail/" + m.group(1); continue; }
            }
            // youzidj v15：slug 集页集段 /episode-N/、/ep-N/、/episode/N/（path 与 hash 路由
            // 同口径）认作 nid——此前只认 hash /episode/N，episode-N 页 nid 为空，
            // declPageEpMatches 绑集佐证与落地身份都认不出集。片身份剥掉集段（季段保留），
            // 集身份靠 nid 对称绑定；与既有 nid（MacCMS/play/detail 形）冲突记复合身份，
            // 不忽略不冒充。多集段取末段。
            String epSegPath = path, epSegFrag = fragPath;
            String epSegNid = "";
            for (int pi = 0; pi < 2; pi++) {
                String p = pi == 0 ? path : fragPath;
                if (p == null || p.isEmpty()) continue;
                Matcher em = Pattern.compile("(?i)/(?:episode|ep)(?:-|/)(\\d{1,5})(?=/|$|\\.(?:html?|shtml|php)(?:/|$))").matcher(p);
                int mStart = -1, mEnd = -1;
                String mNid = "";
                while (em.find()) { mStart = em.start(); mEnd = em.end(); mNid = normNum(em.group(1)); }
                if (mStart < 0) continue;
                String stripped = (p.substring(0, mStart) + "/" + p.substring(mEnd)).replaceAll("/+", "/").replaceAll("/+$", "");
                if (pi == 0) epSegPath = stripped; else epSegFrag = stripped;
                if (epSegNid.isEmpty()) epSegNid = mNid;
                else if (!mNid.equals(epSegNid) && !epSegNid.endsWith("!" + mNid)) epSegNid = epSegNid + "!" + mNid;
            }
            if (!epSegNid.isEmpty()) {
                if (nid.isEmpty()) nid = epSegNid;
                else if (!epSegNid.equals(nid) && !nid.endsWith("!" + epSegNid)) nid = nid + "!" + epSegNid;
            }
            // v8：query 集段与 path 集段冲突不忽略 query——冲突记为复合身份，落地与目标不一致即不背书
            // （/play/100/2/5?episode=6 对目标 nid=5 不再 true；两边同冲突形才相等）。
            String qSid = normNum(queryParam(query, "sid|source|line|playSource"));
            if (sid.isEmpty()) sid = qSid;
            else if (!qSid.isEmpty() && !qSid.equals(sid)) sid = sid + "!" + qSid;
            String qNid = normNum(queryParam(query, "nid|episode|ep|num"));
            if (nid.isEmpty()) nid = qNid;
            else if (!qNid.isEmpty() && !qNid.equals(nid)) nid = nid + "!" + qNid;
            if (!fragPath.isEmpty()) { // v7：hash 路由 /episode/6、/ep/6 集段；v8 与已有 nid 冲突同样记复合
                Matcher fm = Pattern.compile("/(?:episode|ep|nid)/(\\d+)(?:/|$)").matcher(fragPath);
                if (fm.find()) {
                    String fNid = normNum(fm.group(1));
                    if (nid.isEmpty()) nid = fNid;
                    else if (!fNid.equals(nid) && !nid.endsWith("!" + fNid)) nid = nid + "!" + fNid;
                }
            }
            if (film.isEmpty()) {
                Matcher vm = Pattern.compile("(?:^|&)(?:viewkey|vid|videoId|vodId|movieId|id|v)=([A-Za-z0-9_-]+)").matcher(query);
                String vk = vm.find() ? vm.group(1) : "";
                film = "path" + (epSegPath.isEmpty() ? "/" : epSegPath.replaceAll("/+$", ""))
                        + (epSegFrag.isEmpty() ? "" : "#" + epSegFrag.replaceAll("/+$", ""))
                        + (vk.isEmpty() ? "" : "?vid=" + vk);
            }
            return new String[]{host, film, sid, nid};
        } catch (Throwable e) {
            return null;
        }
    }

    private static String queryParam(String query, String names) {
        if (query == null || query.isEmpty()) return "";
        Matcher m = Pattern.compile("(?:^|&)(?:" + names + ")=(\\d+)").matcher(query);
        return m.find() ? m.group(1) : "";
    }

    private static String normNum(String s) {
        if (s == null || s.isEmpty()) return "";
        String r = s.replaceFirst("^0+(?=\\d)", "");
        return r;
    }

    private boolean browserResolveProbeEpOk(JSONObject probe, String epId, String targetPage) {
        int st = browserResolveProbeEpState(probe, epId, targetPage);
        return st == 3 || st == 1 || st == 2;
    }

    private void wakeBrowserResolve() {
        if (mBrowserResolveStopRestore != null) {
            mBrowserResolveHandler.removeCallbacks(mBrowserResolveStopRestore);
            mBrowserResolveStopRestore = null;
        }
        try {
            mBinding.web.onResume();
            mBinding.web.resumeTimers();
            mBrowserResolveWebResumed = true;
            // kankanya v4：解流期用户回前台不装静音并还原已静音视频的 muted/volume。
            mBinding.web.evaluateJavascript(mActivityResumed ? RESOLVE_GUARD_CLEAR_JS : BROWSER_RESOLVE_WAKE_JS, null);
        } catch (Throwable ignored) {}
    }

    private void armBrowserResolveTimeout(long ms) {
        // kankanya v4：记录截止时刻，触发/reload 延期只能延长、不能把原超时改短。
        mBrowserResolveDeadlineAt = System.currentTimeMillis() + ms;
        if (mBrowserResolveTimeout != null) mBrowserResolveHandler.removeCallbacks(mBrowserResolveTimeout);
        mBrowserResolveTimeout = () -> {
            BrowserResolveCallback cb = mBrowserResolveCallback;
            logResolveDiag("timeout", -9);
            String mfMarkPage = mBrowserResolvePageMode ? mBrowserResolveTargetPage
                    : pushEpPageUrl(mBrowserResolveEpId);
            if (browserOnlyForm()) markBrowserOnly("timeout", mfMarkPage, mBrowserResolveEpId);
            else if (cb != null && !mBrowserResolvePageMode && fallbackBrowserResolveToPage(cb)) return;
            else if (browserOnlyFinal()) markBrowserOnly("timeout", mfMarkPage, mBrowserResolveEpId);
            clearBrowserResolveState();
            if (cb != null) cb.onFailed();
        };
        mBrowserResolveHandler.postDelayed(mBrowserResolveTimeout, ms);
    }

    private void armBrowserResolveTimeoutAtLeast(long ms) {
        long remain = mBrowserResolveDeadlineAt - System.currentTimeMillis();
        armBrowserResolveTimeout(Math.max(ms, remain));
    }

    // 九修：解流轮询（1 秒）——唤醒+静音起播+重探，不只等嗅探回调。
    // 点集后路由已变（SPA 进了目标集页）但无流：5 秒模拟一次手动刷新（reload 当前集页）再等，
    // 这正是 Liu 手动「回浏览器选集+刷新再推」能成的那一步；路由没变说明点集没生效，提前导航集页。
    // 导航集页模式：落地 6 秒仍无流同样 reload 一次。只刷新同片当前页，绝不刷新到别的片。
    private static long elapsed0(long at) { return System.currentTimeMillis() - at; }
    private void scheduleBrowserResolvePoll() {
        if (mBrowserResolvePoll != null) mBrowserResolveHandler.removeCallbacks(mBrowserResolvePoll);
        mBrowserResolvePoll = () -> {
            BrowserResolveCallback cb = mBrowserResolveCallback;
            if (cb == null || mBinding == null || mBinding.web == null) return;
            wakeBrowserResolve();
            // youzidj v15：decl/凭证形 seeding 期间除 FRAME_TRIGGER 外加 PUSH_TRIGGER
            // 主动点播（顶层主视频 play/overlay/当前集，JS 内 claim 6 秒节流与 FRAME
            // 单点仲裁），确保后台页视频真起播种 grant；静音 guard 由 wake 先装、
            // FRAME 后评再装，PUSH 本身不解除静音。非 decl 形不加，行为不变。
            if (declCredentialFormKnown()) {
                // decl 中途才出现时交付窗延到起算+45 秒（只延长不缩短既有延期）。
                long declRemain = mBrowserResolveAt + DECL_RESOLVE_TIMEOUT_MS - System.currentTimeMillis();
                if (declRemain > 0 && mBrowserResolveDeadlineAt < mBrowserResolveAt + DECL_RESOLVE_TIMEOUT_MS)
                    armBrowserResolveTimeoutAtLeast(declRemain);
                // 只在已落地目标页触发：集页模式 PageDone+identity 一致，点集模式
                // 当前页 identity 与目标集页一致；旧页不点当前集/不播旧页。
                String trigTarget = mBrowserResolvePageMode ? mBrowserResolveTargetPage
                        : pushEpPageUrl(mBrowserResolveEpId);
                // youzidj v16：当前 URL 已是目标集即算落地（SPA/hash 切集无
                // onPageFinished，PageDone 永不置位是 seeding 后不交付的断点）。
                if (mBrowserResolvePageMode && resolvePageMatches(curWebUrl(), mBrowserResolveTargetPage)) {
                    mBrowserResolvePageStarted = true;
                    if (elapsed0(mBrowserResolveAt) > 1200 || hasPushDeclMaster()) mBrowserResolvePageDone = true;
                }
                boolean trigPageOk = !mPageStateDiag.contains("verify=1") && (mBrowserResolvePageMode
                        ? (mBrowserResolvePageDone && resolvePageMatches(curWebUrl(), trigTarget))
                        : (!trigTarget.isEmpty() && resolvePageMatches(curWebUrl(), trigTarget)));
                try {
                    if (trigPageOk) mBinding.web.evaluateJavascript(
                            "window.__museTrigTargetEp=" + declTargetEpNum(trigTarget, "") + ";" + PUSH_TRIGGER_JS, value -> {
                        if (mBrowserResolveCallback != cb || value == null) return;
                        String acted = value.replace("\"", "");
                        if (!acted.isEmpty()) DebugLogStore.add(LogCategory.PLAY, "WebPlay",
                                "push seeding acted=" + acted + " targetEp=" + declTargetEpNum(trigTarget, ""), false);
                        if ((acted.contains("play") || acted.contains("overlay")
                                || acted.contains("cur") || acted.contains("skip"))
                                && mBrowserResolveTriggeredAt == 0) {
                            mBrowserResolveTriggeredAt = System.currentTimeMillis();
                            armBrowserResolveTimeoutAtLeast(12000);
                        }
                    });
                } catch (Throwable ignored) {}
            }
            // kankanya v2/v3：每轮触发 iframe 内点播放（JS 内 6 秒节流），导航集页/点集路由后都覆盖。
            // 触发已点播放时记时刻：api 换流在途不 reload 刷掉、超时从触发起再给 12 秒，
            // 免得流刚出就超时/被刷新，后台播着播放器却没反应。
            try {
                mBinding.web.evaluateJavascript("window.__museResolveMute=" + (mActivityResumed ? 0 : 1) + ";" + FRAME_TRIGGER_JS, value -> {
                    if (mBrowserResolveCallback != cb || value == null) return;
                    String acted = value.replace("\"", "");
                    if ((acted.contains("play") || acted.contains("skip")) && mBrowserResolveTriggeredAt == 0) {
                        mBrowserResolveTriggeredAt = System.currentTimeMillis();
                        armBrowserResolveTimeoutAtLeast(12000);
                    }
                });
            } catch (Throwable ignored) {}
            long elapsed = System.currentTimeMillis() - mBrowserResolveAt;
            adoptPendingPushSniff();
            readPnlClickState(false);
            readPageState(() -> {
                long capRemain = mBrowserResolveAt + 120000 - System.currentTimeMillis();
                if (capRemain > 0) armBrowserResolveTimeoutAtLeast(Math.min(60000, capRemain));
            });
            // 点击被吞自愈：已 clicked、6 秒无嗅流、页无 busy/验证时重点击一次
            // （站方 busy 同钮会自行忽略；busy 非空不重点击，免重置清单点击戳）。
            if (!mResolveRetried && elapsed > 10000 && mResolveClickDiag.startsWith("clicked")
                    && mBrowserResolveSniff.isEmpty() && mPushPendingSniff.isEmpty() && !manifestReady()
                    && System.currentTimeMillis() - mPageStateAt < 3000
                    && mPageStateDiag.contains("verify=0") && mPageStateDiag.contains("busy=|")) {
                String[] rpp = musePnlParts(mBrowserResolveEpId);
                if (rpp != null) {
                    mResolveRetried = true;
                    logResolveDiag("retry-click", -9);
                    try {
                        mBinding.web.evaluateJavascript(musePnlClickJs(rpp[0], rpp[1], true), v -> {
                            if (mBrowserResolveCallback != cb || v == null) return;
                            String r = v.replace("\"", "");
                            if (r.startsWith("clicked")) mResolveClickDiag = r;
                        });
                    } catch (Throwable ignored) {}
                }
            }
            if (!mPushPendingSniff.isEmpty()) logResolveDiag("pending-sniff", -9);
            String cur = curWebUrl();
            if (mBrowserResolvePageMode) {
                tryDeliverPageResolve(false);
                if (mBrowserResolveCallback != cb) return;
                if (!mPageStateDiag.contains("verify=1") && !mBrowserResolveReloaded && !browserOnlyForm() && !declTrialSuppressesReload() && System.currentTimeMillis() - mResolveProbeInFlightAt > 2500 && elapsed > 4000 && mBrowserResolvePageDone
                        && (mBrowserResolveTriggeredAt == 0 || System.currentTimeMillis() - mBrowserResolveTriggeredAt > 4000)
                        && cur != null && !cur.isEmpty()
                        && pushPageIdentity(cur).equals(pushPageIdentity(mBrowserResolveTargetPage))) {
                    mBrowserResolveReloaded = true;
                    mBrowserResolvePageDone = false;
                    mBrowserResolveSniff = "";
                    DebugLogStore.add(LogCategory.PLAY, "WebPlay", "push 导航集页无流，模拟刷新 url=" + cur, false);
                    try { mBinding.web.reload(); } catch (Throwable ignored) {}
                    armBrowserResolveTimeoutAtLeast(12000);
                }
            } else {
                boolean routed = cur != null && !cur.isEmpty() && !cur.equals(mBrowserResolveStartUrl);
                // SPA 点集不换 URL：与 TV 同口径周期复探（探针在途守卫节流），
                // pending sniff/清单捕获/集校验不再等 URL 变化才复查。
                if (routed || elapsed > 1500) {
                    // 路由已进目标集：探针主片可认（须非旧流/非广告/非换片黑名单），不等嗅探。
                    try {
                        if (System.currentTimeMillis() - mResolveProbeInFlightAt < 2500) { /* v14:探针在途不叠发，防序号互废 */ }
                        else {
                        mResolveProbeInFlightAt = System.currentTimeMillis();
                        final String probeAnchor = mPushPageUrl; mPushProbePageUrl = probeAnchor; final int probeSeq = ++mPushProbeSeq; final int rSeq = ++mResolveProbeSeq; mBinding.web.evaluateJavascript(PROBE_JS, value -> {
                            if (rSeq == mResolveProbeSeq) mResolveProbeInFlightAt = 0;
                            // youzidj v16 P1-4：旧探针迟到回调不覆盖新状态。
                            if (rSeq < mResolveProbeSeq) return;
                            if (mBrowserResolveCallback != cb || mBrowserResolvePageMode) return;
                            JSONObject pobj = parseProbeJson(value);
                            if (pobj != null) storePushStreamFields(pobj, probeAnchor);
                            String main = mPushMainStream;
                            // 九修R1：探针主片须过集页校验（cur 集与目标集相符）且不是点按前基线主片，
                            // DOM 滞后时旧集主片不交付、继续等下一轮重探，宁等不播错集。
                            int epSt = pobj == null ? 0 : browserResolveProbeEpState(pobj, mBrowserResolveEpId, pushEpPageUrl(mBrowserResolveEpId));
                            boolean sameMain = main.equals(mBrowserResolveKnownStream) || main.equals(mBrowserResolveKnownMain);
                            // kankanya v5：同址主片强匹配、或同线集名弱匹配且已路由到目标集才交付；明说不符不交付。
                            if (pobj != null && !TextUtils.isEmpty(main)
                                    && (sameMain ? (epSt == 3 || epSt == 1) : (epSt == 3 || epSt == 1 || epSt == 2))
                                    && isPushStreamUrl(main) && !mPushAdSrcs.contains(main) && !isPrevPushStream(main)) {
                                Map<String, String> h = pushPlayHeaders(main);
                                clearBrowserResolveState();
                                offerPushHeaderSets(main);
                                cb.onStream(main, h);
                                return;
                            }
                            // kankanya v5：点集嗅流先过集校验暂存，探针跟上（强/同线弱/不可识别）再交付，不裸交。
                            String pendingSniff = mBrowserResolveSniff;
                            boolean pendingSame = pendingSniff.equals(mBrowserResolveKnownStream) || pendingSniff.equals(mBrowserResolveKnownMain);
                            // v7：状态2同址不交付，双端同口径（电视同址须强/弱，手机不再状态2交同址）。
                            if (pobj != null && !TextUtils.isEmpty(pendingSniff)
                                    && (pendingSame ? (epSt == 3 || epSt == 1) : (epSt == 3 || epSt == 1 || epSt == 2))
                                    && isPushStreamUrl(pendingSniff) && !mPushAdSrcs.contains(pendingSniff)
                                    && !isPrevPushStream(pendingSniff)) {
                                Map<String, String> h = pushPlayHeaders(pendingSniff);
                                clearBrowserResolveState();
                                offerPushHeaderSets(pendingSniff);
                                cb.onStream(pendingSniff, h);
                            }
                            // 加密清单捕获交付：集校验强/弱/不可识别，或已点集且探针无当前集信息
                            // 等满 3 秒（面板点集本身绑线+集，宁等不播错集：epSt=-1 明说不符拒交）。
                            String mfTarget = pushEpPageUrl(mBrowserResolveEpId);
                            boolean mfIdentity = manifestIdentityOk(curWebUrl(), mfTarget);
                            if (mBrowserResolveCallback == cb
                                    && manifestDeliverable("resolve", epSt, mfIdentity)) {
                                String mfUri = manifestDeliveryRef();
                                Map<String, String> h = pushPlayHeaders(mfUri);
                                logResolveDiag("mf-deliver", epSt);
                                clearBrowserResolveState();
                                cb.onStream(mfUri, h);
                                return;
                            }
                            if (epSt == -1 && !mMfCapDataUri.isEmpty()) logResolveDiag("mf-ep-mismatch", epSt);
                            // youzidj v6：点集路由后 main/sniff 皆空时声明 master 交付（集校验/旧片/广告门同主片，头现取 cookie+试头）。
                            String decl = mPushDeclMaster == null ? "" : mPushDeclMaster;
                            boolean sameDecl = decl.equals(mBrowserResolveKnownDecl) || decl.equals(mBrowserResolveKnownStream) || decl.equals(mBrowserResolveKnownMain);
                            // youzidj v11 P1-3：decl 交付不等 grant 是切集 403 根源——
                            // 集校验合格后还须 grant 试取 200（cookie 名/值变化即重测，
                            // 就绪自动交付不等重点）；首见/同址候选试通才绑集。
                            // 试取不结论且已触发点播、临近超时才兜底交付不死等。
                            // youzidj v15 身份路：探针无当前集信息（epSt=0、curEpName 空）时，
                            // 当前页 identity 与目标集页一致（resolvePageMatches 绑片+线+集，
                            // episode-N 集段已认）即算已落地目标集，epSt=0 不再挡试取/交付；
                            // grant 试取 200 仍是硬门，宁等不播错集。试取在 decl 出现后即跑
                            // （epSt=-1 明说不符除外），不等强匹配；403 继续轮询重试，
                            // cookie 变化重测语义不变。交付回调复核 decl 仍为当前候选/非广告期。
                            String declTargetPage = pushEpPageUrl(mBrowserResolveEpId);
                            boolean declIdentity = epSt == 0 && !declTargetPage.isEmpty()
                                    && resolvePageMatches(curWebUrl(), declTargetPage)
                                    && declIdentityFresh(decl, mBrowserResolveKnownDecl, mBrowserResolveAt,
                                            resolvePageMatches(mBrowserResolveStartUrl, declTargetPage),
                                            mBrowserResolveBaselineDeclSig, pushPlayHeaders(decl));
                            // youzidj v17：decl 已过广告路径/旧片/身份/grant 门，adPlaying（常为 skip 控件误认）不再一票否决交付。
                            boolean declEpOk = (sameDecl ? (epSt == 3 || epSt == 1 || declIdentity)
                                    : (epSt == 3 || epSt == 1 || epSt == 2 || declIdentity));
                            if (mBrowserResolveCallback == cb && pobj != null && !decl.isEmpty()
                                    && epSt != -1 && hasPushDeclMaster()) {
                                String curNorm = resolveEpNameNorm(pobj.optString("curEpName", ""));
                                Runnable deliverDecl = () -> {
                                    // v16 P1-4：异步交付复核当前页仍是目标集。
                                    if (mBrowserResolveCallback != cb || !declEpOk
                                            || !decl.equals(mPushDeclMaster)
                                            || (declIdentity && !resolvePageMatches(curWebUrl(), declTargetPage))) {
                                        if (mBrowserResolveCallback == cb && mBrowserResolvePoll != null)
                                            mBrowserResolveHandler.post(mBrowserResolvePoll);
                                        return;
                                    }
                                    bindDeclEp(decl, curNorm);
                                    mPushDeclTrust = 1;
                                    Map<String, String> h = pushPlayHeaders(decl);
                                    clearBrowserResolveState();
                                    offerPushHeaderSets(decl, true);
                                    DebugLogStore.add(LogCategory.PLAY, "WebPlay", "push decl 交付 ep=" + curNorm, false);
                                    cb.onStream(decl, h);
                                };
                                if (declGrantReady(decl, pushPlayHeaders(decl), deliverDecl)) {
                                    if (declEpOk) deliverDecl.run();
                                    else logDeclSkip(epSt, true, false, sameDecl, declIdentity);
                                } else if (declEpOk && declTrialInconclusive()
                                        && mBrowserResolveTriggeredAt > 0
                                        && System.currentTimeMillis() - mBrowserResolveAt > 10000) deliverDecl.run();
                                else if (!declEpOk)
                                    logDeclSkip(epSt, true, false, sameDecl, declIdentity);
                            } else if (mBrowserResolveCallback == cb) {
                                logDeclSkip(epSt, !decl.isEmpty(), false, sameDecl, declIdentity);
                            }
                        });
                        }
                    } catch (Throwable ignored) {}
                    if (!mPageStateDiag.contains("verify=1") && routed && !mBrowserResolveReloaded && !browserOnlyForm() && !declTrialSuppressesReload() && System.currentTimeMillis() - mResolveProbeInFlightAt > 2500 && elapsed > 4000
                            && (mBrowserResolveTriggeredAt == 0 || System.currentTimeMillis() - mBrowserResolveTriggeredAt > 4000)
                            && pushPageIdentity(cur).equals(pushPageIdentity(mBrowserResolveStartUrl))) {
                        mBrowserResolveReloaded = true;
                        // 九修R2：刷新不占用唯一回落机会——不置 FellBack，刷新后仍无流时超时走回落导航集页二次机会。
                        DebugLogStore.add(LogCategory.PLAY, "WebPlay", "push 点集路由已变无流，模拟刷新 url=" + cur, false);
                        try { mBinding.web.reload(); } catch (Throwable ignored) {}
                        armBrowserResolveTimeoutAtLeast(12000);
                    }
                } else if (!mPageStateDiag.contains("verify=1") && elapsed > 5000 && !mBrowserResolveFellBack && !browserOnlyForm()) {
                    if (fallbackBrowserResolveToPage(cb)) return;
                }
            }
            if (mBrowserResolveCallback == cb) mBrowserResolveHandler.postDelayed(mBrowserResolvePoll, 500); // youzidj v11：轮询 1s→500ms，grant 就绪更快交付
        };
        mBrowserResolveHandler.postDelayed(mBrowserResolvePoll, 500);
    }

    private boolean fallbackBrowserResolveToPage(BrowserResolveCallback cb) {
        if (mBrowserResolveFellBack || cb == null) return false;
        String page = pushEpPageUrl(mBrowserResolveEpId);
        if (!pushFallbackPageOk(page)) return false;
        mBrowserResolveFellBack = true;
        DebugLogStore.add(LogCategory.PLAY, "WebPlay", "push 点集失败，导航集页兜底 url=" + page, false);
        // 九修R1/R2：基线主片/已知嗅流/已刷新标记跨回落保留（startBrowserPageResolve 会清状态并
        // 以当前主片重记基线——点集已路由到目标集时那可能正是目标主片，覆盖后旧集校验失效；
        // 已刷新过则集页模式不再二次刷新、等待缩短，封顶最坏等待）。
        String keepMain = mBrowserResolveKnownMain;
        String keepDecl = mBrowserResolveKnownDecl;
        String keepStream = mBrowserResolveKnownStream;
        boolean keepReloaded = mBrowserResolveReloaded;
        long keepTriggeredAt = mBrowserResolveTriggeredAt;
        String keepEpId = mBrowserResolveEpId;
        startBrowserPageResolve(page, cb);
        mBrowserResolveKnownMain = keepMain;
        mBrowserResolveKnownDecl = keepDecl;
        mBrowserResolveKnownStream = keepStream;
        mBrowserResolveReloaded = keepReloaded;
        mBrowserResolveTriggeredAt = keepTriggeredAt;
        mBrowserResolveEpId = keepEpId;
        if (keepReloaded) armBrowserResolveTimeoutAtLeast(12000);
        return true;
    }

    private void startBrowserResolve(String epId, BrowserResolveCallback callback) {
        // 上一单未完先静默取消（只清状态、不回调旧单——旧单的播放器已切走别的集，Layer 1 守卫本就会丢弃它）。
        clearBrowserResolveState();
        mBrowserResolveCallback = callback;
        mBrowserResolveEpId = epId;
        mBrowserResolveFellBack = false;
        mBrowserResolveKnownStream = mPushLastSniff == null ? "" : mPushLastSniff;
        mBrowserResolveKnownMain = mPushMainStream == null ? "" : mPushMainStream;
        mBrowserResolveKnownDecl = mPushDeclMaster == null ? "" : mPushDeclMaster;
        mBrowserResolveBaselineDeclSig = declBaselineSig(mBrowserResolveKnownDecl, pushPlayHeaders(mBrowserResolveKnownDecl));
        mBrowserResolveAt = System.currentTimeMillis();
        mBrowserResolveReloaded = false;
        mBrowserResolveTriggeredAt = 0;
        mBrowserResolveStartUrl = curWebUrl();
        if (mBrowserResolveStartUrl == null || mBrowserResolveStartUrl.isEmpty()) mBrowserResolveStartUrl = mPushPageUrl;
        // 九修：唤醒后台页（计时器+可见性+静音起播），否则 SPA 点集不发取流请求。
        wakeBrowserResolve();
        armManifestCapture("resolve");
        mResolveClickDiag = "";
        mResolveRetried = false;
        mPageStateGen++; mPageStateDiag = "";
        scheduleBrowserResolvePoll();
        // 先静音全部 video 元素再点——点按会切掉浏览器自己的当前播放，静音避免后台出声。
        int bareEp = museBareEp(epId);
        String btnName = museBtnName(epId);
        String[] nidParts = museNidParts(epId);
        String[] pnlParts = musePnlParts(epId);
        String js = pnlParts != null ? musePnlClickJs(pnlParts[0], pnlParts[1])
                : nidParts != null && nidParts[1].matches("\\d{1,4}") ? museBareClickJs(Integer.parseInt(nidParts[1]))
                : nidParts != null ? museNidClickJs(nidParts[0], nidParts[1])
                : bareEp >= 0 ? museBareClickJs(bareEp)
                : btnName != null ? museBtnClickJs(btnName)
                : "(function(){try{var vs=document.querySelectorAll('video');for(var i=0;i<vs.length;i++){try{if(!window.__museMuteOrig)window.__museMuteOrig=new WeakMap();if(!window.__museMuteOrig.has(vs[i]))window.__museMuteOrig.set(vs[i],{m:vs[i].muted,v:vs[i].volume});vs[i].muted=true;vs[i].volume=0;}catch(e){}}var b=document.querySelector('button[data-id=\""
                + escapeBrowserClickId(epId) + "\"]');if(!b)return 'not-found';try{window.__museMfClickAt=Date.now();}catch(e){}b.click();return 'clicked';}catch(e){return 'error';}})()";
        armBrowserResolveTimeout(resolveTimeoutMs()); // youzidj v15：decl/凭证形 45 秒，非 decl 形 15 秒不变
        try {
            mBinding.web.evaluateJavascript(js, value -> {
                if (mBrowserResolveCallback != callback) return;
                String r = value == null ? "" : value.replace("\"", "");
                mResolveClickDiag = r;
                if (r.startsWith("clicked")) noteManifestClick();
                logResolveDiag("click", -9);
                if ("not-found".equals(r) || "error".equals(r)) {
                    BrowserResolveCallback cb = mBrowserResolveCallback;
                    if (fallbackBrowserResolveToPage(cb)) return;
                    clearBrowserResolveState();
                    if (cb != null) cb.onFailed();
                }
                // 'clicked'：等嗅探抓流（15 秒超时兜底）。
            });
        } catch (Throwable e) {
            BrowserResolveCallback cb = mBrowserResolveCallback;
            clearBrowserResolveState();
            if (cb != null) cb.onFailed();
        }
    }

    /** push v19 (B)：在后台浏览器里导航到指定播放页解流（主线程）。复用 (c) 的接单状态
     *（已知流/起算时刻/超时/嗅流回交），区别：不点按钮，先静音当前页全部 video 再 loadUrl；
     * 导航后新页自动播放也要静音——onPageFinished 里待解单未完时再静音一次，另有 2 秒延迟
     * 补静音（video 元素由站方 JS 后建时兜底）。导航会切掉浏览器自己的当前播放，与 (c) 同款副作用。
     * maybeDeliverBrowserResolve 不用改：它只有时间守卫（mPushSniffAt < mBrowserResolveAt 拦旧流），
     * 没有页面守卫；导航开始时 onPageStarted 把 mPushSniffAt 清零，新页嗅到的流时间戳在起算时刻之后，正常回交。 */
    /** 推送 m3u8 页修法（主线程）：直链集地址不导航，直接经回调交回播放器。先静默清掉上一单（与 startBrowserPageResolve 同款）。 */
    private void deliverDirectPageStream(String pageUrl, BrowserResolveCallback callback) {
        clearBrowserResolveState();
        if (isFinishing() || isDestroyed()) {
            callback.onFailed();
            return;
        }
        Map<String, String> headers = pushPlayHeaders(pageUrl);
        DebugLogStore.add("WebPlay", "page-resolve direct stream, no navigate url=" + pageUrl);
        offerPushHeaderSets(pageUrl);
        callback.onStream(pageUrl, headers);
    }

    private void startBrowserPageResolve(String pageUrl, BrowserResolveCallback callback) {
        clearBrowserResolveState();
        mBrowserResolveCallback = callback;
        mBrowserResolvePageMode = true;
        mBrowserResolveKnownStream = mPushLastSniff == null ? "" : mPushLastSniff;
        mBrowserResolveKnownMain = mPushMainStream == null ? "" : mPushMainStream;
        mBrowserResolveKnownDecl = mPushDeclMaster == null ? "" : mPushDeclMaster;
        mBrowserResolveBaselineDeclSig = declBaselineSig(mBrowserResolveKnownDecl, pushPlayHeaders(mBrowserResolveKnownDecl));
        mBrowserResolveAt = System.currentTimeMillis();
        mBrowserResolveReloaded = false;
        mBrowserResolveTriggeredAt = 0;
        mBrowserResolveStartUrl = curWebUrl();
        if (mBrowserResolveStartUrl == null || mBrowserResolveStartUrl.isEmpty()) mBrowserResolveStartUrl = mPushPageUrl;
        mBrowserResolveTargetPage = pageUrl;
        wakeBrowserResolve();
        mPageStateGen++; mPageStateDiag = ""; mResolveRetried = false;
        armManifestCapture("pageresolve");
        mResolveClickDiag = "";
        scheduleBrowserResolvePoll();
        // 先静音当前页全部 video 再导航——导航会切掉浏览器自己的当前播放，静音避免后台出声。
        try {
            if (!mActivityResumed) mBinding.web.evaluateJavascript(MUTE_ALL_VIDEOS_JS, null);
        } catch (Throwable ignored) {
        }
        armBrowserResolveTimeout(resolveTimeoutMs()); // youzidj v15：decl/凭证形 45 秒，非 decl 形 15 秒不变
        // 导航后补静音：站方播放器由 JS 后建 video 元素时，onPageFinished 那次未必赶得上，
        // 2 秒后再评一次（仍在待解才执行；clearBrowserResolveState 会撤掉它）。
        mBrowserResolveMute = () -> {
            if (mBrowserResolveCallback != callback) return;
            try {
                if (!mActivityResumed && mBinding != null && mBinding.web != null) mBinding.web.evaluateJavascript(MUTE_ALL_VIDEOS_JS, null);
            } catch (Throwable ignored) {
            }
        };
        mBrowserResolveHandler.postDelayed(mBrowserResolveMute, 2000);
        try {
            mBinding.web.loadUrl(pageUrl);
        } catch (Throwable e) {
            BrowserResolveCallback cb = mBrowserResolveCallback;
            clearBrowserResolveState();
            if (cb != null) cb.onFailed();
        }
    }

    /** push v18 (c)：只清待解单状态，不回调（调用方在清状态前后自行决定是否回调）。 */
    private void clearBrowserResolveState() {
        mPageStateGen++;
        // 交付/超时/取消主动 disarm 清单 hook（终审 F）；新一单随后重新武装。
        disarmManifestCapture();
        if (mBrowserResolveTimeout != null) {
            mBrowserResolveHandler.removeCallbacks(mBrowserResolveTimeout);
            mBrowserResolveTimeout = null;
        }
        // push v19 (B)：撤掉页面兜底的延迟补静音（(c) 路从不设它，这里恒为 null，不影响 (c)）。
        if (mBrowserResolveMute != null) {
            mBrowserResolveHandler.removeCallbacks(mBrowserResolveMute);
            mBrowserResolveMute = null;
        }
        // push v25 (B)：撤掉页面兜底的嗅流等待，复位页面模式（(c) 路从不设，恒为初值）。
        if (mBrowserResolveForce != null) {
            mBrowserResolveHandler.removeCallbacks(mBrowserResolveForce);
            mBrowserResolveForce = null;
        }
        if (mBrowserResolvePoll != null) {
            mBrowserResolveHandler.removeCallbacks(mBrowserResolvePoll);
            mBrowserResolvePoll = null;
        }
        mBrowserResolveReloaded = false;
        mBrowserResolveTriggeredAt = 0;
        mBrowserResolveStartUrl = "";
        mBrowserResolveTargetPage = "";
        mBrowserResolvePageMode = false;
        mBrowserResolvePageStarted = false;
        mBrowserResolvePageDone = false;
        mBrowserResolveSniff = "";
        mBrowserResolveCallback = null;
        mBrowserResolveKnownStream = "";
        mBrowserResolveKnownMain = "";
        mBrowserResolveKnownDecl = "";
        mBrowserResolveBaselineDeclSig = "";
        // kankanya v3：解流结束（交付/失败/超时/取消）停后台视频含 iframe——此前只
        // web.onPause，iframe 视频继续播出声、抢音频焦点把播放器暂停，须手动点播放。
        // 用户已回到浏览器前台时只撤静音守卫、不停他正在看的视频。
        try {
            if (mBinding != null && mBinding.web != null) {
                mBinding.web.evaluateJavascript(mActivityResumed ? RESOLVE_GUARD_CLEAR_JS : RESOLVE_STOP_JS, null);
            }
        } catch (Throwable ignored) {
        }
        if (mBrowserResolveWebResumed && !mActivityResumed && !isFinishing() && !isDestroyed()) {
            // youzidj v18：此前紧跟停播 JS 立即 web.onPause，异步 JS 被推迟未跑，
            // 后台视频继续出声抢音频焦点、播放器被暂停须手动点播放。改为保持唤醒
            // 30 秒让停播守卫压住站方自恢复，再恢复可见性并暂停；新解单/回前台撤掉。
            if (mBrowserResolveStopRestore != null)
                mBrowserResolveHandler.removeCallbacks(mBrowserResolveStopRestore);
            mBrowserResolveStopRestore = () -> {
                mBrowserResolveStopRestore = null;
                if (mActivityResumed || mBrowserResolveCallback != null || isFinishing() || isDestroyed()) return;
                mBrowserResolveWebResumed = false;
                try {
                    if (mBinding != null && mBinding.web != null) {
                        mBinding.web.evaluateJavascript(BROWSER_RESOLVE_RESTORE_JS, null);
                        mBinding.web.onPause();
                    }
                } catch (Throwable ignored) {
                }
            };
            mBrowserResolveHandler.postDelayed(mBrowserResolveStopRestore, 30000);
        } else if (mActivityResumed) {
            mBrowserResolveWebResumed = false;
        }
    }

    /**
     * push v18 (c)：嗅到新流时，若有待解单且该流不是点按前已知的旧流，回交给等待中的播放器。
     * 后台线程调用（shouldInterceptRequest 嗅探分支），回调贴回主线程；广告黑名单流在嗅探
     * 分支入口已滤掉，不会进这里。片头广告流若不在黑名单里仍可能被当作正片交回——原型已知风险，待真机验证。
     */
    private void maybeDeliverBrowserResolve(String url) {
        BrowserResolveCallback cb = mBrowserResolveCallback;
        if (cb == null) return;
        if (TextUtils.isEmpty(url) || isPrevPushStream(url)) return;
        // kankanya v3：同址流（与上一集相同）在导航集页模式先记候选，落地后由
        // tryDeliverPageResolve 判定交付；点按钮模式照旧不认已知旧流。
        if (url.equals(mBrowserResolveKnownStream) && !mBrowserResolvePageMode) return;
        if (mPushSniffAt < mBrowserResolveAt) return;
        Map<String, String> headers = pushPlayHeaders(url);
        runOnUiThread(() -> {
            if (mBrowserResolveCallback != cb) return;
            // push v25 (B)：页面兜底模式不再「导航后第一条新嗅流立刻交回」——同站广告帧（missav2 /herebyad4）
            // 的 mp4 会抢先被交出去。改为记下候选嗅流，交给 tryDeliverPageResolve 按「探针主片 > 嗅流」定。
            // (c) 点按钮模式照旧立刻交回（点集瞬间探针可能还读到旧集主片，会播错集）。
            if (mBrowserResolvePageMode) {
                if (!mBrowserResolvePageStarted) return;
                mBrowserResolveSniff = url;
                tryDeliverPageResolve(false);
                if (!mBrowserResolvePageDone && mBrowserResolveForce == null) {
                    mBrowserResolveForce = () -> {
                        mBrowserResolveForce = null;
                        if (mBrowserResolveCallback != cb) return;
                        tryDeliverPageResolve(true);
                    };
                    mBrowserResolveHandler.postDelayed(mBrowserResolveForce, BROWSER_RESOLVE_SNIFF_WAIT_MS);
                }
                return;
            }
            // kankanya v5：点集模式异址嗅流不再零集校验裸交——现跑探针，强/同线弱/不可识别才交；
            // 探针滞后明说不符或无信息时暂存候选，等轮询探针跟上再交（回落导航兜底，不死等）。
            try {
                final String probeAnchor = mPushPageUrl; mPushProbePageUrl = probeAnchor; final int probeSeq = ++mPushProbeSeq; mBinding.web.evaluateJavascript(PROBE_JS, value -> {
                    // youzidj v14 P1-6：序号被更新探针作废时嗅流候选暂存不丢，轮询探针跟上再交。
                    if (probeSeq < mPushProbeSeq) { if (mBrowserResolveCallback == cb && !mBrowserResolvePageMode) mBrowserResolveSniff = url; return; }
                    if (mBrowserResolveCallback != cb || mBrowserResolvePageMode) return;
                    JSONObject pobj = parseProbeJson(value);
                    int epSt = pobj == null ? 0 : browserResolveProbeEpState(pobj, mBrowserResolveEpId, pushEpPageUrl(mBrowserResolveEpId));
                    boolean sniffSame = url.equals(mBrowserResolveKnownStream) || url.equals(mBrowserResolveKnownMain);
                    if (sniffSame ? (epSt == 3 || epSt == 1) : (epSt == 3 || epSt == 1 || epSt == 2)) {
                        clearBrowserResolveState();
                        offerPushHeaderSets(url);
                        cb.onStream(url, headers);
                    } else {
                        mBrowserResolveSniff = url;
                    }
                });
            } catch (Throwable ignored) {
                mBrowserResolveSniff = url;
            }
        });
    }

    /**
     * push v25 (B)：页面兜底模式的回交判定（主线程）。现跑 PROBE_JS：探针 mainStream（主播放器声明地址，
     * 按结构认，不用时长）可用且不在广告黑名单 → 交主片；否则在目标页已落地或嗅流等待到点（force）时，
     * 交候选嗅流（仍排除探针广告黑名单）；都没有就继续等（15 秒超时照旧走 onFailed）。
     */
    private void tryDeliverPageResolve(boolean force) {
        BrowserResolveCallback cb = mBrowserResolveCallback;
        if (cb == null || !mBrowserResolvePageMode || mBinding == null || mBinding.web == null) return;
        // youzidj v14：解流探针在途不叠发——500ms 轮询叠发全量探针、序号互废，
        // 回调永远被下一轮作废，decl 交付/grant 试取永不执行（实机日志无试取行）。
        if (!force && System.currentTimeMillis() - mResolveProbeInFlightAt < 2500) return;
        mResolveProbeInFlightAt = System.currentTimeMillis();
        try {
            final String probeAnchor = mPushPageUrl; mPushProbePageUrl = probeAnchor; final int probeSeq = ++mPushProbeSeq; final int rSeq = ++mResolveProbeSeq; mBinding.web.evaluateJavascript(PROBE_JS, value -> {
                if (rSeq == mResolveProbeSeq) mResolveProbeInFlightAt = 0;
                if (rSeq < mResolveProbeSeq) return;
                if (mBrowserResolveCallback != cb) return;
                JSONObject pobj = parseProbeJson(value);
                if (pobj != null) storePushStreamFields(pobj, probeAnchor);
                String main = mPushMainStream;
                // 九修R1：集页模式探针主片同样过集页校验（目标集页反查目标集；epId 只在它指向本集页时才算数，
                // 直达集页时残留的旧 epId 不参与），且不是导航前基线主片，DOM 滞后旧集主片不交付。
                String effEpId = resolvePageMatches(mBrowserResolveTargetPage, pushEpPageUrl(mBrowserResolveEpId)) ? mBrowserResolveEpId : "";
                int epSt = pobj == null ? 0 : browserResolveProbeEpState(pobj, effEpId, mBrowserResolveTargetPage);
                boolean sameMain = main.equals(mBrowserResolveKnownMain) || main.equals(mBrowserResolveKnownStream);
                // kankanya v4：同址主片不再被 KnownStream 拒绝，但须集校验强匹配，或集名弱匹配且目标页已落地；
                // 探针明说当前集不符（epSt=-1）时主片/嗅流都不交付。
                if (pobj != null && !TextUtils.isEmpty(main)
                        && (sameMain ? (mBrowserResolvePageDone && (epSt == 3 || epSt == 1)) : (epSt == 3 || epSt == 1 || epSt == 2))
                        && isPushStreamUrl(main)
                        && !mPushAdSrcs.contains(main) && !isPrevPushStream(main)) {
                    Map<String, String> h = pushPlayHeaders(main);
                    clearBrowserResolveState();
                    offerPushHeaderSets(main);
                    cb.onStream(main, h);
                    return;
                }
                String sniff = mBrowserResolveSniff;
                // kankanya v3：候选丢失（嗅流早于导航开始标记/同址去重）时，落地后认领
                // 本单期间嗅到的最新流，不等超时。
                if (TextUtils.isEmpty(sniff) && mBrowserResolvePageDone && mPushLastSniff != null
                        && !mPushLastSniff.isEmpty() && mPushSniffAt >= mBrowserResolveAt
                        && isPushStreamUrl(mPushLastSniff)) {
                    sniff = mPushLastSniff;
                    mBrowserResolveSniff = sniff;
                }
                boolean sameSniff = sniff.equals(mBrowserResolveKnownStream) || sniff.equals(mBrowserResolveKnownMain);
                // v7：lambda 捕获须 effectively final（v3 引入编译错误，真实 classpath javac 1 error）。
                final String sniffFinal = sniff;
                // kankanya v4：嗅流交付过集校验——异址嗅流探针明说不符不交付；同址嗅流须强匹配，
                // 或集名弱匹配且目标页已落地，旧集残留同址流不冒充目标集。
                // v7：状态0不再只认 force 那一次（PageDone 晚于 force 就死等到超时）；落地完成且嗅流等待期满后轮询可交，与电视同口径。
                boolean sniffEpOk = sameSniff ? (mBrowserResolvePageDone && (epSt == 3 || epSt == 1)) : (epSt == 3 || epSt == 1 || epSt == 2 || (mBrowserResolvePageDone && epSt == 0 && (force || System.currentTimeMillis() - mBrowserResolveAt >= BROWSER_RESOLVE_SNIFF_WAIT_MS + 3000)));
                if (!TextUtils.isEmpty(sniff) && sniffEpOk && !mPushAdSrcs.contains(sniff) && !isPrevPushStream(sniff)
                        && (mBrowserResolvePageDone || (force && !sameSniff))) {
                    // 2026-12-04 push rou：本次待解后嗅到过清单、候选却是渐进式流时，先看主播放器是否 MSE（blob:），是就交清单（广告位 mp4 不交）。
                    String mf = mPushManifest;
                    if (!TextUtils.isEmpty(mf) && !mf.equals(sniff) && mPushManifestAt >= mBrowserResolveAt && !sniff.toLowerCase(Locale.US).contains(".m3u8")) {
                        mBinding.web.evaluateJavascript(VIDEO_PROBE, v -> {
                            if (mBrowserResolveCallback != cb) return;
                            String s2 = pushPreferManifest(sniffFinal, v == null ? "" : v.replace("\"", "").trim(), mBrowserResolveAt);
                            Map<String, String> h2 = pushPlayHeaders(s2);
                            clearBrowserResolveState();
                            offerPushHeaderSets(s2);
                            cb.onStream(s2, h2);
                        });
                        return;
                    }
                    Map<String, String> h = pushPlayHeaders(sniff);
                    clearBrowserResolveState();
                    offerPushHeaderSets(sniff);
                    cb.onStream(sniff, h);
                    return;
                }
                // 加密清单捕获交付（审计 P1-3：手机 page-resolve 补 TV 同口径）：
                // 目标页落地完成 + 集校验/身份正证据才交，epSt=-1 拒交。
                if (resolvePageMatches(curWebUrl(), mBrowserResolveTargetPage)) {
                    mBrowserResolvePageStarted = true;
                    if (elapsed0(mBrowserResolveAt) > 1200 || !mMfCapDataUri.isEmpty())
                        mBrowserResolvePageDone = true;
                }
                boolean mfLanded = mBrowserResolvePageDone
                        && resolvePageMatches(curWebUrl(), mBrowserResolveTargetPage);
                if (mfLanded && manifestDeliverable("pageresolve", epSt,
                        manifestIdentityOk(curWebUrl(), mBrowserResolveTargetPage))) {
                    String mfUri = manifestDeliveryRef();
                    Map<String, String> h = pushPlayHeaders(mfUri);
                    logResolveDiag("mf-deliver-page", epSt);
                    clearBrowserResolveState();
                    cb.onStream(mfUri, h);
                    return;
                }
                if (epSt == -1 && !mMfCapDataUri.isEmpty()) logResolveDiag("mf-ep-mismatch", epSt);
                // youzidj v6：main/sniff 皆空（MSE 站嗅流只有 init 分片被拒）时声明 master 作现解候选——
                // 集校验同主片（同址须强/弱匹配且目标页落地，异址强/弱/不可识别，epSt=-1 不交付），
                // 旧片/广告 decl 不交付；头走 pushPlayHeaders 现取 cookie + offerPushHeaderSets 试头。
                String decl = mPushDeclMaster == null ? "" : mPushDeclMaster;
                boolean sameDecl = decl.equals(mBrowserResolveKnownDecl) || decl.equals(mBrowserResolveKnownStream) || decl.equals(mBrowserResolveKnownMain);
                // youzidj v11 P1-3：同点集路——grant 试取 200 才交付（异址 decl
                // 不再页载首探即交、赶在种 cookie 前 403）；试通绑集，403 继续
                // seeding 由轮询/cookie 变化重试，自动交付。
                // youzidj v15 身份路：目标页已落地（PageDone 且当前页 identity 与目标页
                // 一致）时 epSt=0（curEpName 空/探针无当前集）不再挡试取/交付，同址
                // decl 亦然；grant 试取 200 仍是硬门。试取 decl 出现后即跑（epSt=-1
                // 除外），不等强匹配；交付回调复核落地身份/decl 仍当前/非广告期，
                // 试取期间切走不交付旧集。
                // v16：SPA 切集无 onPageFinished 时以当前 URL 落地为准补 PageDone。
                if (resolvePageMatches(curWebUrl(), mBrowserResolveTargetPage)) {
                    mBrowserResolvePageStarted = true;
                    if (elapsed0(mBrowserResolveAt) > 1200 || !decl.isEmpty()) mBrowserResolvePageDone = true;
                }
                boolean declIdentity = epSt == 0 && mBrowserResolvePageDone
                        && resolvePageMatches(curWebUrl(), mBrowserResolveTargetPage)
                        && declIdentityFresh(decl, mBrowserResolveKnownDecl, mBrowserResolveAt,
                                resolvePageMatches(mBrowserResolveStartUrl, mBrowserResolveTargetPage),
                                mBrowserResolveBaselineDeclSig, pushPlayHeaders(decl));
                boolean declEpOk = (sameDecl
                        ? (mBrowserResolvePageDone && (epSt == 3 || epSt == 1 || declIdentity))
                        : (epSt == 3 || epSt == 1 || epSt == 2 || declIdentity));
                if (pobj != null && !decl.isEmpty() && epSt != -1 && hasPushDeclMaster()) {
                    String curNorm = resolveEpNameNorm(pobj.optString("curEpName", ""));
                    Runnable deliverDecl = () -> {
                        if (mBrowserResolveCallback != cb || !declEpOk
                                || !decl.equals(mPushDeclMaster)
                                || (declIdentity && !(mBrowserResolvePageDone
                                        && resolvePageMatches(curWebUrl(), mBrowserResolveTargetPage)))) {
                            // v16：试取就绪但捕获条件已变——立即重跑判定，不等重点。
                            if (mBrowserResolveCallback == cb) tryDeliverPageResolve(true);
                            return;
                        }
                        bindDeclEp(decl, curNorm);
                        mPushDeclTrust = 1;
                        Map<String, String> h = pushPlayHeaders(decl);
                        clearBrowserResolveState();
                        offerPushHeaderSets(decl, true);
                        DebugLogStore.add(LogCategory.PLAY, "WebPlay", "push decl 交付 ep=" + curNorm, false);
                        cb.onStream(decl, h);
                    };
                    if (declGrantReady(decl, pushPlayHeaders(decl), deliverDecl)) {
                        if (declEpOk) deliverDecl.run();
                        else logDeclSkip(epSt, true, mBrowserResolvePageDone, sameDecl, declIdentity);
                    } else if (declEpOk && declTrialInconclusive()
                            && mBrowserResolvePageDone && mBrowserResolveTriggeredAt > 0
                            && System.currentTimeMillis() - mBrowserResolveAt > 10000) deliverDecl.run();
                    else if (!declEpOk)
                        logDeclSkip(epSt, true, mBrowserResolvePageDone, sameDecl, declIdentity);
                } else {
                    logDeclSkip(epSt, !decl.isEmpty(), mBrowserResolvePageDone, sameDecl, declIdentity);
                }
            });
        } catch (Throwable ignored) {
        }
    }

    /**
     * v54 KVS 档位线路（Liu 2026-11-26 批）：站方 kt_player 声明了 ≥2 档地址、且本次推的就是站方声明地址时，
     * 每档一条线路（线路名=档名，如 1080p/720p/480p/2160p），每条一个「正片」、地址直接是该档 mp4。
     * 默认档=设备硬解撑得住的最高档：不知道片子编码，按 H.264 硬解器对该分辨率的支持判；判不出（取不到硬解器信息）
     * 时退到站方默认档（default_slot）。默认档排第一，其余按档位从高到低。别的站（没读到站方声明档位）返回 null、不改任何东西。
     */
    private String buildKvsLines(String stream) {
        try {
            if (TextUtils.isEmpty(mPushKvsAll) || TextUtils.isEmpty(mPushKvsUrl) || !mPushKvsUrl.equals(stream)) return null;
            JSONArray all = new JSONArray(mPushKvsAll);
            java.util.List<JSONObject> tiers = new java.util.ArrayList<>();
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (int i = 0; i < all.length(); i++) {
                JSONObject t = all.optJSONObject(i);
                if (t == null) continue;
                String u = t.optString("u", "");
                if (u.isEmpty() || !seen.add(u)) continue;
                tiers.add(t);
            }
            if (tiers.size() < 2) return null;
            tiers.sort((a, b) -> a.optInt("h", 0) != b.optInt("h", 0) ? b.optInt("h", 0) - a.optInt("h", 0) : b.optInt("o", 0) - a.optInt("o", 0));
            int def = -1;
            String why = "站方默认档";
            boolean unknown = false;
            for (int i = 0; i < tiers.size(); i++) {
                int r = kvsHwSupport(tiers.get(i).optInt("w", 0), tiers.get(i).optInt("h", 0));
                if (r < 0) {
                    unknown = true;
                    break;
                }
                if (r == 1) {
                    def = i;
                    why = "硬解撑得住的最高档";
                    break;
                }
            }
            if (def < 0) {
                if (!unknown) why = "硬解都不支持，用站方默认档";
                int slot = -1;
                try {
                    slot = Integer.parseInt(mPushKvsDs.trim()) - 1;
                } catch (Throwable ignored) {
                }
                for (int i = 0; i < tiers.size() && slot >= 0; i++) {
                    if (tiers.get(i).optInt("o", -1) == slot) {
                        def = i;
                        break;
                    }
                }
                if (def < 0) {
                    def = 0;
                    why = "站方无默认档，用最高档";
                }
            }
            java.util.List<JSONObject> order = new java.util.ArrayList<>();
            order.add(tiers.get(def));
            for (int i = 0; i < tiers.size(); i++) if (i != def) order.add(tiers.get(i));
            JSONArray out = new JSONArray();
            java.util.Set<String> names = new java.util.HashSet<>();
            StringBuilder desc = new StringBuilder();
            for (JSONObject t : order) {
                int h = t.optInt("h", 0);
                String name = h > 0 ? h + "p" : t.optString("t", "").trim();
                if (name.isEmpty()) name = "档" + (out.length() + 1);
                String base = name;
                for (int k = 2; !names.add(name); k++) name = base + "-" + k;
                JSONObject line = new JSONObject();
                line.put("name", name);
                line.put("url", t.optString("u"));
                out.put(line);
                if (desc.length() > 0) desc.append(",");
                desc.append(name);
            }
            String site = "";
            try {
                site = Uri.parse(mPushPageUrl).getHost();
            } catch (Exception ignored) {
            }
            DebugLogStore.add(LogCategory.PLAY, "WebPlay", "push KVS 档位线路 默认=" + out.getJSONObject(0).optString("name") + " 依据=" + why + " 档=" + desc + " 站=" + site, false);
            return out.toString();
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** v54：H.264 硬解器是否支持该分辨率——1 支持、0 不支持、-1 判不出（取不到硬解器信息）。宽未知按 16:9 推。 */
    private static int kvsHwSupport(int w, int h) {
        if (h <= 0) return -1;
        if (w <= 0) w = (h * 16 + 8) / 9;
        try {
            android.media.MediaCodecInfo[] infos = new android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).getCodecInfos();
            boolean any = false;
            for (android.media.MediaCodecInfo info : infos) {
                if (info.isEncoder() || !kvsIsHardware(info)) continue;
                for (String type : info.getSupportedTypes()) {
                    if (!"video/avc".equalsIgnoreCase(type)) continue;
                    android.media.MediaCodecInfo.VideoCapabilities vc = info.getCapabilitiesForType(type).getVideoCapabilities();
                    if (vc == null) continue;
                    any = true;
                    if (vc.isSizeSupported(w, h) || vc.isSizeSupported(h, w)) return 1;
                }
            }
            return any ? 0 : -1;
        } catch (Throwable e) {
            return -1;
        }
    }

    private static boolean kvsIsHardware(android.media.MediaCodecInfo info) {
        if (android.os.Build.VERSION.SDK_INT >= 29) return info.isHardwareAccelerated();
        String n = info.getName().toLowerCase(java.util.Locale.ROOT);
        return !(n.startsWith("omx.google.") || n.startsWith("c2.android.") || n.startsWith("omx.ffmpeg.") || n.contains(".sw.") || n.endsWith(".sw"));
    }

    /** O-32-4：从播放页形 URL 提取 vid/sid/nid（MacCMS .html、/vod/play/{vid}/{sid}/{nid}、
     * /play|vodplay/{vid}/{sid}/{nid}）；认不出对应段返回空串。 */
    private static String[] pushPlayIds(String url) {
        String[] ids = {"", "", ""};
        if (url == null || url.isEmpty()) return ids;
        try {
            String p = url;
            try { Uri u = Uri.parse(url); p = (u.getPath() == null ? "" : u.getPath()) + "#" + (u.getFragment() == null ? "" : u.getFragment()); } catch (Throwable ignored) {}
            Matcher m = Pattern.compile("([A-Za-z0-9]+)-(\\d+)-(\\d+)\\.html(?:$|/|[?#])").matcher(p);
            boolean found = m.find();
            if (!found) { m = Pattern.compile("/(?:vod/play|vodplay|play)/(\\d+)/(\\d+)/(\\d+)(?:/|\\.html(?:$|[?#])|$|[?#])").matcher(p); found = m.find(); }
            if (found) { ids[0] = m.group(1); ids[1] = m.group(2); ids[2] = m.group(3); }
        } catch (Throwable ignored) {}
        return ids;
    }


    /**
     * getav 类站多分辨率（2026-12-20，通用不认站名）：探针档位表（hlsDefs，含分组 g）喂 PushMultiRes 前
     * 按推送地址所在组过滤——同片多组同高档（raw/uc-u 等版本组）只留推送地址那组，避免合成时同高去重
     * 误留别组；同高去重优先推送地址本身；无站方默认档标记时，≤1080 的最高档标默认（与 KVS 默认口径
     * 一致，ABR 仍可降档）。推送地址不在表内时原样返回，PushMultiRes 的 contains 身份门照旧拒绝合成。
     */
    private static String filterTierDefs(String stream, String json) {
        try {
            if (TextUtils.isEmpty(json) || TextUtils.isEmpty(stream)) return json;
            JSONArray arr = new JSONArray(json);
            if (arr.length() < 2) return json;
            String group = null;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && stream.equals(o.optString("u", ""))) {
                    String g = o.optString("g", "");
                    if (group == null) group = g;
                    else if (!group.equals(g)) return "[]"; // 同地址属多组，身份不可判，宁不合成
                }
            }
            if (group == null) return json;
            java.util.List<JSONObject> kept = new java.util.ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null || o.optString("u", "").isEmpty()) continue;
                if (group.equals(o.optString("g", ""))) kept.add(o);
            }
            // 推送组不足两档：宁不合成（返回空表），不回落全表混组播错版本
            if (kept.size() < 2) return "[]";
            java.util.Map<Integer, JSONObject> byHeight = new java.util.LinkedHashMap<>();
            java.util.List<JSONObject> zeroH = new java.util.ArrayList<>();
            for (JSONObject o : kept) {
                int h = o.optInt("h", 0);
                if (h <= 0) { zeroH.add(o); continue; } // h=0 档保留（mediaDef 子清单定高），不丢推送档
                JSONObject prev = byHeight.get(h);
                if (prev == null || stream.equals(o.optString("u", ""))) byHeight.put(h, o);
            }
            java.util.List<JSONObject> out = new java.util.ArrayList<>(byHeight.values());
            out.addAll(zeroH);
            if (out.size() < 2) return "[]";
            boolean hasDef = false;
            for (JSONObject o : out) if (o.optInt("d", 0) == 1) hasDef = true;
            if (!hasDef) {
                JSONObject def = null;
                for (JSONObject o : out) {
                    int h = o.optInt("h", 0);
                    if (h > 0 && h <= 1080 && (def == null || h > def.optInt("h", 0))) def = o;
                }
                if (def != null) def.put("d", 1);
            }
            // 推送地址排第一，避免 PushMultiRes MAX_DEFS 截断时身份门误拒
            java.util.Collections.sort(out, (x, y) -> {
                int c = Boolean.compare(stream.equals(y.optString("u", "")),
                        stream.equals(x.optString("u", "")));
                if (c != 0) return c;
                c = Integer.compare(y.optInt("d", 0), x.optInt("d", 0));
                if (c != 0) return c;
                return Integer.compare(y.optInt("h", 0), x.optInt("h", 0));
            });
            JSONArray res = new JSONArray();
            for (JSONObject o : out) res.put(o);
            return res.toString();
        } catch (Throwable ignored) {
            return json;
        }
    }

    private void startProbedPlay(String stream) {
        String rawTitle = mBinding.web.getTitle();
        if (rawTitle == null) rawTitle = "";
        String title = BrowserMeta.cleanTitle(rawTitle);
        if (title.isEmpty()) title = mTitle;
        String flag = "";
        try {
            JSONArray lines = new JSONObject(mPushProbeLines).optJSONArray("lines");
            if (lines != null && lines.length() > 0) {
                flag = lines.getJSONObject(0).optString("name");
                for (int i = 0; i < lines.length(); i++) {
                    if (lines.getJSONObject(i).optInt("cur", 0) == 1) {
                        flag = lines.getJSONObject(i).optString("name");
                        break;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        if (flag.isEmpty()) flag = BrowserMeta.siteName(rawTitle, mTitle);
        String episode = BrowserMeta.episodeName(mPushPageUrl, rawTitle);
        // push v9/v6：单片模式（无线路表）时集名不用网址序号——探针带回的真集名
        // （curEpName）优先，标题里的「第X集」次之，都没有显示「正片」，不显示「第0集」/「第1集」。
        // push v16（report11 §5）：单片模式不再用标题里的「第X集」——标题是站方模板文案，
        // 不是探针认出的当前集；探针带不回真标签时显示「正片」，不再显示假「第X集」。
        if (!probeLinesUsable() || hasProbeStreamTable()) {
            String probeEp = probeCurEpName();
            if (!probeEp.isEmpty()) episode = probeEp;
            else episode = "正片";
        }
        Map<String, String> headers = pushPlayHeaders(stream);
        // push v2：探针带的 origin/vid/sid/ep（当前线路 sid + 当前集号），供 HttpEpisodeResolver 回落用；缺失时从页 URL 解析。
        String origin = "";
        String vid = "";
        String sid = "";
        String nid = "";
        try {
            JSONObject probe = new JSONObject(mPushProbeLines);
            origin = probe.optString("origin");
            vid = probe.optString("vid");
            sid = probe.optString("sid");
            int ep = probe.optInt("ep", -1);
            if (ep >= 0) nid = String.valueOf(ep);
        } catch (Throwable ignored) {
        }
        // O-32-4：ids 一致性补齐——探针 vid 与当前页片 id 矛盾时整套探针 ids 作废；
        // 缺失段从当前页播放形 URL 补，再从保留子帖补：子帖 vid 须唯一（或与已定 vid 相符），
        // sid/nid 须在相符子帖间唯一一致才补，不取首个可识别 id 猜。
        String pageFilmId = pushFilmId(mPushPageUrl);
        String[] pageIds = pushPlayIds(mPushPageUrl);
        // O-33-4：作废不只看 pageFilmId——播放形 pageIds 也是当前页确证 id，
        // videoDetail/query 形现已进 pushFilmId；任一确证 id 与探针 vid 矛盾整套作废。
        if (!vid.isEmpty() && ((!pageFilmId.isEmpty() && !vid.equals(pageFilmId))
                || (!pageIds[0].isEmpty() && !vid.equals(pageIds[0])))) { vid = ""; sid = ""; nid = ""; }
        if (vid.isEmpty()) vid = !pageIds[0].isEmpty() ? pageIds[0] : pageFilmId;
        if (sid.isEmpty()) sid = pageIds[1];
        if (nid.isEmpty()) nid = pageIds[2];
        if (vid.isEmpty() || sid.isEmpty() || nid.isEmpty()) {
            try {
                JSONArray sub = new JSONObject(mPushProbeLines).optJSONArray("subEps");
                java.util.LinkedHashSet<String> subVids = new java.util.LinkedHashSet<>();
                java.util.LinkedHashSet<String> subSids = new java.util.LinkedHashSet<>();
                java.util.LinkedHashSet<String> subNids = new java.util.LinkedHashSet<>();
                if (sub != null) for (int i = 0; i < sub.length(); i++) {
                    JSONObject e = sub.optJSONObject(i);
                    if (e == null) continue;
                    String[] sids3 = pushPlayIds(e.optString("url"));
                    String sv = !sids3[0].isEmpty() ? sids3[0] : pushFilmId(e.optString("url"));
                    if (sv.isEmpty()) continue;
                    if (!vid.isEmpty() && !sv.equals(vid)) continue;
                    // O-33-4：已知当前线路 sid 时，异线路子帖不参与 sid/nid 补齐。
                    if (!sid.isEmpty() && !sids3[1].isEmpty() && !sids3[1].equals(sid)) continue;
                    subVids.add(sv);
                    if (!sids3[1].isEmpty()) subSids.add(sids3[1]);
                    if (!sids3[2].isEmpty()) subNids.add(sids3[2]);
                }
                if (vid.isEmpty() && subVids.size() == 1) vid = subVids.iterator().next();
                if (!vid.isEmpty() && subVids.size() == 1 && subVids.contains(vid)) {
                    if (sid.isEmpty() && subSids.size() == 1) sid = subSids.iterator().next();
                    if (nid.isEmpty() && subNids.size() == 1) nid = subNids.iterator().next();
                }
            } catch (Throwable ignored) {}
        }
        if (origin.isEmpty() || vid.isEmpty() || sid.isEmpty() || nid.isEmpty()) {
            try {
                Matcher pm = Pattern.compile("([A-Za-z0-9]+)-(\\d+)-(\\d+)\\.html(?:$|/|[?#])").matcher(mPushPageUrl);
                if (pm.find()) {
                    if (vid.isEmpty()) vid = pm.group(1);
                    if (sid.isEmpty()) sid = pm.group(2);
                    if (nid.isEmpty()) nid = pm.group(3);
                }
            } catch (Throwable ignored) {
            }
            if (origin.isEmpty() && !mPushPageUrl.isEmpty()) {
                try {
                    Uri pageUri = Uri.parse(mPushPageUrl);
                    if (pageUri.getScheme() != null && pageUri.getHost() != null) origin = pageUri.getScheme() + "://" + pageUri.getHost();
                } catch (Throwable ignored) {
                }
            }
        }
        // push v33 M1：简介/年份/地区随推送带过去（本页读到的才带）；简介去掉片名后不足 10 字（只是标题+站名）就不带。
        String metaContent = "";
        String metaYear = "";
        String metaArea = "";
        String pushPic = mPushPagePic;
        if (mPushMetaPageUrl.equals(mPushPageUrl)) {
            metaContent = mPushPageContent;
            String rest = metaContent;
            if (!TextUtils.isEmpty(title)) rest = rest.replace(title, "");
            if (rest.replaceAll("[\\s\\p{Punct}，。、：；！？…\\-|_]+", "").length() < 10) metaContent = "";
            metaYear = mPushPageYear;
            metaArea = mPushPageArea;
            if (TextUtils.isEmpty(pushPic)) pushPic = mPushPageOgPic;
        }
        // push v43/v25：登记本页站方各档/声明主清单，播放器落地前 PushMultiRes 升级为多画质（不成照原地址）。
        // v54 KVS 档位线路：读到站方声明 ≥2 档时，线路表换成档位线、起播地址换成默认档；别的站 browserLines 原样。
        String browserLines = mPushProbeLines;
        String kvsLines = buildKvsLines(stream);
        if (kvsLines != null) {
            try {
                JSONObject merged = TextUtils.isEmpty(mPushProbeLines) ? new JSONObject() : new JSONObject(mPushProbeLines);
                JSONArray kvsArr = new JSONArray(kvsLines);
                merged.put("kvsLines", kvsArr);
                String defUrl = kvsArr.getJSONObject(0).optString("url", "");
                if (!defUrl.isEmpty()) {
                    stream = defUrl;
                    browserLines = merged.toString();
                }
            } catch (Throwable ignored) {
            }
        }
        if (!stream.startsWith("data:") && !stream.startsWith("musemf:")) {
            PushMultiRes.offer(stream, kvsLines != null ? "" : filterTierDefs(stream, mPushHlsDefs), mPushDeclMaster);
            // SPA 换片后探针档位表可能为空/旧片（RSC 数据不进 script）：登记当前页，
            // PushMultiRes 合成前发现表不含推送地址时回取页 HTML 现抽档位（KVS 线已多档不登记）。
            if (kvsLines == null && !TextUtils.isEmpty(mPushPageUrl))
                PushMultiRes.offerPage(stream, mPushPageUrl, CookieManager.getInstance().getCookie(mPushPageUrl), pushBrowserUa());
        }
        // push v49/v33：登记候选请求头（原样嗅到 → Referer=当前页 → 不带 Referer），PushMultiRes 取清单时按序试。
        offerPushHeaderSets(stream, stream != null && stream.equals(mPushDeclMaster));
        VideoActivity.startWithHeaders(this, stream, headers, title, flag, episode, null, mPushPageUrl, browserLines, pushPic, origin, vid, sid, nid, metaContent, metaYear, metaArea);
    }

    /**
     * push v15：转播放用的请求头——嗅到的 Referer 必须与当前页同 host 才用；
     * 预告/广告窗跨域 iframe 的 Referer 是广告域，带上会被 MissAV 媒体 CDN 以 403 拒绝
     * （空 Referer 放行）。不同 host 就丢弃整份嗅头、现场重建（Referer=当前页、
     * User-Agent=Setting.getUa()，不带嗅到的 Cookie）。
     */
    private Map<String, String> pushPlayHeaders(String stream) {
        Map<String, String> sniffed = mPushSniffedHeaders;
        if (sniffed != null) {
            String referer = pushHeaderValue(sniffed, "Referer");
            // 十修：嗅头 Referer 是另一部片时只换 Referer（Cookie/UA 保留），不整份带旧片头；
            // 且返回头必带浏览器真实 UA（缺 UA 是 Decoding Failed 的一因）。
            boolean refStale = !TextUtils.isEmpty(referer) && !pushFilmId(referer).isEmpty()
                    && !pushFilmId(mPushPageUrl).isEmpty() && !pushFilmKey(referer).equals(pushFilmKey(mPushPageUrl));
            if ((TextUtils.isEmpty(referer) || pushSameHost(referer, mPushPageUrl)) && !refStale) {
                // 十修-O-27-1：Referer:"" 空键拷贝时删掉，不原样返回带空键的嗅头。
                if (!TextUtils.isEmpty(pushHeaderValue(sniffed, "User-Agent")) && !TextUtils.isEmpty(referer)) return withFreshPushCookie(sniffed, stream);
                Map<String, String> copy = new LinkedHashMap<>(sniffed);
                if (TextUtils.isEmpty(referer)) copy.keySet().removeIf(k -> k != null && k.equalsIgnoreCase("Referer"));
                if (TextUtils.isEmpty(pushHeaderValue(copy, "User-Agent"))) {
                    String ua0 = pushBrowserUa();
                    if (!TextUtils.isEmpty(ua0)) copy.put("User-Agent", ua0);
                }
                return withFreshPushCookie(copy, stream);
            }
            if (refStale && pushSameHost(referer, mPushPageUrl)) {
                Map<String, String> copy = new LinkedHashMap<>(sniffed);
                copy.keySet().removeIf(k -> k != null && k.equalsIgnoreCase("Referer"));
                if (!mPushPageUrl.isEmpty()) copy.put("Referer", mPushPageUrl);
                if (TextUtils.isEmpty(pushHeaderValue(copy, "User-Agent"))) {
                    String ua1 = pushBrowserUa();
                    if (!TextUtils.isEmpty(ua1)) copy.put("User-Agent", ua1);
                }
                return withFreshPushCookie(copy, stream);
            }
        }
        Map<String, String> headers = new LinkedHashMap<>();
        if (!mPushPageUrl.isEmpty()) headers.put("Referer", mPushPageUrl);
        String ua = pushBrowserUa();
        if (!TextUtils.isEmpty(ua)) headers.put("User-Agent", ua);
        // youzidj 修：声明流（非嗅流、非 KVS）此前只有 KVS 分支补 cookie，现所有返回路都现取
        // （withFreshPushCookie 内无流地址时退 KVS 声明地址，push v53 口径保留）。
        return withFreshPushCookie(headers, stream);
    }

    private static String pushHeaderValue(Map<String, String> headers, String name) {
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(name)) return entry.getValue();
        }
        return null;
    }

    /** 两地址 host 相同才 true；任一 host 取不到按不同处理（嗅头丢弃、现场重建）。 */
    private static boolean pushSameHost(String a, String b) {
        String ha = null;
        String hb = null;
        try {
            ha = Uri.parse(a).getHost();
        } catch (Exception ignored) {
        }
        try {
            hb = Uri.parse(b).getHost();
        } catch (Exception ignored) {
        }
        return ha != null && hb != null && ha.equalsIgnoreCase(hb);
    }

    /** 十二修审计 F-Cookie：基线只取流 host 的 Cookie，登录态 host-only cookie 在页面 host 时整份丢失
     * （其他站 CDN 不查登录态能容忍，查整套 Cookie 的站推送 403）。同站（注册域相同）时合并
     * 页面 host + 流 host 两份、按名去重流 host 优先；跨站 CDN 不合并，不把登录态送给无关 host。 */
    private String pushMergedCookie(String streamUrl) {
        try {
            String streamCk = cookieAncestors(streamUrl);
            String pageCk = TextUtils.isEmpty(mPushPageUrl) ? null : cookieAncestors(mPushPageUrl);
            // youzidj v5（设备日志实证）：grant cookie Path 限定在声明 master 的路径下
            // （如 /media/<uuid>/），页路径与嗅流路径都不在其下，祖先枚举取不到、日志 cookie 名无 grant。
            // 声明 master/主片路径祖先一并捕获（严格同站才合并，见下）。
            String declCk = null;
            for (String decl : new String[]{mPushDeclMaster, mPushMainStream}) {
                if (TextUtils.isEmpty(decl)) continue;
                try {
                    String dh = Uri.parse(decl).getHost();
                    String ph0 = TextUtils.isEmpty(mPushPageUrl) ? null : Uri.parse(mPushPageUrl).getHost();
                    // youzidj v11 P1-8：https decl → http 流不取 decl cookie 合并。
                    boolean declDowngrade = decl.regionMatches(true, 0, "https://", 0, 8)
                            && streamUrl.regionMatches(true, 0, "http://", 0, 7);
                    if (!declDowngrade && dh != null && ph0 != null && strictCookieSite(dh, ph0)) {
                        String ck = cookieAncestors(decl);
                        if (!TextUtils.isEmpty(ck)) declCk = mergeCookieStrings(declCk, ck);
                    }
                } catch (Throwable ignored) {}
            }
            String sh = Uri.parse(streamUrl).getHost();
            String ph = TextUtils.isEmpty(mPushPageUrl) ? null : Uri.parse(mPushPageUrl).getHost();
            // youzidj v8 P2-2 门位修正：decl cookie 按 decl host 与流 host 判（同 host/严格同站即带，
            // 不因流与页面跨站被整份丢弃）；页面 cookie 仍须页面与流严格同站才合并，登录态不外送。
            String declForStream = null;
            for (String decl : new String[]{mPushDeclMaster, mPushMainStream}) {
                if (TextUtils.isEmpty(decl)) continue;
                try {
                    String dh = Uri.parse(decl).getHost();
                    boolean declDowngrade = decl.regionMatches(true, 0, "https://", 0, 8)
                            && streamUrl.regionMatches(true, 0, "http://", 0, 7);
                    if (!declDowngrade && dh != null && sh != null && strictCookieSite(dh, sh)) {
                        String ck = cookieAncestors(decl);
                        if (!TextUtils.isEmpty(ck)) declForStream = mergeCookieStrings(declForStream, ck);
                    }
                } catch (Throwable ignored) {}
            }
            if (!TextUtils.isEmpty(declForStream)) streamCk = mergeCookieStrings(declForStream, streamCk);
            if (!TextUtils.isEmpty(declCk)) pageCk = mergeCookieStrings(pageCk, declCk);
            // youzidj v3（审计 P1-1）：cookie 合并用严格同站，异租户/异 IP 不合并页面登录态。
            // youzidj v11 P1-8：https 页 → http 流不合并页面 cookie。
            boolean pageDowngrade = mPushPageUrl != null && mPushPageUrl.regionMatches(true, 0, "https://", 0, 8)
                    && streamUrl.regionMatches(true, 0, "http://", 0, 7);
            if (pageDowngrade || TextUtils.isEmpty(pageCk) || sh == null || ph == null || !strictCookieSite(sh, ph)) return streamCk;
            return mergeCookieStrings(pageCk, streamCk);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** youzidj v3（审计 P1-1）：cookie 合并专用严格同站——IP 只认全等；多级公共后缀
     * （co.nz/com.br 等 co/com/org/net/ac/gov/edu + 两字母 TLD 形）与私有后缀
     * （github.io/appspot.com/s3.amazonaws.com 等）按三段注册域判，异租户/异注册域
     * 不合并页面登录态。sameSite 本体（导航/广告共用）不动。 */
    private static boolean strictCookieSite(String a, String b) {
        if (a == null || b == null) return false;
        a = a.toLowerCase(Locale.US); b = b.toLowerCase(Locale.US);
        if (a.equals(b)) return true;
        if (isIpHost(a) || isIpHost(b)) return false;
        String ra = strictRegistrable(a), rb = strictRegistrable(b);
        return ra != null && ra.equals(rb);
    }

    private static boolean isIpHost(String h) {
        return h.matches("\\d+\\.\\d+\\.\\d+\\.\\d+") || h.contains(":");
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

    /** youzidj v3：按 URL 路径祖先逐级取 cookie 再合并——Path 限定 cookie
     * （如 grant 种在 /media/<uuid>/ 下、账号 cookie 在 / 下）任一取法漏掉时
     * 祖先并集补齐；只取同 host 祖先，不跨 host。 */
    private String cookieAncestors(String url) {
        String merged = null;
        try {
            Uri u = Uri.parse(url);
            if (u.getScheme() == null || u.getHost() == null) return CookieManager.getInstance().getCookie(url);
            String origin = u.getScheme() + "://" + u.getHost() + (u.getPort() > 0 ? ":" + u.getPort() : "");
            java.util.List<String> paths = new java.util.ArrayList<>();
            paths.add("/");
            String path = u.getPath() == null ? "/" : u.getPath();
            String[] segs = path.split("/");
            StringBuilder cur = new StringBuilder();
            int depth = 0;
            for (String seg : segs) {
                if (seg.isEmpty()) continue;
                if (++depth > 16) break; // youzidj v4：祖先枚举深度上限，防深路径刷 getCookie
                cur.append("/").append(seg);
                paths.add(cur + "/");
            }
            paths.add(url);
            for (String pth : paths) {
                String ck = CookieManager.getInstance().getCookie(pth.startsWith("http") ? pth : origin + pth);
                if (!TextUtils.isEmpty(ck)) merged = mergeCookieStrings(merged, ck);
            }
        } catch (Throwable ignored) {
        }
        return merged;
    }

    /** youzidj v3 诊断：只记 cookie 名与总长，永不记值。 */
    private static String cookieNames(String cookie) {
        if (TextUtils.isEmpty(cookie)) return "(无)";
        StringBuilder sb = new StringBuilder();
        for (String part : cookie.split(";")) {
            int eq = part.indexOf('=');
            if (eq <= 0) continue;
            if (sb.length() > 0) sb.append(",");
            sb.append(part.substring(0, eq).trim());
        }
        return sb + " len=" + cookie.length();
    }


    static String mergeCookieStrings(String base, String override) {
        java.util.LinkedHashMap<String, String> map = new java.util.LinkedHashMap<>();
        for (String src : new String[]{base, override}) {
            if (src == null) continue;
            for (String part : src.split(";")) {
                String p = part.trim();
                int eq = p.indexOf('=');
                if (eq <= 0) continue;
                map.put(p.substring(0, eq).trim(), p);
            }
        }
        return String.join("; ", map.values());
    }

    /** 十二修审计 F-AdManifest：广告清单也是 HLS，基线清单优先会把片头广告清单当正片
     * （无片头广告的站容忍）。只在广告播放中、且路径含整段 ad/ads/preroll 时判广告流。 */
    static boolean isPushAdPath(String url) {
        if (url == null) return false;
        try {
            String path = Uri.parse(url).getPath();
            if (path == null) return false;
            for (String seg : path.toLowerCase(Locale.US).split("/"))
                if (seg.equals("ad") || seg.equals("ads") || seg.equals("preroll") || seg.equals("pre-roll")
                        || seg.equals("advert") || seg.equals("advertising") || seg.equals("sponsor")
                        || seg.equals("sponsored") || seg.equals("promo") || seg.equals("banner")
                        || seg.equals("trailer") || seg.equals("preview")) return true;
        } catch (Throwable ignored) {
        }
        return false;
    }

    /** push v1：嗅探时把该请求的 Referer/UA + 页面 Cookie 记下来，供转播放时带头。后台线程调用，只读请求对象与 Cookie，不碰 WebView 方法。 */
    private void capturePushSniffHeaders(WebResourceRequest request, String url) {
        Map<String, String> headers = new LinkedHashMap<>();
        Map<String, String> reqHeaders = request.getRequestHeaders();
        if (reqHeaders != null) {
            for (Map.Entry<String, String> entry : reqHeaders.entrySet()) {
                if (entry.getKey() == null || entry.getValue() == null || entry.getValue().trim().isEmpty()) continue;
                if (entry.getKey().equalsIgnoreCase("Referer") || entry.getKey().equalsIgnoreCase("User-Agent"))
                    headers.put(entry.getKey(), entry.getValue());
            }
        }
        if (!hasPushHeader(headers, "Referer") && !mPushPageUrl.isEmpty()) headers.put("Referer", mPushPageUrl);
        if (!hasPushHeader(headers, "User-Agent")) {
            String ua = pushBrowserUa();
            if (!TextUtils.isEmpty(ua)) headers.put("User-Agent", ua);
        }
        try {
            String cookie = pushMergedCookie(url);
            if (!TextUtils.isEmpty(cookie)) headers.put("Cookie", cookie);
        } catch (Throwable ignored) {
        }
        mPushSniffedHeaders = headers;
    }

    /** 2026-12-04 push rou：嗅流里的清单（.m3u8 后缀或 H 报的无后缀 HLS）另记一份，不被之后的渐进式 .mp4（广告位小视频循环请求）覆盖；切页清。 */
    private void notePushManifest(String url) {
        mPushManifest = url;
        mPushManifestAt = mPushSniffAt;
        mPushManifestPage = mPushSniffPageUrl;
        mPushManifestHeaders = mPushSniffedHeaders;
    }

    /** 2026-12-04 push rou：主播放器是 MSE（src 为 blob:）时，它吃的是清单/分片，渐进式 .mp4 嗅流不可能是它的流（是旁边广告位 video 的）；
     * 本页 since 之后嗅到过清单就改用清单，并把它的嗅头设为当前嗅头。sniff 本身是清单、或主播放器不是 MSE 时原样返回。按结构判，不看域名/尺寸。 */
    private String pushPreferManifest(String sniff, String mainSrc, long since) {
        String m = mPushManifest;
        if (TextUtils.isEmpty(m) || mainSrc == null || !mainSrc.startsWith("blob:")) return sniff;
        // 十一修：清单锚定同嗅流口径（身份+集不变、30 分钟），query 漂移/广告停留不再误杀。
        if (TextUtils.isEmpty(mPushManifestPage) || !pushPageIdentity(mPushManifestPage).equals(pushPageIdentity(mPushPageUrl))
                || pushEpisodeChanged(mPushManifestPage, mPushPageUrl) || mPushManifestAt < since || System.currentTimeMillis() - mPushManifestAt >= 1800000) return sniff;
        if (mPushAdSrcs.contains(m) || m.equals(sniff)) return sniff;
        if (mPushAdPlaying && isPushAdPath(m)) return sniff;
        if (!TextUtils.isEmpty(sniff) && sniff.toLowerCase(Locale.US).contains(".m3u8")) return sniff;
        mPushLastSniff = m;
        mPushSniffAt = mPushManifestAt;
        mPushSniffPageUrl = mPushManifestPage;
        mPushSniffedHeaders = mPushManifestHeaders;
        DebugLogStore.add(LogCategory.PLAY, "WebPlay", "push rou MSE 主播放器取清单 " + m + "（弃 " + sniff + "）", false);
        return m;
    }

    /** 2026-12-04 push H：JS 报来的无后缀 HLS 清单地址当嗅到的流记下（只认当前页、同站文档报的；广告黑名单照滤）。JS 桥线程调用，不碰 WebView。
     * 头：Referer=报告页、UA=页面 navigator.userAgent（无则 Setting.getUa()）、Cookie=该地址的 Cookie。原生播放器对无后缀地址先按渐进式试，
     * 容器解析失败时 ExoPlayerEngine.retryFormat 自动改按 M3U8 重来（既有机制）。 */
    private void onJsHlsSniff(String url, String docUrl, String ua) {
        if (TextUtils.isEmpty(url) || TextUtils.isEmpty(docUrl) || TextUtils.isEmpty(mPushPageUrl)) return;
        if (!url.startsWith("http://") && !url.startsWith("https://")) return;
        String docHost = clickHostOf(docUrl);
        String pageHost = clickHostOf(mPushPageUrl);
        if (docHost.isEmpty() || !sameSite(docHost, pageHost)) return;
        if (!pushPageIdentity(docUrl).equals(pushPageIdentity(mPushPageUrl))) return;
        if (mPushAdSrcs.contains(url) || url.equals(mPushLastSniff) || isPrevPushStream(url)) return;
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Referer", docUrl);
        String u = TextUtils.isEmpty(ua) ? pushBrowserUa() : ua;
        if (!TextUtils.isEmpty(u)) headers.put("User-Agent", u);
        try {
            String cookie = pushMergedCookie(url);
            if (!TextUtils.isEmpty(cookie)) headers.put("Cookie", cookie);
        } catch (Throwable ignored) {
        }
        notePushStreamSeen(url);
        mPushLastSniff = url;
        mPushSniffAt = System.currentTimeMillis();
        mPushSniffPageUrl = mPushPageUrl;
        mPushSniffedHeaders = headers;
        notePushManifest(url);
        DebugLogStore.add(LogCategory.PLAY, "WebPlay", "push H 无后缀 HLS 嗅到 " + url + " 页=" + docUrl, false);
            maybeDeliverBrowserResolve(url);
        probePageInfo();
    }

    private static boolean hasPushHeader(Map<String, String> headers, String name) {
        for (String key : headers.keySet()) if (key.equalsIgnoreCase(name)) return true;
        return false;
    }

    @Override
    protected void onBackInvoked() {
        if (mCustomView != null) mChromeClient.onHideCustomView();
        else if (mBrowserActionSession) finish();
        else if (!mBarsVisible) showBars();
        else if (mBinding.web.canGoBack()) mBinding.web.goBack();
        else finish();
    }

    @Override
    protected void onResume() {
        super.onResume();
        mActivityResumed = true;
        if (mBrowserResolveStopRestore != null) {
            mBrowserResolveHandler.removeCallbacks(mBrowserResolveStopRestore);
            mBrowserResolveStopRestore = null;
        }
        mBrowserResolveWebResumed = false;
        mBinding.web.onResume();
        // gaze 切集轮：回前台整页黑屏修复——后台解流曾 web.onPause/假可见/停播守卫，
        // 回前台须恢复 timers、alpha、可见性 override 并强制重绘，否则 WebView 表面不重画整页黑。
        try { mBinding.web.resumeTimers(); } catch (Throwable ignored) {}
        if (mForceShowWeb != null) { mBinding.web.removeCallbacks(mForceShowWeb); mForceShowWeb = null; }
        showWebAfterClean(mBinding.web);
        try { mBinding.web.setVisibility(View.VISIBLE); } catch (Throwable ignored) {}
        // kankanya v4：回前台撤静音守卫并还原 muted/volume，解流轮询也不再重装（RM 按前台置 0）。
        try { mBinding.web.evaluateJavascript(BROWSER_RESOLVE_RESTORE_JS, null); } catch (Throwable ignored) {}
        try { mBinding.web.evaluateJavascript(RESOLVE_GUARD_CLEAR_JS, null); } catch (Throwable ignored) {}
        if (mPageStateDiag.contains("verify=1"))
            try { mBinding.web.evaluateJavascript(ORPHAN_BACKDROP_JS, null); } catch (Throwable ignored) {}
        try { mBinding.web.requestLayout(); mBinding.web.invalidate(); } catch (Throwable ignored) {}
    }

    // 2026-11-30 批3-2：页面不可见（onStop）时暂停页内正在播的 video/audio（主框 + 可访问的同源子框）。
    // 画中画期间不暂停；只在离开那一刻暂停一次、不挂监听，后台解流/点集时站方或壳子再起播不受影响；不改 DOM。
    private static final String PAUSE_MEDIA_JS = "(function(){var n=0;function p(d){try{var ms=d.querySelectorAll('video,audio');for(var i=0;i<ms.length;i++){var m=ms[i];if(!m.paused){try{m.pause();n++;}catch(e){}}}var fs=d.querySelectorAll('iframe,frame');for(var j=0;j<fs.length;j++){var cd=null;try{cd=fs[j].contentDocument;}catch(e){}if(cd)p(cd);}}catch(e){}}p(document);return n;})()";

    private void pauseWebMediaOnHide() {
        if (mBinding == null || mBinding.web == null) return;
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N && isInPictureInPictureMode()) return;
        try {
            mBinding.web.evaluateJavascript(PAUSE_MEDIA_JS, null);
        } catch (Exception ignored) {
        }
    }

    @Override
    protected void onStop() {
        pauseWebMediaOnHide();
        super.onStop();
    }

    @Override
    protected void onPause() {
        mActivityResumed = false;
        mBinding.web.onPause();
        // v56：切后台/切站前把 Cookie 落盘，验证状态不因进程回收而丢。
        CookieManager.getInstance().flush();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        // push v18 (c)：浏览器销毁时待解单直接失败（播放器等不到流时回落现有 toast，不无限等）。
        BrowserResolveCallback pendingResolve = mBrowserResolveCallback;
        clearBrowserResolveState();
        if (sBrowserInstance != null && sBrowserInstance.get() == this) sBrowserInstance = null;
        if (pendingResolve != null) pendingResolve.onFailed();
        cancelPushProbeRetry();
        cancelPushProbePreloadPoll();
        if (mBinding != null) {
            // 审计 P2-3：撤掉未跑的强制显示任务，免得它滞留持有 WebView/Activity 引用。
            if (mForceShowWeb != null) mBinding.web.removeCallbacks(mForceShowWeb);
            mForceShowWeb = null;
            if (mBlankRecheck != null) mBinding.web.removeCallbacks(mBlankRecheck);
            mBinding.web.loadUrl("about:blank");
            mBinding.web.destroy();
        }
        super.onDestroy();
    }
}

