package com.rabbitc.subway.data;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import com.rabbitc.subway.utils.JsonFileUtils;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

/**
 * 地图数据加载器，负责从 assets 和内部存储中加载地铁数据文件。
 *
 * <p>支持的文件格式，按文件头自动识别：</p>
 * <ul>
 *   <li><b>.bmetro</b> — gzip 压缩的线网 JSON</li>
 *   <li><b>.json</b> — 纯文本线网 JSON</li>
 * </ul>
 *
 * <p>离线瓦片底图功能已移除；地图包就是 gzip 压缩的线网数据，不再有 zip/basemap。</p>
 *
 * <p>加载策略（按优先级，无磁盘缓存副本）：</p>
 * <ol>
 *   <li>加载上次使用的地图（SharedPreferences 记录的名字）</li>
 *   <li>按文件名字典序尝试内部存储中的用户文件（导入/实测副本）</li>
 *   <li>按文件名字典序尝试 assets 中的内置地图</li>
 * </ol>
 *
 * <p>内置地图永远直接读 assets，不再往 {@code files/maps/} 写副本，也不再靠
 * 副本长度比对来判断是否过期。全局 {@link DataCache} 只承载“当前已加载地图”的
 * 运行时索引，不承担文件级缓存职责。</p>
 *
 * <p>该类的所有方法均为静态方法，不可实例化。</p>
 *
 * @see DataCache
 * @see DataParser
 */
public final class DataLoader {

    private static final String TAG = "DataLoader";
    private static final String PREF_NAME = "subway_weights";
    private static final String KEY_LAST_MAP_FILE = "last_map_file";
    /** 用户导入的文件名集合：这些文件不参与“内置地图缓存副本”的自动刷新 */
    private static final String KEY_IMPORTED = "imported_map_names";
    private static final String MAPS_DIR = "maps";
    private static final String ASSET_MAP_DIR = "map";

    /**
     * 创建 DataLoader 实例，初始化内部状态。
     */
    private DataLoader() {}

    // ======================== 公共入口 ========================

    /**
     * 加载地铁地图数据，是数据加载的唯一入口。
     *
     * <p>依次尝试：上次使用的地图、内部存储的用户文件（名字典序）、assets 内置地图
     * （名字典序）。每次调用都真正读一次源并重建运行时索引，不因为进程内已有数据
     * 就跳过；调用方负责只在需要加载时调用。</p>
     *
     * @param context Android 上下文，用于访问 SharedPreferences 和文件系统
     * @return {@code true} 如果数据加载成功，{@code false} 如果所有来源均加载失败
     */
    public static boolean loadData(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        String active = prefs.getString(KEY_LAST_MAP_FILE, null);
        if (active != null && !active.isEmpty() && loadMapByName(context, active)) {
            return true;
        }

        File[] internalFiles = getMapsDir(context).listFiles((dir, name) ->
                name.endsWith(".json") || name.endsWith(".bmetro"));
        if (internalFiles != null) {
            List<File> fileList = new ArrayList<>();
            Collections.addAll(fileList, internalFiles);
            fileList.sort(Comparator.comparing(File::getName));
            for (File file : fileList) {
                if (loadMapByName(context, file.getName())) return true;
            }
        }

        for (String assetName : getAssetFiles(context)) {
            if (loadMapByName(context, assetName)) return true;
        }
        return false;
    }

    // ======================== 文件操作 ========================

    /**
     * 将 JSON 字符串保存为地图文件到内部存储的 maps 目录。
     *
     * @param context  Android 上下文
     * @param fileName 文件名（如 "beijing.json"）
     * @param json     JSON 格式的地图数据字符串
     */
    public static void saveMapToInternalStorage(Context context, String fileName, String json) {
        File mapsDir = getMapsDir(context);
        if (!mapsDir.exists() && !mapsDir.mkdirs()) {
            Log.e(TAG, "无法创建地图目录: " + mapsDir.getAbsolutePath());
            return;
        }
        File destFile = new File(mapsDir, fileName);
        try (FileOutputStream fos = new FileOutputStream(destFile)) {
            fos.write(json.getBytes());
            fos.flush();
            Log.d(TAG, "保存地图成功: " + fileName);
        } catch (Exception e) {
            Log.e(TAG, "保存地图失败: " + fileName, e);
        }
    }

