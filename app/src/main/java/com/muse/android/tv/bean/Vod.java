package com.muse.android.tv.bean;

import android.os.Parcel;
import android.os.Parcelable;
import android.text.Html;
import android.text.TextUtils;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.muse.android.tv.App;
import com.muse.android.tv.impl.Diffable;
import com.muse.android.tv.utils.Sniffer;
import com.muse.android.tv.utils.Util;
import com.github.catvod.utils.Trans;
import com.google.gson.annotations.SerializedName;
import com.google.gson.reflect.TypeToken;

import org.json.JSONObject;
import org.simpleframework.xml.Element;
import org.simpleframework.xml.ElementList;
import org.simpleframework.xml.Path;
import org.simpleframework.xml.Root;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.stream.IntStream;

@Root(strict = false)
public class Vod implements Parcelable, Diffable<Vod> {

    @Element(name = "id", required = false)
    @SerializedName("vod_id")
    private String vodId;
    @Element(name = "name", required = false)
    @SerializedName("vod_name")
    private String vodName;
    @Element(name = "type", required = false)
    @SerializedName("type_name")
    private String typeName;
    @Element(name = "pic", required = false)
    @SerializedName("vod_pic")
    private String vodPic;
    @Element(name = "note", required = false)
    @SerializedName("vod_remarks")
    private String vodRemarks;
    @Element(name = "year", required = false)
    @SerializedName("vod_year")
    private String vodYear;
    @Element(name = "area", required = false)
    @SerializedName("vod_area")
    private String vodArea;
    @Element(name = "director", required = false)
    @SerializedName("vod_director")
    private String vodDirector;
    @Element(name = "actor", required = false)
    @SerializedName("vod_actor")
    private String vodActor;
    @Element(name = "des", required = false)
    @SerializedName("vod_content")
    private String vodContent;
    @SerializedName("vod_play_from")
    private String vodPlayFrom;
    @SerializedName("vod_play_url")
    private String vodPlayUrl;
    @SerializedName("vod_tag")
    private String vodTag;
    @SerializedName("action")
    private String action;
    @SerializedName("cate")
    private Cate cate;
    @SerializedName("style")
    private Style style;
    @SerializedName("land")
    private Integer land;
    @SerializedName("circle")
    private Integer circle;
    @SerializedName("ratio")
    private Float ratio;
    @Path("dl")
    @ElementList(entry = "dd", required = false, inline = true)
    private List<Flag> vodFlags;
    private Site site;

    public Vod() {
    }

    protected Vod(Parcel in) {
        this.vodId = in.readString();
        this.vodName = in.readString();
        this.typeName = in.readString();
        this.vodPic = in.readString();
        this.vodRemarks = in.readString();
        this.vodYear = in.readString();
        this.vodArea = in.readString();
        this.vodDirector = in.readString();
        this.vodActor = in.readString();
        this.vodContent = in.readString();
        this.vodPlayFrom = in.readString();
        this.vodPlayUrl = in.readString();
        this.vodTag = in.readString();
        this.action = in.readString();
        this.land = (Integer) in.readValue(Integer.class.getClassLoader());
        this.circle = (Integer) in.readValue(Integer.class.getClassLoader());
        this.ratio = (Float) in.readValue(Float.class.getClassLoader());
        this.cate = in.readParcelable(Cate.class.getClassLoader());
        this.style = in.readParcelable(Style.class.getClassLoader());
        this.vodFlags = in.createTypedArrayList(Flag.CREATOR);
        this.site = in.readParcelable(Site.class.getClassLoader());
    }

    public static Vod objectFrom(String str) {
        Vod vod = App.gson().fromJson(str, Vod.class);
        return vod == null ? new Vod() : vod.trans().setFlags();
    }

    public static List<Vod> arrayFrom(String str) {
        Type listType = TypeToken.getParameterized(List.class, Vod.class).getType();
        List<Vod> items = App.gson().fromJson(str, listType);
        return items == null ? Collections.emptyList() : items;
    }

    public String getId() {
        return TextUtils.isEmpty(vodId) ? "" : vodId.trim();
    }

    public void setId(String vodId) {
        this.vodId = vodId;
    }

    public String getName() {
        return TextUtils.isEmpty(vodName) ? "" : Html.fromHtml(vodName, Html.FROM_HTML_MODE_LEGACY).toString().trim();
    }

    public void setName(String vodName) {
        this.vodName = vodName;
    }

