package com.car.talk;

/**
 * 版本号单一数据源。
 * 构建脚本从 AndroidManifest 读取 versionName/versionCode，页面也从这里读，
 * 避免「文件名 v1.1.0、界面却写 1.0」这种版本辨别事故。
 */
public final class AppVersion {
    public static final String NAME = "1.2.16";
    public static final int CODE = 28;
    public static final String REPO = "yonah0704/car-outward-speaker";
    public static final String RELEASE_API =
            "https://api.github.com/repos/" + REPO + "/releases/latest";
    public static final String VERSION_JSON =
            "https://raw.githubusercontent.com/" + REPO + "/main/version.json";
    /** 国内车机实测 raw.githubusercontent.com 超时，api.github.com 可达，故加 API 兜底 */
    public static final String VERSION_JSON_API =
            "https://api.github.com/repos/" + REPO + "/contents/version.json";
    public static final String RELEASE_PAGE =
            "https://github.com/" + REPO + "/releases/latest";

    private AppVersion() { }
}