    /**
     * 将原始字节数组保存为地图文件到内部存储的 maps 目录。
     *
     * <p>主要用于保存 .bmetro 格式的压缩数据文件。</p>
     *
     * @param context  Android 上下文
     * @param fileName 文件名（如 "beijing.bmetro"）
     * @param data     原始字节数据
     */
    // 新增：保存字节数组（用于 .bmetro）
    public static void saveMapBytesToInternalStorage(Context context, String fileName, byte[] data) {
        File mapsDir = getMapsDir(context);
        if (!mapsDir.exists() && !mapsDir.mkdirs()) {
            Log.e(TAG, "无法创建地图目录: " + mapsDir.getAbsolutePath());
            return;
        }
        File destFile = new File(mapsDir, fileName);
        try (FileOutputStream fos = new FileOutputStream(destFile)) {
            fos.write(data);
            fos.flush();
            Log.d(TAG, "保存地图（二进制）成功: " + fileName);
        } catch (Exception e) {
            Log.e(TAG, "保存地图（二进制）失败: " + fileName, e);
        }
    }

    /**
     * 把地图导出成 gzip 压缩的 {@code .bmetro}（线网 JSON）。
     *
     * <p>行为：</p>
     * <ul>
     *   <li>源文件已经是 gzip .bmetro → 原样复制，保证一字节不改</li>
     *   <li>源文件是 .json → 现压成 gzip .bmetro</li>
     * </ul>
     *
     * @param context      Android 上下文
     * @param fileName     要导出的文件名（内部存储文件，或 assets 里的内置地图）
     * @param outputStream 目标输出流（调用方负责关闭）
     * @return {@code true} 导出成功
     */
    public static boolean exportMapToStream(Context context, String fileName, OutputStream outputStream) {
        try {
            File srcFile = new File(getMapsDir(context), fileName);

            // 已经是 gzip 包，直接搬字节。
            if (srcFile.exists() && kindOf(srcFile) == Kind.GZIP) {
                try (InputStream in = new FileInputStream(srcFile)) {
                    copyStream(in, outputStream);
                }
                outputStream.flush();
                Log.d(TAG, "导出成功（原样复制 gzip 包）: " + fileName);
                return true;
            }

            // 取出线网 JSON（内部存储或 assets）
            String mapJson;
            if (srcFile.exists()) {
                mapJson = readMapJsonFromFile(srcFile);
            } else {
                byte[] raw;
                try (InputStream is = context.getAssets().open(ASSET_MAP_DIR + "/" + fileName)) {
                    raw = readBytesFromStream(is);
                }
                mapJson = readMapJsonFromBytes(raw);
            }

            // gzip 压缩写出
            try (GZIPOutputStream gz = new GZIPOutputStream(outputStream)) {
                gz.write(mapJson.getBytes(StandardCharsets.UTF_8));
            }
            Log.d(TAG, "导出成功（gzip .bmetro）: " + fileName);
            return true;
        } catch (Exception e) {
            Log.e(TAG, "导出失败: " + fileName, e);
            return false;
        }
    }

    /**
     * 从输入流导入地图文件到内部存储，返回实际落盘的文件名。
     *
     * <p>格式以文件头为准，后缀只作参考：</p>
     * <ul>
     *   <li>gzip → 原样存为 {@code <名>.bmetro}</li>
     *   <li>纯 JSON → 校验后存为 {@code <名>.json}</li>
     * </ul>
     *
     * @param context     Android 上下文
     * @param inputStream 输入流（调用方负责关闭）
     * @param fileName    原始文件名，只用来推导目标文件名
     * @return 实际保存的文件名；失败返回 {@code null}
     */
    public static String importMap(Context context, InputStream inputStream, String fileName) {
        try {
            byte[] allBytes = readBytesFromStream(inputStream);
            if (allBytes == null || allBytes.length == 0) {
                Log.e(TAG, "导入文件为空");
                return null;
            }

            String base = stripExtension(fileName);
            if (base.isEmpty()) {
                base = "imported_" + System.currentTimeMillis();
            }

            // 后缀不可信，一切以文件头为准。
            String saved;
            switch (kindOf(allBytes, allBytes.length)) {
                case GZIP: {
                    // 只收 v2 地图：stations 必须是数组，v1 结构没有解析器可用。
                    String json = readMapJsonFromBytes(allBytes);
                    if (!isV2Document(json)) {
                        Log.e(TAG, "导入失败：不是 v2 地图（stations 必须是数组）");
                        return null;
                    }
                    saved = base + ".bmetro";
                    saveMapBytesToInternalStorage(context, saved, allBytes);
                    Log.d(TAG, "导入成功（gzip .bmetro）: " + saved);
                    break;
                }
                case JSON: {
                    String json = new String(allBytes, StandardCharsets.UTF_8);
                    if (!isV2Document(json)) {
                        Log.e(TAG, "导入失败：不是 v2 地图（stations 必须是数组）");
                        return null;
                    }
                    saved = base + ".json";
                    saveMapToInternalStorage(context, saved, json);
                    Log.d(TAG, "导入成功（纯 JSON）: " + saved);
                    break;
                }
                default:
                    Log.e(TAG, "无法识别的文件格式: " + fileName);
                    return null;
            }
            // 记下来，别让它被"内置地图缓存副本"的刷新逻辑顶掉。
            markUserImported(context, saved);
            return saved;
        } catch (Exception e) {
            Log.e(TAG, "导入失败: " + fileName, e);
            return null;
        }
    }