    public String getTypeName() {
        return TextUtils.isEmpty(typeName) ? "" : typeName.trim();
    }

    public String getPic() {
        return TextUtils.isEmpty(vodPic) ? "" : vodPic.trim();
    }

    public void setPic(String vodPic) {
        this.vodPic = vodPic;
    }

    public String getRemarks() {
        return TextUtils.isEmpty(vodRemarks) ? "" : vodRemarks.trim();
    }

    public String getYear() {
        return TextUtils.isEmpty(vodYear) ? "" : vodYear.trim();
    }

    public String getArea() {
        return TextUtils.isEmpty(vodArea) ? "" : vodArea.trim();
    }

    /** push v33 M1：浏览器推送带来的年份/地区落地用。 */
    public void setYear(String vodYear) {
        this.vodYear = vodYear;
    }

    public void setArea(String vodArea) {
        this.vodArea = vodArea;
    }

    public String getDirector() {
        return TextUtils.isEmpty(vodDirector) ? "" : vodDirector.trim();
    }

    public void setDirector(String vodDirector) {
        this.vodDirector = vodDirector;
    }

    public String getActor() {
        return TextUtils.isEmpty(vodActor) ? "" : vodActor.trim();
    }

    public String getContent() {
        return TextUtils.isEmpty(vodContent) ? "" : Util.clean(vodContent);
    }

    public void setContent(String vodContent) {
        this.vodContent = vodContent;
    }

    public String getPlayFrom() {
        return TextUtils.isEmpty(vodPlayFrom) ? "" : vodPlayFrom;
    }

    public void setPlayFrom(String vodPlayFrom) {
        this.vodPlayFrom = vodPlayFrom;
    }

    public String getPlayUrl() {
        return TextUtils.isEmpty(vodPlayUrl) ? "" : vodPlayUrl;
    }

    public void setPlayUrl(String vodPlayUrl) {
        this.vodPlayUrl = vodPlayUrl;
    }

    public String getTag() {
        return TextUtils.isEmpty(vodTag) ? "" : vodTag;
    }

    public String getAction() {
        return TextUtils.isEmpty(action) ? "" : action;
    }

    public Cate getCate() {
        return cate;
    }

    public Style getStyle() {
        return style != null ? style : Style.get(getLand(), getCircle(), getRatio());
    }

    public int getLand() {
        return land == null ? 0 : land;
    }

    public int getCircle() {
        return circle == null ? 0 : circle;
    }

    public float getRatio() {
        return ratio == null ? 0 : ratio;
    }

    public List<Flag> getFlags() {
        return vodFlags = vodFlags == null ? new ArrayList<>() : vodFlags;
    }

    public void setFlags(List<Flag> vodFlags) {
        this.vodFlags = vodFlags;
    }

    public Site getSite() {
        return site;
    }

    public void setSite(Site site) {
        this.site = site;
    }

    public String getSiteName() {
        return getSite() == null ? "" : getSite().getName();
    }

    public String getSiteKey() {
        return getSite() == null ? "" : getSite().getKey();
    }

    public int getSiteVisible() {
        return getSite() == null ? View.GONE : View.VISIBLE;
    }

    public int getYearVisible() {
        return getSite() != null || getYear().length() < 4 ? View.GONE : View.VISIBLE;
    }

    public int getNameVisible() {
        return getName().isEmpty() ? View.GONE : View.VISIBLE;
    }

    public int getRemarkVisible() {
        return getRemarks().isEmpty() ? View.GONE : View.VISIBLE;
    }

    public boolean isFolder() {
        return "folder".equals(getTag()) || getCate() != null;
    }

    public boolean isAction() {
        return !getAction().isEmpty();
    }

    /**
     * 十九修：工具类源的浏览器动作卡。vod_tag="action" 且 vod_id 是
     * {"type":"browser","url":…,"title":…,"header":{…}} 时，点击应直接开壳内浏览器，
     * 不进详情/播放器（游戏页等非视频页进 Exo 必然失败）。壳内 WebSpider 发的同格式
     * browser 卡（小说/图片/降级卡，无 vod_tag）一并认——普通视频 vod_id 不会长这样。
     * vod_tag 是别的值（folder 等）时不认，原路径优先。
     */
    public boolean isBrowserAction() {
        return browserActionJson() != null;
    }

