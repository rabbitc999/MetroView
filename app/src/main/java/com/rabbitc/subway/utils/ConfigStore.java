package com.rabbitc.subway.utils;

import android.content.Context;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * 全局配置存储：把「未来模式 / 虚拟换乘 / 防沉迷」三个开关整体存到手机文件
 * {@code filesDir/config.json}，App 重启后按文件恢复。
 *
 * <p>以前每项各写一个 SharedPreferences 键，换机/清数据后容易只剩一半；
 * 这里统一成一个 JSON 文件，任何开关变化都会整份重写。</p>
 */
public final class ConfigStore {

    private static final String FILE_NAME = "config.json";

    private static JSONObject cache;

    /**
     * 创建 ConfigStore 实例，初始化内部状态。
     */
    private ConfigStore() {
    }

    /**
     * 文件。
     *
     * @param context 上下文
     * @return File 实例
     */
    public static File file(Context context) {
        return new File(context.getApplicationContext().getFilesDir(), FILE_NAME);
    }

    /**
     * 从本地存储读取数据。
     *
     * @param context 上下文
     * @return JSONObject 实例
     */
    private static synchronized JSONObject load(Context context) {
        if (cache != null) return cache;
        JSONObject obj = new JSONObject();
        File f = file(context);
        if (f.exists()) {
            try (InputStream in = new FileInputStream(f)) {
                byte[] buf = new byte[(int) f.length()];
                int n = in.read(buf);
                if (n > 0) {
                    obj = new JSONObject(new String(buf, 0, n, StandardCharsets.UTF_8));
                }
            } catch (Exception ignored) {
                // 文件损坏就当空配置，下次写入会重建
            }
        }
        cache = obj;
        return cache;
    }

    /** 读一个布尔配置；没有记录时先从旧 SharedPreferences 迁移，再回默认值。 */
    public static synchronized boolean getBoolean(Context context, String key, boolean def) {
        if (context == null) return def;
        try {
            JSONObject obj = load(context);
            if (obj.has(key)) return obj.getBoolean(key);
            // 旧版本把三项分别存在 app_settings 里，这里做一次迁移
            boolean legacy = context.getApplicationContext()
                    .getSharedPreferences("app_settings", Context.MODE_PRIVATE)
                    .getBoolean(key, def);
            obj.put(key, legacy);
            save(context, obj);
            return legacy;
        } catch (Exception e) {
            return def;
        }
    }

    /** 写一个布尔配置并立即整份保存到手机。 */
    public static synchronized void putBoolean(Context context, String key, boolean value) {
        if (context == null) return;
        try {
            JSONObject obj = load(context);
            obj.put(key, value);
            save(context, obj);
        } catch (Exception ignored) {
        }
    }

    /** 强制把当前缓存写盘（设置页「保存整体配置」按钮用）。 */
    public static synchronized void saveAll(Context context) {
        if (context == null) return;
        try {
            save(context, load(context));
        } catch (Exception ignored) {
        }
    }

    /**
     * 把数据持久化到本地存储。
     *
     * @param context 上下文
     * @param obj obj 参数
     */
    private static void save(Context context, JSONObject obj) throws Exception {
        File f = file(context);
        File parent = f.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(obj.toString(2).getBytes(StandardCharsets.UTF_8));
        }
    }
}