    /**
     * 从输入流导入地图文件（只关心成败的旧签名）。
     *
     * @param context     Android 上下文
     * @param inputStream 输入流（调用方负责关闭）
     * @param fileName    目标文件名
     * @return {@code true} 如果导入成功
     * @see #importMap(Context, InputStream, String)
     */
    public static boolean importMapFromStream(Context context, InputStream inputStream, String fileName) {
        return importMap(context, inputStream, fileName) != null;
    }

    /**
     * 删除内部存储中的指定地图文件。
     *
     * @param context  Android 上下文
     * @param fileName 要删除的文件名
     * @return {@code true} 如果文件存在且删除成功，{@code false} 否则
     */
    public static boolean deleteMapFile(Context context, String fileName) {
        File file = new File(getMapsDir(context), fileName);
        if (file.exists()) {
            boolean deleted = file.delete();
            if (deleted) {
                Log.d(TAG, "删除成功: " + fileName);
                unmarkUserImported(context, fileName);
            } else {
                Log.e(TAG, "删除失败: " + fileName);
            }
            return deleted;
        }
        return false;
    }

    // ======================== 查询 ========================

    /**
     * 获取内部存储中存放地图文件的 maps 目录。
     *
     * @param context Android 上下文
     * @return maps 目录的 File 对象
     */
    public static File getMapsDir(Context context) {
        return new File(context.getFilesDir(), MAPS_DIR);
    }

    /**
     * 获取所有可用的地图文件列表，包括内部存储文件和 assets 中文件。
     *
     * <p>���果按文件名字典序排列，内部存储文件优先于同名的 assets 文件。</p>
     *
     * @param context Android 上下文
     * @return 可用地图文件信息列表
     * @see MapFileInfo
     */
    public static List<MapFileInfo> getAvailableMaps(Context context) {
        List<MapFileInfo> result = new ArrayList<>();

        // 内部存储文件（.json 和 .bmetro）
        File mapsDir = getMapsDir(context);
        File[] internalFiles = mapsDir.listFiles((dir, name) ->
                name.endsWith(".json") || name.endsWith(".bmetro"));
        if (internalFiles != null) {
            for (File f : internalFiles) {
                result.add(new MapFileInfo(f.getName(), true, f.length()));
            }
        }

        // assets 文件（仅 .json，可扩展）
        List<String> assetFiles = getAssetFiles(context);
        for (String name : assetFiles) {
            boolean exists = false;
            for (MapFileInfo info : result) {
                if (info.fileName.equals(name)) {
                    exists = true;
                    break;
                }
            }
            if (!exists) {
                result.add(new MapFileInfo(name, false, 0));
            }
        }

        result.sort(Comparator.comparing(a -> a.fileName));
        return result;
    }

    // ======================== 核心加载 ========================