    private JSONObject browserActionJson() {
        String tag = getTag().trim();
        if (!tag.isEmpty() && !"action".equalsIgnoreCase(tag)) return null;
        String id = getId();
        if (!id.startsWith("{") || !id.endsWith("}")) return null;
        try {
            JSONObject json = new JSONObject(id);
            if (!"browser".equalsIgnoreCase(json.optString("type", "").trim())) return null;
            return isBrowserUrl(json.optString("url", "").trim()) ? json : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 只放行 http/https 且 host 非空；空白/控制字符一律拒（防 javascript:/file: 等混入）。 */
    private static boolean isBrowserUrl(String url) {
        if (url.isEmpty() || url.length() > 8192) return false;
        for (int i = 0; i < url.length(); i++) if (url.charAt(i) <= ' ' || url.charAt(i) == 0x7f) return false;
        String lower = url.toLowerCase(Locale.ROOT);
        int scheme = lower.startsWith("https://") ? 8 : lower.startsWith("http://") ? 7 : -1;
        if (scheme < 0) return false;
        String rest = url.substring(scheme);
        int end = rest.length();
        for (char c : new char[]{'/', '?', '#'}) {
            int i = rest.indexOf(c);
            if (i >= 0 && i < end) end = i;
        }
        String host = rest.substring(0, end);
        return !host.isEmpty() && host.indexOf('@') < 0;
    }

    public String getBrowserUrl() {
        JSONObject json = browserActionJson();
        return json == null ? "" : json.optString("url", "").trim();
    }

    public String getBrowserTitle() {
        JSONObject json = browserActionJson();
        String title = json == null ? "" : json.optString("title", "").trim();
        return title.isEmpty() ? getName() : title;
    }

    /**
     * 浏览器卡 header 只透传普通头（UA/Referer/Accept-Language），键名归一化；
     * Cookie 等任意头不塞进 WebView（登录态走 WebView 自己的 CookieManager）。
     */
    public Map<String, String> getBrowserHeaders() {
        Map<String, String> headers = new HashMap<>();
        JSONObject json = browserActionJson();
        JSONObject raw = json == null ? null : json.optJSONObject("header");
        if (raw == null) return headers;
        java.util.Iterator<String> keys = raw.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            String name = "User-Agent".equalsIgnoreCase(key) ? "User-Agent"
                    : "Referer".equalsIgnoreCase(key) ? "Referer"
                    : "Accept-Language".equalsIgnoreCase(key) ? "Accept-Language" : null;
            if (name == null || headers.containsKey(name)) continue;
            String value = raw.optString(key, "").trim();
            if (value.isEmpty() || value.length() > 2048 || value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) continue;
            headers.put(name, value);
        }
        return headers;
    }

    /** 二十一修：卡 header 里的 UA 默认不进 WebView（多为 py 抓取用的桌面 UA，会把游戏页
     *  变成桌面布局，与浏览器模式不一致）；确需指定 UA 的卡在 JSON 顶层声明 "forceUa":true。 */
    public boolean getBrowserForceUa() {
        JSONObject json = browserActionJson();
        if (json == null) return false;
        Object value = json.opt("forceUa");
        return Boolean.TRUE.equals(value)
                || (value instanceof Number && ((Number) value).intValue() != 0)
                || (value instanceof String && "true".equalsIgnoreCase(((String) value).trim()));
    }

    /** 二十一修：卡声明的 textZoom（默认 100），钳制 50–200 防异常值撑爆布局。 */
    public int getBrowserTextZoom() {
        JSONObject json = browserActionJson();
        int zoom = json == null ? 100 : json.optInt("textZoom", 100);
        return Math.max(50, Math.min(200, zoom));
    }

    /** 二十二修：卡声明的方向（"orientation":"landscape"/"portrait"）。默认空=auto，
     *  跟随设备/系统方向、与浏览器模式一致——不少游戏页自己把画布旋转 90° 做竖屏布局，
     *  壳子再强制横屏会与站方旋转叠加成倒置、菜单弹层错位点不开。确需锁方向的卡才声明。 */
    public String getBrowserOrientation() {
        JSONObject json = browserActionJson();
        if (json == null) return "";
        String value = json.optString("orientation", json.optString("screenOrientation", "")).trim().toLowerCase(Locale.ROOT);
        if (value.contains("landscape")) return "landscape";
        if (value.contains("portrait")) return "portrait";
        return "";
    }

    /** 二十二修：动作卡默认不跑广告清扫（CLEAN_JS）——py 明确声明的浏览器页按站方原样
     *  显示，清扫的覆盖层规则会把游戏菜单弹层当广告层藏掉（四格菜单点不开）。
     *  确需清扫的卡声明 "clean":true。普通浏览器/网页源清扫不变。 */
    public boolean getBrowserClean() {
        JSONObject json = browserActionJson();
        if (json == null) return false;
        Object value = json.opt("clean");
        return Boolean.TRUE.equals(value)
                || (value instanceof Number && ((Number) value).intValue() != 0)
                || (value instanceof String && "true".equalsIgnoreCase(((String) value).trim()));
    }

/** 二十三修：卡声明的视口（"viewport"）。默认 0=设备视口（device-width，与手机端/
     *  浏览器模式一致）——电视浏览器默认强制 width=1920 布局视口 + initial-scale 缩小，
     *  站方按设备像素（screen.width/height）定尺寸的游戏容器会被同比例缩到左上小块、
     *  大片黑边（Liu 电视实机截图）。动作卡是 py 明确声明的页面，默认按站方原样显示，
     *  不套电视浏览器视口。确需电视视口的卡声明 "viewport":"tv"（或 true）返回 -1；
     *  声明数字（如 1280，钳制 320–2560）则按该布局宽度注入。 */
    public int getBrowserViewport() {
        JSONObject json = browserActionJson();
        if (json == null) return 0;
        Object value = json.opt("viewport");
        if (value instanceof Number) {
            int w = ((Number) value).intValue();
            return w <= 0 ? 0 : Math.max(320, Math.min(2560, w));
        }
        if (Boolean.TRUE.equals(value)) return -1;
        if (value instanceof String) {
            String s = ((String) value).trim().toLowerCase(Locale.ROOT);
            if (s.equals("tv") || s.equals("true")) return -1;
            try {
                int w = Integer.parseInt(s);
                return w <= 0 ? 0 : Math.max(320, Math.min(2560, w));
            } catch (NumberFormatException ignored) {
            }
        }
        return 0;
    }

/** 二十四修：电视端动作卡是否用桌面 UA（默认否）。二十三修默认桌面 UA 虽拿到正向
     *  画布，但站方随之去掉虚拟操控按钮，与手机端布局差别过大（Liu 电视实机：没有
     *  操控按钮）。电视默认改回与手机端一致的移动 UA + 手机布局（见
     *  getBrowserPhoneLayout，电视端把竖屏手机布局旋转成正向全屏，虚拟按钮/手柄都在）。
     *  确需桌面布局的卡声明 "desktopUa":true 或 "ua":"desktop"；"forceUa":true
     *  优先于本项（header UA 原样保留）。手机端不用此项。 */
    public boolean getBrowserDesktopUa() {
        JSONObject json = browserActionJson();
        if (json == null) return false;
        String ua = json.optString("ua", "").trim().toLowerCase(Locale.ROOT);
        if (ua.equals("desktop")) return true;
        if (ua.equals("mobile")) return false;
        Object value = json.opt("desktopUa");
        return Boolean.TRUE.equals(value)
                || (value instanceof Number && ((Number) value).intValue() != 0)
                || (value instanceof String && "true".equalsIgnoreCase(((String) value).trim()));
    }

    /** 二十四修：电视端动作卡是否按手机布局显示（默认是，仅 py 明确声明的
     *  vod_tag="action" 卡或声明 gamepad 的卡）。手机布局 = 移动 UA + 设备视口，
     *  页面按竖屏手机排版（虚拟操控按钮在）；电视端把 WebView 以竖屏尺寸排版后
     *  旋转 -90° 铺满横屏——画布正向全屏、方向键在左、动作键在右，与手机端同一
     *  套布局，只是转正到电视上。壳内无 vod_tag 的 browser 卡（小说/图片/降级卡）
     *  默认不套，避免阅读页被旋转。卡声明 "layout":"phone"（或 mobile/portrait）
     *  强制手机布局；"layout":"tv"（或 landscape/desktop/normal）、桌面 UA 或
     *  "orientation":"landscape" 则按电视横屏原样显示。手机端不用此项。 */
    public boolean getBrowserPhoneLayout() {
        JSONObject json = browserActionJson();
        if (json == null) return false;
        String layout = json.optString("layout", "").trim().toLowerCase(Locale.ROOT);
        if (layout.equals("phone") || layout.equals("mobile") || layout.equals("portrait")) return true;
        if (layout.equals("tv") || layout.equals("landscape") || layout.equals("desktop") || layout.equals("normal")) return false;
        if (getBrowserDesktopUa()) return false;
        if ("landscape".equals(getBrowserOrientation())) return false;
        if ("action".equalsIgnoreCase(getTag().trim())) return true;
        Object value = json.opt("gamepad");
        return Boolean.TRUE.equals(value)
                || (value instanceof Number && ((Number) value).intValue() != 0)
                || (value instanceof String && "true".equalsIgnoreCase(((String) value).trim()));
    }

    public void checkPic(String pic) {
        if (getPic().isEmpty()) setPic(pic);
    }

    public void checkName(String name) {
        if (getName().isEmpty()) setName(name);
    }

    public Style getStyle(Style style) {
        return getStyle() != null ? getStyle() : style != null ? style : Style.rect();
    }

    public Vod setFlags() {
        String[] playUrls = getPlayUrl().split("\\$\\$\\$");
        String[] playFlags = getPlayFrom().split("\\$\\$\\$");
        if (!getFlags().isEmpty()) for (Flag item : getFlags()) item.setEpisodes(item.getUrls());
        else IntStream.range(0, playFlags.length).filter(i -> !playFlags[i].trim().isEmpty() && i < playUrls.length && !TextUtils.isEmpty(playUrls[i])).mapToObj(i -> Flag.create(playFlags[i].trim(), playUrls[i])).forEach(getFlags()::add);
        return this;
    }

    public Vod trans() {
        if (Trans.pass()) return this;
        this.vodName = Trans.s2t(vodName);
        this.vodArea = Trans.s2t(vodArea);
        this.typeName = Trans.s2t(typeName);
        if (vodActor != null) this.vodActor = Sniffer.CLICKER.matcher(vodActor).find() ? vodActor : Trans.s2t(vodActor);
        if (vodRemarks != null) this.vodRemarks = Sniffer.CLICKER.matcher(vodRemarks).find() ? vodRemarks : Trans.s2t(vodRemarks);
        if (vodContent != null) this.vodContent = Sniffer.CLICKER.matcher(vodContent).find() ? vodContent : Trans.s2t(vodContent);
        if (vodDirector != null) this.vodDirector = Sniffer.CLICKER.matcher(vodDirector).find() ? vodDirector : Trans.s2t(vodDirector);
        return this;
    }

    @NonNull
    @Override
    public String toString() {
        return App.gson().toJson(this);
    }

    @Override
    public boolean equals(@Nullable Object obj) {
        if (this == obj) return true;
        if (!(obj instanceof Vod it)) return false;
        return !getId().isEmpty() && !it.getId().isEmpty() ? Objects.equals(getId(), it.getId()) : Objects.equals(getName(), it.getName());
    }

    @Override
    public int hashCode() {
        return !getId().isEmpty() ? Objects.hash(getId()) : Objects.hash(getName());
    }

    @Override
    public int describeContents() {
        return 0;
    }

    @Override
    public void writeToParcel(Parcel dest, int flags) {
        dest.writeString(this.vodId);
        dest.writeString(this.vodName);
        dest.writeString(this.typeName);
        dest.writeString(this.vodPic);
        dest.writeString(this.vodRemarks);
        dest.writeString(this.vodYear);
        dest.writeString(this.vodArea);
        dest.writeString(this.vodDirector);
        dest.writeString(this.vodActor);
        dest.writeString(this.vodContent);
        dest.writeString(this.vodPlayFrom);
        dest.writeString(this.vodPlayUrl);
        dest.writeString(this.vodTag);
        dest.writeString(this.action);
        dest.writeValue(this.land);
        dest.writeValue(this.circle);
        dest.writeValue(this.ratio);
        dest.writeParcelable(this.cate, flags);
        dest.writeParcelable(this.style, flags);
        dest.writeTypedList(this.vodFlags);
        dest.writeParcelable(this.site, flags);
    }

    @Override
    public boolean isSameItem(Vod other) {
        return equals(other);
    }

    @Override
    public boolean isSameContent(Vod other) {
        return getName().equals(other.getName()) && getPic().equals(other.getPic()) && getRemarks().equals(other.getRemarks()) && Objects.equals(getSite(), other.getSite());
    }

    public static final Creator<Vod> CREATOR = new Creator<>() {
        @Override
        public Vod createFromParcel(Parcel source) {
            return new Vod(source);
        }

        @Override
        public Vod[] newArray(int size) {
            return new Vod[size];
        }
    };
}
