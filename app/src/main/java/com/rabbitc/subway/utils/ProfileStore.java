package com.rabbitc.subway.utils;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.text.TextUtils;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * 头像与昵称的本地存储（SharedPreferences + 内部存储文件）。
 * 主页面标题栏与右滑菜单资料卡读取同一份数据。
 *
 * <p>⚠️ 头像必须复制进应用内部存储后保存**本地文件路径**：
 * 相册/照片选择器返回的 content:// URI 只是临时授权，应用更新/重装后授权失效，
 * 直接 setImageURI 会抛 SecurityException 导致 onResume 闪退（真机实测）。</p>
 */
public final class ProfileStore {

    private static final String TAG = "ProfileStore";
    private static final String PREFS = "profile";
    private static final String KEY_NAME = "profile_name";
    private static final String KEY_AVATAR = "profile_avatar_path";
    private static final String AVATAR_FILE = "profile_avatar.jpg";
    /** 读取头像时最长边上限（px），防止大图解码 OOM。 */
    private static final int AVATAR_MAX_SIDE = 512;

    public static final String DEFAULT_NAME = "小兔糖糖_OvO";

    /**
     * 创建 ProfileStore 实例，初始化内部状态。
     */
    private ProfileStore() {
    }

    /**
     * prefs。
     *
     * @param context 上下文
     * @return SharedPreferences 实例
     */
    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** 当前昵称，未设置时返回默认昵称。 */
    public static String getName(Context context) {
        String name = prefs(context).getString(KEY_NAME, "");
        return TextUtils.isEmpty(name) ? DEFAULT_NAME : name;
    }

    /** 兼容旧调用：返回内部存储头像的绝对路径；无有效头像时返回 null。 */
    public static String getAvatarUri(Context context) {
        String path = prefs(context).getString(KEY_AVATAR, null);
        if (TextUtils.isEmpty(path)) return null;
        if (!new File(path).isFile()) {
            clearAvatar(context);
            return null;
        }
        return path;
    }

    /**
     * 读取本地头像图片，失败/缺失时返回 null；调用方回退默认头像。
     * 旧版本误存的 content:// URI 会被识别为无效文件并清掉。
     */
    public static Bitmap loadAvatar(Context context) {
        String path = getAvatarUri(context);
        if (path == null) return null;
        try {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, opts);
            if (opts.outWidth <= 0 || opts.outHeight <= 0) {
                clearAvatar(context);
                return null;
            }
            opts.inSampleSize = sampleSize(opts.outWidth, opts.outHeight);
            opts.inJustDecodeBounds = false;
            Bitmap bitmap = BitmapFactory.decodeFile(path, opts);
            if (bitmap == null) clearAvatar(context);
            return bitmap;
        } catch (Exception e) {
            Log.w(TAG, "读取头像失败，回退默认头像", e);
            clearAvatar(context);
            return null;
        }
    }

    /**
     * 保存昵称与头像。头像 Uri 的内容会被复制进内部存储，之后不再依赖临时 URI 授权。
     *
     * @param avatarUri 新选的头像 Uri；null 表示本次不改头像（只更新昵称）
     */
    public static void save(Context context, String name, Uri avatarUri) {
        SharedPreferences.Editor editor = prefs(context).edit();
        editor.putString(KEY_NAME, name == null ? "" : name.trim());
        if (avatarUri != null) {
            String path = copyAvatarToInternalStorage(context, avatarUri);
            if (path != null) {
                editor.putString(KEY_AVATAR, path);
            } else {
                // 复制失败（授权失效 / 图片损坏）：保留旧头像，而不是写入坏 URI
                Log.w(TAG, "头像复制失败，保留原有头像");
            }
        }
        editor.apply();
    }

    /**
     * 清空头像。
     *
     * @param context 上下文
     */
    public static void clearAvatar(Context context) {
        prefs(context).edit().remove(KEY_AVATAR).apply();
    }

    /**
     * copy头像转为internalstorage。
     *
     * @param context 上下文
     * @param uri 地址
     * @return 结果字符串
     */
    private static String copyAvatarToInternalStorage(Context context, Uri uri) {
        File target = new File(context.getApplicationContext().getFilesDir(), AVATAR_FILE);
        InputStream input = null;
        OutputStream output = null;
        try {
            input = context.getContentResolver().openInputStream(uri);
            if (input == null) return null;
            output = new FileOutputStream(target, false);
            byte[] buf = new byte[8192];
            int len;
            while ((len = input.read(buf)) > 0) {
                output.write(buf, 0, len);
            }
            output.flush();
            return target.getAbsolutePath();
        } catch (Exception e) {
            Log.w(TAG, "复制头像失败", e);
            if (target.exists()) target.delete();
            return null;
        } finally {
            try { if (input != null) input.close(); } catch (Exception ignored) {}
            try { if (output != null) output.close(); } catch (Exception ignored) {}
        }
    }

    /**
     * 返回采样数量。
     *
     * @param width width 参数
     * @param height height 参数
     * @return 计算得到的整数值
     */
    private static int sampleSize(int width, int height) {
        int max = Math.max(width, height);
        int sample = 1;
        while (max / sample > AVATAR_MAX_SIDE * 2) {
            sample *= 2;
        }
        return sample;
    }
}