    /**
     * 按文件名加载地图数据。
     *
     * <p>内置地图（assets/map 里同名文件）直接读 assets，且会顺手删掉早期版本
     * 留下的同名磁盘副本；用户导入或实测产生的文件才从内部存储读取，并允许
     * 同名覆盖内置地图。</p>
     *
     * @param context  Android 上下文
     * @param fileName 地图文件名
     * @return {@code true} 如果加载并解析成功，{@code false} 否则
     * @see DataParser#parse()
     */
    public static boolean loadMapByName(Context context, String fileName) {
        if (fileName == null || fileName.isEmpty()) return false;
        byte[] assetRaw = readAssetBytes(context, fileName);
        boolean builtIn = assetRaw != null;
        File internalFile = new File(getMapsDir(context), fileName);

        // 内置地图不再落盘缓存：历史版本留下的副本直接清掉，避免它盖住新的 assets 数据。
        if (builtIn && !isUserImported(context, fileName) && internalFile.exists()
                && !internalFile.delete()) {
            Log.w(TAG, "旧内置地图副本删除失败: " + fileName);
        }

        // 用户文件（含同名覆盖）优先；内置地图则直接走 assets。
        if (!builtIn || isUserImported(context, fileName)) {
            try {
                if (internalFile.exists() && parseAndCache(readMapJsonFromFile(internalFile), context, fileName)) {
                    return true;
                }
            } catch (Exception e) {
                Log.e(TAG, "内部地图读取失败: " + fileName, e);
            }
        }

        if (!builtIn) return false;
        try {
            /**
             * 解析与缓存。
             *
             * @param context 上下文
             * @param fileName 文件名称 参数
             * @return 处理结果
             */
            return parseAndCache(readMapJsonFromBytes(assetRaw), context, fileName);
        } catch (Exception e) {
            Log.e(TAG, "从 assets 加载失败: " + fileName, e);
            return false;
        }
    }

    /**
     * 标记这个文件名是用户导入的（而不是内置地图的缓存副本），刷新逻辑会绕开它。
     *
     * @param context  Android 上下文
     * @param fileName 文件名
     */
    public static void markUserImported(Context context, String fileName) {
        if (fileName == null || fileName.isEmpty()) return;
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        java.util.Set<String> names = new java.util.HashSet<>(
                prefs.getStringSet(KEY_IMPORTED, Collections.<String>emptySet()));
        if (names.add(fileName)) {
            prefs.edit().putStringSet(KEY_IMPORTED, names).apply();
        }
    }

    /**
     * 取消“用户导入”标记（删除文件时调用）。
     *
     * @param context  Android 上下文
     * @param fileName 文件名
     */
    public static void unmarkUserImported(Context context, String fileName) {
        if (fileName == null || fileName.isEmpty()) return;
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        java.util.Set<String> names = new java.util.HashSet<>(
                prefs.getStringSet(KEY_IMPORTED, Collections.<String>emptySet()));
        if (names.remove(fileName)) {
            prefs.edit().putStringSet(KEY_IMPORTED, names).apply();
        }
    }

    /**
     * 判断用户imported是否成立。
     *
     * @param context 上下文
     * @param fileName 文件名称 参数
     * @return 是否满足条件
     */
    private static boolean isUserImported(Context context, String fileName) {
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        return prefs.getStringSet(KEY_IMPORTED, Collections.<String>emptySet()).contains(fileName);
    }

    /**
     * 读 assets/map 下的地图文件。
     *
     * @param context  Android 上下文
     * @param fileName 文件名
     * @return 文件字节；assets 里没有这个文件返回 {@code null}
     */
    private static byte[] readAssetBytes(Context context, String fileName) {
        try (InputStream is = context.getAssets().open(ASSET_MAP_DIR + "/" + fileName)) {
            /**
             * 读取bytes从流。
             *
             * @param is 是否是否
             * @return 处理结果
             */
            return readBytesFromStream(is);
        } catch (Exception e) {
            return null;
        }
    }

    // ======================== 私有辅助 ========================

    /** 只接受 v2 文档：stations 为数组；v1 的解析器已移除。 */
    private static boolean isV2Document(String json) {
        try {
            return new org.json.JSONObject(json).getJSONArray("stations") != null;
        } catch (Exception e) {
            return false;
        }
    }

    /** 地图文件格式：gzip 压缩的 JSON，或纯 JSON 文本 */
    private enum Kind { GZIP, JSON, UNKNOWN }

    /** 按文件头判断格式：1F 8B = gzip，跳过 BOM/空白后以 { 开头 = JSON */
    private static Kind kindOf(byte[] head, int length) {
        if (length >= 2 && (head[0] & 0xFF) == 0x1F && (head[1] & 0xFF) == 0x8B) {
            return Kind.GZIP;
        }
        for (int i = 0; i < length; i++) {
            int b = head[i] & 0xFF;
            if (b == 0xEF || b == 0xBB || b == 0xBF || b == ' ' || b == '\r' || b == '\n' || b == '\t') {
                continue;
            }
            return b == '{' ? Kind.JSON : Kind.UNKNOWN;
        }
        return Kind.UNKNOWN;
    }

    /**
     * kind的。
     *
     * @param file 文件
     * @return Kind 实例
     */
    private static Kind kindOf(File file) {
        try (InputStream in = new FileInputStream(file)) {
            byte[] head = new byte[8];
            int n = in.read(head);
            return n <= 0 ? Kind.UNKNOWN : kindOf(head, n);
        } catch (IOException e) {
            return Kind.UNKNOWN;
        }
    }

    /** 从字节取出线网 JSON 文本（gzip 解压或纯文本） */
    private static String readMapJsonFromBytes(byte[] all) throws IOException {
        if (kindOf(all, all.length) == Kind.GZIP) {
            try (GZIPInputStream gz = new GZIPInputStream(new ByteArrayInputStream(all))) {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                byte[] buffer = new byte[4096];
                int len;
                while ((len = gz.read(buffer)) > 0) baos.write(buffer, 0, len);
                return new String(baos.toByteArray(), StandardCharsets.UTF_8);
            }
        }
        return new String(all, StandardCharsets.UTF_8);
    }

    /**
     * 读取地图JSON从文件。
     *
     * @param file 文件
     * @return 结果字符串
     */
    private static String readMapJsonFromFile(File file) throws IOException {
        /**
         * 读取地图JSON从bytes。
         *
         * @return 处理结果
         */
        return readMapJsonFromBytes(readBytesFromFile(file));
    }

    /**
     * 解析 JSON 数据并填充缓存，同时记录使用的文件名到 SharedPreferences。
     *
     * @param json     JSON 格式的地图数据字符串
     * @param context  Android 上下文
     * @param fileName 当前使用的文件名
     * @return {@code true} 如果解析成功，{@code false} 否则
     */
    private static boolean parseAndCache(String json, Context context, String fileName) {
        DataCache cache = DataCache.getInstance();
        String previousJson = cache.getJsonData();
        try {
            // 解析前清理旧地图，防止新旧城市的索引混在一起。
            cache.clear();
            cache.setJsonData(json);
            DataParser.parse();
            // 只有完整解析成功后才记录“上次使用文件”。
            saveLastMapFile(context, fileName);
            return true;
        } catch (Exception e) {
            cache.clear();
            if (previousJson != null) {
                try {
                    cache.setJsonData(previousJson);
                    DataParser.parse();
                } catch (Exception restoreError) {
                    cache.clear();
                    Log.e(TAG, "恢复原地图失败", restoreError);
                }
            }
            Log.e(TAG, "解析地图失败", e);
            return false;
        }
    }

    /**
     * 保存最近一次成功加载的地图文件名到 SharedPreferences。
     *
     * @param context  Android 上下文
     * @param fileName 文件名
     */
    private static void saveLastMapFile(Context context, String fileName) {
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        prefs.edit().putString(KEY_LAST_MAP_FILE, fileName).apply();
    }

    /**
     * 获取 assets/map 目录下所有 .json 和 .bmetro 文件列表��按文件名字典序排列。
     *
     * @param context Android 上下文
     * @return 文件名列表（仅文件名，不含路径）
     */
    public static String getActiveMapName(Context context) {
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getString(KEY_LAST_MAP_FILE, null);
    }

    /**
     * 获取built在maps。
     *
     * @param context 上下文
     * @return 结果列表
     */
    public static List<String> getBuiltInMaps(Context context) {
        /**
         * 获取asset文件。
         *
         * @param context 上下文
         * @return 处理结果
         */
        return getAssetFiles(context);
    }

    /**
     * 读取built在地图。
     *
     * @param context 上下文
     * @param name 名称
     * @return 结果字符串
     */
    public static String readBuiltInMap(Context context, String name) throws Exception {
        if (!getAssetFiles(context).contains(name)) {
            throw new IllegalArgumentException("请选择内置地图");
        }
        try (InputStream input = context.getAssets().open("map/" + name)) {
            byte[] data = readBytesFromStream(input);
            return name.endsWith(".bmetro") ? decompressGzip(data) : new String(data, StandardCharsets.UTF_8);
        }
    }

    /**
     * 获取asset文件。
     *
     * @param context 上下文
     * @return 结果列表
     */
    private static List<String> getAssetFiles(Context context) {
        try {
            String[] assetsFiles = context.getAssets().list("map");
            if (assetsFiles == null) return Collections.emptyList();
            List<String> jsonFiles = new ArrayList<>();
            for (String name : assetsFiles) {
                if (name.endsWith(".json") || name.endsWith(".bmetro")) {
                    jsonFiles.add(name);
                }
            }
            Collections.sort(jsonFiles);
            return jsonFiles;
        } catch (Exception e) {
            Log.e(TAG, "读取 assets 目录失败", e);
            return Collections.emptyList();
        }
    }

    /**
     * 解压压缩数据，自动试探 GZip 和 deflate (zlib) 两种格式。
     *
     * <p>GZip 格式的文件头以 {@code 0x1F 0x8B} 开头。若 GZip 解压失败，则回退到
     * deflate (zlib) 解压方式。</p>
     *
     * @param compressed 压缩后的字节数组
     * @return 解压后的 JSON 字符串
     * @throws Exception 解压失败时抛出
     */
    // ---------- 新增 GZip 解压 ----------
    private static String decompressGzip(byte[] compressed) throws Exception {
        Log.d(TAG, "文件头: " + String.format("%02X %02X", compressed[0], compressed[1]));
        // 部分编辑器输出的是标准 GZip，另一部分输出 zlib/deflate；按顺序尝试兼容两者。
        // 先尝试 GZip
        try {
            /**
             * decompressgzipinternal。
             *
             * @param compressed compressed 参数
             * @return 处理结果
             */
            return decompressGZipInternal(compressed);
        } catch (IOException e) {
            try {
            Log.w(TAG, "不是 GZip 格式，尝试 Deflate (zlib)");
            // 尝试 Deflate (zlib)
            /**
             * decompresszlib。
             *
             * @param compressed compressed 参数
             * @return 处理结果
             */
            return decompressZlib(compressed);
            } catch (Exception ee)
            { Log.w(TAG, ee); return ""; }
        }
    }

    /**
     * 使用 GZip 流解压字节数组。
     *
     * @param compressed 经过 GZip 压缩的字节数组
     * @return 解压后的 UTF-8 字符串
     * @throws IOException 解压失败时抛出
     */
    private static String decompressGZipInternal(byte[] compressed) throws IOException {
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream();
             GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            byte[] buffer = new byte[4096];
            int len;
            while ((len = gzip.read(buffer)) > 0) {
                baos.write(buffer, 0, len);
            }
            return new String(baos.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    /**
     * 使用 deflate (zlib) 算法解压字节数组。
     *
     * <p>使用 {@link Inflater} 且传入 {@code true} 表示期望 zlib 包装头。</p>
     *
     * @param compressed 经过 deflate 压缩的字节数组
     * @return 解压后的 UTF-8 字符串
     * @throws Exception 解压失败时抛出
     */
    private static String decompressZlib(byte[] compressed) throws Exception {
        Inflater inflater = new Inflater(true); // true 表示 zlib 头
        inflater.setInput(compressed);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        while (!inflater.finished()) {
            int count = inflater.inflate(buffer);
            baos.write(buffer, 0, count);
        }
        inflater.end();
        return new String(baos.toByteArray(), StandardCharsets.UTF_8);
    }

    /**
     * 读取文件全部字节。
     *
     * @param file 目标文件
     * @return 文件的完整字节数组
     * @throws IOException 读取失败时抛出
     */
    // 读取文件全部字节
    private static byte[] readBytesFromFile(File file) throws IOException {
        try (FileInputStream fis = new FileInputStream(file)) {
            /**
             * 读取bytes从流。
             *
             * @param fis fis 参数
             * @return 处理结果
             */
            return readBytesFromStream(fis);
        }
    }

    /**
     * 将输入流中的所有字节读入字节数组。
     *
     * @param is 输入流
     * @return 包含流中所有字节的数组
     * @throws IOException 读取失败时抛出
     */
    private static byte[] readBytesFromStream(InputStream is) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int len;
        while ((len = is.read(buffer)) > 0) {
            baos.write(buffer, 0, len);
        }
        return baos.toByteArray();
    }

    /** 去掉目录和扩展名，只留文件名主干 */
    private static String stripExtension(String fileName) {
        if (fileName == null) return "";
        String name = fileName.trim();
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) name = name.substring(slash + 1);
        int dot = name.lastIndexOf('.');
        if (dot > 0) name = name.substring(0, dot);
        return name.trim();
    }

    /**
     * copy流。
     *
     * @param in 在 参数
     * @param out out 参数
     */
    private static void copyStream(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[16 * 1024];
        int len;
        while ((len = in.read(buffer)) > 0) {
            out.write(buffer, 0, len);
        }
    }
}
